package android

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/url"
	"strings"
	"time"
)

const configCommandType = "config_update"

var errConfigPending = errors.New("another endpoint update is pending")

type signedConfigCommand struct {
	Payload   string `json:"payload"`
	Signature string `json:"sig"`
}

type configCommand struct {
	wire   signedConfigCommand
	device string
	expiry time.Time
}

// ConfigVerificationKey reads the same unpadded public SPKI format pinned by
// the app. Fleet has no configuration-signing private key.
func ConfigVerificationKey(encoded string) (*ecdsa.PublicKey, error) {
	der, err := base64.RawURLEncoding.Strict().DecodeString(encoded)
	if err != nil {
		return nil, ErrInvalid
	}
	key, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return nil, ErrInvalid
	}
	public, ok := key.(*ecdsa.PublicKey)
	if !ok || public.Curve != elliptic.P256() {
		return nil, ErrInvalid
	}
	return public, nil
}

func verifiedConfigCommand(raw json.RawMessage, key *ecdsa.PublicKey, now time.Time) (*configCommand, error) {
	var wire signedConfigCommand
	if len(raw) > 8192 || json.Unmarshal(raw, &wire) != nil || len(wire.Payload) > 6144 || len(wire.Signature) > 128 {
		return nil, ErrInvalid
	}
	payload, err := base64.RawURLEncoding.Strict().DecodeString(wire.Payload)
	if err != nil || base64.RawURLEncoding.EncodeToString(payload) != wire.Payload {
		return nil, ErrInvalid
	}
	signature, err := base64.RawURLEncoding.Strict().DecodeString(wire.Signature)
	hash := sha256.Sum256(payload)
	if err != nil || base64.RawURLEncoding.EncodeToString(signature) != wire.Signature ||
		!ecdsa.VerifyASN1(key, hash[:], signature) {
		return nil, ErrInvalid
	}
	var body struct {
		Version int    `json:"v"`
		Server  string `json:"server_url"`
		Gateway string `json:"gateway_url"`
		Device  string `json:"device_identifier"`
		Nonce   string `json:"nonce"`
		Issued  int64  `json:"iat"`
		Expires int64  `json:"exp"`
	}
	if json.Unmarshal(payload, &body) != nil || body.Version != 1 || body.Device == "" || len(body.Device) > 255 ||
		body.Nonce == "" || len(body.Nonce) > 128 || strings.TrimSpace(body.Nonce) != body.Nonce ||
		!configEndpoint(body.Server, false) || (body.Gateway != "" && !configEndpoint(body.Gateway, true)) ||
		body.Issued <= 0 || body.Issued > now.Add(5*time.Minute).Unix() ||
		body.Expires <= body.Issued || body.Expires <= now.Unix() || body.Expires-body.Issued > int64((7*24*time.Hour)/time.Second) {
		return nil, ErrInvalid
	}
	return &configCommand{wire: wire, device: body.Device, expiry: time.Unix(body.Expires, 0).UTC()}, nil
}

func configEndpoint(raw string, gateway bool) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Hostname() != "" && u.User == nil && !u.ForceQuery && u.RawQuery == "" &&
		!strings.Contains(raw, "#") && (u.Scheme == "https" || (gateway && u.Scheme == "wss"))
}
