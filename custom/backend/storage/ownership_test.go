package storage

import (
	"maps"
	"testing"
)

func TestOwnership(t *testing.T) {
	o := Ownership{Pool{"fleet_core", "fleet", "fleet_ddl", "goose", 5}, Pool{"fleet_custom", "app", "app_ddl", "platform", 2}}
	if o.Validate() != nil {
		t.Fatal("valid pools")
	}
	for _, edit := range []func(*Ownership){
		func(x *Ownership) { x.Custom.RuntimeUser = x.Core.MigrationUser },
		func(x *Ownership) { x.Custom.Schema = x.Core.Schema },
		func(x *Ownership) { x.Custom.Journal = x.Core.Journal },
		func(x *Ownership) { x.Core.MaxOpen = 0 },
	} {
		copy := o
		edit(&copy)
		if copy.Validate() == nil {
			t.Fatal("invalid ownership")
		}
	}
}
func TestRecovery(t *testing.T) {
	a := Recovery{Journal{"tables/20260901000000": "A", "tables/20261101000000": "B", "data/1": "C"}, Journal{"platform/1": "D"}, "cut", "cut", "cut", "apk", "config", "release"}
	if a.Match(a) != nil {
		t.Fatal("matched recovery")
	}
	for _, edit := range []func(*Recovery){
		func(r *Recovery) { delete(r.Core, "tables/20260901000000") },
		func(r *Recovery) { r.Core["data/1"] = "drift" },
		func(r *Recovery) { r.Custom["platform/2"] = "unexpected" },
		func(r *Recovery) { r.ArtifactCut = "later" },
		func(r *Recovery) { r.Revision = "older" },
		func(r *Recovery) { r.ConfigDigest = "" },
	} {
		r := a
		r.Core = maps.Clone(a.Core)
		r.Custom = maps.Clone(a.Custom)
		edit(&r)
		if r.Match(a) == nil {
			t.Fatal("mismatched recovery")
		}
	}
}

func TestReservationRecovery(t *testing.T) {
	// Simulate uniqueness and transaction boundaries in memory only.
	journal := map[string]*Operation{}
	reserve := func(key string) *Operation {
		if prior := journal[key]; prior != nil {
			return prior
		}
		op := &Operation{Key: key, ReservedUUID: "reserved", Generation: 1, State: Reserved}
		journal[key] = op
		return op
	}
	op := reserve("one")
	if reserve("one") != op || op.CanDispatch(1) {
		t.Fatal("duplicate reservation")
	}
	core := map[string]uint64{op.ReservedUUID: 12} // committed, response lost before local update
	retry := reserve("one")
	retry.HostID = core[retry.ReservedUUID]
	retry.State = HostCommitted
	if retry.CanDispatch(1) || retry.HostID != 12 || len(core) != 1 {
		t.Fatal("partial enrollment")
	}
	retry.State = Active
	retry.Pending = true
	if !retry.CanDispatch(1) {
		t.Fatal("committed outbox")
	}
	retry.Generation++
	retry.State = Revoked
	if op.CanDispatch(1) || op.CanDispatch(2) || reserve("one").State != Revoked {
		t.Fatal("deletion fence")
	}
}
