//go:build fleetembedded

package fleet

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/authz"
	"github.com/fleetdm/fleet/v4/server/contexts/viewer"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const dpcOnlineWindow = 3 * time.Minute

func dpcFreshRange(now time.Time) (time.Time, time.Time) {
	now = now.UTC().Truncate(time.Microsecond)
	return now.Add(-dpcOnlineWindow), now.Add(time.Minute)
}

func dpcConnectivity(now time.Time, seen *time.Time) native.HostStatus {
	oldest, newest := dpcFreshRange(now)
	if seen == nil || seen.IsZero() || seen.After(newest) {
		return native.StatusUnknown
	}
	if seen.Before(oldest) {
		return native.StatusOffline
	}
	return native.StatusOnline
}

// Recovery history remains authoritative even if only credential rows are
// restored. A report without a usable binding cannot assert connectivity.
const dpcReportingBinding = `(
	(e.secret_digest IS NOT NULL AND NOT EXISTS (
		SELECT 1 FROM device_signing_keys k WHERE k.operation_id=r.operation_id)
		AND NOT EXISTS (SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=r.operation_id)
		AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
			AND rotation.consumed_at IS NOT NULL))
	OR (e.secret_digest IS NULL AND EXISTS (
		SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id
		AND NOT EXISTS (SELECT 1 FROM device_key_recoveries recovery
			WHERE recovery.operation_id=k.operation_id AND recovery.previous_key_version>=k.key_version)
		AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
			AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL))))`

// WithDPCConnectivity takes one request-scoped snapshot of committed heartbeat
// evidence. Core applies its normal host authorization and matches all three
// identity components before using the snapshot for filtering and counts.
func WithDPCConnectivity(ctx context.Context, now time.Time) (context.Context, error) {
	a, ok := ctx.Value(dpcTransferContextKey{}).(*HostAuthority)
	v, hasViewer := viewer.FromContext(ctx)
	if !ok || !hasViewer || v.User == nil {
		return ctx, nil
	}
	query := `SELECT r.host_id, BIN_TO_UUID(r.proposed_uuid), r.team_id,
		IF(dr.last_seen_at>=?, 'online', 'offline')
		FROM device_reports dr JOIN reservations r USING(operation_id)
		JOIN enrollment e USING(operation_id)
		WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released
		AND ` + dpcReportingBinding + ` AND dr.last_seen_at<=?`
	oldest, newest := dpcFreshRange(now)
	args := []any{oldest, newest}
	statuses := make(native.DPCConnectivity)
	if v.User.GlobalRole == nil {
		teams := v.User.TeamIDsWithAnyRole()
		if len(teams) == 0 {
			return native.WithDPCConnectivity(ctx, statuses), nil
		}
		query += " AND r.team_id IN (?" + strings.Repeat(",?", len(teams)-1) + ")"
		for _, team := range teams {
			args = append(args, team)
		}
	}
	rows, err := a.DB.QueryContext(ctx, query, args...)
	if err != nil {
		return ctx, err
	}
	defer rows.Close()
	for rows.Next() {
		var id, team uint64
		var uuid string
		var status native.HostStatus
		if err := rows.Scan(&id, &uuid, &team, &status); err != nil {
			return ctx, err
		}
		statuses[native.DPCConnectivityKey(id, uuid, team)] = status
	}
	if err := rows.Err(); err != nil {
		return ctx, err
	}
	return native.WithDPCConnectivity(ctx, statuses), nil
}

// ApplyDPCConnectivity sets only the native response connectivity. Whether an
// owner observation is known is independent, and is exposed by ObserveDPC.
func ApplyDPCConnectivity(ctx context.Context, host *native.Host, now time.Time, seen *time.Time) {
	if !native.IsCustomDPCConnectivityHost(host) {
		return
	}
	if _, ok := ctx.Value(dpcTransferContextKey{}).(*HostAuthority); !ok {
		return
	}
	if v, ok := viewer.FromContext(ctx); !ok || v.User == nil {
		return
	}
	statuses, hasSnapshot := native.DPCConnectivityFromContext(ctx)
	status := dpcConnectivity(now, seen)
	if hasSnapshot {
		status = statuses[native.DPCConnectivityKey(uint64(host.ID), host.UUID, deref(host.TeamID))]
		if status == "" {
			status = native.StatusUnknown
		}
	}
	host.DPCStatus = status
}

// DPCMonitoring is the minimal read-side projection for authorized Fleet
// hosts. Raw inventory, device identifiers, and credentials are not selected.
type DPCMonitoring struct {
	Assignment       string
	Mode             string
	ConnectivitySeen *time.Time
	Report           struct {
		LastSeen        *time.Time `json:"last_seen"`
		InventoryAt     *time.Time `json:"inventory_at"`
		OwnerObservedAt *time.Time `json:"owner_observed_at"`
		DeviceOwner     *bool      `json:"device_owner"`
		ProfileOwner    *bool      `json:"profile_owner"`
		Version         string     `json:"dpc_version,omitempty"`
	}
}

func ObserveDPC(ctx context.Context, host *native.Host) (*DPCMonitoring, error) {
	a, ok := ctx.Value(dpcTransferContextKey{}).(*HostAuthority)
	if !ok || host == nil || host.Platform != "android" || host.PlatformLike != DPCPlatformLike {
		return nil, nil
	}
	if v, ok := viewer.FromContext(ctx); !ok || v.User == nil {
		return nil, nil
	}
	h := contracts.Host{ID: uint64(host.ID), UUID: host.UUID, Team: deref(host.TeamID)}
	var seen, inventory, ownerAt sql.NullInt64
	var owner sql.NullBool
	var usable bool
	var m DPCMonitoring
	err := a.DB.QueryRowContext(ctx, `SELECT r.generation,e.assignment_to,e.management_mode,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',dr.last_seen_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',dr.inventory_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',dr.owner_observed_at),
		dr.owner_active,COALESCE(dr.dpc_version,''),`+dpcReportingBinding+` FROM reservations r
		JOIN enrollment e USING(operation_id) LEFT JOIN device_reports dr USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.state='active'
		AND NOT e.released`, h.ID, h.UUID, h.Team).Scan(
		&h.Generation, &m.Assignment, &m.Mode, &seen, &inventory, &ownerAt, &owner, &m.Report.Version, &usable)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	current, err := a.boundHost(ctx, h)
	if errors.Is(err, contracts.ErrDenied) || errors.Is(err, contracts.ErrDeleted) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if err := authz.Must().Authorize(ctx, current, native.ActionRead); err != nil {
		return nil, nil
	}
	asTime := func(v sql.NullInt64) *time.Time {
		if !v.Valid {
			return nil
		}
		return new(time.UnixMicro(v.Int64).UTC())
	}
	m.Report.LastSeen, m.Report.InventoryAt, m.Report.OwnerObservedAt = asTime(seen), asTime(inventory), asTime(ownerAt)
	if usable {
		m.ConnectivitySeen = m.Report.LastSeen
	}
	// A later heartbeat without an owner observation must not renew old owner
	// evidence or convert missing/unknown into false.
	if seen.Valid && ownerAt.Valid && owner.Valid && ownerAt.Int64 == seen.Int64 {
		switch m.Mode {
		case "device_owner":
			m.Report.DeviceOwner = &owner.Bool
		case "profile_owner":
			m.Report.ProfileOwner = &owner.Bool
		}
	}
	return &m, nil
}
