package contracts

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
