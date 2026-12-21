// Package fleet defines narrow ports for integration with the pinned Fleet service.
// Phase 3 provides no production implementation and registers no live handlers.
package fleet

import (
	"context"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type Provider string

const (
	AMAPI Provider = "amapi"
	DPC   Provider = "dpc"
)

type Target struct {
	Host     contracts.Host
	Provider Provider
}

// Hosts reads authoritative identity. Callers must fail closed on ambiguous matches.
type Hosts interface {
	Resolve(context.Context, uint64) ([]Target, error)
	Ensure(context.Context, string, contracts.Host, contracts.EnrollmentInventory) (contracts.Host, error)
}

type Scope struct {
	Team          uint64
	Search        string
	Offset, Limit uint
}

type Projection interface {
	List(context.Context, contracts.Identity, Scope) ([]Target, uint, error)
	Activity(context.Context, contracts.Identity, contracts.Host, contracts.Action) error
}

type Lease struct {
	Host   contracts.Host
	Origin string
	Path   string
}

// Transport checks fresh scoped admission and revokes older generations.
type Transport interface {
	Admit(context.Context, Lease) error
	Revoke(context.Context, contracts.Host) error
}

func ResolveDPC(ctx context.Context, hosts Hosts, expected contracts.Host) (contracts.Host, error) {
	if err := ctx.Err(); err != nil {
		return contracts.Host{}, err
	}
	if hosts == nil || expected.ID == 0 || expected.UUID == "" || expected.Generation == 0 {
		return contracts.Host{}, contracts.ErrDenied
	}
	matches, err := hosts.Resolve(ctx, expected.ID)
	if err != nil {
		return contracts.Host{}, err
	}
	if len(matches) != 1 || matches[0].Provider != DPC || matches[0].Host != expected {
		return contracts.Host{}, contracts.ErrDenied
	}
	return matches[0].Host, nil
}
