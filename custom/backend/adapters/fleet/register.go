//go:build fleetembedded

package fleet

// Narrow startup seam. Installed only in a disposable Fleet export by the
// integration composer. Fleet keeps ownership of the router, setup gate,
// TLS, lifecycle and cancellation.

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/WatchBeam/clock"
	"github.com/fleetdm/fleet/v4/server/authz"
	"github.com/fleetdm/fleet/v4/server/config"
	"github.com/fleetdm/fleet/v4/server/contexts/viewer"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
	apkmgmt "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/apkmanagement"
	filemod "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/filemanagement"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/modules/policies"
	remotemod "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/remote"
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
	kv native.KeyValueStore, clk clock.Clock, customDB *sql.DB, apk []byte) endpointer.HandlerRoutesFunc {
	return func(r *mux.Router, _ []kithttp.ServerOption) {
		if ds == nil || limiter == nil || svc == nil || customDB == nil || kv == nil || clk == nil || len(apk) == 0 {
			return
		}
		a := &HostAuthority{DS: ds, DB: customDB, Limiter: limiter}
		wake, err := configuredWake()
		if err != nil {
			logger.Warn("Custom DPC Wake disabled by invalid private Gateway configuration")
		}
		authorizer := authz.Must()
		var configUpdateKey *ecdsa.PublicKey
		if encoded := os.Getenv("FLEET_DPC_CONFIG_UPDATE_PUBLIC_KEY"); encoded != "" {
			configUpdateKey, err = custom.ConfigVerificationKey(encoded)
			if err != nil {
				logger.Warn("Custom DPC online endpoint update disabled by invalid public verification key")
			}
		}
		serverURL := func(ctx context.Context) (string, error) {
			app, err := ds.AppConfig(ctx)
			if err != nil {
				return "", err
			}
			if app == nil {
				return "", errDPCServerURL
			}
			return canonicalDPCServer(app.ServerSettings.ServerURL, cfg.Server.URLPrefix)
		}
		handler := custom.Handler{
			Service: custom.Service{
				DB:               customDB,
				ServerURL:        serverURL,
				Ensure:           a.Ensure,
				Verify:           a.Verify,
				ProjectInventory: a.ProjectInventory,
				Wake:             wake,
			},
			APK:               apk,
			BootstrapTeam:     BootstrapTeam(ds, kv, clk),
			ConfigUpdateKey:   configUpdateKey,
			EnableKeyRotation: os.Getenv("FLEET_DPC_ENABLE_KEY_ROTATION") == "true",
			AuthorizeConfigWrite: func(r *http.Request) error {
				return authorizer.Authorize(r.Context(), &native.AppConfig{}, native.ActionWrite)
			},
			AuthorizeRead: func(r *http.Request, id uint64) (contracts.Host, error) {
				ctx := r.Context()
				h := contracts.Host{ID: id}
				err := customDB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(proposed_uuid),team_id,generation
					FROM reservations WHERE host_id=? AND state='active'`, id).Scan(&h.UUID, &h.Team, &h.Generation)
				if err != nil {
					return contracts.Host{}, contracts.ErrDenied
				}
				host, err := a.boundHost(ctx, h)
				if err != nil || authorizer.Authorize(ctx, host, native.ActionRead) != nil {
					return contracts.Host{}, contracts.ErrDenied
				}
				return h, nil
			},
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
		handler.AuthorizeKeyRecovery, err = configuredRecoveryPolicy(handler.AuthorizeWrite)
		if err != nil {
			logger.Warn("Custom DPC incident recovery disabled by invalid independent approval configuration")
		}
		handler.AuthorizeTrustedEnrollment = configuredTrustedEnrollment(handler.AuthorizeConfigWrite)
		handler.DisableLegacyEnrollment = os.Getenv("FLEET_DPC_DISABLE_LEGACY_ENROLLMENT") == "true" ||
			(handler.AuthorizeTrustedEnrollment != nil && os.Getenv("FLEET_DPC_ALLOW_LEGACY_ENROLLMENT") != "true")
		handler.RequireKeystoreEnrollment = os.Getenv("FLEET_DPC_REQUIRE_KEYSTORE_ENROLLMENT") == "true"
		appsDir := strings.TrimSpace(os.Getenv("FLEET_DPC_APPS_DIR"))
		if appsDir == "" {
			appsDir = filepath.Join(os.TempDir(), "fleet-dpc-apps")
		}
		var maxAPKBytes int64
		if raw := strings.TrimSpace(os.Getenv("FLEET_DPC_MAX_APK_BYTES")); raw != "" {
			if parsed, parseErr := strconv.ParseInt(raw, 10, 64); parseErr == nil && parsed > 0 {
				maxAPKBytes = parsed
			}
		}
		authorizeRead := func(r *http.Request) error {
			v, ok := viewer.FromContext(r.Context())
			if !ok || v.User == nil {
				return contracts.ErrDenied
			}
			return nil
		}
		authorizeGlobalWrite := func(r *http.Request) (uint64, error) {
			v, ok := viewer.FromContext(r.Context())
			if !ok || v.User == nil || v.User.GlobalRole == nil {
				return 0, contracts.ErrDenied
			}
			role := *v.User.GlobalRole
			if role != native.RoleAdmin && role != native.RoleMaintainer {
				return 0, contracts.ErrDenied
			}
			return uint64(v.User.ID), nil
		}
		authorizeTeamWrite := func(r *http.Request, teamID uint64) (uint64, error) {
			v, ok := viewer.FromContext(r.Context())
			if !ok || v.User == nil {
				return 0, contracts.ErrDenied
			}
			if v.User.GlobalRole != nil {
				role := *v.User.GlobalRole
				if role == native.RoleAdmin || role == native.RoleMaintainer {
					return uint64(v.User.ID), nil
				}
			}
			for _, t := range v.User.Teams {
				if uint64(t.ID) == teamID && (t.Role == native.RoleAdmin || t.Role == native.RoleMaintainer) {
					return uint64(v.User.ID), nil
				}
			}
			return 0, contracts.ErrDenied
		}
		authorizeHostWrite := func(r *http.Request, id uint64) (contracts.Host, uint64, error) {
			v, ok := viewer.FromContext(r.Context())
			if !ok || v.User == nil {
				return contracts.Host{}, 0, contracts.ErrDenied
			}
			h, err := handler.AuthorizeWrite(r, id)
			if err != nil {
				return contracts.Host{}, 0, contracts.ErrDenied
			}
			return h, uint64(v.User.ID), nil
		}
		apkHandler := apkmgmt.Handler{
			Service: apkmgmt.Service{
				DB:              customDB,
				Store:           apkmgmt.FileStore{Dir: appsDir, MaxBytes: maxAPKBytes},
				ServerURL:       serverURL,
				IssueAppCommand: handler.Service.IssueAppCommand,
			},
			AuthorizeCatalogRead:  authorizeRead,
			AuthorizeCatalogWrite: authorizeGlobalWrite,
			AuthorizeTeamWrite:    authorizeTeamWrite,
			AuthorizeHostRead:     handler.AuthorizeRead,
			AuthorizeHostWrite:    authorizeHostWrite,
			AuthenticateDevice:    handler.AuthenticateDeviceGet,
			LogError: func(ctx context.Context, op string, err error) {
				if logger != nil {
					logger.ErrorContext(ctx, "Custom DPC APK handler error", "op", op, "err", err)
				}
			},
		}
		policyLogErr := func(ctx context.Context, op string, err error) {
			if logger != nil {
				logger.ErrorContext(ctx, "Custom DPC profile handler error", "op", op, "err", err)
			}
		}
		policyHandler := policies.Handler{
			Service: policies.Service{
				DB:                  customDB,
				IssueProfileCommand: handler.Service.IssueProfileCommand,
				LogError:            policyLogErr,
			},
			AuthorizeRead:        authorizeRead,
			AuthorizeGlobalWrite: authorizeGlobalWrite,
			AuthorizeTeamWrite:   authorizeTeamWrite,
			AuthorizeHostRead:    handler.AuthorizeRead,
			AuthorizeHostWrite:   authorizeHostWrite,
			LogError:             policyLogErr,
		}
		remoteRelay, relayErr := configuredRemoteRelay()
		if relayErr != nil {
			logger.Warn("Custom DPC Remote Control disabled by invalid private Gateway configuration")
		}
		remoteLogErr := func(ctx context.Context, op string, err error) {
			if logger != nil {
				logger.ErrorContext(ctx, "Custom DPC remote control handler error", "op", op, "err", err)
			}
		}
		remoteHandler := remotemod.Handler{
			Service: remotemod.Service{
				DB:           customDB,
				Relay:        remoteRelay,
				ServerURL:    serverURL,
				VerifyHost:   a.Verify,
				IssueCommand: handler.Service.IssueRemoteCommand,
				LogError:     remoteLogErr,
			},
			AuthorizeHostRead:  handler.AuthorizeRead,
			AuthorizeHostWrite: authorizeHostWrite,
		}
		fileRelay, fileRelayErr := configuredFileRelay()
		if fileRelayErr != nil {
			logger.Warn("Custom DPC Remote File Management disabled by invalid private Gateway configuration")
		}
		fileLogErr := func(ctx context.Context, op string, err error) {
			if logger != nil {
				logger.ErrorContext(ctx, "Custom DPC file management handler error", "op", op, "err", err)
			}
		}
		fileHandler := filemod.Handler{
			Service: filemod.Service{
				DB:           customDB,
				Relay:        fileRelay,
				Grace:        filemod.NewGraceTracker(0),
				ServerURL:    serverURL,
				VerifyHost:   a.Verify,
				IssueCommand: handler.Service.IssueRemoteCommand,
				LogError:     fileLogErr,
			},
			AuthorizeHostRead:  handler.AuthorizeRead,
			AuthorizeHostWrite: authorizeHostWrite,
		}
		if apkHandler.Valid() == nil {
			handler.Service.OnDeviceSynced = apkHandler.Service.ReconcileDevicePolicies
		}
		if policyHandler.Valid() == nil {
			handler.Service.OnHeartbeatPolicy = policyHandler.Service.HandleHeartbeatChecksum
			handler.Service.OnProfileResult = policyHandler.Service.HandleProfileResult
		}
		if remoteHandler.Valid() == nil {
			handler.Service.OnRemoteCommandResult = remoteHandler.Service.HandleCommandResult
		}
		if fileHandler.Valid() == nil {
			handler.Service.OnFileCommandResult = fileHandler.Service.HandleCommandResult
		}

		base := strings.TrimRight(cfg.Server.URLPrefix, "/") + custom.Path
		hash := sha256.Sum256(apk)
		settings := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Cache-Control", "no-store")
			server, err := serverURL(r.Context())
			if err != nil {
				http.Error(w, "Fleet Server URL unavailable", http.StatusServiceUnavailable)
				return
			}
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]string{
				"server_url": server,
				"apk_url":    server + custom.Path + "/apk",
				"apk_sha256": hex.EncodeToString(hash[:]),
			})
		})
		r.Handle(base+"/settings",
			auth.SetRequestsContextMiddleware(svc, auth.AuthenticatedUserMiddleware(svc, http.Error, settings)),
		).Methods(http.MethodGet)
		if !handler.DisableLegacyEnrollment {
			r.HandleFunc(base+"/bootstrap", handler.BootstrapHTTP).Methods(http.MethodPost)
			r.HandleFunc(base+"/enroll", handler.EnrollHTTP).Methods(http.MethodPost)
		} else {
			logger.Info("Custom DPC legacy /bootstrap and /enroll disabled; Keystore trusted enrollment required")
		}
		r.HandleFunc(base+"/heartbeat", handler.HeartbeatHTTP).Methods(http.MethodPost)
		r.HandleFunc(base+"/inventory", handler.InventoryHTTP).Methods(http.MethodPost)
		r.HandleFunc(base+"/commands/pending", handler.PendingCommandsHTTP).Methods(http.MethodGet)
		r.HandleFunc(base+"/results", handler.ResultsHTTP).Methods(http.MethodPost)
		r.Handle(custom.VerifyBindingPath, restoreDPCPathPrefix(
			http.HandlerFunc(handler.VerifyBindingHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
		if handler.AuthorizeTrustedEnrollment != nil {
			r.Handle(base+"/trusted_enrollment/prepare", auth.SetRequestsContextMiddleware(svc,
				auth.AuthenticatedUserMiddleware(svc, http.Error, http.HandlerFunc(handler.PrepareTrustedEnrollmentHTTP)))).Methods(http.MethodPost)
			r.Handle(custom.Path+"/trusted_enrollment/complete", restoreDPCPathPrefix(
				http.HandlerFunc(handler.CompleteTrustedEnrollmentHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
			r.Handle(custom.Path+"/trusted_enrollment/confirm", restoreDPCPathPrefix(
				http.HandlerFunc(handler.ConfirmDeviceKeyHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
		}
		if handler.EnableKeyRotation {
			r.Handle(custom.KeyRotationPreparePath, restoreDPCPathPrefix(
				http.HandlerFunc(handler.PrepareRotationHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
			r.Handle(custom.KeyRotationCompletePath, restoreDPCPathPrefix(
				http.HandlerFunc(handler.CompleteRotationHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
		}
		if handler.AuthorizeKeyRecovery != nil {
			r.Handle(base+"/key_recovery/approve", auth.SetRequestsContextMiddleware(svc,
				auth.AuthenticatedUserMiddleware(svc, http.Error, http.HandlerFunc(handler.ApproveDeviceKeyRecoveryHTTP)))).Methods(http.MethodPost)
			r.Handle(custom.KeyRecoveryCompletePath, restoreDPCPathPrefix(
				http.HandlerFunc(handler.CompleteDeviceKeyRecoveryHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
			r.Handle(custom.KeyRecoveryConfirmPath, restoreDPCPathPrefix(
				http.HandlerFunc(handler.ConfirmDeviceKeyHTTP), cfg.Server.URLPrefix)).Methods(http.MethodPost)
		}
		if wake != nil {
			prefix := strings.TrimRight(cfg.Server.URLPrefix, "/")
			r.HandleFunc(prefix+custom.WakeRegisterPath, handler.WakeRegisterHTTP).Methods(http.MethodPost)
			r.HandleFunc(prefix+custom.WakePath, handler.WakeConnectHTTP).Methods(http.MethodGet)
			go handler.RunWake(ctx)
		}
		r.Handle(base+"/commands", auth.SetRequestsContextMiddleware(svc,
			auth.AuthenticatedUserMiddleware(svc, http.Error, http.HandlerFunc(handler.IssueCommandHTTP)))).Methods(http.MethodPost)
		r.HandleFunc(base+"/apk", handler.APKHTTP).Methods(http.MethodGet)
		withVars := func(next http.HandlerFunc) http.HandlerFunc {
			return func(w http.ResponseWriter, r *http.Request) {
				for k, v := range mux.Vars(r) {
					r.SetPathValue(k, v)
				}
				next(w, r)
			}
		}
		authed := func(next http.HandlerFunc) http.Handler {
			return auth.SetRequestsContextMiddleware(svc,
				auth.AuthenticatedUserMiddleware(svc, http.Error, withVars(next)))
		}
		r.Handle(base+"/devices/{host_id:[0-9]+}/assignment", authed(handler.AssignmentHTTP)).Methods(http.MethodPut)
		r.Handle(base+"/hosts/{host_id:[0-9]+}/device-apps", authed(handler.ListDeviceAppsHTTP)).Methods(http.MethodGet)
		r.Handle(base+"/hosts/{host_id:[0-9]+}/device-apps/action", authed(handler.DeviceAppActionHTTP)).Methods(http.MethodPost)
		r.Handle(base+"/hosts/{host_id:[0-9]+}/device-actions", authed(handler.DeviceActionHTTP)).Methods(http.MethodPost)
		r.Handle(base+"/hosts/{host_id:[0-9]+}/commands", authed(handler.ListHostCommandsHTTP)).Methods(http.MethodGet)

		if apkHandler.Valid() == nil {
			listDPCHosts := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				ctx := r.Context()
				v, ok := viewer.FromContext(ctx)
				if !ok || v.User == nil {
					http.Error(w, "access denied", http.StatusForbidden)
					return
				}
				rows, qErr := customDB.QueryContext(ctx, `SELECT r.host_id,BIN_TO_UUID(r.proposed_uuid),
					r.team_id,r.generation,e.assignment_to,e.management_mode
					FROM reservations r JOIN enrollment e USING(operation_id)
					WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released
					ORDER BY r.host_id ASC LIMIT 2000`)
				if qErr != nil {
					http.Error(w, "internal error", http.StatusInternalServerError)
					return
				}
				defer rows.Close()
				type dpcHostSummary struct {
					ID             uint64 `json:"id"`
					Hostname       string `json:"hostname"`
					AssignmentTo   string `json:"assignment_to"`
					TeamID         uint64 `json:"team_id"`
					ManagementMode string `json:"management_mode"`
				}
				hosts := []dpcHostSummary{}
				for rows.Next() {
					var h contracts.Host
					var assignTo, mode string
					if scanErr := rows.Scan(&h.ID, &h.UUID, &h.Team, &h.Generation, &assignTo, &mode); scanErr != nil {
						continue
					}
					nativeHost, bErr := a.boundHost(ctx, h)
					if bErr != nil || authorizer.Authorize(ctx, nativeHost, native.ActionRead) != nil {
						continue
					}
					name := nativeHost.DisplayName()
					if name == "" {
						name = nativeHost.Hostname
					}
					hosts = append(hosts, dpcHostSummary{
						ID:             h.ID,
						Hostname:       name,
						AssignmentTo:   assignTo,
						TeamID:         h.Team,
						ManagementMode: mode,
					})
				}
				w.Header().Set("Cache-Control", "no-store")
				w.Header().Set("Content-Type", "application/json")
				_ = json.NewEncoder(w).Encode(map[string]any{"hosts": hosts})
			})
			r.Handle(base+"/hosts", authed(listDPCHosts)).Methods(http.MethodGet)
			r.Handle(base+"/apps", authed(apkHandler.ListAppsHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/apps", authed(apkHandler.CreateAppHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/apps/{app_id:[0-9]+}", authed(apkHandler.GetAppHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/apps/{app_id:[0-9]+}", authed(apkHandler.UpdateAppHTTP)).Methods(http.MethodPut)
			r.Handle(base+"/apps/{app_id:[0-9]+}", authed(apkHandler.DeleteAppHTTP)).Methods(http.MethodDelete)
			r.Handle(base+"/apps/{app_id:[0-9]+}/assignments", authed(apkHandler.UpsertAssignmentHTTP)).Methods(http.MethodPut)
			r.Handle(base+"/apps/{app_id:[0-9]+}/assignments", authed(apkHandler.DeleteAssignmentHTTP)).Methods(http.MethodDelete)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/apps", authed(apkHandler.ListHostAppsHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/apps/{app_id:[0-9]+}/install",
				authed(apkHandler.HostAppActionHTTP(apkmgmt.CommandInstallApp))).Methods(http.MethodPost)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/apps/{app_id:[0-9]+}/uninstall",
				authed(apkHandler.HostAppActionHTTP(apkmgmt.CommandUninstallApp))).Methods(http.MethodPost)

			r.HandleFunc(base+"/catalog", apkHandler.DeviceCatalogHTTP).Methods(http.MethodGet)
			r.HandleFunc(base+"/apps/{app_id:[0-9]+}/apk", withVars(apkHandler.DeviceDownloadAPKHTTP)).Methods(http.MethodGet)
		}
		if policyHandler.Valid() == nil {
			r.Handle(base+"/profiles/summary", authed(policyHandler.SummaryHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/profiles/hosts", authed(policyHandler.ListHostStatesHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/profiles", authed(policyHandler.ListProfilesHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/profiles", authed(policyHandler.CreateProfileHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}", authed(policyHandler.GetProfileHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}", authed(policyHandler.UpdateProfileHTTP)).Methods(http.MethodPut)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}", authed(policyHandler.DeleteProfileHTTP)).Methods(http.MethodDelete)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}/targets", authed(policyHandler.UpsertTargetHTTP)).Methods(http.MethodPut)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}/targets", authed(policyHandler.DeleteTargetHTTP)).Methods(http.MethodDelete)
			r.Handle(base+"/profiles/{profile_id:[0-9]+}/resend", authed(policyHandler.ResendProfileHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/profile-status", authed(policyHandler.HostProfileStatusHTTP)).Methods(http.MethodGet)
		}
		if remoteHandler.Valid() == nil {
			prefix := strings.TrimRight(cfg.Server.URLPrefix, "/")
			r.Handle(base+"/hosts/{host_id:[0-9]+}/remote/sessions", authed(remoteHandler.ListHostSessionsHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/remote/sessions", authed(remoteHandler.StartSessionHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/remote/sessions/{session_uuid}/stop", authed(remoteHandler.StopSessionHTTP)).Methods(http.MethodPost)
			r.HandleFunc(prefix+remotemod.DeviceWSPath, remoteHandler.DeviceWSHTTP).Methods(http.MethodGet)
			r.HandleFunc(prefix+remotemod.ViewerWSPath, remoteHandler.ViewerWSHTTP).Methods(http.MethodGet)
			r.HandleFunc(prefix+remotemod.ControlWSPath, remoteHandler.ControlWSHTTP).Methods(http.MethodGet)
		}
		if fileHandler.Valid() == nil {
			prefix := strings.TrimRight(cfg.Server.URLPrefix, "/")
			r.Handle(base+"/hosts/{host_id:[0-9]+}/files/sessions", authed(fileHandler.ListHostSessionsHTTP)).Methods(http.MethodGet)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/files/sessions", authed(fileHandler.StartSessionHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/files/sessions/{session_uuid}/reattach", authed(fileHandler.ReattachSessionHTTP)).Methods(http.MethodPost)
			r.Handle(base+"/hosts/{host_id:[0-9]+}/files/sessions/{session_uuid}/stop", authed(fileHandler.StopSessionHTTP)).Methods(http.MethodPost)
			r.HandleFunc(prefix+filemod.DeviceWSPath, fileHandler.DeviceWSHTTP).Methods(http.MethodGet)
			r.HandleFunc(prefix+filemod.ClientWSPath, fileHandler.ClientWSHTTP).Methods(http.MethodGet)
		}
		go a.reconcile(ctx, handler.Service, logger)
	}
}

var errDPCServerURL = errors.New("invalid or missing Fleet Server URL")

// Use Fleet's configured address, never the incoming Host or a DPC override.
// As with Fleet's service links, append the runtime prefix only if absent.
func canonicalDPCServer(serverURL, prefix string) (string, error) {
	base := strings.TrimRight(strings.TrimSpace(serverURL), "/")
	u, err := url.Parse(base)
	if err != nil || u.Hostname() == "" || (u.Scheme != "https" && u.Scheme != "http") ||
		u.User != nil || u.ForceQuery || u.RawQuery != "" || strings.Contains(base, "#") {
		return "", errDPCServerURL
	}
	prefix = strings.TrimRight(prefix, "/")
	if prefix != "" && !strings.HasSuffix(u.Path, prefix) {
		return url.JoinPath(base, prefix)
	}
	return base, nil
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
	maxOpen := 16
	if raw := os.Getenv("FLEET_CUSTOM_MAX_OPEN_CONNS"); raw != "" {
		if n, err := strconv.Atoi(raw); err == nil && n >= 2 && n <= 64 {
			maxOpen = n
		}
	}
	db.SetMaxOpenConns(maxOpen)
	db.SetMaxIdleConns(maxOpen / 2)
	return db, nil
}
