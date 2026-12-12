package fleet

import (
	"context"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"testing"
)

// Synthetic lease admission only. A real gateway must query current authority.
type fakeGateway struct{ current contracts.Host }

type lookup struct {
	Hosts
	rows []Target
}

func (l lookup) Resolve(context.Context, uint64) ([]Target, error) { return l.rows, nil }

func TestResolveDPCCollisions(t *testing.T) {
	want := contracts.Host{ID: 2, UUID: "shared", Team: 2, Generation: 3}
	valid := Target{Host: want, Provider: DPC}
	native := Target{Host: want, Provider: AMAPI}
	for name, rows := range map[string][]Target{
		"deleted": nil, "native": {native}, "ambiguous": {valid, native},
		"duplicate":  {valid, valid},
		"other team": {{Host: contracts.Host{ID: 2, UUID: "shared", Team: 3, Generation: 3}, Provider: DPC}},
		"reused id":  {{Host: contracts.Host{ID: 2, UUID: "new", Team: 2, Generation: 3}, Provider: DPC}},
		"stale":      {{Host: contracts.Host{ID: 2, UUID: "shared", Team: 2, Generation: 4}, Provider: DPC}},
	} {
		if got, err := ResolveDPC(t.Context(), lookup{rows: rows}, want); err != contracts.ErrDenied || got != (contracts.Host{}) {
			t.Errorf("%s: exposed target %+v, error %v", name, got, err)
		}
	}
	if got, err := ResolveDPC(t.Context(), lookup{rows: []Target{valid}}, want); err != nil || got != want {
		t.Fatal(got, err)
	}
}

func (g *fakeGateway) Admit(ctx context.Context, l Lease) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if l.Origin != "https://fixture.invalid" || l.Host != g.current || l.Host.Generation == 0 {
		return contracts.ErrDenied
	}
	switch l.Path {
	case "/remote/ws/wake", "/remote/ws/device", "/remote/ws/viewer", "/remote/ws/control", "/remote/ws/files/device", "/remote/ws/files/viewer":
		return nil
	}
	return contracts.ErrDenied
}
func (g *fakeGateway) Revoke(ctx context.Context, h contracts.Host) error {
	if h == g.current {
		g.current.Generation++
	}
	return ctx.Err()
}
func TestLeaseFence(t *testing.T) {
	h := contracts.Host{ID: 1, UUID: "test", Team: 3, Generation: 1}
	var gateway Transport = &fakeGateway{h}
	lease := Lease{Host: h, Origin: "https://fixture.invalid", Path: "/remote/ws/wake"}
	if gateway.Admit(t.Context(), lease) != nil {
		t.Fatal("valid lease")
	}
	wrong := lease
	wrong.Origin = "https://other.invalid"
	if gateway.Admit(t.Context(), wrong) == nil {
		t.Fatal("wrong origin")
	}
	wrong = lease
	wrong.Path += "/extra"
	if gateway.Admit(t.Context(), wrong) == nil {
		t.Fatal("wrong path")
	}
	if gateway.Revoke(t.Context(), h) != nil || gateway.Admit(t.Context(), lease) == nil {
		t.Fatal("stale generation")
	}
}
