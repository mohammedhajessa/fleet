//go:build fleetembedded

package fleet

// Narrow startup seam. Installed only in a disposable Fleet export by the
// integration composer. Fleet keeps ownership of the router, setup gate,
// TLS, lifecycle and cancellation.

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"strings"

	"github.com/WatchBeam/clock"
	"github.com/fleetdm/fleet/v4/server/authz"
	"github.com/fleetdm/fleet/v4/server/config"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
	"github.com/fleetdm/fleet/v4/server/platform/endpointer"
	"github.com/fleetdm/fleet/v4/server/service/middleware/auth"
	kithttp "github.com/go-kit/kit/transport/http"
	go_mysql "github.com/go-sql-driver/mysql"
	"github.com/gorilla/mux"
)

// DPCRoutes builds the single feature-route registration function passed to
// service.MakeHandler. It fails closed unless every trusted dependency exists.
func DPCRoutes(ctx context.Context, logger *slog.Logger,
	ds native.Datastore, limiter native.EnrollHostLimiter, svc native.Service, cfg config.FleetConfig,
	kv native.KeyValueStore, clk clock.Clock, customDB *sql.DB, apk []byte, serverURL string) endpointer.HandlerRoutesFunc {
	return func(r *mux.Router, _ []kithttp.ServerOption) {
		if ds == nil || limiter == nil || svc == nil || customDB == nil || kv == nil || clk == nil || len(apk) == 0 || serverURL == "" {
			return
		}
		a := &HostAuthority{DS: ds, DB: customDB, Limiter: limiter}
		authorizer := authz.Must()
		handler := custom.Handler{
			Service: custom.Service{
				DB:     customDB,
				Server: strings.TrimRight(serverURL, "/") + strings.TrimRight(cfg.Server.URLPrefix, "/"),
				Ensure: a.Ensure,
				Verify: a.Verify,
			},
			APK:           apk,
			BootstrapTeam: BootstrapTeam(ds, kv, clk),
			AuthorizeWrite: func(r *http.Request, id uint64) (contracts.Host, error) {
				ctx := r.Context()
				h := contracts.Host{ID: id}
				err := customDB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(proposed_uuid),team_id,generation
					FROM reservations WHERE host_id=? AND state='active'`, id).Scan(&h.UUID, &h.Team, &h.Generation)
				if err != nil {
					return contracts.Host{}, contracts.ErrDenied
				}
				host, err := a.boundHost(ctx, h)
				if err != nil || authorizer.Authorize(ctx, host, native.ActionWrite) != nil {
					return contracts.Host{}, contracts.ErrDenied
				}
				return h, nil
			},
		}
		if err := handler.Valid(); err != nil {
			return
		}
		base := strings.TrimRight(cfg.Server.URLPrefix, "/") + custom.Path
		hash := sha256.Sum256(apk)
		settings := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Cache-Control", "no-store")
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]string{
				"server_url": handler.Server,
				"apk_url":    handler.Server + custom.Path + "/apk",
				"apk_sha256": hex.EncodeToString(hash[:]),
			})
		})
		r.Handle(base+"/settings",
			auth.SetRequestsContextMiddleware(svc, auth.AuthenticatedUserMiddleware(svc, http.Error, settings)),
		).Methods(http.MethodGet)
		r.HandleFunc(base+"/bootstrap", handler.BootstrapHTTP).Methods(http.MethodPost)
		r.HandleFunc(base+"/enroll", handler.EnrollHTTP).Methods(http.MethodPost)
		r.HandleFunc(base+"/apk", handler.APKHTTP).Methods(http.MethodGet)
		assignment := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			r.SetPathValue("host_id", mux.Vars(r)["host_id"])
			handler.AssignmentHTTP(w, r)
		})
		r.Handle(base+"/devices/{host_id:[0-9]+}/assignment",
			auth.SetRequestsContextMiddleware(svc, auth.AuthenticatedUserMiddleware(svc, http.Error, assignment)),
		).Methods(http.MethodPut)
		go a.reconcile(ctx, handler.Service, logger)
	}
}

// DPCEnrollmentReturnQuery preserves the custom flow in Fleet's validated SSO
// session return URL. It never accepts a caller-supplied return destination.
func DPCEnrollmentReturnQuery(r *http.Request) string {
	query := r.URL.Query()
	if query.Get("android_provider") != "fleet_dpc" {
		return ""
	}
	values := url.Values{"android_provider": {"fleet_dpc"}}
	if assignment := query.Get("assignment_to"); len(assignment) <= 512 && assignment != "" {
		values.Set("assignment_to", assignment)
	}
	return "&" + values.Encode()
}

// CustomDatabase opens only the custom schema with its own least-privilege
// runtime user. Credentials come from the process environment, never from Git.
func CustomDatabase() (*sql.DB, error) {
	cfg := go_mysql.NewConfig()
	cfg.Net, cfg.Addr = "tcp", os.Getenv("FLEET_MYSQL_ADDRESS")
	if cfg.Addr == "" {
		cfg.Addr = "mysql:3306"
	}
	cfg.DBName = "fleet_custom"
	cfg.User = os.Getenv("FLEET_CUSTOM_USER")
	cfg.Passwd = os.Getenv("FLEET_CUSTOM_PASSWORD")
	if cfg.User == "" || cfg.Passwd == "" {
		return nil, contracts.ErrDenied
	}
	conn, err := go_mysql.NewConnector(cfg)
	if err != nil {
		return nil, contracts.ErrDenied
	}
	db := sql.OpenDB(conn)
	db.SetMaxOpenConns(2)
	return db, nil
}
