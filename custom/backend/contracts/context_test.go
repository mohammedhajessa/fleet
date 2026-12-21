package contracts

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"testing"
	"time"
)

type policy bool

func (p policy) Allow(context.Context, Identity, Host, Action) bool { return bool(p) }

type logSink struct{ strings.Builder }

func (s *logSink) Decision(a Action, ok bool) { fmt.Fprintf(s, "%s=%v", a, ok) }

func TestAuthorization(t *testing.T) {
	op := Identity{Kind: Operator, Subject: "private", Team: 3}
	device := Identity{Device, "private", 3, 7, 9}
	host := Host{7, "uuid", 3, 9}
	sink := new(logSink)
	for _, c := range []struct {
		name      string
		id        Identity
		action    Action
		grant, ok bool
	}{
		{"operator", op, ReadHost, true, true}, {"device", device, ReportInventory, true, true},
		{"assignment writer", op, WriteAssignment, true, true},
		{"assignment observer", op, WriteAssignment, false, false},
		{"assignment device", device, WriteAssignment, true, false},
		{"wrong actor", device, ReadHost, true, false}, {"no credentials", Identity{}, ReadHost, true, false},
		{"denied by Fleet", op, ReadHost, false, false}, {"unrecognized", op, "private", true, false},
		{"wrong team", Identity{Kind: Operator, Subject: "private", Team: 4}, ReadHost, true, false},
		{"expired", Identity{Device, "private", 3, 7, 8}, ReportInventory, true, false},
		{"wrong host", Identity{Device, "private", 3, 8, 9}, ReportInventory, true, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			err := Check(t.Context(), policy(c.grant), sink, c.id, host, c.action)
			if (err == nil) != c.ok {
				t.Fatal(err)
			}
		})
	}
	if sink.Len() == 0 || strings.Contains(sink.String()+fmt.Sprint(op), "private") {
		t.Fatal("unsafe audit")
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if Check(ctx, policy(true), sink, op, host, ReadHost) != context.Canceled {
		t.Fatal("cancel")
	}
}
func TestConfig(t *testing.T) {
	if (Config{"https://test.invalid", time.Second}).Validate() != nil {
		t.Fatal("valid origin")
	}
	for _, c := range []Config{{"http://test.invalid", time.Second}, {"https://user@test.invalid", time.Second}, {"https://test.invalid/path", time.Second}, {"https://test.invalid", 0}} {
		if c.Validate() == nil {
			t.Fatal("accepted invalid config")
		}
	}
}

func TestOptionalEvidence(t *testing.T) {
	var omitted, reported struct {
		Enabled *bool `json:"enabled"`
	}
	if json.Unmarshal([]byte("{}"), &omitted) != nil || json.Unmarshal([]byte(`{"enabled":false}`), &reported) != nil {
		t.Fatal("invalid fixture")
	}
	if omitted.Enabled != nil || reported.Enabled == nil || *reported.Enabled {
		t.Fatal("false and unknown conflated")
	}
}
