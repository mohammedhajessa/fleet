//go:build fleetembedded

package fleet

// Real Fleet-backed host authority. Only compiled inside the pinned Fleet module.
// It never writes provider columns or invents a device identity.

import (
	"context"
	"database/sql"
	"errors"

	"github.com/fleetdm/fleet/v4/server/contexts/ctxdb"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// DPCPlatformLike identifies rows excluded by the native Android and Orbit
// enrollment matchers in the integration candidate.
const DPCPlatformLike = "fleet-dpc"

type HostAuthority struct {
	DS      native.Datastore
	DB      *sql.DB
	Limiter native.EnrollHostLimiter
}

func (a *HostAuthority) Verify(ctx context.Context, h contracts.Host) error {
	_, err := a.boundHost(ctx, h)
	return err
}

func (a *HostAuthority) boundHost(ctx context.Context, h contracts.Host) (*native.Host, error) {
	if h.ID == 0 || uint64(uint(h.ID)) != h.ID || h.UUID == "" || h.Generation == 0 {
		return nil, contracts.ErrDenied
	}
	ctx = ctxdb.BypassCachedMysql(ctxdb.RequirePrimary(ctx, true), true)
	host, err := a.DS.Host(ctx, uint(h.ID))
	if err != nil {
		if native.IsNotFound(err) {
			// A replacement or collision at the same UUID is ambiguous.
			if _, err := a.DS.HostByUUID(ctx, h.UUID); native.IsNotFound(err) {
				return nil, contracts.ErrDeleted
			} else if err != nil {
				return nil, err
			}
			return nil, contracts.ErrDenied
		}
		return nil, err
	}
	if host == nil || host.UUID != h.UUID || deref(host.TeamID) != h.Team ||
		host.Platform != "android" || host.PlatformLike != DPCPlatformLike ||
		host.NodeKey != nil || host.OrbitNodeKey != nil || host.OsqueryHostID != nil {
		return nil, contracts.ErrDenied
	}
	return host, nil
}

func (a *HostAuthority) Ensure(ctx context.Context, op string, h contracts.Host, inventory contracts.EnrollmentInventory) (contracts.Host, error) {
	if h.UUID == "" || uint64(uint(h.Team)) != h.Team {
		return contracts.Host{}, contracts.ErrDenied
	}
	tx, err := a.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.Host{}, err
	}
	defer tx.Rollback()

	// Serialize creation among Fleet processes using the custom reservation.
	// Lock only this operation; do not hold its enrollment-token lock while
	// calling the Fleet datastore.
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(host_id,0) FROM reservations
		WHERE operation_id=? AND proposed_uuid=UUID_TO_BIN(?) AND team_id=? AND generation=? AND state='reserved'
		FOR UPDATE`, op, h.UUID, h.Team, h.Generation).Scan(&h.ID)
	if errors.Is(err, sql.ErrNoRows) {
		return contracts.Host{}, contracts.ErrDenied
	}
	if err != nil {
		return contracts.Host{}, err
	}
	if h.ID != 0 {
		return h, tx.Commit()
	}

	// HostByUUID has LIMIT 1. Treat any result as a conflict; an unbound
	// native row is never evidence that this operation created it.
	ctx = ctxdb.BypassCachedMysql(ctxdb.RequirePrimary(ctx, true), true)
	if _, err := a.DS.HostByUUID(ctx, h.UUID); err == nil {
		return contracts.Host{}, contracts.ErrDenied
	} else if !native.IsNotFound(err) {
		return contracts.Host{}, err
	}
	allowed, err := a.Limiter.CanEnrollNewHost(ctx)
	if err != nil {
		return contracts.Host{}, err
	}
	if !allowed {
		return contracts.Host{}, contracts.ErrDenied
	}

	var teamID *uint
	if h.Team != 0 {
		id := uint(h.Team)
		teamID = &id
	}
	// DPC authentication uses the custom digest. This row must not carry
	// credentials or identifiers usable by osquery, Orbit, or AMAPI.
	created, err := a.DS.NewHost(ctx, &native.Host{
		Hostname:     inventory.Hostname,
		UUID:         h.UUID,
		Platform:     "android",
		PlatformLike: DPCPlatformLike,
		TeamID:       teamID,
	})
	if err != nil {
		return contracts.Host{}, err
	}
	if created == nil || created.ID == 0 {
		return contracts.Host{}, contracts.ErrDenied
	}
	h.ID = uint64(created.ID)
	if _, err := tx.ExecContext(ctx, `UPDATE reservations SET host_id=? WHERE operation_id=?`, h.ID, op); err != nil {
		return contracts.Host{}, err
	}
	return h, tx.Commit()
}

func deref(value *uint) uint64 {
	if value == nil {
		return 0
	}
	return uint64(*value)
}
