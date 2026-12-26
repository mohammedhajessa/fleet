// Package android owns the custom DPC enrollment state. Fleet remains authoritative
// for bootstrap authentication, host creation, provider, team and deletion.
package android

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

var (
	ErrInvalid  = errors.New("invalid enrollment fields")
	ErrRecovery = errors.New("enrollment requires review")
	ErrDeleted  = contracts.ErrDeleted
)

type Inventory = contracts.EnrollmentInventory

type Request struct {
	Token      string `json:"token"`
	Device     string `json:"device_identifier"`
	Assignment string `json:"assignment_to"`
	Mode       string `json:"management_mode"`
	PublicKey  string `json:"public_key,omitempty"`
	Inventory
}

type Response struct {
	Device   string `json:"device_identifier"`
	Secret   string `json:"secret,omitempty"`
	HostUUID string `json:"host_uuid,omitempty"`
	KeyID    string `json:"key_id,omitempty"`
	Server   string `json:"server_url"`
	Mode     string `json:"management_mode"`
}

type Service struct {
	DB     *sql.DB
	Server string
	Wake   *Wake
	// ServerURL resolves the operator-configured address. Server is used by
	// compositions that publish a fixed address (including standalone tests).
	ServerURL func(context.Context) (string, error)
	// Ensure must serialize on the reserved UUID and never adopt a caller-supplied ID.
	Ensure func(context.Context, string, contracts.Host, Inventory) (contracts.Host, error)
	// Verify checks a unique DPC provider match on the primary, including team and generation.
	Verify func(context.Context, contracts.Host) error
	// ProjectInventory refreshes the native Fleet inventory of an already
	// verified DPC host. Only the embedded Fleet integration supplies it.
	ProjectInventory func(context.Context, contracts.DPCInventory) error
	// OnDeviceSynced runs best-effort post-inventory reconciliation (e.g.,
	// enforcing Required DPC app installations) after fleet_custom commits.
	OnDeviceSynced func(context.Context, string, contracts.Host)
	// OnHeartbeatPolicy runs best-effort post-heartbeat profile drift reconciliation
	// outside any fleet_custom lock. Returns true if an apply_profile command was queued.
	OnHeartbeatPolicy func(context.Context, string, contracts.Host, string, string) bool
	// OnProfileResult records apply_profile command outcomes and OS read-back
	// policy_verification payloads after /results commits.
	OnProfileResult func(context.Context, string, contracts.Host, string, string, string, string, json.RawMessage)
	// OnRemoteCommandResult records start_remote_session / stop_remote_session
	// command outcomes (such as accessibility service unavailable) after /results commits.
	OnRemoteCommandResult func(context.Context, contracts.Host, string, string, string, string, string)
	// OnFileCommandResult records start_file_session / stop_file_session command outcomes.
	OnFileCommandResult func(context.Context, contracts.Host, string, string, string, string, string)
}

func assignment(value string) (string, error) {
	value = strings.TrimSpace(value)
	if value == "" || !utf8.ValidString(value) || utf8.RuneCountInString(value) > 128 || strings.IndexFunc(value, unicode.IsControl) >= 0 {
		return "", ErrInvalid
	}
	return value, nil
}

func validMode(mode string) bool { return mode == "device_owner" || mode == "profile_owner" }

func randomText() string {
	var b [32]byte
	rand.Read(b[:])
	return base64.RawURLEncoding.EncodeToString(b[:])
}

func digest(value string) []byte {
	sum := sha256.Sum256([]byte(value))
	return sum[:]
}

func (s Service) serverURL(ctx context.Context) (string, error) {
	if s.ServerURL != nil {
		return s.ServerURL(ctx)
	}
	if s.Server == "" {
		return "", contracts.ErrDenied
	}
	return s.Server, nil
}

func (s Service) Enroll(ctx context.Context, r Request) (*Response, error) {
	value, err := assignment(r.Assignment)
	if err != nil || !validMode(r.Mode) || r.Token == "" || strings.TrimSpace(r.Device) == "" || len(r.Device) > 255 {
		return nil, ErrInvalid
	}
	if s.DB == nil || s.Ensure == nil || s.Verify == nil {
		return nil, contracts.ErrDenied
	}
	server, err := s.serverURL(ctx)
	if err != nil {
		return nil, err
	}
	r.Assignment = value
	token := digest(r.Token)
	op := fmt.Sprintf("%x", digest(string(token)+r.Device))
	expected, err := s.reserve(ctx, op, token, r, "")
	if err != nil {
		return nil, err
	}
	h, err := s.Ensure(ctx, op, expected, r.Inventory)
	if err != nil {
		if errors.Is(err, contracts.ErrDenied) || errors.Is(err, ErrDeleted) {
			return nil, s.quarantine(ctx, op)
		}
		return nil, err
	}
	if h.ID == 0 || (expected.ID != 0 && h.ID != expected.ID) ||
		h.UUID != expected.UUID || h.Team != expected.Team || h.Generation != expected.Generation {
		return nil, s.quarantine(ctx, op)
	}
	if err = s.Verify(ctx, h); err != nil {
		if errors.Is(err, contracts.ErrDenied) || errors.Is(err, ErrDeleted) {
			return nil, s.quarantine(ctx, op)
		}
		return nil, err
	}
	secret := randomText()
	if err = s.activate(ctx, op, token, h, digest(secret)); err != nil {
		return nil, err
	}
	// A commit with a lost reply cannot be distinguished from a second caller.
	// Never retrieve or rotate a prior secret here, even on a matching retry.
	return &Response{Device: r.Device, Secret: secret, Server: server, Mode: r.Mode}, nil
}

// EnrollWithKey completes standard enrollment by binding an Android Keystore P-256
// public key proven via RFC 9421 signature, leaving secret_digest NULL so no
// reusable reporting secret is ever issued or transmitted.
func (s Service) EnrollWithKey(ctx context.Context, r Request, der []byte, proof requestProof) (*Response, error) {
	value, err := assignment(r.Assignment)
	if err != nil || !validMode(r.Mode) || r.Token == "" || strings.TrimSpace(r.Device) == "" || len(r.Device) > 255 ||
		len(der) == 0 || len(proof.keyID) != 32 {
		return nil, ErrInvalid
	}
	if s.DB == nil || s.Ensure == nil || s.Verify == nil {
		return nil, contracts.ErrDenied
	}
	server, err := s.serverURL(ctx)
	if err != nil {
		return nil, err
	}
	r.Assignment = value
	keyIDHex := hex.EncodeToString(proof.keyID)
	token := digest(r.Token)
	op := fmt.Sprintf("%x", digest(string(token)+r.Device))
	expected, err := s.reserve(ctx, op, token, r, keyIDHex)
	if err != nil {
		return nil, err
	}
	h, err := s.Ensure(ctx, op, expected, r.Inventory)
	if err != nil {
		if errors.Is(err, contracts.ErrDenied) || errors.Is(err, ErrDeleted) {
			return nil, s.quarantine(ctx, op)
		}
		return nil, err
	}
	if h.ID == 0 || (expected.ID != 0 && h.ID != expected.ID) ||
		h.UUID != expected.UUID || h.Team != expected.Team || h.Generation != expected.Generation {
		return nil, s.quarantine(ctx, op)
	}
	if err = s.Verify(ctx, h); err != nil {
		if errors.Is(err, contracts.ErrDenied) || errors.Is(err, ErrDeleted) {
			return nil, s.quarantine(ctx, op)
		}
		return nil, err
	}
	if err = s.activateWithKey(ctx, op, token, h, der, proof); err != nil {
		return nil, err
	}
	return &Response{Device: r.Device, HostUUID: h.UUID, KeyID: keyIDHex, Server: server, Mode: r.Mode}, nil
}

func (s Service) reserve(ctx context.Context, op string, token []byte, r Request, keyIDHex string) (contracts.Host, error) {
	var h contracts.Host
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return h, err
	}
	defer tx.Rollback()
	var available bool
	err = tx.QueryRowContext(ctx, `SELECT team_id,max_uses IS NULL OR uses+pending<max_uses
		FROM enrollment_tokens WHERE digest=? AND NOT revoked
		AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(6)) FOR UPDATE`, token).Scan(&h.Team, &available)
	if errors.Is(err, sql.ErrNoRows) {
		return h, contracts.ErrDenied
	}
	if err != nil {
		return h, err
	}
	fp := enrollmentFingerprint(r, keyIDHex)
	var matches bool
	err = tx.QueryRowContext(ctx, `SELECT BIN_TO_UUID(proposed_uuid),generation,COALESCE(host_id,0),
		state='reserved' AND fingerprint=? AND team_id=? FROM reservations WHERE operation_id=? FOR UPDATE`,
		fp, h.Team, op).Scan(&h.UUID, &h.Generation, &h.ID, &matches)
	if err == nil {
		if !matches {
			return h, ErrRecovery
		}
		return h, tx.Commit()
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return h, err
	}
	if !available {
		return h, contracts.ErrDenied
	}
	h, err = insertEnrollmentReservationWithFingerprint(ctx, tx, op, token, h.Team, r, fp)
	if err != nil {
		return h, err
	}
	if _, err = tx.ExecContext(ctx, `UPDATE enrollment_tokens SET pending=pending+1 WHERE digest=?`, token); err != nil {
		return h, err
	}
	return h, tx.Commit()
}

func enrollmentFingerprint(r Request, keyIDHex string) []byte {
	// Inventory may change during a retry; it is not identity evidence.
	parts := []string{r.Device, r.Mode, r.Assignment}
	if keyIDHex != "" {
		parts = append(parts, keyIDHex)
	}
	binding, _ := json.Marshal(parts)
	return digest(string(binding))
}

func insertEnrollmentReservation(ctx context.Context, tx *sql.Tx, op string, token []byte, team uint64, r Request) (contracts.Host, error) {
	return insertEnrollmentReservationWithFingerprint(ctx, tx, op, token, team, r, enrollmentFingerprint(r, ""))
}

func insertEnrollmentReservationWithFingerprint(ctx context.Context, tx *sql.Tx, op string, token []byte, team uint64, r Request, fp []byte) (contracts.Host, error) {
	h := contracts.Host{Team: team, Generation: 1}
	inventory, err := json.Marshal(r.Inventory)
	if err != nil {
		return h, ErrInvalid
	}
	var id [16]byte
	rand.Read(id[:])
	id[6] = id[6]&0x0f | 0x40
	id[8] = id[8]&0x3f | 0x80
	h.UUID = fmt.Sprintf("%x-%x-%x-%x-%x", id[:4], id[4:6], id[6:8], id[8:10], id[10:])
	if _, err = tx.ExecContext(ctx, `INSERT INTO reservations(operation_id,fingerprint,proposed_uuid,team_id)
		VALUES(?,?,?,?)`, op, fp, id[:], h.Team); err != nil {
		return h, err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO enrollment(operation_id,token_digest,device_identifier,
		assignment_to,management_mode,inventory) VALUES(?,?,?,?,?,?)`, op, token, r.Device, r.Assignment, r.Mode, string(inventory)); err != nil {
		return h, conflict(err)
	}
	return h, nil
}

// The database driver lives in the composition root. Do not expose duplicate-key values.
func conflict(err error) error {
	if strings.HasPrefix(err.Error(), "Error 1062 ") {
		return ErrRecovery
	}
	return err
}

func (s Service) quarantine(ctx context.Context, op string) error {
	_, err := s.DB.ExecContext(ctx, `UPDATE reservations SET state='quarantined',generation=generation+1
		WHERE operation_id=? AND state='reserved'`, op)
	if err != nil {
		return err
	}
	return ErrRecovery
}

func changed(result sql.Result, err error) error {
	if err != nil {
		return conflict(err)
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return ErrRecovery
	}
	return nil
}

func (s Service) activate(ctx context.Context, op string, token []byte, h contracts.Host, hash []byte) error {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = activateEnrollmentReservation(ctx, tx, op, token, h); err != nil {
		return err
	}
	if err = changed(tx.ExecContext(ctx, `UPDATE enrollment SET secret_digest=? WHERE operation_id=?
		AND token_digest=? AND NOT released AND secret_digest IS NULL`, hash, op, token)); err != nil {
		return err
	}
	return tx.Commit()
}

func (s Service) activateWithKey(ctx context.Context, op string, token []byte, h contracts.Host, der []byte, proof requestProof) error {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = activateEnrollmentReservation(ctx, tx, op, token, h); err != nil {
		return err
	}
	if err = bindFirstDeviceKey(ctx, tx, op, der, proof); err != nil {
		return err
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO device_request_replays(key_id,nonce,expires_at)
		SELECT ?,?,? FROM DUAL WHERE UTC_TIMESTAMP(6) < ?`,
		proof.keyID, proof.nonce, proof.expires.UTC(), proof.expires.UTC())
	if err != nil {
		if errors.Is(conflict(err), ErrRecovery) {
			return ErrInvalidSignature
		}
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 1 {
		return ErrInvalidSignature
	}
	return tx.Commit()
}

func activateEnrollmentReservation(ctx context.Context, tx *sql.Tx, op string, token []byte, h contracts.Host) error {
	if err := changed(tx.ExecContext(ctx, `UPDATE enrollment_tokens SET pending=pending-1,uses=uses+1
		WHERE digest=? AND team_id=? AND pending>0 AND NOT revoked AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(6))`,
		token, h.Team)); err != nil {
		return err
	}
	if err := changed(tx.ExecContext(ctx, `UPDATE reservations r JOIN enrollment e USING(operation_id)
		SET r.host_id=?,r.state='active'
		WHERE r.operation_id=? AND r.state='reserved' AND r.generation=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=?
		AND (r.host_id IS NULL OR r.host_id=?) AND e.token_digest=? AND NOT e.released AND e.secret_digest IS NULL`,
		h.ID, op, h.Generation, h.UUID, h.Team, h.ID, token)); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO outbox(event_id,operation_id,generation) VALUES(?,?,?)`, op, op, h.Generation)
	return err
}

// Deleted is an internal reconciliation input after confirmed primary deletion,
// never a device request, a timeout, or an unverified deletion hint.
func (s Service) Deleted(ctx context.Context, h contracts.Host) error {
	if h.ID == 0 || h.UUID == "" || h.Generation == 0 {
		return contracts.ErrDenied
	}
	if err := s.Verify(ctx, h); !errors.Is(err, ErrDeleted) {
		return contracts.ErrDenied
	}
	result, err := s.DB.ExecContext(ctx, `UPDATE reservations r JOIN enrollment e USING(operation_id)
		SET r.state='revoked',r.generation=r.generation+1,e.secret_digest=NULL,e.released=TRUE
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=? AND r.state='active'`,
		h.ID, h.UUID, h.Team, h.Generation)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n != 2 {
		return ErrRecovery
	}
	if s.Wake != nil {
		// Best-effort Wake hint wakes the device immediately (instead of waiting
		// up to 60s for its next periodic heartbeat) so it observes HTTP 401
		// host_revoked and clears local enrollment right away.
		wakeCtx, cancel := context.WithTimeout(ctx, wakeIOTimeout)
		if reply, werr := s.Wake.gateway(wakeCtx, "/wake/signal", wakeScope(h.UUID, h.Generation)); werr == nil {
			reply.Close()
		}
		cancel()
	}
	return nil
}

// Assign is called only after Fleet authorizes host write for the current operator.
func (s Service) assign(ctx context.Context, h contracts.Host, value string) error {
	if err := s.Verify(ctx, h); err != nil {
		return err
	}
	result, err := s.DB.ExecContext(ctx, `UPDATE enrollment e JOIN reservations r USING(operation_id)
		SET e.assignment_to=? WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=?
		AND r.generation=? AND r.state='active' AND NOT e.released`, value, h.ID, h.UUID, h.Team, h.Generation)
	if err != nil {
		return conflict(err)
	}
	if n, err := result.RowsAffected(); err != nil || n != 0 {
		return err
	}
	// MySQL reports zero changes for a repeated value.
	var current string
	if err = s.DB.QueryRowContext(ctx, `SELECT assignment_to FROM enrollment JOIN reservations USING(operation_id)
		WHERE host_id=? AND proposed_uuid=UUID_TO_BIN(?) AND team_id=? AND generation=? AND state='active' AND NOT released`,
		h.ID, h.UUID, h.Team, h.Generation).Scan(&current); err != nil || current != value {
		return ErrRecovery
	}
	return nil
}
