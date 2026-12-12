//go:build fleetembedded

package fleet

import (
	"errors"
	"net/http"
	"sync"

	"github.com/WatchBeam/clock"
	"github.com/fleetdm/fleet/v4/pkg/mdm"
	native "github.com/fleetdm/fleet/v4/server/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// BootstrapTeam uses the same secret, OTA policy and server-side session as Fleet.
// The request body cannot assert a team, an IdP identity or a session ID.
func BootstrapTeam(ds native.AndroidDatastore, kv native.KeyValueStore, clk clock.Clock) func(*http.Request, string) (uint64, error) {
	// Fleet exposes separate Validate and Consume operations. Serialize their use
	// inside this registration so concurrent bootstrap requests cannot both win.
	var sessionMu sync.Mutex
	return func(r *http.Request, secret string) (uint64, error) {
		ctx := r.Context()
		if ds == nil || secret == "" {
			return 0, contracts.ErrDenied
		}
		enroll, err := ds.VerifyEnrollSecret(ctx, secret)
		if err != nil || enroll == nil {
			return 0, contracts.ErrDenied
		}
		cfg, err := ds.AppConfig(ctx)
		if err != nil {
			return 0, err
		}
		if cfg == nil {
			return 0, contracts.ErrDenied
		}
		required, err := mdm.RequiresEnrollOTAAuthentication(ctx, ds, secret, cfg.MDM.MacOSSetup.EnableEndUserAuthentication)
		if err != nil {
			return 0, err
		}
		cookie, err := r.Cookie(mdm.BYODIdpCookieName)
		if err != nil && !errors.Is(err, http.ErrNoCookie) {
			return 0, contracts.ErrDenied
		}
		if cookie != nil {
			if cookie.Valid() != nil || kv == nil || clk == nil {
				return 0, contracts.ErrDenied
			}
			sessionMu.Lock()
			defer sessionMu.Unlock()
			if err := ctx.Err(); err != nil {
				return 0, err
			}
			uuid, err := mdm.ValidateBYODIdPSession(ctx, kv, clk, cookie.Value)
			var expired *native.AuthRequiredError
			if err != nil && !errors.As(err, &expired) {
				return 0, err
			}
			if err == nil && uuid != "" {
				account, err := ds.GetMDMIdPAccountByUUID(ctx, uuid)
				if err != nil || account == nil {
					return 0, contracts.ErrDenied
				}
				if err = mdm.ConsumeBYODIdPSession(ctx, kv, clk, cookie.Value); err != nil {
					return 0, err
				}
				required = false
			}
		}
		if required {
			return 0, contracts.ErrDenied
		}
		if enroll.TeamID == nil {
			return 0, nil
		}
		return uint64(*enroll.TeamID), nil
	}
}
