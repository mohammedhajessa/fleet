package remote

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	DeviceWSPath  = "/remote/ws/device"
	ViewerWSPath  = "/remote/ws/viewer"
	ControlWSPath = "/remote/ws/control"

	QualityAuto     = "auto"
	QualityLow      = "low"
	QualityBalanced = "balanced"
	QualityHigh     = "high"

	StatusRequested  = "requested"
	StatusConnecting = "connecting"
	StatusLive       = "live"
	StatusEnded      = "ended"
	StatusFailed     = "failed"

	maxConcurrentSessions = 16
	defaultSessionTTL     = 30 * time.Minute
)

var (
	ErrInvalid     = errors.New("invalid remote session request")
	ErrNotFound    = errors.New("remote session not found")
	ErrUnavailable = errors.New("remote gateway unavailable")
	ErrCapacity    = errors.New("maximum concurrent remote sessions reached")
)

// Session is the redacted operator-facing view of a durable remote session.
// Scoped tokens are never stored in plaintext or re-exposed after creation.
type Session struct {
	SessionUUID string     `json:"session_uuid"`
	HostID      uint64     `json:"host_id"`
	ActorUserID uint64     `json:"actor_user_id"`
	Quality     string     `json:"quality"`
	Status      string     `json:"status"`
	ExpiresAt   time.Time  `json:"expires_at"`
	StartedAt   *time.Time `json:"started_at,omitempty"`
	EndedAt     *time.Time `json:"ended_at,omitempty"`
	EndReason   string     `json:"end_reason,omitempty"`
	LastError   string     `json:"last_error,omitempty"`
	CreatedAt   time.Time  `json:"created_at"`
	UpdatedAt   time.Time  `json:"updated_at"`
}

// StartSessionResult returns the created session plus one-time viewer credentials
// and same-origin WebSocket paths for the Dashboard client.
type StartSessionResult struct {
	Session     Session `json:"session"`
	ViewerToken string  `json:"viewer_token"`
	ViewerPath  string  `json:"viewer_path"`
	ControlPath string  `json:"control_path"`
}

// AuditEvent records a security-relevant remote control lifecycle transition.
type AuditEvent struct {
	ID          uint64    `json:"id"`
	SessionUUID string    `json:"session_uuid"`
	HostID      uint64    `json:"host_id"`
	ActorUserID uint64    `json:"actor_user_id"`
	EventType   string    `json:"event_type"`
	Detail      string    `json:"detail,omitempty"`
	CreatedAt   time.Time `json:"created_at"`
}

// HostSessionsResponse bundles a host's active session, recent sessions, and audit trail.
type HostSessionsResponse struct {
	ActiveSession *Session     `json:"active_session"`
	Sessions      []Session    `json:"sessions"`
	Audit         []AuditEvent `json:"audit"`
}

// SessionAuth represents a verified WebSocket peer binding.
type SessionAuth struct {
	SessionUUID string
	OperationID string
	Host        contracts.Host
	ActorUserID uint64
	Role        string
	ExpiresAt   time.Time
}

// Service owns durable remote session state, token validation, and audit records
// exclusively in fleet_custom.
type Service struct {
	DB           *sql.DB
	Relay        *RelayClient
	ServerURL    func(context.Context) (string, error)
	VerifyHost   func(context.Context, contracts.Host) error
	IssueCommand func(context.Context, contracts.Host, string, json.RawMessage) (contracts.AppCommand, error)
	LogError     func(context.Context, string, error)
}

func validQuality(q string) (string, bool, error) {
	q = strings.ToLower(strings.TrimSpace(q))
	if q == "" || q == QualityAuto {
		return QualityBalanced, true, nil
	}
	switch q {
	case QualityLow, QualityBalanced, QualityHigh:
		return q, false, nil
	default:
		return "", false, ErrInvalid
	}
}

func validUUID(id string) bool {
	if len(id) != 36 || id[8] != '-' || id[13] != '-' || id[18] != '-' || id[23] != '-' {
		return false
	}
	raw, err := hex.DecodeString(strings.ReplaceAll(id, "-", ""))
	return err == nil && len(raw) == 16 && id == strings.ToLower(id)
}

func newUUIDv4() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = (b[6] & 0x0f) | 0x40
	b[8] = (b[8] & 0x3f) | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:])
}

func newTokenHex() string {
	var b [32]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}

func tokenDigest(raw string) []byte {
	sum := sha256.Sum256([]byte(raw))
	return sum[:]
}

func deviceGatewayURL(serverURL string) (string, error) {
	u, err := url.Parse(strings.TrimRight(strings.TrimSpace(serverURL), "/"))
	if err != nil || u.Host == "" {
		return "", ErrUnavailable
	}
	switch u.Scheme {
	case "https":
		u.Scheme = "wss"
	case "http":
		u.Scheme = "ws"
	default:
		return "", ErrUnavailable
	}
	u.Path = strings.TrimRight(u.Path, "/") + DeviceWSPath
	u.RawQuery = ""
	u.Fragment = ""
	return u.String(), nil
}

func (s Service) expireStaleSessions(ctx context.Context) {
	if s.DB == nil {
		return
	}
	rows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(session_uuid),host_id
		FROM dpc_remote_sessions
		WHERE status IN ('requested','connecting','live') AND expires_at <= UTC_TIMESTAMP(6)
		LIMIT 64`)
	if err != nil {
		return
	}
	type stale struct {
		uuid   string
		hostID uint64
	}
	var list []stale
	for rows.Next() {
		var item stale
		if rows.Scan(&item.uuid, &item.hostID) == nil {
			list = append(list, item)
		}
	}
	rows.Close()
	for _, item := range list {
		res, err := s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason='expired'
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`, item.uuid)
		if err == nil {
			if n, _ := res.RowsAffected(); n > 0 {
				s.recordAudit(ctx, item.uuid, item.hostID, 0, "session_expired", "session TTL reached")
				if s.Relay != nil {
					_ = s.Relay.CloseRoom(ctx, item.uuid)
				}
			}
		}
	}
}

func (s Service) recordAudit(ctx context.Context, sessionUUID string, hostID, actorID uint64, eventType, detail string) {
	if s.DB == nil || !validUUID(sessionUUID) {
		return
	}
	if utf8.RuneCountInString(detail) > 512 {
		detail = string([]rune(detail)[:512])
	}
	_, _ = s.DB.ExecContext(ctx, `INSERT INTO dpc_remote_session_audit
		(session_uuid,host_id,actor_user_id,event_type,detail,created_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6))`,
		sessionUUID, hostID, actorID, eventType, detail)
}

// StartSession creates a new remote control session for an active DPC host,
// replacing any prior active session on that host, and delivers start_remote_session
// via the durable command queue + Wake outbox.
func (s Service) StartSession(ctx context.Context, host contracts.Host, actorID uint64, quality string) (*StartSessionResult, error) {
	if s.DB == nil || s.Relay == nil || s.ServerURL == nil || s.VerifyHost == nil || s.IssueCommand == nil {
		return nil, ErrUnavailable
	}
	q, adaptive, err := validQuality(quality)
	if err != nil {
		return nil, err
	}
	if host.ID == 0 || host.UUID == "" {
		return nil, contracts.ErrDenied
	}
	if err := s.VerifyHost(ctx, host); err != nil {
		return nil, contracts.ErrDenied
	}

	serverURL, err := s.ServerURL(ctx)
	if err != nil {
		return nil, ErrUnavailable
	}
	gwURL, err := deviceGatewayURL(serverURL)
	if err != nil {
		return nil, err
	}

	s.expireStaleSessions(ctx)

	// Look up active operation_id for this host and check any existing active sessions.
	var op string
	err = s.DB.QueryRowContext(ctx, `SELECT r.operation_id
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.generation=? AND r.state='active' AND NOT e.released`,
		host.ID, host.UUID, host.Generation).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}

	// End any existing active session on this host first (single active session per device).
	priorRows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(session_uuid) FROM dpc_remote_sessions
		WHERE host_id=? AND status IN ('requested','connecting','live')`, host.ID)
	if err != nil {
		return nil, err
	}
	var priorUUIDs []string
	for priorRows.Next() {
		var id string
		if priorRows.Scan(&id) == nil {
			priorUUIDs = append(priorUUIDs, id)
		}
	}
	priorRows.Close()
	for _, oldID := range priorUUIDs {
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason='replaced'
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`, oldID)
		s.recordAudit(ctx, oldID, host.ID, actorID, "session_stopped", "replaced by new session")
		_ = s.Relay.CloseRoom(ctx, oldID)
	}

	// Enforce cluster-wide active remote session cap so 600-device heartbeats stay isolated.
	var activeCount int
	if err := s.DB.QueryRowContext(ctx, `SELECT COUNT(*) FROM dpc_remote_sessions
		WHERE status IN ('requested','connecting','live') AND expires_at > UTC_TIMESTAMP(6)`).Scan(&activeCount); err != nil {
		return nil, err
	}
	if activeCount >= maxConcurrentSessions {
		return nil, ErrCapacity
	}

	sessionUUID := newUUIDv4()
	deviceToken := newTokenHex()
	viewerToken := newTokenHex()
	now := time.Now().UTC().Truncate(time.Microsecond)
	expiresAt := now.Add(defaultSessionTTL)

	_, err = s.DB.ExecContext(ctx, `INSERT INTO dpc_remote_sessions
		(session_uuid,operation_id,host_id,generation,actor_user_id,quality,status,
		device_token_digest,viewer_token_digest,expires_at,created_at,updated_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,?,?, ?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))`,
		sessionUUID, op, host.ID, host.Generation, actorID, q, StatusRequested,
		tokenDigest(deviceToken), tokenDigest(viewerToken), expiresAt.Format("2006-01-02 15:04:05.000000"))
	if err != nil {
		return nil, err
	}

	cmdPayload, err := json.Marshal(map[string]any{
		"session_uuid": sessionUUID,
		"gateway_url":  gwURL,
		"token":        deviceToken,
		"quality":      q,
		"adaptive":     adaptive,
	})
	if err != nil {
		return nil, err
	}

	cmd, err := s.IssueCommand(ctx, host, "start_remote_session", cmdPayload)
	if err != nil {
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
			SET status='failed',ended_at=UTC_TIMESTAMP(6),end_reason='command_failed',last_error=?
			WHERE session_uuid=UUID_TO_BIN(?)`, truncateError(err.Error()), sessionUUID)
		s.recordAudit(ctx, sessionUUID, host.ID, actorID, "session_failed", "failed to queue start_remote_session")
		return nil, err
	}

	_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
		SET start_command_uuid=UUID_TO_BIN(?),status='connecting'
		WHERE session_uuid=UUID_TO_BIN(?)`, cmd.UUID, sessionUUID)
	auditDetail := "quality=" + q
	if adaptive {
		auditDetail = "quality=auto"
	}
	s.recordAudit(ctx, sessionUUID, host.ID, actorID, "session_started", auditDetail)

	return &StartSessionResult{
		Session: Session{
			SessionUUID: sessionUUID,
			HostID:      host.ID,
			ActorUserID: actorID,
			Quality:     q,
			Status:      StatusConnecting,
			ExpiresAt:   expiresAt,
			CreatedAt:   now,
			UpdatedAt:   now,
		},
		ViewerToken: viewerToken,
		ViewerPath:  ViewerWSPath,
		ControlPath: ControlWSPath,
	}, nil
}

// StopSession terminates a remote control session, closes its Gateway relay room,
// and queues a durable stop_remote_session command to halt capture on the device.
func (s Service) StopSession(ctx context.Context, host contracts.Host, sessionUUID string, actorID uint64, reason string) (*Session, error) {
	if s.DB == nil || !validUUID(sessionUUID) {
		return nil, ErrInvalid
	}
	if reason == "" {
		reason = "operator_stopped"
	}
	var currentStatus string
	err := s.DB.QueryRowContext(ctx, `SELECT status FROM dpc_remote_sessions
		WHERE session_uuid=UUID_TO_BIN(?) AND host_id=?`, sessionUUID, host.ID).Scan(&currentStatus)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}

	if currentStatus == StatusRequested || currentStatus == StatusConnecting || currentStatus == StatusLive {
		var stopCmdUUID any
		if s.IssueCommand != nil {
			payload, _ := json.Marshal(map[string]string{"session_uuid": sessionUUID})
			if cmd, cmdErr := s.IssueCommand(ctx, host, "stop_remote_session", payload); cmdErr == nil {
				stopCmdUUID = cmd.UUID
			}
		}
		_, err = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason=?,
			stop_command_uuid=COALESCE(UUID_TO_BIN(?),stop_command_uuid)
			WHERE session_uuid=UUID_TO_BIN(?) AND host_id=? AND status IN ('requested','connecting','live')`,
			reason, stopCmdUUID, sessionUUID, host.ID)
		if err != nil {
			return nil, err
		}
		s.recordAudit(ctx, sessionUUID, host.ID, actorID, "session_stopped", reason)
	}
	if s.Relay != nil {
		_ = s.Relay.CloseRoom(ctx, sessionUUID)
	}
	return s.getSession(ctx, host.ID, sessionUUID)
}

func (s Service) getSession(ctx context.Context, hostID uint64, sessionUUID string) (*Session, error) {
	var sess Session
	var expiresUS, createdUS, updatedUS int64
	var startedUS, endedUS sql.NullInt64
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(session_uuid),host_id,actor_user_id,quality,status,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',started_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ended_at),
		end_reason,last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_remote_sessions WHERE session_uuid=UUID_TO_BIN(?) AND host_id=?`,
		sessionUUID, hostID).Scan(
		&sess.SessionUUID, &sess.HostID, &sess.ActorUserID, &sess.Quality, &sess.Status,
		&expiresUS, &startedUS, &endedUS, &sess.EndReason, &sess.LastError, &createdUS, &updatedUS,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	sess.ExpiresAt = time.UnixMicro(expiresUS).UTC()
	sess.CreatedAt = time.UnixMicro(createdUS).UTC()
	sess.UpdatedAt = time.UnixMicro(updatedUS).UTC()
	if startedUS.Valid {
		t := time.UnixMicro(startedUS.Int64).UTC()
		sess.StartedAt = &t
	}
	if endedUS.Valid {
		t := time.UnixMicro(endedUS.Int64).UTC()
		sess.EndedAt = &t
	}
	return &sess, nil
}

// ListHostSessions returns the active session (if any), recent sessions, and audit events.
func (s Service) ListHostSessions(ctx context.Context, host contracts.Host) (*HostSessionsResponse, error) {
	if s.DB == nil {
		return nil, ErrUnavailable
	}
	s.expireStaleSessions(ctx)

	rows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(session_uuid),host_id,actor_user_id,quality,status,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',started_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ended_at),
		end_reason,last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_remote_sessions WHERE host_id=? ORDER BY created_at DESC LIMIT 20`, host.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	resp := &HostSessionsResponse{
		Sessions: []Session{},
		Audit:    []AuditEvent{},
	}
	for rows.Next() {
		var sess Session
		var expiresUS, createdUS, updatedUS int64
		var startedUS, endedUS sql.NullInt64
		if err := rows.Scan(
			&sess.SessionUUID, &sess.HostID, &sess.ActorUserID, &sess.Quality, &sess.Status,
			&expiresUS, &startedUS, &endedUS, &sess.EndReason, &sess.LastError, &createdUS, &updatedUS,
		); err != nil {
			return nil, err
		}
		sess.ExpiresAt = time.UnixMicro(expiresUS).UTC()
		sess.CreatedAt = time.UnixMicro(createdUS).UTC()
		sess.UpdatedAt = time.UnixMicro(updatedUS).UTC()
		if startedUS.Valid {
			t := time.UnixMicro(startedUS.Int64).UTC()
			sess.StartedAt = &t
		}
		if endedUS.Valid {
			t := time.UnixMicro(endedUS.Int64).UTC()
			sess.EndedAt = &t
		}
		resp.Sessions = append(resp.Sessions, sess)
		if resp.ActiveSession == nil && (sess.Status == StatusRequested || sess.Status == StatusConnecting || sess.Status == StatusLive) {
			cp := sess
			resp.ActiveSession = &cp
		}
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	aRows, err := s.DB.QueryContext(ctx, `SELECT id,BIN_TO_UUID(session_uuid),host_id,actor_user_id,event_type,detail,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at)
		FROM dpc_remote_session_audit WHERE host_id=? ORDER BY created_at DESC, id DESC LIMIT 40`, host.ID)
	if err == nil {
		defer aRows.Close()
		for aRows.Next() {
			var ev AuditEvent
			var createdUS int64
			if aRows.Scan(&ev.ID, &ev.SessionUUID, &ev.HostID, &ev.ActorUserID, &ev.EventType, &ev.Detail, &createdUS) == nil {
				ev.CreatedAt = time.UnixMicro(createdUS).UTC()
				resp.Audit = append(resp.Audit, ev)
			}
		}
	}
	return resp, nil
}

// AuthenticateWS verifies a scoped device or viewer token (hashed via SHA-256),
// confirms the session is active and unexpired, and verifies the bound host is
// still active and unrevoked.
func (s Service) AuthenticateWS(ctx context.Context, role, rawToken string) (*SessionAuth, error) {
	if s.DB == nil || s.VerifyHost == nil || len(rawToken) != 64 {
		return nil, contracts.ErrDenied
	}
	if _, err := hex.DecodeString(rawToken); err != nil {
		return nil, contracts.ErrDenied
	}
	col := "viewer_token_digest"
	switch role {
	case "device":
		col = "device_token_digest"
	case "viewer", "control":
		col = "viewer_token_digest"
	default:
		return nil, contracts.ErrDenied
	}

	var auth SessionAuth
	var expiresUS int64
	auth.Role = role
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(s.session_uuid),s.operation_id,s.host_id,
		BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation,s.actor_user_id,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',s.expires_at)
		FROM dpc_remote_sessions s
		JOIN reservations r USING(operation_id)
		JOIN enrollment e USING(operation_id)
		WHERE s.`+col+`=? AND s.status IN ('requested','connecting','live')
		AND s.expires_at > UTC_TIMESTAMP(6)
		AND r.state='active' AND NOT e.released AND r.generation=s.generation`,
		tokenDigest(rawToken)).Scan(
		&auth.SessionUUID, &auth.OperationID, &auth.Host.ID,
		&auth.Host.UUID, &auth.Host.Team, &auth.Host.Generation, &auth.ActorUserID, &expiresUS,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	auth.ExpiresAt = time.UnixMicro(expiresUS).UTC()
	if err := s.VerifyHost(ctx, auth.Host); err != nil {
		return nil, contracts.ErrDenied
	}

	if role == "device" {
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
			SET status='live',started_at=COALESCE(started_at,UTC_TIMESTAMP(6))
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting')`, auth.SessionUUID)
		s.recordAudit(ctx, auth.SessionUUID, auth.Host.ID, 0, "device_connected", "device stream attached")
	} else if role == "viewer" {
		s.recordAudit(ctx, auth.SessionUUID, auth.Host.ID, auth.ActorUserID, "viewer_connected", "viewer stream attached")
	} else {
		s.recordAudit(ctx, auth.SessionUUID, auth.Host.ID, auth.ActorUserID, "control_connected", "control lane attached")
	}
	return &auth, nil
}

// SessionAlive verifies an ongoing WebSocket connection's session has not been
// stopped, expired, or revoked.
func (s Service) SessionAlive(ctx context.Context, auth *SessionAuth) bool {
	if s.DB == nil || s.VerifyHost == nil || auth == nil {
		return false
	}
	var alive int
	err := s.DB.QueryRowContext(ctx, `SELECT 1 FROM dpc_remote_sessions s
		JOIN reservations r USING(operation_id)
		JOIN enrollment e USING(operation_id)
		WHERE s.session_uuid=UUID_TO_BIN(?) AND s.status IN ('requested','connecting','live')
		AND s.expires_at > UTC_TIMESTAMP(6)
		AND r.state='active' AND NOT e.released AND r.generation=s.generation`,
		auth.SessionUUID).Scan(&alive)
	if err != nil || alive != 1 {
		return false
	}
	return s.VerifyHost(ctx, auth.Host) == nil
}

// HandleCommandResult updates session status when start_remote_session reports an
// immediate device error (for example, accessibility service not enabled).
func (s Service) HandleCommandResult(ctx context.Context, host contracts.Host, cmdUUID, cmdType, status, errCode, errMsg string) {
	if s.DB == nil || cmdType != "start_remote_session" || status != "error" || !validUUID(cmdUUID) {
		return
	}
	msg := strings.TrimSpace(errMsg)
	if msg == "" {
		msg = strings.TrimSpace(errCode)
	}
	if msg == "" {
		msg = "Device could not start remote session"
	}
	var sessionUUID string
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(session_uuid) FROM dpc_remote_sessions
		WHERE start_command_uuid=UUID_TO_BIN(?) AND host_id=?`, cmdUUID, host.ID).Scan(&sessionUUID)
	if err != nil {
		return
	}
	_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_remote_sessions
		SET status='failed',ended_at=UTC_TIMESTAMP(6),end_reason='device_error',last_error=?
		WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`,
		truncateError(msg), sessionUUID)
	s.recordAudit(ctx, sessionUUID, host.ID, 0, "session_failed", truncateError(msg))
	if s.Relay != nil {
		_ = s.Relay.CloseRoom(ctx, sessionUUID)
	}
}

func truncateError(msg string) string {
	msg = strings.TrimSpace(msg)
	if utf8.RuneCountInString(msg) > 1024 {
		return string([]rune(msg)[:1024])
	}
	return msg
}
