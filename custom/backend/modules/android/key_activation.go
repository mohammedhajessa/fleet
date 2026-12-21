package android

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	keyActivationLifetime = 5 * time.Minute
	maxKeyActivationBody  = 4096
)

// DeviceKeyApproval is returned by trusted operator authorization, not decoded
// from request data. The approver must have verified the actual device/key.
type DeviceKeyApproval struct {
	Host     contracts.Host
	ActorID  uint64
	KeyID    [32]byte
	Recovery *SupervisedRecoveryDecision
}

type keyActivationGrant struct {
	Authorization string    `json:"authorization"`
	Challenge     string    `json:"challenge"`
	ExpiresAt     time.Time `json:"expires_at"`
}

func newKeyActivationGrant(now time.Time) *keyActivationGrant {
	return &keyActivationGrant{Authorization: randomText(), Challenge: randomText(), ExpiresAt: now.Add(keyActivationLifetime)}
}

type keyActivationRequest struct {
	Authorization    string `json:"authorization"`
	Challenge        string `json:"challenge"`
	PublicKey        string `json:"public_key"`
	HostUUID         string `json:"host_uuid,omitempty"`
	EnrolledDeviceID string `json:"enrolled_device_id,omitempty"`
	Mode             string `json:"management_mode,omitempty"`
}

type keyActivationReceipt struct {
	HostUUID string `json:"host_uuid"`
	KeyID    string `json:"key_id"`
}

// Both issuance and activation take locks in enrollment-then-grant order.
// Only an existing legacy registration without any signing history is
// eligible. Revoked keys cannot use this path to return to active.
func lockLegacyActivationTarget(ctx context.Context, tx *sql.Tx, id uint64) (string, contracts.Host, error) {
	host := contracts.Host{ID: id}
	var op string
	err := tx.QueryRowContext(ctx, `SELECT r.operation_id,BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.state='active' AND NOT e.released AND e.secret_digest IS NOT NULL
		AND NOT EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.operation_id=r.operation_id FOR UPDATE)
		AND NOT EXISTS (SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=r.operation_id FOR UPDATE)
		AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
			AND rotation.consumed_at IS NOT NULL FOR UPDATE)
		FOR UPDATE`, id).Scan(&op, &host.UUID, &host.Team, &host.Generation)
	if errors.Is(err, sql.ErrNoRows) {
		err = contracts.ErrDenied
	}
	return op, host, err
}

func (s Service) approveDeviceKey(ctx context.Context, approval DeviceKeyApproval) (*keyActivationGrant, error) {
	if approval.ActorID == 0 || approval.KeyID == ([32]byte{}) {
		return nil, contracts.ErrDenied
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	op, host, err := lockLegacyActivationTarget(ctx, tx, approval.Host.ID)
	if err != nil {
		return nil, err
	}
	if host != approval.Host {
		return nil, contracts.ErrDenied
	}
	if err := s.Verify(ctx, host); err != nil {
		return nil, err
	}
	now := time.Now().UTC().Truncate(time.Microsecond)
	grant := newKeyActivationGrant(now)
	if err := writeDeviceKeyGrant(ctx, tx, op, host.Generation, approval.ActorID, approval.KeyID, now, grant); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return grant, nil
}

func writeDeviceKeyGrant(ctx context.Context, tx *sql.Tx, op string, generation, actorID uint64, keyID [32]byte, now time.Time, grant *keyActivationGrant) error {
	auth, challenge := digest(grant.Authorization), digest(grant.Challenge)
	// Renew only an expired unconsumed grant. An active approval or a consumed
	// grant cannot be overwritten, and neither token is stored in cleartext.
	result, err := tx.ExecContext(ctx, `UPDATE device_key_activations SET authorization_digest=?,
		challenge_digest=?,approved_key_id=?,generation=?,approved_by=?,approved_at=?,expires_at=?
		WHERE operation_id=? AND consumed_at IS NULL AND expires_at<=UTC_TIMESTAMP(6)`,
		auth, challenge, keyID[:], generation, actorID, now, grant.ExpiresAt, op)
	if err != nil {
		return conflict(err)
	}
	rows, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if rows == 0 {
		_, err = tx.ExecContext(ctx, `INSERT INTO device_key_activations
			(operation_id,authorization_digest,challenge_digest,approved_key_id,generation,approved_by,approved_at,expires_at)
			VALUES (?,?,?,?,?,?,?,?)`, op, auth, challenge, keyID[:], generation, actorID, now, grant.ExpiresAt)
		if err != nil {
			return conflict(err)
		}
	}
	return nil
}

func (s Service) activateDeviceKey(ctx context.Context, request keyActivationRequest, der []byte, proof requestProof) (*keyActivationReceipt, error) {
	auth, challenge := digest(request.Authorization), digest(request.Challenge)
	var id uint64
	// Discover the identity with the token, but do not grant any authority
	// until the matching grant and current enrollment are locked below.
	err := s.DB.QueryRowContext(ctx, `SELECT r.host_id FROM device_key_activations a JOIN reservations r USING(operation_id)
		WHERE a.authorization_digest=? AND a.challenge_digest=? AND a.approved_key_id=?
		AND r.state='active' AND a.consumed_at IS NULL AND a.expires_at>UTC_TIMESTAMP(6)`,
		auth, challenge, proof.keyID).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	op, host, err := lockLegacyActivationTarget(ctx, tx, id)
	if err != nil {
		return nil, err
	}
	if err := s.Verify(ctx, host); err != nil {
		return nil, err
	}
	if err := consumeDeviceKeyGrant(ctx, tx, op, host.Generation, auth, challenge, proof); err != nil {
		return nil, err
	}
	if err := bindFirstDeviceKey(ctx, tx, op, der, proof); err != nil {
		return nil, err
	}
	if err := changed(tx.ExecContext(ctx, `UPDATE enrollment SET secret_digest=NULL
		WHERE operation_id=? AND NOT released AND secret_digest IS NOT NULL`, op)); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &keyActivationReceipt{HostUUID: host.UUID, KeyID: hex.EncodeToString(proof.keyID)}, nil
}

func consumeDeviceKeyGrant(ctx context.Context, tx *sql.Tx, op string, generation uint64, auth, challenge []byte, proof requestProof) error {
	result, err := tx.ExecContext(ctx, `UPDATE device_key_activations SET consumed_at=UTC_TIMESTAMP(6)
		WHERE operation_id=? AND generation=? AND authorization_digest=? AND challenge_digest=?
		AND approved_key_id=? AND consumed_at IS NULL AND UTC_TIMESTAMP(6)<expires_at AND UTC_TIMESTAMP(6)<?`,
		op, generation, auth, challenge, proof.keyID, proof.expires.UTC())
	if err != nil {
		return err
	}
	rows, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if rows != 1 {
		return contracts.ErrDenied
	}
	return nil
}

func bindFirstDeviceKey(ctx context.Context, tx *sql.Tx, op string, der []byte, proof requestProof) error {
	return bindSupervisedDeviceKey(ctx, tx, op, 1, der, proof)
}

func bindSupervisedDeviceKey(ctx context.Context, tx *sql.Tx, op string, version uint64, der []byte, proof requestProof) error {
	_, err := tx.ExecContext(ctx, `INSERT INTO device_signing_keys
		(key_id,operation_id,key_version,public_key_der,trust_level,activated_at)
		VALUES (?,?,?,?,'supervised_limited',UTC_TIMESTAMP(6))`, proof.keyID, op, version, der)
	if err != nil {
		return conflict(err)
	}
	return nil
}

func (h Handler) approveDeviceKeyHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeSupervisedKey == nil || r.TLS == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	approval, err := readDeviceKeyApproval(w, r, h.AuthorizeSupervisedKey)
	if err != nil {
		respond(w, nil, err)
		return
	}
	grant, err := h.approveDeviceKey(r.Context(), approval)
	respond(w, grant, err)
}

func readDeviceKeyApproval(w http.ResponseWriter, r *http.Request, authorize func(*http.Request, uint64) (DeviceKeyApproval, error)) (DeviceKeyApproval, error) {
	var input struct {
		HostID uint64 `json:"host_id"`
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxKeyActivationBody)
	if err := decode(w, r, &input); err != nil {
		return DeviceKeyApproval{}, err
	}
	if input.HostID == 0 {
		return DeviceKeyApproval{}, ErrInvalid
	}
	approval, err := authorize(r, input.HostID)
	if err != nil || approval.Host.ID != input.HostID {
		return DeviceKeyApproval{}, contracts.ErrDenied
	}
	return approval, nil
}

func (h Handler) activateDeviceKeyHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeSupervisedKey == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	request, der, proof, err := decodeKeyActivationProof(w, r)
	if err != nil {
		respond(w, nil, err)
		return
	}
	receipt, err := h.activateDeviceKey(r.Context(), request, der, proof)
	respond(w, receipt, err)
}

func decodeKeyActivationProof(w http.ResponseWriter, r *http.Request) (keyActivationRequest, []byte, requestProof, error) {
	var request keyActivationRequest
	proof, err := parseRequestProof(r, time.Now())
	if err != nil {
		return request, nil, proof, err
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxKeyActivationBody)
	body, err := io.ReadAll(r.Body)
	if err != nil || json.Unmarshal(body, &request) != nil ||
		!validActivationToken(request.Authorization) || !validActivationToken(request.Challenge) {
		return request, nil, proof, ErrInvalid
	}
	der, err := base64.StdEncoding.Strict().DecodeString(request.PublicKey)
	if err != nil || len(der) == 0 || len(der) > 128 {
		return request, nil, proof, ErrInvalid
	}
	r.Body = io.NopCloser(bytes.NewReader(body))
	if err := verifyDeviceSignature(r, proof, der); err != nil {
		return request, nil, proof, err
	}
	return request, der, proof, nil
}

func validActivationToken(value string) bool {
	if len(value) != 43 {
		return false
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(value)
	return err == nil && len(decoded) == 32
}
