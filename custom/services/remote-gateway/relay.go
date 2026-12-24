// Bounded in-memory remote session relay hub.
//
// Security & reliability invariants:
//   - Zero database credentials; Fleet authorizes every device/viewer/control
//     connection before talking to the private Gateway over internal TLS.
//   - Latest-frame-wins 1-slot video buffer so slow viewers never back-pressure
//     the device or grow memory unboundedly.
//   - Separate bounded text/control queue so pointer/key/nav input and acks
//     never wait behind large binary screen frames.
//   - Hard cluster-wide room cap (maxRelayRooms) so remote viewing cannot starve
//     600-device Wake streams.
package main

import (
	"encoding/binary"
	"io"
	"net/http"
	"regexp"
	"sync"
	"time"
)

const (
	maxRelayRooms      = 16
	maxBinaryFrameSize = 2 << 20 // 2 MiB
	maxTextFrameSize   = 16 << 10
	controlQueueSize   = 64
	relayStreamTTL     = 35 * time.Minute
	relayWriteTimeout  = 5 * time.Second
	relayKeepalive     = 20 * time.Second

	frameKindText      byte = 0x01
	frameKindBinary    byte = 0x02
	frameKindKeepalive byte = 0x03
)

var uuidPattern = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

type relayFrame struct {
	kind byte
	data []byte
}

type relaySubscriber struct {
	textCh  chan []byte
	videoCh chan []byte // buffered(1), latest-frame-wins (viewer only)
	done    chan struct{}
}

func newRelaySubscriber(withVideo bool) *relaySubscriber {
	sub := &relaySubscriber{
		textCh: make(chan []byte, controlQueueSize),
		done:   make(chan struct{}),
	}
	if withVideo {
		sub.videoCh = make(chan []byte, 1)
	}
	return sub
}

func (s *relaySubscriber) pushText(data []byte) {
	select {
	case s.textCh <- data:
	default:
		// Drop oldest queued control/metrics text message under extreme burst
		// so writers never block.
		select {
		case <-s.textCh:
		default:
		}
		select {
		case s.textCh <- data:
		default:
		}
	}
}

func (s *relaySubscriber) pushVideo(data []byte) {
	if s.videoCh == nil {
		return
	}
	// Latest-frame-wins: replace any unread older frame immediately.
	for {
		select {
		case s.videoCh <- data:
			return
		default:
			select {
			case <-s.videoCh:
			default:
			}
		}
	}
}

type relayRoom struct {
	mu        sync.Mutex
	closed    bool
	device    *relaySubscriber
	viewer    *relaySubscriber
	control   *relaySubscriber
	lastFrame []byte
	lastState []byte
	createdAt time.Time
}

func (rm *relayRoom) closeAll() {
	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		return
	}
	rm.closed = true
	subs := []*relaySubscriber{rm.device, rm.viewer, rm.control}
	rm.device, rm.viewer, rm.control = nil, nil, nil
	rm.lastFrame = nil
	rm.lastState = nil
	rm.mu.Unlock()
	for _, sub := range subs {
		if sub != nil {
			close(sub.done)
		}
	}
}

type relayHub struct {
	mu    sync.Mutex
	rooms map[string]*relayRoom
}

func newRelayHub() *relayHub {
	return &relayHub{rooms: make(map[string]*relayRoom)}
}

func (h *relayHub) getOrCreateRoom(sessionID string) (*relayRoom, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	for id, rm := range h.rooms {
		rm.mu.Lock()
		expired := rm.closed || now.Sub(rm.createdAt) > relayStreamTTL
		rm.mu.Unlock()
		if expired {
			rm.closeAll()
			delete(h.rooms, id)
		}
	}
	if rm := h.rooms[sessionID]; rm != nil {
		return rm, true
	}
	if len(h.rooms) >= maxRelayRooms {
		return nil, false
	}
	rm := &relayRoom{createdAt: now}
	h.rooms[sessionID] = rm
	return rm, true
}

func (h *relayHub) getRoom(sessionID string) *relayRoom {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.rooms[sessionID]
}

func (h *relayHub) closeRoom(sessionID string) {
	h.mu.Lock()
	rm := h.rooms[sessionID]
	delete(h.rooms, sessionID)
	h.mu.Unlock()
	if rm != nil {
		rm.closeAll()
	}
}

func (h *relayHub) handleHTTP(w http.ResponseWriter, r *http.Request) {
	sessionID := r.Header.Get("X-Fleet-Relay-Session")
	role := r.Header.Get("X-Fleet-Relay-Role")
	if r.Method != http.MethodPost || r.URL.RawQuery != "" || !uuidPattern.MatchString(sessionID) {
		http.Error(w, "Invalid relay request", http.StatusBadRequest)
		return
	}

	switch r.URL.Path {
	case "/relay/subscribe":
		if r.ContentLength != 0 || (role != "device" && role != "viewer" && role != "control") {
			http.Error(w, "Invalid relay subscribe", http.StatusBadRequest)
			return
		}
		h.handleSubscribe(w, r, sessionID, role)
	case "/relay/publish":
		if role != "device" && role != "viewer" && role != "control" {
			http.Error(w, "Invalid relay publish", http.StatusBadRequest)
			return
		}
		h.handlePublish(w, r, sessionID, role)
	case "/relay/close":
		if r.ContentLength != 0 {
			http.Error(w, "Invalid relay close", http.StatusBadRequest)
			return
		}
		h.closeRoom(sessionID)
		w.WriteHeader(http.StatusNoContent)
	default:
		http.NotFound(w, r)
	}
}

func (h *relayHub) handleSubscribe(w http.ResponseWriter, r *http.Request, sessionID, role string) {
	rm, ok := h.getOrCreateRoom(sessionID)
	if !ok {
		http.Error(w, "Remote relay capacity reached", http.StatusServiceUnavailable)
		return
	}

	sub := newRelaySubscriber(role == "viewer")
	var oldSub *relaySubscriber
	var initialFrame, initialState []byte
	var askDeviceStream *relaySubscriber

	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		http.Error(w, "Session closed", http.StatusGone)
		return
	}
	switch role {
	case "device":
		oldSub = rm.device
		rm.device = sub
	case "viewer":
		oldSub = rm.viewer
		rm.viewer = sub
		initialFrame = rm.lastFrame
		initialState = rm.lastState
		askDeviceStream = rm.device
	case "control":
		oldSub = rm.control
		rm.control = sub
		initialState = rm.lastState
	}
	rm.mu.Unlock()

	if oldSub != nil {
		close(oldSub.done)
	}
	if len(initialState) > 0 {
		sub.pushText(initialState)
	}
	if len(initialFrame) > 0 {
		sub.pushVideo(initialFrame)
	}
	if askDeviceStream != nil {
		// Trigger an immediate screen frame from the connected device for a newly attached viewer.
		askDeviceStream.pushText([]byte(`{"type":"stream"}`))
	}

	defer func() {
		rm.mu.Lock()
		switch role {
		case "device":
			if rm.device == sub {
				rm.device = nil
			}
		case "viewer":
			if rm.viewer == sub {
				rm.viewer = nil
			}
		case "control":
			if rm.control == sub {
				rm.control = nil
			}
		}
		empty := rm.device == nil && rm.viewer == nil && rm.control == nil
		rm.mu.Unlock()
		if empty {
			h.mu.Lock()
			if h.rooms[sessionID] == rm {
				rm.mu.Lock()
				stillEmpty := rm.device == nil && rm.viewer == nil && rm.control == nil
				rm.mu.Unlock()
				if stillEmpty {
					delete(h.rooms, sessionID)
				}
			}
			h.mu.Unlock()
		}
	}()

	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(http.StatusOK)

	controller := http.NewResponseController(w)
	writeFrame := func(kind byte, payload []byte) bool {
		if err := controller.SetWriteDeadline(time.Now().Add(relayWriteTimeout)); err != nil {
			return false
		}
		var hdr [5]byte
		hdr[0] = kind
		binary.BigEndian.PutUint32(hdr[1:], uint32(len(payload)))
		if _, err := w.Write(hdr[:]); err != nil {
			return false
		}
		if len(payload) > 0 {
			if _, err := w.Write(payload); err != nil {
				return false
			}
		}
		if controller.Flush() != nil {
			return false
		}
		return controller.SetWriteDeadline(time.Time{}) == nil
	}

	if !writeFrame(frameKindKeepalive, nil) {
		return
	}

	ttlTimer := time.NewTimer(relayStreamTTL)
	defer ttlTimer.Stop()
	pingTicker := time.NewTicker(relayKeepalive)
	defer pingTicker.Stop()

	for {
		// Prioritize control/text messages over binary frames when both are ready.
		select {
		case msg := <-sub.textCh:
			if !writeFrame(frameKindText, msg) {
				return
			}
			continue
		default:
		}

		select {
		case <-r.Context().Done():
			return
		case <-sub.done:
			return
		case <-ttlTimer.C:
			return
		case <-pingTicker.C:
			if !writeFrame(frameKindKeepalive, nil) {
				return
			}
		case msg := <-sub.textCh:
			if !writeFrame(frameKindText, msg) {
				return
			}
		case frame := <-sub.videoCh:
			if !writeFrame(frameKindBinary, frame) {
				return
			}
		}
	}
}

func (h *relayHub) handlePublish(w http.ResponseWriter, r *http.Request, sessionID, role string) {
	kindHeader := r.Header.Get("X-Fleet-Relay-Kind")
	var maxBytes int64
	var isBinary bool
	switch kindHeader {
	case "binary":
		isBinary = true
		maxBytes = maxBinaryFrameSize
	case "text":
		isBinary = false
		maxBytes = maxTextFrameSize
	default:
		http.Error(w, "Invalid relay frame kind", http.StatusBadRequest)
		return
	}
	if isBinary && role != "device" {
		http.Error(w, "Only device may publish binary frames", http.StatusBadRequest)
		return
	}

	body, err := io.ReadAll(io.LimitReader(r.Body, maxBytes+1))
	if err != nil {
		http.Error(w, "Read error", http.StatusBadRequest)
		return
	}
	if int64(len(body)) > maxBytes {
		http.Error(w, "Frame exceeds limit", http.StatusRequestEntityTooLarge)
		return
	}

	rm := h.getRoom(sessionID)
	if rm == nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}

	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		http.Error(w, "Session closed", http.StatusGone)
		return
	}
	var dev, view, ctrl *relaySubscriber
	switch role {
	case "device":
		if isBinary {
			rm.lastFrame = body
			view = rm.viewer
		} else {
			// Cache state messages so late-attaching viewers immediately know the device is live.
			if len(body) < 256 && containsStateType(body) {
				rm.lastState = body
			}
			view = rm.viewer
			ctrl = rm.control
		}
	case "viewer", "control":
		dev = rm.device
	}
	rm.mu.Unlock()

	if isBinary {
		if view != nil {
			view.pushVideo(body)
		}
	} else {
		if view != nil {
			view.pushText(body)
		}
		if ctrl != nil {
			ctrl.pushText(body)
		}
		if dev != nil {
			dev.pushText(body)
		}
	}
	w.WriteHeader(http.StatusNoContent)
}

func containsStateType(raw []byte) bool {
	s := string(raw)
	for i := 0; i+14 <= len(s); i++ {
		if s[i:i+14] == `"type":"state"` {
			return true
		}
	}
	return false
}
