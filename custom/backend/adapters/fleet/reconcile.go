//go:build fleetembedded

package fleet

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/fleetdm/fleet/v4/server/contexts/ctxdb"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
)

// Reconcile only confirmed missing core hosts. Existing rows whose team or
// provider changed retain their binding for operator review.
func (a *HostAuthority) reconcile(ctx context.Context, svc custom.Service, logger *slog.Logger) {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	var after uint64
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			pass, cancel := context.WithTimeout(ctx, 4*time.Second)
			last, err := a.reconcileBatch(pass, svc, after)
			if purgeErr := svc.PurgeDeviceReplays(pass); purgeErr != nil && ctx.Err() == nil {
				logger.WarnContext(ctx, "DPC request replay cleanup deferred")
			}
			cancel()
			if err != nil && ctx.Err() == nil {
				logger.WarnContext(ctx, "DPC deletion reconciliation deferred")
			}
			after = last
		}
	}
}

func (a *HostAuthority) reconcileBatch(ctx context.Context, svc custom.Service, after uint64) (uint64, error) {
	const batchSize = 100
	rows, err := a.DB.QueryContext(ctx, `SELECT host_id,BIN_TO_UUID(proposed_uuid),team_id,generation
		FROM reservations WHERE host_id>? AND state='active' ORDER BY host_id LIMIT ?`, after, batchSize)
	if err != nil {
		return after, err
	}
	defer rows.Close()
	var bindings []contracts.Host
	var ids []uint
	for rows.Next() {
		var h contracts.Host
		if err := rows.Scan(&h.ID, &h.UUID, &h.Team, &h.Generation); err != nil {
			return after, err
		}
		bindings = append(bindings, h)
		ids = append(ids, uint(h.ID))
	}
	if err := rows.Err(); err != nil {
		return after, err
	}
	if len(bindings) == 0 {
		return 0, nil
	}

	ctx = ctxdb.BypassCachedMysql(ctxdb.RequirePrimary(ctx, true), true)
	hosts, err := a.DS.ListHostsLiteByIDs(ctx, ids)
	if err != nil {
		return after, err
	}
	present := make(map[uint]bool, len(hosts))
	for _, host := range hosts {
		present[host.ID] = true
	}
	var deferred error
	for _, binding := range bindings {
		if present[uint(binding.ID)] {
			continue
		}
		// Deleted re-probes the authoritative DB and fences the exact
		// ID, reservation UUID, team and generation before releasing.
		err := svc.Deleted(ctx, binding)
		if err != nil && !errors.Is(err, contracts.ErrDenied) && !errors.Is(err, custom.ErrRecovery) {
			deferred = err
		}
	}
	if len(bindings) < batchSize {
		return 0, deferred
	}
	return bindings[len(bindings)-1].ID, deferred
}
