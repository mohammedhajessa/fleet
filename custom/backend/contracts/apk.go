package contracts

import (
	"context"
	"time"
)

// AuthenticatedDevice is returned by a verified device authenticator
// (RFC 9421 Keystore signature or legacy device credential) after confirming
// the active custom binding and primary Fleet host identity.
type AuthenticatedDevice struct {
	OperationID string
	Host        Host
}

// AppCommand describes a durable app action command queued for a DPC device.
type AppCommand struct {
	UUID   string `json:"command_uuid"`
	Host   string `json:"host_uuid"`
	Type   string `json:"command_type"`
	Status string `json:"status"`
}

// TransferDeadlineExtender lifts the underlying HTTP connection's read and/or
// write deadlines for an already-authenticated large APK upload or download.
// A non-positive duration leaves that deadline unchanged.
type TransferDeadlineExtender func(readTimeout, writeTimeout time.Duration) error

type transferDeadlineKey struct{}

// WithTransferDeadlineExtender attaches a connection deadline extender to ctx.
func WithTransferDeadlineExtender(ctx context.Context, fn TransferDeadlineExtender) context.Context {
	if fn == nil {
		return ctx
	}
	return context.WithValue(ctx, transferDeadlineKey{}, fn)
}

// ExtendTransferDeadlines invokes the attached deadline extender when present.
func ExtendTransferDeadlines(ctx context.Context, readTimeout, writeTimeout time.Duration) error {
	if ctx == nil {
		return nil
	}
	fn, ok := ctx.Value(transferDeadlineKey{}).(TransferDeadlineExtender)
	if !ok || fn == nil {
		return nil
	}
	return fn(readTimeout, writeTimeout)
}
