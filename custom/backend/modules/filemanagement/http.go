package filemanagement

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/gorilla/websocket"
)

const (
	wsHandshakeTimeout   = 5 * time.Second
	wsWriteTimeout       = 30 * time.Second
	wsPingInterval       = 10 * time.Second
	wsReadPongTimeout    = 25 * time.Second
	wsLivenessInterval   = 30 * time.Second
	wsClientIdleTimeout  = 5 * time.Minute
	maxFileTransferBytes = 512 << 20 // 512 MiB hard upload cap per file
)

// Handler exposes REST endpoints and same-origin WebSocket lanes for Android DPC
// Remote File Management.
type Handler struct {
	Service
	AuthorizeHostRead  func(*http.Request, uint64) (contracts.Host, error)
	AuthorizeHostWrite func(*http.Request, uint64) (contracts.Host, uint64, error)
}

func (h Handler) Valid() error {
	if h.DB == nil || h.Relay == nil || h.ServerURL == nil || h.VerifyHost == nil || h.IssueCommand == nil {
		return ErrUnavailable
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Date", time.Now().UTC().Format(http.TimeFormat))
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func (h Handler) writeError(w http.ResponseWriter, r *http.Request, err error) {
	switch {
	case errors.Is(err, contracts.ErrDenied):
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "access denied"})
	case errors.Is(err, ErrNotFound):
		writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrInvalid):
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrCapacity):
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrUnavailable):
		writeJSON(w, http.StatusServiceUnavailable, map[string]string{"error": err.Error()})
	default:
		if h.LogError != nil && r != nil {
			h.LogError(r.Context(), r.Method+" "+r.URL.Path, err)
		}
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "internal error"})
	}
}

func parseHostID(raw string) (uint64, error) {
	id, err := strconv.ParseUint(strings.TrimSpace(raw), 10, 64)
	if err != nil || id == 0 {
		return 0, ErrInvalid
	}
	return id, nil
}

// StartSessionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/files/sessions
func (h Handler) StartSessionHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeHostWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	hostID, err := parseHostID(r.PathValue("host_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	host, actorID, err := h.AuthorizeHostWrite(r, hostID)
	if err != nil || host.ID != hostID {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	res, err := h.StartSession(r.Context(), host, actorID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, res)
}

// ListHostSessionsHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/files/sessions
func (h Handler) ListHostSessionsHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeHostRead == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	hostID, err := parseHostID(r.PathValue("host_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	host, err := h.AuthorizeHostRead(r, hostID)
	if err != nil || host.ID != hostID {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	res, err := h.ListHostSessions(r.Context(), host)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

// StopSessionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/files/sessions/{session_uuid}/stop
func (h Handler) StopSessionHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeHostWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	hostID, err := parseHostID(r.PathValue("host_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	sessionUUID := strings.TrimSpace(r.PathValue("session_uuid"))
	if !validUUID(sessionUUID) {
		h.writeError(w, r, ErrInvalid)
		return
	}
	host, actorID, err := h.AuthorizeHostWrite(r, hostID)
	if err != nil || host.ID != hostID {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	sess, err := h.StopSession(r.Context(), host, sessionUUID, actorID, "operator_stopped")
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"session": sess})
}

// ReattachSessionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/files/sessions/{session_uuid}/reattach
func (h Handler) ReattachSessionHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeHostWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	hostID, err := parseHostID(r.PathValue("host_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	sessionUUID := strings.TrimSpace(r.PathValue("session_uuid"))
	if !validUUID(sessionUUID) {
		h.writeError(w, r, ErrInvalid)
		return
	}
	host, actorID, err := h.AuthorizeHostWrite(r, hostID)
	if err != nil || host.ID != hostID {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	var body struct {
		Rewake bool `json:"rewake"`
	}
	if r.Body != nil {
		_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&body)
	}
	res, err := h.ReattachSession(r.Context(), host, sessionUUID, actorID, body.Rewake)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, res)
}

func sameOriginAllowed(r *http.Request) bool {
	origin := strings.TrimSpace(r.Header.Get("Origin"))
	if origin == "" {
		return false
	}
	u, err := url.Parse(origin)
	if err != nil || u.Host == "" {
		return false
	}
	if r.TLS != nil && u.Scheme != "https" {
		return false
	}
	if r.TLS == nil && u.Scheme != "http" && u.Scheme != "https" {
		return false
	}
	return strings.EqualFold(u.Host, r.Host)
}

func extractWSToken(r *http.Request) string {
	if auth := r.Header.Get("Authorization"); strings.HasPrefix(auth, "Bearer ") {
		return strings.TrimSpace(strings.TrimPrefix(auth, "Bearer "))
	}
	return strings.TrimSpace(r.URL.Query().Get("token"))
}

// DeviceWSHTTP serves GET /remote/ws/files/device?token=<device_token>
func (h Handler) DeviceWSHTTP(w http.ResponseWriter, r *http.Request) {
	h.serveWS(w, r, "device", false)
}

// ClientWSHTTP serves GET /remote/ws/files/client?token=<client_token>
func (h Handler) ClientWSHTTP(w http.ResponseWriter, r *http.Request) {
	h.serveWS(w, r, "client", true)
}

type clientFileOp struct {
	RequestID   string   `json:"request_id"`
	Type        string   `json:"type"`
	Path        string   `json:"path"`
	Paths       []string `json:"paths"`
	Name        string   `json:"name"`
	Destination string   `json:"destination"`
	Size        int64    `json:"size"`
}

// inspectClientFileOp validates size bounds and determines if the client JSON
// command requires an audit entry in dpc_file_audit.
func inspectClientFileOp(payload []byte) (reqID, eventType, path string, sizeBytes uint64, rejectMsg string) {
	var op clientFileOp
	if err := json.Unmarshal(payload, &op); err != nil {
		return "", "", "", 0, "invalid JSON request"
	}
	reqID = op.RequestID
	switch op.Type {
	case "files.mkdir":
		p := op.Path
		if op.Name != "" {
			p = strings.TrimRight(p, "/") + "/" + op.Name
		}
		return reqID, "mkdir", p, 0, ""
	case "files.rename", "files.move":
		p := op.Path
		if p == "" && len(op.Paths) > 0 {
			p = op.Paths[0]
		}
		return reqID, "move", p, 0, ""
	case "files.copy":
		p := op.Path
		if p == "" && len(op.Paths) > 0 {
			p = op.Paths[0]
		}
		return reqID, "copy", p, 0, ""
	case "files.delete":
		p := op.Path
		if p == "" && len(op.Paths) > 0 {
			p = op.Paths[0]
		}
		return reqID, "delete", p, 0, ""
	case "files.download.start":
		return reqID, "download", op.Path, 0, ""
	case "files.upload.start":
		if op.Size < 0 || op.Size > maxFileTransferBytes {
			return reqID, "", op.Path, 0, "file exceeds 512 MiB maximum upload limit"
		}
		return reqID, "upload", op.Path, uint64(op.Size), ""
	default:
		return reqID, "", "", 0, ""
	}
}

func (h Handler) serveWS(w http.ResponseWriter, r *http.Request, role string, requireOrigin bool) {
	if h.Relay == nil || !websocket.IsWebSocketUpgrade(r) {
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}
	if requireOrigin && !sameOriginAllowed(r) {
		http.Error(w, "Forbidden", http.StatusForbidden)
		return
	}
	rawToken := extractWSToken(r)
	auth, err := h.AuthenticateWS(r.Context(), role, rawToken)
	if err != nil {
		if !errors.Is(err, contracts.ErrDenied) && h.LogError != nil {
			h.LogError(r.Context(), "WS "+r.URL.Path, err)
		}
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}

	remaining := time.Until(auth.ExpiresAt)
	if remaining <= 0 {
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}
	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()

	admission := time.AfterFunc(wsHandshakeTimeout, cancel)
	relayStream, err := h.Relay.Subscribe(ctx, auth.SessionUUID, role)
	admission.Stop()
	if err != nil {
		http.Error(w, "File gateway unavailable", http.StatusServiceUnavailable)
		return
	}
	defer relayStream.Close()

	upgrader := websocket.Upgrader{
		HandshakeTimeout: wsHandshakeTimeout,
		CheckOrigin: func(req *http.Request) bool {
			if !requireOrigin {
				return true
			}
			return sameOriginAllowed(req)
		},
	}
	conn, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()

	if role == "client" {
		h.NoteClientConnected(auth.SessionUUID)
		defer func() {
			bgCtx, bgCancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer bgCancel()
			stillAlive := h.SessionAlive(bgCtx, auth)
			h.NoteClientDisconnected(auth.SessionUUID, auth.Host, stillAlive)
		}()
	}

	conn.SetReadLimit(maxRelayBinaryFrame)
	_ = conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
	})

	type outbound struct {
		msgType int
		data    []byte
	}
	outCh := make(chan outbound, 32)
	localErrCh := make(chan []byte, 8)
	activityCh := make(chan struct{}, 1)
	var hadTraffic atomic.Bool
	touchActivity := func() {
		hadTraffic.Store(true)
		select {
		case activityCh <- struct{}{}:
		default:
		}
	}
	sendLocalError := func(reqID, msg string) {
		raw, _ := json.Marshal(map[string]any{
			"type":          "files.error",
			"request_id":    reqID,
			"ok":            false,
			"error_message": msg,
		})
		select {
		case localErrCh <- raw:
		default:
		}
	}

	// Reader goroutine: public WebSocket -> private Remote Gateway /file-relay/publish.
	go func() {
		defer cancel()
		for {
			msgType, payload, readErr := conn.ReadMessage()
			if readErr != nil {
				return
			}
			_ = conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
			touchActivity()

			isBinary := msgType == websocket.BinaryMessage
			if !isBinary && msgType != websocket.TextMessage {
				continue
			}
			var reqID string
			if role == "client" && !isBinary {
				var eventType, path, rejectMsg string
				var sizeBytes uint64
				reqID, eventType, path, sizeBytes, rejectMsg = inspectClientFileOp(payload)
				if rejectMsg != "" {
					sendLocalError(reqID, rejectMsg)
					continue
				}
				if eventType != "" {
					h.RecordAudit(ctx, auth.SessionUUID, auth.Host.ID, auth.ActorUserID, eventType, path, sizeBytes, "")
				}
			}

			if err := h.Relay.Publish(ctx, auth.SessionUUID, role, isBinary, payload); err != nil {
				if errors.Is(err, ErrPeerNotConnected) && role == "client" {
					sendLocalError(reqID, "Device file channel is not connected yet. Waiting for Android DPC...")
					continue
				}
				return
			}
		}
	}()

	// Relay subscriber goroutine: private Remote Gateway -> outCh (strict lossless FIFO).
	go func() {
		defer cancel()
		defer close(outCh)
		for {
			kind, data, frameErr := ReadRelayFrame(relayStream)
			if frameErr != nil {
				return
			}
			if kind == FrameKindKeepalive {
				continue
			}
			mt := websocket.TextMessage
			if kind == FrameKindBinary {
				mt = websocket.BinaryMessage
			}
			select {
			case outCh <- outbound{msgType: mt, data: data}:
			case <-ctx.Done():
				return
			}
		}
	}()

	pingTicker := time.NewTicker(wsPingInterval)
	defer pingTicker.Stop()
	livenessTicker := time.NewTicker(wsLivenessInterval)
	defer livenessTicker.Stop()
	expiresTimer := time.NewTimer(remaining)
	defer expiresTimer.Stop()
	resetExpires := func(next time.Time) {
		d := time.Until(next)
		if d <= 0 {
			d = time.Millisecond
		}
		if !expiresTimer.Stop() {
			select {
			case <-expiresTimer.C:
			default:
			}
		}
		expiresTimer.Reset(d)
	}

	var idleTimer *time.Timer
	var idleC <-chan time.Time
	resetIdle := func() {
		if idleTimer == nil {
			return
		}
		if !idleTimer.Stop() {
			select {
			case <-idleTimer.C:
			default:
			}
		}
		idleTimer.Reset(wsClientIdleTimeout)
	}
	if role == "client" {
		idleTimer = time.NewTimer(wsClientIdleTimeout)
		defer idleTimer.Stop()
		idleC = idleTimer.C
	}

	for {
		select {
		case <-ctx.Done():
			_ = conn.WriteControl(websocket.CloseMessage,
				websocket.FormatCloseMessage(websocket.CloseNormalClosure, "session ended"),
				time.Now().Add(time.Second))
			return
		case <-expiresTimer.C:
			_ = conn.WriteControl(websocket.CloseMessage,
				websocket.FormatCloseMessage(websocket.CloseNormalClosure, "session expired"),
				time.Now().Add(time.Second))
			return
		case <-idleC:
			_ = conn.WriteControl(websocket.CloseMessage,
				websocket.FormatCloseMessage(websocket.CloseNormalClosure, "idle timeout"),
				time.Now().Add(time.Second))
			return
		case <-activityCh:
			resetIdle()
		case <-pingTicker.C:
			if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(wsWriteTimeout)); err != nil {
				return
			}
		case <-livenessTicker.C:
			if hadTraffic.Swap(false) {
				if nextExp, extended := h.ExtendSessionLease(ctx, auth.SessionUUID); extended {
					resetExpires(nextExp)
				}
			}
			if !h.SessionAlive(ctx, auth) {
				return
			}
		case errRaw := <-localErrCh:
			_ = conn.SetWriteDeadline(time.Now().Add(wsWriteTimeout))
			if err := conn.WriteMessage(websocket.TextMessage, errRaw); err != nil {
				return
			}
		case msg, open := <-outCh:
			if !open {
				return
			}
			hadTraffic.Store(true)
			resetIdle()
			_ = conn.SetWriteDeadline(time.Now().Add(wsWriteTimeout))
			if err := conn.WriteMessage(msg.msgType, msg.data); err != nil {
				return
			}
		}
	}
}
