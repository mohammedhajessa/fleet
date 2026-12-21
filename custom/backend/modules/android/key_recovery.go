package android

import (
	"context"
	"database/sql"
	"errors"
	"math"
	"net/http"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	KeyRecoveryApprovePath  = Path + "/key_recovery/approve"
	KeyRecoveryCompletePath = Path + "/key_recovery/complete"
	KeyRecoveryConfirmPath  = Path + "/key_recovery/confirm"
)

// SupervisedRecoveryDecision is supplied by the independent policy, never by
// the device or requesting Fleet user. The window is bounded to one grant
// lifetime, and the decision applies only to the observed credential version.
type SupervisedRecoveryDecision struct {
	EnrollmentID    string    `json:"enrollment_id"`
	ManagementMode  string    `json:"management_mode"`
	PreviousVersion *uint64   `json:"previous_key_version"`
	IssuedAt        time.Time `json:"issued_at"`
	ExpiresAt       time.Time `json:"expires_at"`
}

func (d SupervisedRecoveryDecision) ValidAt(now time.Time) bool {
	return d.EnrollmentID != "" && len(d.EnrollmentID) <= 255 && validMode(d.ManagementMode) && d.PreviousVersion != nil &&
		!d.IssuedAt.IsZero() && !now.Before(d.IssuedAt) && now.Before(d.ExpiresAt) &&
		d.ExpiresAt.Sub(d.IssuedAt) <= keyActivationLifetime
}

type recoveryTarget struct {
	host      contracts.Host
	operation string
	mode      string
	deviceID  string
	legacy    bool
	latest    uint64
	activeKey bool
	trust     string
}

func (t recoveryTarget) matchesEnrollment(id string) bool {
	return id == t.deviceID || (t.latest > 0 && id == t.host.UUID)
}

// Use the reporting lock order: enrollment first, then credential state.
func (s Service) lockRecoveryTarget(ctx context.Context, tx *sql.Tx, id uint64) (recoveryTarget, error) {
	target := recoveryTarget{host: contracts.Host{ID: id}}
	err := tx.QueryRowContext(ctx, `SELECT r.operation_id,BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation,
		e.management_mode,e.device_identifier,e.secret_digest IS NOT NULL
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.state='active' AND NOT e.released FOR UPDATE`, id).
		Scan(&target.operation, &target.host.UUID, &target.host.Team, &target.host.Generation, &target.mode, &target.deviceID, &target.legacy)
	if errors.Is(err, sql.ErrNoRows) {
		return target, contracts.ErrDenied
	}
	if err != nil {
		return target, err
	}
	err = tx.QueryRowContext(ctx, `SELECT key_version,revoked_at IS NULL,trust_level FROM device_signing_keys
		WHERE operation_id=? ORDER BY key_version DESC LIMIT 1 FOR UPDATE`, target.operation).
		Scan(&target.latest, &target.activeKey, &target.trust)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return target, err
	}
	var restoredOlderKey bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_key_rotations
		WHERE operation_id=? AND previous_key_version>=? AND consumed_at IS NOT NULL FOR UPDATE)`,
		target.operation, target.latest).Scan(&restoredOlderKey); err != nil {
		return target, err
	}
	if restoredOlderKey {
		return target, contracts.ErrDenied
	}
	err = s.Verify(ctx, target.host)
	if errors.Is(err, ErrDeleted) {
		err = contracts.ErrDenied
	}
	return target, err
}

func (s Service) approveDeviceKeyRecovery(ctx context.Context, approval DeviceKeyApproval) (*trustedEnrollmentGrant, error) {
	if approval.ActorID == 0 || approval.KeyID == ([32]byte{}) {
		return nil, contracts.ErrDenied
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	target, err := s.lockRecoveryTarget(ctx, tx, approval.Host.ID)
	if err != nil {
		return nil, err
	}
	if target.host != approval.Host || target.latest == math.MaxUint64 || target.trust == "attested" {
		return nil, contracts.ErrDenied
	}
	now := time.Now().UTC().Truncate(time.Microsecond)
	if decision := approval.Recovery; decision != nil {
		if !decision.ValidAt(now) || target.latest != *decision.PreviousVersion ||
			target.mode != decision.ManagementMode || !target.matchesEnrollment(decision.EnrollmentID) {
			return nil, contracts.ErrDenied
		}
		// The enrollment lock serializes issuance. A decision predating a
		// committed approval for this version cannot issue another grant,
		// even after the first grant expires. A renewal needs fresh approval.
		var used bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_key_recoveries
			WHERE operation_id=? AND generation=? AND previous_key_version=? AND approved_at>=? FOR UPDATE)`,
			target.operation, target.host.Generation, target.latest, decision.IssuedAt.UTC()).Scan(&used); err != nil {
			return nil, err
		}
		if used {
			return nil, ErrRecovery
		}
	}
	var conflictFound bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_signing_keys WHERE key_id=?)
		OR EXISTS (SELECT 1 FROM device_key_recoveries WHERE operation_id=? AND generation=?
		AND consumed_at IS NULL AND expires_at>UTC_TIMESTAMP(6))`,
		approval.KeyID[:], target.operation, target.host.Generation).Scan(&conflictFound)
	if err != nil {
		return nil, err
	}
	if conflictFound {
		return nil, ErrRecovery
	}
	grant := newKeyActivationGrant(now)
	_, err = tx.ExecContext(ctx, `INSERT INTO device_key_recoveries
		(authorization_digest,operation_id,challenge_digest,approved_key_id,generation,previous_key_version,approved_by,approved_at,expires_at)
		VALUES (?,?,?,?,?,?,?,?,?)`, digest(grant.Authorization), target.operation, digest(grant.Challenge),
		approval.KeyID[:], target.host.Generation, target.latest, approval.ActorID, now, grant.ExpiresAt)
	if err != nil {
		return nil, conflict(err)
	}
	if target.legacy {
		err = changed(tx.ExecContext(ctx, `UPDATE enrollment SET secret_digest=NULL
			WHERE operation_id=? AND secret_digest IS NOT NULL`, target.operation))
		if err != nil {
			return nil, err
		}
	}
	// Retain the tombstone even when the device never completes recovery.
	if _, err := tx.ExecContext(ctx, `UPDATE device_signing_keys SET revoked_at=UTC_TIMESTAMP(6)
		WHERE active_operation=?`, target.operation); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &trustedEnrollmentGrant{keyActivationGrant: *grant, HostUUID: target.host.UUID}, nil
}

func (s Service) completeDeviceKeyRecovery(ctx context.Context, request keyActivationRequest, der []byte, proof requestProof) (*trustedEnrollmentReceipt, error) {
	auth, challenge := digest(request.Authorization), digest(request.Challenge)
	var id uint64
	err := s.DB.QueryRowContext(ctx, `SELECT r.host_id FROM device_key_recoveries a JOIN reservations r USING(operation_id)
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
	target, err := s.lockRecoveryTarget(ctx, tx, id)
	if err != nil {
		return nil, err
	}
	// Legacy clients retain the registered device identifier; trusted initial
	// enrollment stores the assigned host UUID instead.
	if !target.matchesEnrollment(request.EnrolledDeviceID) || request.HostUUID != target.host.UUID || request.Mode != target.mode ||
		target.legacy || target.activeKey || target.latest == math.MaxUint64 || target.trust == "attested" {
		return nil, contracts.ErrDenied
	}
	result, err := tx.ExecContext(ctx, `UPDATE device_key_recoveries SET consumed_at=UTC_TIMESTAMP(6)
		WHERE authorization_digest=? AND operation_id=? AND challenge_digest=? AND approved_key_id=?
		AND generation=? AND previous_key_version=? AND consumed_at IS NULL
		AND UTC_TIMESTAMP(6)<expires_at AND UTC_TIMESTAMP(6)<?`,
		auth, target.operation, challenge, proof.keyID, target.host.Generation, target.latest, proof.expires.UTC())
	if err != nil {
		return nil, err
	}
	rows, err := result.RowsAffected()
	if err != nil {
		return nil, err
	}
	if rows != 1 {
		return nil, contracts.ErrDenied
	}
	if err := bindSupervisedDeviceKey(ctx, tx, target.operation, target.latest+1, der, proof); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return trustedReceipt(target.host.UUID, proof.keyID, target.mode), nil
}

func (h Handler) ApproveDeviceKeyRecoveryHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeKeyRecovery == nil || r.TLS == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	approval, err := readDeviceKeyApproval(w, r, h.AuthorizeKeyRecovery)
	if err != nil {
		respond(w, nil, err)
		return
	}
	grant, err := h.approveDeviceKeyRecovery(r.Context(), approval)
	respond(w, grant, err)
}

func (h Handler) CompleteDeviceKeyRecoveryHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeKeyRecovery == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	request, der, proof, err := decodeKeyActivationProof(w, r)
	if err != nil {
		respond(w, nil, err)
		return
	}
	receipt, err := h.completeDeviceKeyRecovery(r.Context(), request, der, proof)
	respond(w, receipt, err)
}
