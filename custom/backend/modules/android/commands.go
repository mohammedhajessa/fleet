package android

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const commandBatchMax = 32

type issueCommandRequest struct {
	HostID  uint64          `json:"host_id"`
	Type    string          `json:"command_type"`
	Payload json.RawMessage `json:"payload"`
}

type deviceCommand struct {
	UUID    string          `json:"command_uuid"`
	Host    string          `json:"host_uuid"`
	Type    string          `json:"command_type"`
	Payload json.RawMessage `json:"payload,omitempty"`
	Status  string          `json:"status"`
}

type commandResult struct {
	UUID               string          `json:"command_uuid"`
	Status             string          `json:"status"`
	Code               string          `json:"error_code"`
	Message            string          `json:"error_message"`
	PolicyVerification json.RawMessage `json:"policy_verification,omitempty"`
}

type commandResultsRequest struct {
	deviceCredential
	Results     []commandResult   `json:"results"`
	FileResults []json.RawMessage `json:"file_results"`
}

func commandUUID() string {
	var raw [16]byte
	rand.Read(raw[:])
	raw[6] = (raw[6] & 15) | 64
	raw[8] = (raw[8] & 63) | 128
	return fmt.Sprintf("%x-%x-%x-%x-%x", raw[:4], raw[4:6], raw[6:8], raw[8:10], raw[10:])
}

func validCommandUUID(id string) bool {
	if len(id) != 36 || id[8] != '-' || id[13] != '-' || id[18] != '-' || id[23] != '-' {
		return false
	}
	raw, err := hex.DecodeString(strings.ReplaceAll(id, "-", ""))
	return err == nil && len(raw) == 16
}

func pendingCommands(ctx context.Context, tx *sql.Tx, op string, host contracts.Host) ([]deviceCommand, error) {
	rows, err := tx.QueryContext(ctx, `SELECT BIN_TO_UUID(command_uuid),command_type,payload
		FROM device_commands WHERE operation_id=? AND generation=? AND status='pending'
		AND expires_at>UTC_TIMESTAMP(6) ORDER BY created_at,command_uuid LIMIT ?`, op, host.Generation, commandBatchMax)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var commands []deviceCommand
	for rows.Next() {
		c := deviceCommand{Host: host.UUID, Status: "pending"}
		var payload []byte
		if err := rows.Scan(&c.UUID, &c.Type, &payload); err != nil {
			return nil, err
		}
		c.Payload = payload
		commands = append(commands, c)
	}
	return commands, rows.Err()
}

func hasPendingCommands(ctx context.Context, tx *sql.Tx, op string, host contracts.Host) (bool, error) {
	var exists bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM device_commands WHERE operation_id=? AND generation=? AND status='pending'
		AND expires_at>UTC_TIMESTAMP(6))`, op, host.Generation).Scan(&exists)
	return exists, err
}

func (s Service) issueCommand(ctx context.Context, host contracts.Host, update *configCommand) (*deviceCommand, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	var op, device string
	var signed bool
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id,e.live_device,e.secret_digest IS NULL
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op, &device, &signed)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	c := &deviceCommand{Host: host.UUID, Type: "inventory", Status: "pending"}
	var payload, expires any
	if update != nil {
		if !signed || (update.device != device && update.device != host.UUID) {
			return nil, contracts.ErrDenied
		}
		if !update.expiry.After(time.Now()) {
			return nil, ErrInvalid
		}
		c.Type = configCommandType
		c.Payload, err = json.Marshal(update.wire)
		if err != nil {
			return nil, err
		}
		payload, expires = string(c.Payload), update.expiry
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return nil, contracts.ErrDenied
		}
		return nil, err
	}
	// Serialize on the enrollment: coalesce inventory refreshes and keep just
	// one live relocation. A retry of the same signed envelope can also read
	// its terminal receipt, without creating another command.
	var same bool
	err = tx.QueryRowContext(ctx, `SELECT BIN_TO_UUID(command_uuid),status,COALESCE(payload=CAST(? AS JSON),FALSE)
		FROM device_commands WHERE operation_id=? AND generation=? AND command_type=?
		AND expires_at>UTC_TIMESTAMP(6) AND (status='pending' OR payload=CAST(? AS JSON))
		ORDER BY (status='pending') DESC,created_at,command_uuid LIMIT 1`,
		payload, op, host.Generation, c.Type, payload).Scan(&c.UUID, &c.Status, &same)
	if err == nil && update != nil && !same {
		return nil, errConfigPending
	}
	if errors.Is(err, sql.ErrNoRows) {
		c.UUID = commandUUID()
		_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
			(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
			VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6),COALESCE(?,UTC_TIMESTAMP(6)+INTERVAL 1 HOUR))`,
			c.UUID, op, host.Generation, c.Type, payload, expires)
		if err == nil && s.Wake != nil {
			_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
				VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, c.UUID)
		}
	}
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return c, nil
}

// IssueAppCommand queues a durable install_app, update_app, or uninstall_app
// command for an active DPC host, atomically superseding any older pending app
// command for the same catalog package_name so only one intended package state
// executes.
func (s Service) IssueAppCommand(ctx context.Context, host contracts.Host, cmdType, packageName string, payload json.RawMessage) (contracts.AppCommand, error) {
	if s.DB == nil || s.Verify == nil || host.ID == 0 || packageName == "" || len(payload) == 0 {
		return contracts.AppCommand{}, ErrInvalid
	}
	if cmdType != "install_app" && cmdType != "update_app" && cmdType != "uninstall_app" {
		return contracts.AppCommand{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	defer tx.Rollback()
	var op string
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return contracts.AppCommand{}, contracts.ErrDenied
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return contracts.AppCommand{}, contracts.ErrDenied
		}
		return contracts.AppCommand{}, err
	}
	// Supersede any older still-pending app command for this same package.
	_, err = tx.ExecContext(ctx, `UPDATE device_commands
		SET status='error',error_code='superseded',error_message='Superseded by newer app action',resolved_at=UTC_TIMESTAMP(6)
		WHERE operation_id=? AND generation=? AND status='pending'
		AND command_type IN ('install_app','update_app','uninstall_app')
		AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.package_name'))=?`,
		op, host.Generation, packageName)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	uuid := commandUUID()
	_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
		(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 24 HOUR)`,
		uuid, op, host.Generation, cmdType, string(payload))
	if err == nil && s.Wake != nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
			VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, uuid)
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err := tx.Commit(); err != nil {
		return contracts.AppCommand{}, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return contracts.AppCommand{UUID: uuid, Host: host.UUID, Type: cmdType, Status: "pending"}, nil
}

// IssueProfileCommand queues a durable apply_profile command for an active DPC
// host, atomically superseding any older pending apply_profile command so only
// the latest desired profile generation executes.
func (s Service) IssueProfileCommand(ctx context.Context, host contracts.Host, payload json.RawMessage) (contracts.AppCommand, error) {
	if s.DB == nil || s.Verify == nil || host.ID == 0 || len(payload) == 0 {
		return contracts.AppCommand{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	defer tx.Rollback()
	var op string
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return contracts.AppCommand{}, contracts.ErrDenied
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return contracts.AppCommand{}, contracts.ErrDenied
		}
		return contracts.AppCommand{}, err
	}
	_, err = tx.ExecContext(ctx, `UPDATE device_commands
		SET status='error',error_code='superseded',error_message='Superseded by newer profile generation',resolved_at=UTC_TIMESTAMP(6)
		WHERE operation_id=? AND generation=? AND status='pending' AND command_type='apply_profile'`,
		op, host.Generation)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	uuid := commandUUID()
	_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
		(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
		VALUES (UUID_TO_BIN(?),?,?,?, ?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 24 HOUR)`,
		uuid, op, host.Generation, "apply_profile", string(payload))
	if err == nil && s.Wake != nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
			VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, uuid)
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err := tx.Commit(); err != nil {
		return contracts.AppCommand{}, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return contracts.AppCommand{UUID: uuid, Host: host.UUID, Type: "apply_profile", Status: "pending"}, nil
}

// IssueRemoteCommand queues a durable start_remote_session, stop_remote_session,
// start_file_session, or stop_file_session command for an active DPC host and kicks Wake.
func (s Service) IssueRemoteCommand(ctx context.Context, host contracts.Host, cmdType string, payload json.RawMessage) (contracts.AppCommand, error) {
	if s.DB == nil || s.Verify == nil || host.ID == 0 || len(payload) == 0 ||
		(cmdType != "start_remote_session" && cmdType != "stop_remote_session" &&
			cmdType != "start_file_session" && cmdType != "stop_file_session") {
		return contracts.AppCommand{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	defer tx.Rollback()
	var op string
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return contracts.AppCommand{}, contracts.ErrDenied
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return contracts.AppCommand{}, contracts.ErrDenied
		}
		return contracts.AppCommand{}, err
	}
	// Supersede any stale pending start/stop remote commands on this host.
	if _, err = tx.ExecContext(ctx, `UPDATE device_commands
		SET status='error',error_code='superseded',error_message='Superseded by newer remote session command',resolved_at=UTC_TIMESTAMP(6)
		WHERE operation_id=? AND generation=? AND status='pending' AND command_type IN ('start_remote_session','stop_remote_session')`,
		op, host.Generation); err != nil {
		return contracts.AppCommand{}, err
	}
	uuid := commandUUID()
	_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
		(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 10 MINUTE)`,
		uuid, op, host.Generation, cmdType, string(payload))
	if err == nil && s.Wake != nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
			VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, uuid)
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err := tx.Commit(); err != nil {
		return contracts.AppCommand{}, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return contracts.AppCommand{UUID: uuid, Host: host.UUID, Type: cmdType, Status: "pending"}, nil
}

type resolvedRemoteCmd struct {
	cmdType string
	result  commandResult
}

func (s Service) commandResults(ctx context.Context, req commandResultsRequest) error {
	if !validDeviceCredential(req.deviceCredential) || s.DB == nil || s.Verify == nil {
		return contracts.ErrDenied
	}
	// Do not acknowledge or discard future file work before its result handler
	// is installed. No file requests are issued by this slice.
	if len(req.Results) > commandBatchMax || len(req.FileResults) != 0 {
		return ErrInvalid
	}
	for _, result := range req.Results {
		if !validCommandUUID(result.UUID) || (result.Status != "acknowledged" && result.Status != "error") ||
			utf8.RuneCountInString(result.Code) > 128 || utf8.RuneCountInString(result.Message) > 1024 {
			return ErrInvalid
		}
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	op, _, host, err := s.lockDevice(ctx, tx, req.deviceCredential)
	if err != nil {
		return err
	}
	var resolvedProfiles []commandResult
	var resolvedRemotes []resolvedRemoteCmd
	var resolvedFiles []resolvedRemoteCmd
	for _, result := range req.Results {
		var cmdType string
		err := tx.QueryRowContext(ctx, `SELECT command_type FROM device_commands WHERE command_uuid=UUID_TO_BIN(?)
			AND operation_id=? AND generation=?`, result.UUID, op, host.Generation).Scan(&cmdType)
		if errors.Is(err, sql.ErrNoRows) {
			return contracts.ErrDenied
		}
		if err != nil {
			return err
		}
		// First committed terminal result wins. Replays or results after expiry
		// do not change the stored outcome or timestamps.
		res, err := tx.ExecContext(ctx, `UPDATE device_commands SET status=?,error_code=?,error_message=?,resolved_at=UTC_TIMESTAMP(6)
			WHERE command_uuid=UUID_TO_BIN(?) AND operation_id=? AND generation=? AND status='pending' AND expires_at>UTC_TIMESTAMP(6)`,
			result.Status, nullableText(result.Code), nullableText(result.Message), result.UUID, op, host.Generation)
		if err != nil {
			return err
		}
		if affected, _ := res.RowsAffected(); affected > 0 {
			if cmdType == "apply_profile" {
				resolvedProfiles = append(resolvedProfiles, result)
			} else if cmdType == "start_remote_session" || cmdType == "stop_remote_session" {
				resolvedRemotes = append(resolvedRemotes, resolvedRemoteCmd{cmdType: cmdType, result: result})
			} else if cmdType == "start_file_session" || cmdType == "stop_file_session" {
				resolvedFiles = append(resolvedFiles, resolvedRemoteCmd{cmdType: cmdType, result: result})
			}
		}
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	if s.OnProfileResult != nil {
		for _, r := range resolvedProfiles {
			s.OnProfileResult(ctx, op, host, r.UUID, r.Status, r.Code, r.Message, r.PolicyVerification)
		}
	}
	if s.OnRemoteCommandResult != nil {
		for _, r := range resolvedRemotes {
			s.OnRemoteCommandResult(ctx, host, r.result.UUID, r.cmdType, r.result.Status, r.result.Code, r.result.Message)
		}
	}
	if s.OnFileCommandResult != nil {
		for _, r := range resolvedFiles {
			s.OnFileCommandResult(ctx, host, r.result.UUID, r.cmdType, r.result.Status, r.result.Code, r.result.Message)
		}
	}
	return nil
}

func (h Handler) IssueCommandHTTP(w http.ResponseWriter, r *http.Request) {
	var req issueCommandRequest
	if err := decode(w, r, &req); err != nil {
		respond(w, nil, err)
		return
	}
	if req.HostID == 0 || (req.Type != "inventory" && req.Type != configCommandType) {
		respond(w, nil, ErrInvalid)
		return
	}
	var update *configCommand
	if req.Type == configCommandType {
		if r.TLS == nil || h.ConfigUpdateKey == nil || h.AuthorizeConfigWrite == nil || h.AuthorizeConfigWrite(r) != nil {
			respond(w, nil, contracts.ErrDenied)
			return
		}
		var err error
		update, err = verifiedConfigCommand(req.Payload, h.ConfigUpdateKey, time.Now())
		if err != nil {
			respond(w, nil, err)
			return
		}
	} else if payload, err := parseObject(req.Payload); err != nil || len(payload) != 0 {
		respond(w, nil, ErrInvalid)
		return
	}
	host, err := h.AuthorizeWrite(r, req.HostID)
	if err != nil || host.ID != req.HostID {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	command, err := h.issueCommand(r.Context(), host, update)
	respond(w, map[string]*deviceCommand{"command": command}, err)
}

func (h Handler) ResultsHTTP(w http.ResponseWriter, r *http.Request) {
	var req commandResultsRequest
	if err := h.decodeDevice(w, r, 1<<20, &req, &req.deviceCredential); err != nil {
		respond(w, nil, err)
		return
	}
	respond(w, struct{}{}, h.commandResults(r.Context(), req))
}

// PendingCommandsHTTP serves pending commands over the canonical RFC 9421 GET
// profile so devices poll commands independently from lightweight heartbeats.
func (h Handler) PendingCommandsHTTP(w http.ResponseWriter, r *http.Request) {
	signed, err := h.authenticateSignature(w, r, 0)
	if err != nil {
		respond(w, nil, err)
		return
	}
	if h.DB == nil || h.Verify == nil {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		respond(w, nil, err)
		return
	}
	defer tx.Rollback()
	op, _, host, err := h.lockDevice(r.Context(), tx, deviceCredential{signed: signed})
	if err != nil {
		respond(w, nil, err)
		return
	}
	commands, err := pendingCommands(r.Context(), tx, op, host)
	if err != nil {
		respond(w, nil, err)
		return
	}
	if err := tx.Commit(); err != nil {
		respond(w, nil, err)
		return
	}
	if commands == nil {
		commands = []deviceCommand{}
	}
	respond(w, map[string][]deviceCommand{"commands": commands}, nil)
}
