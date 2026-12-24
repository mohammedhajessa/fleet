package remote

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/gorilla/websocket"
)

const (
	wsHandshakeTimeout  = 5 * time.Second
	wsWriteTimeout      = 5 * time.Second
	wsPingInterval      = 20 * time.Second
	wsReadPongTimeout   = 60 * time.Second
	wsLivenessInterval  = 30 * time.Second
	wsViewerIdleTimeout = 5 * time.Minute
	maxControlMsgBytes  = 4 << 10
	maxDeviceMsgBytes   = 2 << 20
)

// Handler exposes operator REST endpoints and same-origin WebSocket lanes for
// Android DPC Remote Control.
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
			// Redact query strings so scoped tokens are never logged.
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

// StartSessionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/remote/sessions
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
	var req struct {
		Quality string `json:"quality"`
	}
	if r.Body != nil {
		dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
		dec.DisallowUnknownFields()
		if err := dec.Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			h.writeError(w, r, ErrInvalid)
			return
		}
	}
	res, err := h.StartSession(r.Context(), host, actorID, req.Quality)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, res)
}

// ListHostSessionsHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/remote/sessions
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

// StopSessionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/remote/sessions/{session_uuid}/stop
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

// sameOriginAllowed enforces strict browser Origin binding for viewer and control
// WebSockets so cross-site pages cannot attach even if they guess a path.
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

// DeviceWSHTTP serves GET /remote/ws/device?token=<device_token>
func (h Handler) DeviceWSHTTP(w http.ResponseWriter, r *http.Request) {
	h.serveWS(w, r, "device", false)
}

// ViewerWSHTTP serves GET /remote/ws/viewer?token=<viewer_token>
func (h Handler) ViewerWSHTTP(w http.ResponseWriter, r *http.Request) {
	h.serveWS(w, r, "viewer", true)
}

// ControlWSHTTP serves GET /remote/ws/control?token=<viewer_token>
func (h Handler) ControlWSHTTP(w http.ResponseWriter, r *http.Request) {
	h.serveWS(w, r, "control", true)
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
	ctx, cancel := context.WithTimeout(r.Context(), remaining)
	defer cancel()

	// Connect to private Remote Gateway relay room before upgrading public WS.
	admission := time.AfterFunc(wsHandshakeTimeout, cancel)
	relayStream, err := h.Relay.Subscribe(ctx, auth.SessionUUID, role)
	admission.Stop()
	if err != nil {
		http.Error(w, "Remote gateway unavailable", http.StatusServiceUnavailable)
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

	if role == "device" {
		conn.SetReadLimit(maxDeviceMsgBytes)
	} else {
		conn.SetReadLimit(maxControlMsgBytes)
	}
	_ = conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
	})

	type outbound struct {
		msgType int
		data    []byte
	}
	outCh := make(chan outbound, 16)
	activityCh := make(chan struct{}, 1)
	touchActivity := func() {
		select {
		case activityCh <- struct{}{}:
		default:
		}
	}

	// Reader goroutine: public WebSocket -> private Remote Gateway Publish.
	go func() {
		defer cancel()
		lastControlBurst := time.Now()
		controlBudget := 60 // bounded burst for smooth drag/scroll gestures
		for {
			msgType, payload, readErr := conn.ReadMessage()
			if readErr != nil {
				return
			}
			_ = conn.SetReadDeadline(time.Now().Add(wsReadPongTimeout))
			touchActivity()

			switch role {
			case "device":
				if msgType == websocket.BinaryMessage {
					if err := h.Relay.Publish(ctx, auth.SessionUUID, "device", true, payload); err != nil {
						return
					}
				} else if msgType == websocket.TextMessage {
					if len(payload) > maxRelayTextFrame {
						return
					}
					if err := h.Relay.Publish(ctx, auth.SessionUUID, "device", false, payload); err != nil {
						return
					}
				}
			case "viewer":
				// Viewer channel only allows lightweight ping or stream requests.
				if msgType == websocket.TextMessage && len(payload) <= 256 {
					if err := h.Relay.Publish(ctx, auth.SessionUUID, "viewer", false, payload); err != nil {
						return
					}
				}
			case "control":
				if msgType != websocket.TextMessage || len(payload) > maxControlMsgBytes {
					return
				}
				// Simple token-bucket rate limiter (60 events/sec max) to protect device accessibility thread.
				now := time.Now()
				elapsed := now.Sub(lastControlBurst)
				if elapsed >= time.Second {
					controlBudget = 60
					lastControlBurst = now
				}
				if controlBudget <= 0 {
					continue
				}
				controlBudget--
				if err := h.Relay.Publish(ctx, auth.SessionUUID, "control", false, payload); err != nil {
					return
				}
			}
		}
	}()

	// Relay subscriber goroutine: private Remote Gateway -> outCh.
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
		idleTimer.Reset(wsViewerIdleTimeout)
	}
	if role == "viewer" || role == "control" {
		idleTimer = time.NewTimer(wsViewerIdleTimeout)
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
			if !h.SessionAlive(ctx, auth) {
				return
			}
		case msg, open := <-outCh:
			if !open {
				return
			}
			if msg.msgType == websocket.BinaryMessage {
				resetIdle()
			}
			_ = conn.SetWriteDeadline(time.Now().Add(wsWriteTimeout))
			if err := conn.WriteMessage(msg.msgType, msg.data); err != nil {
				return
			}
		}
	}
}
