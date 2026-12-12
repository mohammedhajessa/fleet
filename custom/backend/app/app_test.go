package app

import (
	"context"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/adapters/fleet"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

type fake struct {
	matches []fleet.Target
}

func (f *fake) Resolve(ctx context.Context, id uint64) ([]fleet.Target, error) {
	return f.matches, ctx.Err()
}
func (f *fake) Ensure(context.Context, string, string) (contracts.Host, error) {
	panic("unexpected write")
}
func (f *fake) List(context.Context, contracts.Identity, fleet.Scope) ([]fleet.Target, uint, error) {
	panic("unexpected query")
}
func (f *fake) Activity(context.Context, contracts.Identity, contracts.Host, contracts.Action) error {
	panic("unexpected activity")
}
func (f *fake) Admit(context.Context, fleet.Lease) error     { panic("unexpected socket") }
func (f *fake) Revoke(context.Context, contracts.Host) error { panic("unexpected revocation") }
func (f *fake) Allow(context.Context, contracts.Identity, contracts.Host, contracts.Action) bool {
	return true
}
func (f *fake) Decision(contracts.Action, bool) {}

func TestRoot(t *testing.T) {
	f := new(fake)
	cfg := contracts.Config{Origin: "https://fixture.invalid", RequestTimeout: time.Second}
	if _, err := New(cfg, Dependencies{}); err == nil {
		t.Fatal("missing dependencies")
	}
	a, err := New(cfg, Dependencies{f, f, f, f, f})
	if err != nil {
		t.Fatal(err)
	}
	called := 0
	bind := func(context.Context) error { called++; return nil }
	if a.Register(t.Context(), bind) != nil || a.Register(t.Context(), bind) == nil || called != 1 {
		t.Fatal("registration count", called)
	}
	h := contracts.Host{ID: 1, UUID: "a", Team: 3, Generation: 1}
	who := contracts.Identity{Kind: contracts.Operator, Subject: "admin", Team: 3}
	target := fleet.Target{Host: h, Provider: fleet.DPC}
	f.matches = []fleet.Target{target}
	if err := a.Authorize(t.Context(), who, h, contracts.ReadHost); err != nil {
		t.Fatal(err)
	}
	other := h
	other.UUID = "b"
	for _, invalid := range [][]fleet.Target{nil, {target, target}, {{Host: h, Provider: fleet.AMAPI}}, {{Host: other, Provider: fleet.DPC}}} {
		f.matches = invalid
		if a.Authorize(t.Context(), who, h, contracts.ReadHost) != contracts.ErrDenied {
			t.Fatal("invalid provider or identity accepted")
		}
	}
}
