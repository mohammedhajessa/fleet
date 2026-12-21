package app

import (
	"context"
	"database/sql"
	"net/http"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/adapters/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
)

func (a *App) enrollment(db *sql.DB) android.Service {
	return android.Service{
		DB: db, Server: a.config.Origin, Ensure: a.deps.Hosts.Ensure,
		Verify: func(ctx context.Context, host contracts.Host) error {
			_, err := fleet.ResolveDPC(ctx, a.deps.Hosts, host)
			return err
		},
	}
}

// ReconcileDeletion receives internal lifecycle hints, never a public delete request.
func (a *App) ReconcileDeletion(ctx context.Context, db *sql.DB, host contracts.Host) error {
	if db == nil {
		return contracts.ErrDenied
	}
	return a.enrollment(db).Deleted(ctx, host)
}

// RegisterEnrollment binds to a private subrouter, after Fleet setup and store checks.
// Both callbacks must use Fleet's authenticated request context, never body-supplied roles.
func (a *App) RegisterEnrollment(ctx context.Context, mux *http.ServeMux, db *sql.DB, apk []byte,
	bootstrap func(*http.Request, string) (uint64, error),
	operator func(*http.Request, uint64) (contracts.Identity, contracts.Host, error)) error {
	if bootstrap == nil || operator == nil {
		return contracts.ErrDenied
	}
	h := android.Handler{
		Service: a.enrollment(db),
		APK:     apk, BootstrapTeam: bootstrap,
		AuthorizeWrite: func(r *http.Request, id uint64) (contracts.Host, error) {
			who, host, err := operator(r, id)
			if err != nil || host.ID != id {
				return contracts.Host{}, contracts.ErrDenied
			}
			return host, a.Authorize(r.Context(), who, host, contracts.WriteAssignment)
		},
	}
	return a.Register(ctx, func(ctx context.Context) error { return h.Register(ctx, mux) })
}
