// Package app owns the composition boundary. No Fleet business logic belongs here.
package app

import (
	"context"
	"errors"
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
