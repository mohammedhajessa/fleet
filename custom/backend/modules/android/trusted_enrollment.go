package android

import (
	"context"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// TrustedEnrollmentApproval is issued by the trusted policy after independent
// verification of the intended device and key. It is not a public DTO.
type TrustedEnrollmentApproval struct {
	TeamID     uint64
	ActorID    uint64
	Device     string
	Assignment string
	Mode       string
	KeyID      [32]byte
	Inventory  Inventory
}

type trustedEnrollmentGrant struct {
	keyActivationGrant
	HostUUID string `json:"host_uuid"`
}

type trustedEnrollmentReceipt struct {
	keyActivationReceipt
	Mode string `json:"management_mode"`
}

func (s Service) prepareTrustedEnrollment(ctx context.Context, approval TrustedEnrollmentApproval) (*trustedEnrollmentGrant, error) {
	value, err := assignment(approval.Assignment)
	if err != nil || !validMode(approval.Mode) || strings.TrimSpace(approval.Device) == "" ||
		len(approval.Device) > 255 || approval.ActorID == 0 || approval.KeyID == ([32]byte{}) {
		return nil, contracts.ErrDenied
	}
	enroll := Request{Device: approval.Device, Assignment: value, Mode: approval.Mode, Inventory: approval.Inventory}
	now := time.Now().UTC().Truncate(time.Microsecond)
	grant := newKeyActivationGrant(now)
	token := digest(grant.Authorization)

	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	var previousToken []byte
	var op string
	var host contracts.Host
	// Only the same independently approved identity and key can renew an
	// expired preparation. An active or unrelated registration stays fenced.
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id,BIN_TO_UUID(r.proposed_uuid),r.generation,e.token_digest
		FROM enrollment e JOIN reservations r USING(operation_id) JOIN device_key_activations a USING(operation_id)
		WHERE e.live_device=? AND BINARY e.assignment_to=? AND e.management_mode=? AND r.team_id=? AND r.state='reserved'
		AND a.generation=r.generation AND a.authorization_digest=e.token_digest AND a.approved_key_id=?
		AND a.consumed_at IS NULL AND e.secret_digest IS NULL`,
		enroll.Device, enroll.Assignment, enroll.Mode, approval.TeamID, approval.KeyID[:]).
		Scan(&op, &host.UUID, &host.Generation, &previousToken)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}
	if previousToken != nil {
		// Lock the old token before its reservation, in the same order as
		// completion. A token rotated or consumed by another request cannot
		// have its reservation rebound by this transaction.
		if err := changed(tx.ExecContext(ctx, `UPDATE enrollment_tokens SET revoked=TRUE,pending=0
			WHERE digest=? AND NOT revoked AND pending=1 AND uses=0 AND max_uses=1
			AND expires_at<=UTC_TIMESTAMP(6)`, previousToken)); err != nil {
			return nil, err
		}
	}
	// Reserve the only use at issuance. The legacy endpoint sees no available
	// uses, and this reservation's ID is outside the legacy hex-digest space.
	if _, err := tx.ExecContext(ctx, `INSERT INTO enrollment_tokens(digest,team_id,expires_at,max_uses,pending)
		VALUES (?,?,?,1,1)`, token, approval.TeamID, grant.ExpiresAt); err != nil {
		return nil, conflict(err)
	}
	if previousToken == nil {
		op = randomText()
		host, err = insertEnrollmentReservation(ctx, tx, op, token, approval.TeamID, enroll)
		if err != nil {
			return nil, err
		}
	} else if err := changed(tx.ExecContext(ctx, `UPDATE enrollment e JOIN reservations r USING(operation_id)
		SET e.token_digest=? WHERE r.operation_id=? AND r.state='reserved' AND r.generation=?
		AND e.token_digest=? AND NOT e.released`, token, op, host.Generation, previousToken)); err != nil {
		return nil, err
	}
	if err := writeDeviceKeyGrant(ctx, tx, op, host.Generation, approval.ActorID, approval.KeyID, now, grant); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &trustedEnrollmentGrant{keyActivationGrant: *grant, HostUUID: host.UUID}, nil
}

func (s Service) completeTrustedEnrollment(ctx context.Context, request keyActivationRequest, der []byte, proof requestProof) (*trustedEnrollmentReceipt, error) {
	token, challenge := digest(request.Authorization), digest(request.Challenge)
	var op string
	var expected contracts.Host
	var inventoryJSON []byte
	var mode string
	// Requiring the grant to name the enrollment token separates this flow
	// from supervised recovery grants for already-enrolled devices.
	err := s.DB.QueryRowContext(ctx, `SELECT r.operation_id,BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation,
			COALESCE(r.host_id,0),e.inventory,e.management_mode
		FROM device_key_activations a JOIN reservations r USING(operation_id) JOIN enrollment e USING(operation_id)
		JOIN enrollment_tokens t ON t.digest=e.token_digest
		WHERE a.authorization_digest=? AND a.challenge_digest=? AND a.approved_key_id=?
		AND a.authorization_digest=e.token_digest AND r.state='reserved' AND r.generation=a.generation
		AND a.consumed_at IS NULL AND a.expires_at>UTC_TIMESTAMP(6) AND UTC_TIMESTAMP(6)<?
		AND NOT e.released AND e.secret_digest IS NULL AND t.team_id=r.team_id
		AND t.max_uses=1 AND t.uses=0 AND t.pending=1 AND NOT t.revoked AND t.expires_at>UTC_TIMESTAMP(6)`,
		token, challenge, proof.keyID, proof.expires.UTC()).
		Scan(&op, &expected.UUID, &expected.Team, &expected.Generation, &expected.ID, &inventoryJSON, &mode)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	var inventory Inventory
	if err := json.Unmarshal(inventoryJSON, &inventory); err != nil {
		return nil, err
	}

	// Native creation is idempotent on a recorded reservation binding. Leave
	// its identity pending until the Custom transaction succeeds. A Core-only
	// insertion with no verified binding must not be adopted on retry.
	host, err := s.Ensure(ctx, op, expected, inventory)
	if err != nil {
		return nil, err
	}
	if host.ID == 0 || (expected.ID != 0 && host.ID != expected.ID) ||
		host.UUID != expected.UUID || host.Team != expected.Team || host.Generation != expected.Generation {
		return nil, s.quarantine(ctx, op)
	}
	if err := s.Verify(ctx, host); err != nil {
		return nil, err
	}

	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	if err := activateEnrollmentReservation(ctx, tx, op, token, host); err != nil {
		return nil, err
	}
	if err := consumeDeviceKeyGrant(ctx, tx, op, host.Generation, token, challenge, proof); err != nil {
		return nil, err
	}
	if err := bindFirstDeviceKey(ctx, tx, op, der, proof); err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return trustedReceipt(host.UUID, proof.keyID, mode), nil
}

func trustedReceipt(uuid string, keyID []byte, mode string) *trustedEnrollmentReceipt {
	return &trustedEnrollmentReceipt{
		keyActivationReceipt: keyActivationReceipt{HostUUID: uuid, KeyID: hex.EncodeToString(keyID)},
		Mode:                 mode,
	}
}

func (s Service) confirmDeviceKey(ctx context.Context, signed *signedDevice, expectedUUID string) (*trustedEnrollmentReceipt, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	_, mode, host, err := s.lockDevice(ctx, tx, deviceCredential{signed: signed})
	if err != nil {
		return nil, err
	}
	if host.UUID != expectedUUID {
		return nil, contracts.ErrDenied
	}
	return trustedReceipt(host.UUID, signed.keyID, mode), nil
}

func (h Handler) PrepareTrustedEnrollmentHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeTrustedEnrollment == nil || r.TLS == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxKeyActivationBody)
	approval, err := h.AuthorizeTrustedEnrollment(r)
	if err != nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	grant, err := h.prepareTrustedEnrollment(r.Context(), approval)
	respond(w, grant, err)
}

func (h Handler) CompleteTrustedEnrollmentHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeTrustedEnrollment == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	request, der, proof, err := decodeKeyActivationProof(w, r)
	if err != nil {
		respond(w, nil, err)
		return
	}
	receipt, err := h.completeTrustedEnrollment(r.Context(), request, der, proof)
	respond(w, receipt, err)
}

// Confirms a committed binding after a lost reply. It does not update
// inventory, dispatch commands, or accept an enrollment/legacy credential.
func (h Handler) ConfirmDeviceKeyHTTP(w http.ResponseWriter, r *http.Request) {
	signed, err := h.authenticateSignature(w, r, maxKeyActivationBody)
	if err != nil {
		respond(w, nil, err)
		return
	}
	var input struct {
		HostUUID string `json:"host_uuid"`
	}
	if err := decode(w, r, &input); err != nil {
		respond(w, nil, err)
		return
	}
	receipt, err := h.confirmDeviceKey(r.Context(), signed, input.HostUUID)
	respond(w, receipt, err)
}
