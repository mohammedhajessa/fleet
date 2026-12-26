package filemanagement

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
	"sync"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	DeviceWSPath = "/remote/ws/files/device"
	ClientWSPath = "/remote/ws/files/client"

	StatusRequested  = "requested"
	StatusConnecting = "connecting"
	StatusLive       = "live"
	StatusEnded      = "ended"
	StatusFailed     = "failed"

	maxConcurrentFileSessions = 8
	defaultFileSessionTTL     = 15 * time.Minute
	maxFileSessionTTL         = 60 * time.Minute
	leaseExtendThreshold      = 5 * time.Minute
	DefaultClientGraceTTL     = 60 * time.Second
)

// GraceTracker schedules a short teardown window after a browser client leaves
// the Files tab so quick returns reattach immediately without lingering open
// connections on managed devices.
type GraceTracker struct {
	mu            sync.Mutex
	ttl           time.Duration
	nextGen       uint64
	activeClients map[string]int
	entries       map[string]graceEntry
}

type graceEntry struct {
	gen   uint64
	timer *time.Timer
}

// NewGraceTracker creates a client-disconnect grace tracker. A non-positive ttl
// defaults to DefaultClientGraceTTL (60s).
func NewGraceTracker(ttl time.Duration) *GraceTracker {
	if ttl <= 0 {
		ttl = DefaultClientGraceTTL
	}
	return &GraceTracker{
		ttl:           ttl,
		activeClients: make(map[string]int),
		entries:       make(map[string]graceEntry),
	}
}

// TTL returns the configured client grace duration.
func (g *GraceTracker) TTL() time.Duration {
	if g == nil || g.ttl <= 0 {
		return DefaultClientGraceTTL
	}
	return g.ttl
}

// ClientConnected records an active browser WebSocket for sessionUUID and
// cancels any pending client-disconnect grace timer.
func (g *GraceTracker) ClientConnected(sessionUUID string) {
	if g == nil || sessionUUID == "" {
		return
	}
	g.mu.Lock()
	g.activeClients[sessionUUID]++
	if prev, ok := g.entries[sessionUUID]; ok {
		if prev.timer != nil {
			prev.timer.Stop()
		}
		delete(g.entries, sessionUUID)
	}
	g.mu.Unlock()
}

// ClientDisconnected decrements the active browser connection count for
// sessionUUID and schedules onExpire after TTL only when zero clients remain.
func (g *GraceTracker) ClientDisconnected(sessionUUID string, onExpire func()) {
	if g == nil || sessionUUID == "" {
		return
	}
	g.mu.Lock()
	if cur := g.activeClients[sessionUUID]; cur > 1 {
		g.activeClients[sessionUUID] = cur - 1
		g.mu.Unlock()
		return
	}
	delete(g.activeClients, sessionUUID)
	if onExpire == nil {
		g.mu.Unlock()
		return
	}
	if prev, ok := g.entries[sessionUUID]; ok && prev.timer != nil {
		prev.timer.Stop()
	}
	g.nextGen++
	gen := g.nextGen
	ttl := g.ttl
	timer := time.AfterFunc(ttl, func() {
		g.mu.Lock()
		if g.activeClients[sessionUUID] > 0 {
			delete(g.entries, sessionUUID)
			g.mu.Unlock()
			return
		}
		cur, ok := g.entries[sessionUUID]
		if !ok || cur.gen != gen {
			g.mu.Unlock()
			return
		}
		delete(g.entries, sessionUUID)
		g.mu.Unlock()
		onExpire()
	})
	g.entries[sessionUUID] = graceEntry{gen: gen, timer: timer}
	g.mu.Unlock()
}

// Schedule starts (or resets) the grace timer for sessionUUID. If Cancel is
// called before TTL elapses, onExpire is not invoked.
func (g *GraceTracker) Schedule(sessionUUID string, onExpire func()) {
	if g == nil || sessionUUID == "" || onExpire == nil {
		return
	}
	g.mu.Lock()
	if prev, ok := g.entries[sessionUUID]; ok && prev.timer != nil {
		prev.timer.Stop()
	}
	g.nextGen++
	gen := g.nextGen
	ttl := g.ttl
	timer := time.AfterFunc(ttl, func() {
		g.mu.Lock()
		cur, ok := g.entries[sessionUUID]
		if !ok || cur.gen != gen {
			g.mu.Unlock()
			return
		}
		delete(g.entries, sessionUUID)
		g.mu.Unlock()
		onExpire()
	})
	g.entries[sessionUUID] = graceEntry{gen: gen, timer: timer}
	g.mu.Unlock()
}

// Cancel aborts any pending grace timer for sessionUUID.
func (g *GraceTracker) Cancel(sessionUUID string) {
	if g == nil || sessionUUID == "" {
		return
	}
	g.mu.Lock()
	if prev, ok := g.entries[sessionUUID]; ok {
		if prev.timer != nil {
			prev.timer.Stop()
		}
		delete(g.entries, sessionUUID)
	}
	g.mu.Unlock()
}

var (
	ErrInvalid     = errors.New("invalid file session request")
	ErrNotFound    = errors.New("file session not found")
	ErrUnavailable = errors.New("remote file gateway unavailable")
	ErrCapacity    = errors.New("maximum concurrent file sessions reached")
)

// Session is the redacted operator-facing view of a durable on-demand file session.
type Session struct {
	SessionUUID string     `json:"session_uuid"`
	HostID      uint64     `json:"host_id"`
	ActorUserID uint64     `json:"actor_user_id"`
	Status      string     `json:"status"`
	ExpiresAt   time.Time  `json:"expires_at"`
	StartedAt   *time.Time `json:"started_at,omitempty"`
	EndedAt     *time.Time `json:"ended_at,omitempty"`
	EndReason   string     `json:"end_reason,omitempty"`
	LastError   string     `json:"last_error,omitempty"`
	CreatedAt   time.Time  `json:"created_at"`
	UpdatedAt   time.Time  `json:"updated_at"`
}

// StartSessionResult returns the created session plus one-time client credentials.
type StartSessionResult struct {
	Session     Session `json:"session"`
	ClientToken string  `json:"client_token"`
	ClientPath  string  `json:"client_path"`
}

// HostSessionsResponse bundles a host's active file session and recent history.
type HostSessionsResponse struct {
	ActiveSession *Session  `json:"active_session"`
	Sessions      []Session `json:"sessions"`
}

// SessionAuth represents a verified file WebSocket peer binding.
type SessionAuth struct {
	SessionUUID string
	OperationID string
	Host        contracts.Host
	ActorUserID uint64
	Role        string
	ExpiresAt   time.Time
}

// Service owns durable file session state, scoped token verification, and
// append-only file audit records exclusively in fleet_custom.
type Service struct {
	DB           *sql.DB
	Relay        *RelayClient
	Grace        *GraceTracker
	ServerURL    func(context.Context) (string, error)
	VerifyHost   func(context.Context, contracts.Host) error
	IssueCommand func(context.Context, contracts.Host, string, json.RawMessage) (contracts.AppCommand, error)
	LogError     func(context.Context, string, error)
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
		FROM dpc_file_sessions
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
		res, err := s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason='expired'
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`, item.uuid)
		if err == nil {
			if n, _ := res.RowsAffected(); n > 0 {
				s.RecordAudit(ctx, item.uuid, item.hostID, 0, "session_expired", "", 0, "session TTL reached")
				if s.Relay != nil {
					_ = s.Relay.CloseRoom(ctx, item.uuid)
				}
			}
		}
	}
}

// RecordAudit writes an append-only audit event to dpc_file_audit.
func (s Service) RecordAudit(ctx context.Context, sessionUUID string, hostID, actorID uint64, eventType, path string, sizeBytes uint64, detail string) {
	if s.DB == nil || !validUUID(sessionUUID) {
		return
	}
	path = truncateUTF8(path, 1024)
	detail = truncateUTF8(detail, 512)
	_, _ = s.DB.ExecContext(ctx, `INSERT INTO dpc_file_audit
		(session_uuid,host_id,actor_user_id,event_type,path,bytes,detail,created_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,?,?,UTC_TIMESTAMP(6))`,
		sessionUUID, hostID, actorID, eventType, path, sizeBytes, detail)
}

// StartSession creates a new on-demand scoped file session for an active DPC host,
// replacing any prior active file session on that host, and delivers start_file_session
// via the durable command queue + Wake outbox.
func (s Service) StartSession(ctx context.Context, host contracts.Host, actorID uint64) (*StartSessionResult, error) {
	if s.DB == nil || s.Relay == nil || s.ServerURL == nil || s.VerifyHost == nil || s.IssueCommand == nil {
		return nil, ErrUnavailable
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

	// Single active file session per host.
	priorRows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(session_uuid) FROM dpc_file_sessions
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
		s.CancelClientGrace(oldID)
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason='replaced'
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`, oldID)
		s.RecordAudit(ctx, oldID, host.ID, actorID, "session_stopped", "", 0, "replaced by new file session")
		_ = s.Relay.CloseRoom(ctx, oldID)
	}

	var activeCount int
	if err := s.DB.QueryRowContext(ctx, `SELECT COUNT(*) FROM dpc_file_sessions
		WHERE status IN ('requested','connecting','live') AND expires_at > UTC_TIMESTAMP(6)`).Scan(&activeCount); err != nil {
		return nil, err
	}
	if activeCount >= maxConcurrentFileSessions {
		return nil, ErrCapacity
	}

	sessionUUID := newUUIDv4()
	deviceToken := newTokenHex()
	clientToken := newTokenHex()
	now := time.Now().UTC().Truncate(time.Microsecond)
	expiresAt := now.Add(defaultFileSessionTTL)

	_, err = s.DB.ExecContext(ctx, `INSERT INTO dpc_file_sessions
		(session_uuid,operation_id,host_id,generation,actor_user_id,status,
		device_token_digest,client_token_digest,expires_at,created_at,updated_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,?, ?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))`,
		sessionUUID, op, host.ID, host.Generation, actorID, StatusRequested,
		tokenDigest(deviceToken), tokenDigest(clientToken), expiresAt.Format("2006-01-02 15:04:05.000000"))
	if err != nil {
		return nil, err
	}

	cmdPayload, err := json.Marshal(map[string]string{
		"session_uuid": sessionUUID,
		"gateway_url":  gwURL,
		"token":        deviceToken,
	})
	if err != nil {
		return nil, err
	}

	cmd, err := s.IssueCommand(ctx, host, "start_file_session", cmdPayload)
	if err != nil {
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET status='failed',ended_at=UTC_TIMESTAMP(6),end_reason='command_failed',last_error=?
			WHERE session_uuid=UUID_TO_BIN(?)`, truncateUTF8(err.Error(), 1024), sessionUUID)
		s.RecordAudit(ctx, sessionUUID, host.ID, actorID, "session_failed", "", 0, "failed to queue start_file_session")
		return nil, err
	}

	_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
		SET start_command_uuid=UUID_TO_BIN(?),status='connecting'
		WHERE session_uuid=UUID_TO_BIN(?)`, cmd.UUID, sessionUUID)
	s.RecordAudit(ctx, sessionUUID, host.ID, actorID, "session_started", "", 0, "scoped file session requested")

	return &StartSessionResult{
		Session: Session{
			SessionUUID: sessionUUID,
			HostID:      host.ID,
			ActorUserID: actorID,
			Status:      StatusConnecting,
			ExpiresAt:   expiresAt,
			CreatedAt:   now,
			UpdatedAt:   now,
		},
		ClientToken: clientToken,
		ClientPath:  ClientWSPath,
	}, nil
}

// ReattachSession rotates a fresh single-use client WebSocket token for an
// already-live file session owned by actorID (for example when the admin returns
// to the Files tab within the 60s grace period or recovers a dropped browser
// socket without sending a new Wake command to the Android device). When rewake
// is true, it also rotates device_token_digest and re-issues start_file_session
// on the exact same session_uuid so a device that dropped Wi-Fi longer than its
// local reconnect retries rejoins the room and resumes in-flight transfers.
func (s Service) ReattachSession(ctx context.Context, host contracts.Host, sessionUUID string, actorID uint64, rewake bool) (*StartSessionResult, error) {
	if s.DB == nil || s.Relay == nil || s.VerifyHost == nil {
		return nil, ErrUnavailable
	}
	if host.ID == 0 || host.UUID == "" || actorID == 0 {
		return nil, contracts.ErrDenied
	}
	if !validUUID(sessionUUID) {
		return nil, ErrInvalid
	}
	if err := s.VerifyHost(ctx, host); err != nil {
		return nil, contracts.ErrDenied
	}

	s.expireStaleSessions(ctx)

	var status string
	var ownerID uint64
	var expiresUS int64
	err := s.DB.QueryRowContext(ctx, `SELECT status,actor_user_id,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at)
		FROM dpc_file_sessions
		WHERE session_uuid=UUID_TO_BIN(?) AND host_id=?`,
		sessionUUID, host.ID).Scan(&status, &ownerID, &expiresUS)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	if ownerID != actorID {
		return nil, contracts.ErrDenied
	}
	if (status != StatusConnecting && status != StatusLive) || time.Now().UTC().After(time.UnixMicro(expiresUS).UTC()) {
		return nil, ErrNotFound
	}

	s.CancelClientGrace(sessionUUID)

	clientToken := newTokenHex()
	if rewake && s.ServerURL != nil && s.IssueCommand != nil {
		serverURL, urlErr := s.ServerURL(ctx)
		if urlErr != nil {
			return nil, ErrUnavailable
		}
		gwURL, gwErr := deviceGatewayURL(serverURL)
		if gwErr != nil {
			return nil, gwErr
		}
		deviceToken := newTokenHex()
		res, err := s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET client_token_digest=?,device_token_digest=?,updated_at=UTC_TIMESTAMP(6)
			WHERE session_uuid=UUID_TO_BIN(?) AND host_id=? AND status IN ('connecting','live') AND expires_at > UTC_TIMESTAMP(6)`,
			tokenDigest(clientToken), tokenDigest(deviceToken), sessionUUID, host.ID)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n == 0 {
			return nil, ErrNotFound
		}
		cmdPayload, _ := json.Marshal(map[string]string{
			"session_uuid": sessionUUID,
			"gateway_url":  gwURL,
			"token":        deviceToken,
		})
		if cmd, cmdErr := s.IssueCommand(ctx, host, "start_file_session", cmdPayload); cmdErr == nil {
			_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
				SET start_command_uuid=UUID_TO_BIN(?),updated_at=UTC_TIMESTAMP(6)
				WHERE session_uuid=UUID_TO_BIN(?)`, cmd.UUID, sessionUUID)
		}
		_, _ = s.ExtendSessionLease(ctx, sessionUUID)
		s.RecordAudit(ctx, sessionUUID, host.ID, actorID, "session_rewoke", "", 0, "device re-woken for active file session")
	} else {
		res, err := s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET client_token_digest=?,updated_at=UTC_TIMESTAMP(6)
			WHERE session_uuid=UUID_TO_BIN(?) AND host_id=? AND status IN ('connecting','live') AND expires_at > UTC_TIMESTAMP(6)`,
			tokenDigest(clientToken), sessionUUID, host.ID)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n == 0 {
			return nil, ErrNotFound
		}
		_, _ = s.ExtendSessionLease(ctx, sessionUUID)
		s.RecordAudit(ctx, sessionUUID, host.ID, actorID, "session_reattached", "", 0, "client reattached within grace window")
	}

	sess, err := s.getSession(ctx, host.ID, sessionUUID)
	if err != nil {
		return nil, err
	}
	return &StartSessionResult{
		Session:     *sess,
		ClientToken: clientToken,
		ClientPath:  ClientWSPath,
	}, nil
}

// ExtendSessionLease slides expires_at forward by defaultFileSessionTTL when an
// active transfer is running and less than leaseExtendThreshold remains, clamped
// to created_at + maxFileSessionTTL (60 min hard cap) so slow large transfers
// do not time out at minute 15 while sessions can never live indefinitely.
func (s Service) ExtendSessionLease(ctx context.Context, sessionUUID string) (time.Time, bool) {
	if s.DB == nil || !validUUID(sessionUUID) {
		return time.Time{}, false
	}
	var createdUS, expiresUS int64
	err := s.DB.QueryRowContext(ctx, `SELECT
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at)
		FROM dpc_file_sessions
		WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('connecting','live')`,
		sessionUUID).Scan(&createdUS, &expiresUS)
	if err != nil {
		return time.Time{}, false
	}
	now := time.Now().UTC().Truncate(time.Microsecond)
	createdAt := time.UnixMicro(createdUS).UTC()
	expiresAt := time.UnixMicro(expiresUS).UTC()
	if now.After(expiresAt) || expiresAt.Sub(now) > leaseExtendThreshold {
		return expiresAt, false
	}
	hardCap := createdAt.Add(maxFileSessionTTL)
	desired := now.Add(defaultFileSessionTTL)
	if desired.After(hardCap) {
		desired = hardCap
	}
	if !desired.After(expiresAt.Add(30 * time.Second)) {
		return expiresAt, false
	}
	res, err := s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
		SET expires_at=?,updated_at=UTC_TIMESTAMP(6)
		WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('connecting','live')`,
		desired.Format("2006-01-02 15:04:05.000000"), sessionUUID)
	if err != nil {
		return expiresAt, false
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return expiresAt, false
	}
	return desired, true
}

// NoteClientConnected marks an active browser WebSocket for sessionUUID and
// cancels any pending client-disconnect grace countdown.
func (s Service) NoteClientConnected(sessionUUID string) {
	if s.Grace != nil && validUUID(sessionUUID) {
		s.Grace.ClientConnected(sessionUUID)
	}
}

// NoteClientDisconnected decrements active browser sockets for sessionUUID and,
// when zero browser sockets remain, starts a short grace countdown (60s) before
// stopping the session and sending stop_file_session to the device.
func (s Service) NoteClientDisconnected(sessionUUID string, host contracts.Host, scheduleStop bool) {
	if s.Grace == nil || !validUUID(sessionUUID) {
		return
	}
	var onExpire func()
	if scheduleStop {
		onExpire = func() {
			bgCtx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			_, _ = s.StopSession(bgCtx, host, sessionUUID, 0, "client_idle_timeout")
		}
	}
	s.Grace.ClientDisconnected(sessionUUID, onExpire)
}

// CancelClientGrace clears any pending client-disconnect grace countdown.
func (s Service) CancelClientGrace(sessionUUID string) {
	if s.Grace != nil {
		s.Grace.Cancel(sessionUUID)
	}
}

// StopSession closes the Gateway file room and queues stop_file_session.
func (s Service) StopSession(ctx context.Context, host contracts.Host, sessionUUID string, actorID uint64, reason string) (*Session, error) {
	if s.DB == nil || !validUUID(sessionUUID) {
		return nil, ErrInvalid
	}
	s.CancelClientGrace(sessionUUID)
	if reason == "" {
		reason = "operator_stopped"
	}
	var currentStatus string
	err := s.DB.QueryRowContext(ctx, `SELECT status FROM dpc_file_sessions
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
			if cmd, cmdErr := s.IssueCommand(ctx, host, "stop_file_session", payload); cmdErr == nil {
				stopCmdUUID = cmd.UUID
			}
		}
		_, err = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET status='ended',ended_at=UTC_TIMESTAMP(6),end_reason=?,
			stop_command_uuid=COALESCE(UUID_TO_BIN(?),stop_command_uuid)
			WHERE session_uuid=UUID_TO_BIN(?) AND host_id=? AND status IN ('requested','connecting','live')`,
			reason, stopCmdUUID, sessionUUID, host.ID)
		if err != nil {
			return nil, err
		}
		s.RecordAudit(ctx, sessionUUID, host.ID, actorID, "session_stopped", "", 0, reason)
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
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(session_uuid),host_id,actor_user_id,status,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',started_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ended_at),
		end_reason,last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_file_sessions WHERE session_uuid=UUID_TO_BIN(?) AND host_id=?`,
		sessionUUID, hostID).Scan(
		&sess.SessionUUID, &sess.HostID, &sess.ActorUserID, &sess.Status,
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

// ListHostSessions returns the active file session (if any) and recent sessions.
func (s Service) ListHostSessions(ctx context.Context, host contracts.Host) (*HostSessionsResponse, error) {
	if s.DB == nil {
		return nil, ErrUnavailable
	}
	s.expireStaleSessions(ctx)

	rows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(session_uuid),host_id,actor_user_id,status,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',expires_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',started_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ended_at),
		end_reason,last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_file_sessions WHERE host_id=? ORDER BY created_at DESC LIMIT 10`, host.ID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	resp := &HostSessionsResponse{Sessions: []Session{}}
	for rows.Next() {
		var sess Session
		var expiresUS, createdUS, updatedUS int64
		var startedUS, endedUS sql.NullInt64
		if err := rows.Scan(
			&sess.SessionUUID, &sess.HostID, &sess.ActorUserID, &sess.Status,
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
	return resp, nil
}

// AuthenticateWS verifies a scoped file session token via SHA-256 digest and
// confirms the session and bound host are active and unrevoked.
func (s Service) AuthenticateWS(ctx context.Context, role, rawToken string) (*SessionAuth, error) {
	if s.DB == nil || s.VerifyHost == nil || len(rawToken) != 64 {
		return nil, contracts.ErrDenied
	}
	if _, err := hex.DecodeString(rawToken); err != nil {
		return nil, contracts.ErrDenied
	}
	var col string
	switch role {
	case "device":
		col = "device_token_digest"
	case "client":
		col = "client_token_digest"
	default:
		return nil, contracts.ErrDenied
	}

	var auth SessionAuth
	var expiresUS int64
	auth.Role = role
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(s.session_uuid),s.operation_id,s.host_id,
		BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation,s.actor_user_id,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',s.expires_at)
		FROM dpc_file_sessions s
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
		_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
			SET status='live',started_at=COALESCE(started_at,UTC_TIMESTAMP(6))
			WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting')`, auth.SessionUUID)
		s.RecordAudit(ctx, auth.SessionUUID, auth.Host.ID, 0, "device_connected", "", 0, "device file channel attached")
	} else {
		s.RecordAudit(ctx, auth.SessionUUID, auth.Host.ID, auth.ActorUserID, "client_connected", "", 0, "operator file channel attached")
	}
	return &auth, nil
}

// SessionAlive verifies an ongoing file WebSocket session has not been stopped or revoked.
func (s Service) SessionAlive(ctx context.Context, auth *SessionAuth) bool {
	if s.DB == nil || s.VerifyHost == nil || auth == nil {
		return false
	}
	var alive int
	err := s.DB.QueryRowContext(ctx, `SELECT 1 FROM dpc_file_sessions s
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

// HandleCommandResult updates session status when start_file_session reports an
// immediate device error (for example, an older DPC APK that needs v158).
func (s Service) HandleCommandResult(ctx context.Context, host contracts.Host, cmdUUID, cmdType, status, errCode, errMsg string) {
	if s.DB == nil || cmdType != "start_file_session" || status != "error" || !validUUID(cmdUUID) {
		return
	}
	msg := strings.TrimSpace(errMsg)
	if msg == "" {
		msg = strings.TrimSpace(errCode)
	}
	if msg == "" {
		msg = "Device could not start file session"
	}
	var sessionUUID string
	err := s.DB.QueryRowContext(ctx, `SELECT BIN_TO_UUID(session_uuid) FROM dpc_file_sessions
		WHERE start_command_uuid=UUID_TO_BIN(?) AND host_id=?`, cmdUUID, host.ID).Scan(&sessionUUID)
	if err != nil {
		return
	}
	_, _ = s.DB.ExecContext(ctx, `UPDATE dpc_file_sessions
		SET status='failed',ended_at=UTC_TIMESTAMP(6),end_reason='device_error',last_error=?
		WHERE session_uuid=UUID_TO_BIN(?) AND status IN ('requested','connecting','live')`,
		truncateUTF8(msg, 1024), sessionUUID)
	s.RecordAudit(ctx, sessionUUID, host.ID, 0, "session_failed", "", 0, truncateUTF8(msg, 512))
	if s.Relay != nil {
		_ = s.Relay.CloseRoom(ctx, sessionUUID)
	}
}

func truncateUTF8(s string, maxRunes int) string {
	s = strings.TrimSpace(s)
	if utf8.RuneCountInString(s) > maxRunes {
		return string([]rune(s)[:maxRunes])
	}
	return s
}
