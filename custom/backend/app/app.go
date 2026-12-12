// Package app owns the composition boundary. No Fleet business logic belongs here.
package app

import (
	"context"
	"database/sql"
	"errors"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/storage"
	"sync"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/adapters/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type Dependencies struct {
	Hosts      fleet.Hosts
	Projection fleet.Projection
	Transport  fleet.Transport
	Auth       contracts.Authorizer
	Audit      contracts.Audit
}

type App struct {
	config     contracts.Config
	deps       Dependencies
	mu         sync.Mutex
	registered bool
}

func New(config contracts.Config, d Dependencies) (*App, error) {
	if err := config.Validate(); err != nil {
		return nil, err
	}
	if d.Hosts == nil || d.Projection == nil || d.Transport == nil || d.Auth == nil || d.Audit == nil {
		return nil, errors.New("missing platform dependency")
	}
	return &App{config: config, deps: d}, nil
}

// Register is a one-shot startup guard. A partial failure requires a fresh root.
func (a *App) Register(ctx context.Context, bind func(context.Context) error) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	a.mu.Lock()
	if a.registered || bind == nil {
		a.mu.Unlock()
		return errors.New("invalid or duplicate registration")
	}
	a.registered = true
	a.mu.Unlock()
	return bind(ctx)
}

func (a *App) Authorize(ctx context.Context, who contracts.Identity, expected contracts.Host, action contracts.Action) error {
	ctx, cancel := context.WithTimeout(ctx, a.config.RequestTimeout)
	defer cancel()
	h, err := fleet.ResolveDPC(ctx, a.deps.Hosts, expected)
	if err != nil {
		return err
	}
	return contracts.Check(ctx, a.deps.Auth, a.deps.Audit, who, h, action)
}

// CheckStores verifies the actual database and authenticated principal of each pool.
// Do not include driver errors in the startup log because they can contain credentials.
func CheckStores(ctx context.Context, owners storage.Ownership, core, custom *sql.DB) error {
	if err := owners.Validate(); err != nil {
		return err
	}
	if core == nil || custom == nil || core == custom {
		return storage.ErrUnsafe
	}
	for _, binding := range []struct {
		db   *sql.DB
		want storage.Pool
	}{{core, owners.Core}, {custom, owners.Custom}} {
		var schema, user string
		err := binding.db.QueryRowContext(ctx, "SELECT DATABASE(), SUBSTRING_INDEX(CURRENT_USER(), '@', 1)").Scan(&schema, &user)
		if err != nil || schema != binding.want.Schema || user != binding.want.RuntimeUser {
			return storage.ErrUnsafe
		}
	}
	return nil
}
