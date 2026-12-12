// Package contracts defines the shared boundary between trusted adapters and domains.
package contracts

import (
	"context"
	"encoding/json"
	"errors"
	"net/url"
	"time"
)

var ErrDenied = errors.New("access denied")

// ErrDeleted may only be returned by an authoritative primary lookup, never a scoped list.
var ErrDeleted = errors.New("primary confirmed host deletion")

type Config struct {
	Origin         string
	RequestTimeout time.Duration
}

func (c Config) Validate() error {
	u, err := url.Parse(c.Origin)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil || c.Origin != "https://"+u.Host || c.RequestTimeout <= 0 {
		return errors.New("invalid origin or timeout")
	}
	return nil
}

// Identity is supplied by a trusted authenticator, never by JSON request fields.
type Kind uint8

const (
	Operator Kind = iota + 1
	Device
)

type Identity struct {
	Kind       Kind
	Subject    string
	Team       uint64
	DeviceHost uint64
	Generation uint64
}

type Host struct {
	ID         uint64
	UUID       string
	Team       uint64
	Generation uint64
}

// EnrollmentInventory contains observations, never a host identity or authorization.
type EnrollmentInventory struct {
	Hostname     string          `json:"hostname"`
	Version      string          `json:"dpc_version"`
	Hardware     json.RawMessage `json:"hardware_info,omitempty"`
	OS           json.RawMessage `json:"os_info,omitempty"`
	Apps         json.RawMessage `json:"app_inventory,omitempty"`
	Capabilities json.RawMessage `json:"capabilities,omitempty"`
}

type Action string

const (
	ReadHost        Action = "host.read"
	WriteAssignment Action = "host.assignment.write"
	ReportInventory Action = "inventory.report"
)

type Authorizer interface {
	Allow(context.Context, Identity, Host, Action) bool
}

// Audit accepts only fixed labels. Credentials, payloads and identifiers stay outside the sink.
type Audit interface{ Decision(Action, bool) }

func (i Identity) String() string { return "[redacted identity]" }

func Check(ctx context.Context, auth Authorizer, audit Audit, i Identity, h Host, action Action) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if auth == nil || audit == nil {
		return ErrDenied
	}
	known := action == ReadHost || action == WriteAssignment || action == ReportInventory
	if !known {
		return ErrDenied
	}
	valid := i.Subject != "" && h.ID != 0 && h.UUID != "" && h.Generation != 0 && i.Team == h.Team
	permitted := (i.Kind == Operator && (action == ReadHost || action == WriteAssignment) && i.DeviceHost == 0) ||
		(i.Kind == Device && action == ReportInventory && i.DeviceHost == h.ID && i.Generation == h.Generation)
	allowed := valid && permitted && auth.Allow(ctx, i, h, action)
	if err := ctx.Err(); err != nil {
		return err
	}
	audit.Decision(action, allowed)
	if !allowed {
		return ErrDenied
	}
	return nil
}
