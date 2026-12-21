package android

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/hex"
	"errors"
	"math"
	"net/http"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	KeyRotationPreparePath  = Path + "/key_rotation/prepare"
	KeyRotationCompletePath = Path + "/key_rotation/complete"
)

type rotationGrant struct {
	keyActivationGrant
	HostUUID string `json:"host_uuid"`
	Mode     string `json:"management_mode"`
}

func (s Service) prepareRotation(ctx context.Context, current *signedDevice, replacement []byte) (*rotationGrant, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	operation, mode, host, err := s.lockDevice(ctx, tx, deviceCredential{signed: current})
	if err != nil {
		return nil, err
	}
	var version uint64
	var trust string
	if err := tx.QueryRowContext(ctx, `SELECT key_version,trust_level FROM device_signing_keys WHERE key_id=? FOR UPDATE`,
		current.keyID).Scan(&version, &trust); err != nil {
		return nil, err
	}
	// This lab flow preserves supervised limited trust. An attested binding
	// needs replacement attestation; possession alone cannot carry that trust.
	if trust != "supervised_limited" || version == math.MaxUint64 || bytes.Equal(current.keyID, replacement) {
		return nil, contracts.ErrDenied
	}
	var alreadyBound bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_signing_keys WHERE key_id=?)`, replacement).
		Scan(&alreadyBound); err != nil {
		return nil, err
	}
	if alreadyBound {
		return nil, contracts.ErrDenied
	}

	var previousReplacement []byte
	var generation uint64
	var live bool
	err = tx.QueryRowContext(ctx, `SELECT replacement_key_id,generation,expires_at>UTC_TIMESTAMP(6)
		FROM device_key_rotations WHERE previous_key_id=? AND consumed_at IS NULL FOR UPDATE`, current.keyID).
		Scan(&previousReplacement, &generation, &live)
	now := time.Now().UTC().Truncate(time.Microsecond)
	grant := newKeyActivationGrant(now)
	auth, challenge := digest(grant.Authorization), digest(grant.Challenge)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		_, err = tx.ExecContext(ctx, `INSERT INTO device_key_rotations
			(previous_key_id,operation_id,generation,previous_key_version,replacement_key_id,
			authorization_digest,challenge_digest,authorized_at,expires_at) VALUES (?,?,?,?,?,?,?,?,?)`,
			current.keyID, operation, host.Generation, version, replacement, auth, challenge, now, grant.ExpiresAt)
	case err != nil:
		return nil, err
	case live && generation == host.Generation && !bytes.Equal(previousReplacement, replacement):
		return nil, ErrRecovery
	default:
		// If a prepare reply was lost, only the still-active old key can issue
		// a fresh grant; the prior grant stops being usable immediately.
		_, err = tx.ExecContext(ctx, `UPDATE device_key_rotations SET generation=?,replacement_key_id=?,
			authorization_digest=?,challenge_digest=?,authorized_at=?,expires_at=?
			WHERE previous_key_id=? AND consumed_at IS NULL`,
			host.Generation, replacement, auth, challenge, now, grant.ExpiresAt, current.keyID)
	}
	if err != nil {
		return nil, conflict(err)
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &rotationGrant{keyActivationGrant: *grant, HostUUID: host.UUID, Mode: mode}, nil
}

func (s Service) completeRotation(ctx context.Context, input keyActivationRequest, der []byte, proof requestProof) (*trustedEnrollmentReceipt, error) {
	auth, challenge := digest(input.Authorization), digest(input.Challenge)
	var old signedDevice
	var version uint64
	err := s.DB.QueryRowContext(ctx, `SELECT previous_key_id,operation_id,generation,previous_key_version
		FROM device_key_rotations WHERE authorization_digest=? AND challenge_digest=? AND replacement_key_id=?
		AND consumed_at IS NULL AND expires_at>UTC_TIMESTAMP(6)`, auth, challenge, proof.keyID).
		Scan(&old.keyID, &old.operation, &old.generation, &version)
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
	operation, mode, host, err := s.lockDevice(ctx, tx, deviceCredential{signed: &old})
	if err != nil {
		return nil, err
	}
	if input.HostUUID != host.UUID || input.Mode != mode || version == math.MaxUint64 {
		return nil, contracts.ErrDenied
	}
	if err := changed(tx.ExecContext(ctx, `UPDATE device_key_rotations SET consumed_at=UTC_TIMESTAMP(6)
		WHERE previous_key_id=? AND generation=? AND authorization_digest=? AND challenge_digest=?
		AND replacement_key_id=? AND consumed_at IS NULL AND UTC_TIMESTAMP(6)<expires_at AND UTC_TIMESTAMP(6)<?`,
		old.keyID, host.Generation, auth, challenge, proof.keyID, proof.expires.UTC())); err != nil {
		return nil, err
	}
	if err := changed(tx.ExecContext(ctx, `UPDATE device_signing_keys SET revoked_at=UTC_TIMESTAMP(6)
		WHERE key_id=? AND operation_id=? AND key_version=? AND trust_level='supervised_limited' AND revoked_at IS NULL`,
		old.keyID, operation, version)); err != nil {
		return nil, err
	}
	if err := bindSupervisedDeviceKey(ctx, tx, operation, version+1, der, proof); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return trustedReceipt(host.UUID, proof.keyID, mode), nil
}

func (h Handler) PrepareRotationHTTP(w http.ResponseWriter, r *http.Request) {
	current, err := h.authenticateSignature(w, r, 1024)
	if err != nil {
		respond(w, nil, err)
		return
	}
	var input struct {
		KeyID string `json:"replacement_key_id"`
	}
	if err := decode(w, r, &input); err != nil {
		respond(w, nil, err)
		return
	}
	replacement, err := hex.DecodeString(input.KeyID)
	if err != nil || len(replacement) != 32 || hex.EncodeToString(replacement) != input.KeyID ||
		bytes.Equal(replacement, make([]byte, 32)) {
		respond(w, nil, ErrInvalid)
		return
	}
	grant, err := h.prepareRotation(r.Context(), current, replacement)
	respond(w, grant, err)
}

func (h Handler) CompleteRotationHTTP(w http.ResponseWriter, r *http.Request) {
	input, der, proof, err := decodeKeyActivationProof(w, r)
	if err != nil {
		respond(w, nil, err)
		return
	}
	receipt, err := h.completeRotation(r.Context(), input, der, proof)
	respond(w, receipt, err)
}
