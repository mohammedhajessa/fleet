// Package storage defines preflight contracts. It opens no connections and runs no SQL.
package storage

import (
	"errors"
	"maps"
	"strings"
)

type Pool struct {
	Schema, RuntimeUser, MigrationUser, Journal string
	MaxOpen                                     int
}
type Ownership struct{ Core, Custom Pool }

var ErrUnsafe = errors.New("schema or recovery boundary violation")

func (o Ownership) Validate() error {
	if o.Core.Schema != "fleet_core" || o.Custom.Schema != "fleet_custom" || o.Core.Journal != "goose" || o.Custom.Journal != "platform" {
		return ErrUnsafe
	}
	seen := map[string]bool{}
	for _, p := range []Pool{o.Core, o.Custom} {
		if p.MaxOpen < 1 {
			return ErrUnsafe
		}
		for _, u := range []string{p.RuntimeUser, p.MigrationUser} {
			if u == "" || strings.TrimSpace(u) != u || seen[u] {
				return ErrUnsafe
			}
			seen[u] = true
		}
	}
	return nil
}

// Journal maps owner-qualified migration IDs to reviewed digests, including lower IDs.
type Journal map[string]string
type Recovery struct {
	Core, Custom                           Journal
	CoreCut, CustomCut, ArtifactCut        string
	ArtifactDigest, ConfigDigest, Revision string
}

// Match requires the exact approved journals and one coordinated recovery point.
// Database checksums and object hashes must be independently measured by callers.
func (r Recovery) Match(approved Recovery) error {
	if r.CoreCut == "" || r.CoreCut != r.CustomCut || r.CoreCut != r.ArtifactCut || r.CoreCut != approved.CoreCut ||
		r.CustomCut != approved.CustomCut || r.ArtifactCut != approved.ArtifactCut ||
		r.ArtifactDigest == "" || r.ArtifactDigest != approved.ArtifactDigest || r.ConfigDigest == "" || r.ConfigDigest != approved.ConfigDigest ||
		r.Revision == "" || r.Revision != approved.Revision || len(r.Core) == 0 || r.Custom == nil || approved.Custom == nil ||
		!maps.Equal(r.Core, approved.Core) || !maps.Equal(r.Custom, approved.Custom) {
		return ErrUnsafe
	}
	for _, journal := range []Journal{r.Core, r.Custom} {
		for id, digest := range journal {
			if id == "" || digest == "" {
				return ErrUnsafe
			}
		}
	}
	return nil
}

type State uint8

const (
	Reserved State = iota + 1
	HostCommitted
	Active
	Revoked
)

// Operation models a durable reservation. Persistence and locking belong to later work.
type Operation struct {
	Key, ReservedUUID  string
	State              State
	HostID, Generation uint64
	Pending            bool
}

func (op Operation) CanDispatch(generation uint64) bool {
	return op.State == Active && op.Pending && op.Key != "" && op.HostID != 0 &&
		op.ReservedUUID != "" && generation != 0 && generation == op.Generation
}
