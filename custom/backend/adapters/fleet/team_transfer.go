//go:build fleetembedded

package fleet

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"slices"

	"github.com/fleetdm/fleet/v4/server/authz"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type dpcTransferContextKey struct{}

// WithDPCTransferReconciliation supplies the custom capability only to the
// Fleet API. There is deliberately no independent transfer/recovery endpoint.
func WithDPCTransferReconciliation(next http.Handler, ds native.Datastore, db *sql.DB) http.Handler {
	a := &HostAuthority{DS: ds, DB: db}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), dpcTransferContextKey{}, a)))
	})
}

// CheckDPCTeamTransfer runs after Fleet's source and destination checks, but
// before Fleet writes. Reasserting a transfer also needs authority over the
// old custom scope, even when Core already shows the destination.
func CheckDPCTeamTransfer(ctx context.Context, ids []uint, destination *uint) error {
	a, ok := ctx.Value(dpcTransferContextKey{}).(*HostAuthority)
	if !ok {
		return nil
	}
	return a.checkOrReconcileTeam(ctx, ids, destination, false)
}

// ReconcileDPCTeamTransfer is called only after Fleet commits and records the
// authorized transfer. If a process stops between commits, the mismatched
// binding stays fenced until the same native operation is authorized again.
func ReconcileDPCTeamTransfer(ctx context.Context, ids []uint, destination *uint) error {
	a, ok := ctx.Value(dpcTransferContextKey{}).(*HostAuthority)
	if !ok {
		return nil
	}
	return a.checkOrReconcileTeam(ctx, ids, destination, true)
}

func (a *HostAuthority) checkOrReconcileTeam(ctx context.Context, ids []uint, destination *uint, apply bool) error {
	ids = slices.Clone(ids)
	slices.Sort(ids)
	ids = slices.Compact(ids)
	for _, id := range ids {
		if err := a.checkOrReconcileHostTeam(ctx, id, destination, apply); err != nil {
			return err
		}
	}
	return nil
}

func (a *HostAuthority) checkOrReconcileHostTeam(ctx context.Context, id uint, destination *uint, apply bool) error {
	const read = `SELECT BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation,
		NOT e.released
		FROM reservations r JOIN enrollment e USING (operation_id)
		WHERE r.host_id=? AND r.state='active'`
	var h contracts.Host
	h.ID = uint64(id)
	var valid bool
	var tx *sql.Tx
	var row *sql.Row
	if apply {
		var err error
		tx, err = a.DB.BeginTx(ctx, nil)
		if err != nil {
			return err
		}
		defer tx.Rollback()
		row = tx.QueryRowContext(ctx, read+" FOR UPDATE", id)
	} else {
		row = a.DB.QueryRowContext(ctx, read, id)
	}
	err := row.Scan(&h.UUID, &h.Team, &h.Generation, &valid)
	if errors.Is(err, sql.ErrNoRows) {
		return nil // No active DPC enrollment to move.
	}
	if err != nil {
		return err
	}
	if !valid {
		return contracts.ErrDenied
	}
	target := deref(destination)
	if h.Team == target {
		return nil // Retry after Custom commit must not advance the generation.
	}
	var old *uint
	if h.Team != 0 {
		if uint64(uint(h.Team)) != h.Team {
			return contracts.ErrDenied
		}
		old = new(uint(h.Team))
	}
	if err := authz.Must().Authorize(ctx, &native.Host{TeamID: old}, native.ActionTransferHost); err != nil {
		return err
	}
	if !apply {
		return nil
	}
	current := h
	current.Team = target
	if _, err := a.boundHost(ctx, current); err != nil {
		return err
	}
	res, err := tx.ExecContext(ctx, `UPDATE reservations SET team_id=?,generation=generation+1
		WHERE host_id=? AND proposed_uuid=UUID_TO_BIN(?) AND state='active' AND team_id=? AND generation=?`,
		target, h.ID, h.UUID, h.Team, h.Generation)
	if err != nil {
		return err
	}
	if n, err := res.RowsAffected(); err != nil || n != 1 {
		if err != nil {
			return err
		}
		return contracts.ErrDenied
	}
	return tx.Commit()
}
