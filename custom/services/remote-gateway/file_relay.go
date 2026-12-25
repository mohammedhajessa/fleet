// Lossless, backpressure-bounded in-memory file transfer relay hub.
//
// Isolated from Wake hints and Remote Control video rooms so bulk file
// transfers never starve heartbeats or live screen streaming:
//   - Separate room pool (maxFileRelayRooms = 8).
//   - Strict FIFO ordered delivery (never drops binary file chunks).
//   - Bounded 32-message queue per peer with backpressure blocking on Publish
//     so slow readers throttle senders cleanly instead of growing memory.
//   - Emits lightweight peer presence JSON (`files.peer`) to the client when
//     the device attaches or detaches.
package main

import (
	"encoding/binary"
	"io"
	"net/http"
	"sync"
	"time"
)

const (
	maxFileRelayRooms   = 8
	maxFileTextBytes    = 512 << 10 // 512 KiB (250-entry list JSON or 96 KiB base64 thumbnail)
	maxFileBinaryBytes  = 512 << 10 // 512 KiB (256 KiB chunk + envelope header)
	fileQueueSize       = 32
	fileBackpressureTTL = 10 * time.Second
	fileStreamTTL       = 20 * time.Minute
	fileWriteTimeout    = 10 * time.Second
	fileKeepalive       = 20 * time.Second
)

type fileSubscriber struct {
	msgCh chan relayFrame
	done  chan struct{}
}

func newFileSubscriber() *fileSubscriber {
	return &fileSubscriber{
		msgCh: make(chan relayFrame, fileQueueSize),
		done:  make(chan struct{}),
	}
}

func (s *fileSubscriber) pushNonBlocking(frame relayFrame) {
	select {
	case s.msgCh <- frame:
	default:
	}
}

type fileRelayRoom struct {
	mu        sync.Mutex
	closed    bool
	device    *fileSubscriber
	client    *fileSubscriber
	createdAt time.Time
}

func (rm *fileRelayRoom) closeAll() {
	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		return
	}
	rm.closed = true
	subs := []*fileSubscriber{rm.device, rm.client}
	rm.device, rm.client = nil, nil
	rm.mu.Unlock()
	for _, sub := range subs {
		if sub != nil {
			close(sub.done)
		}
	}
}

type fileRelayHub struct {
	mu    sync.Mutex
	rooms map[string]*fileRelayRoom
}

func newFileRelayHub() *fileRelayHub {
	return &fileRelayHub{rooms: make(map[string]*fileRelayRoom)}
}

func (h *fileRelayHub) getOrCreateRoom(sessionID string) (*fileRelayRoom, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	now := time.Now()
	for id, rm := range h.rooms {
		rm.mu.Lock()
		expired := rm.closed || now.Sub(rm.createdAt) > fileStreamTTL
		rm.mu.Unlock()
		if expired {
			rm.closeAll()
			delete(h.rooms, id)
		}
	}
	if rm := h.rooms[sessionID]; rm != nil {
		return rm, true
	}
	if len(h.rooms) >= maxFileRelayRooms {
		return nil, false
	}
	rm := &fileRelayRoom{createdAt: now}
	h.rooms[sessionID] = rm
	return rm, true
}

func (h *fileRelayHub) getRoom(sessionID string) *fileRelayRoom {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.rooms[sessionID]
}

func (h *fileRelayHub) closeRoom(sessionID string) {
	h.mu.Lock()
	rm := h.rooms[sessionID]
	delete(h.rooms, sessionID)
	h.mu.Unlock()
	if rm != nil {
		rm.closeAll()
	}
}

func (h *fileRelayHub) handleHTTP(w http.ResponseWriter, r *http.Request) {
	sessionID := r.Header.Get("X-Fleet-Relay-Session")
	role := r.Header.Get("X-Fleet-Relay-Role")
	if r.Method != http.MethodPost || r.URL.RawQuery != "" || !uuidPattern.MatchString(sessionID) {
		http.Error(w, "Invalid file relay request", http.StatusBadRequest)
		return
	}

	switch r.URL.Path {
	case "/file-relay/subscribe":
		if r.ContentLength != 0 || (role != "device" && role != "client") {
			http.Error(w, "Invalid file relay subscribe", http.StatusBadRequest)
			return
		}
		h.handleSubscribe(w, r, sessionID, role)
	case "/file-relay/publish":
		if role != "device" && role != "client" {
			http.Error(w, "Invalid file relay publish", http.StatusBadRequest)
			return
		}
		h.handlePublish(w, r, sessionID, role)
	case "/file-relay/close":
		if r.ContentLength != 0 {
			http.Error(w, "Invalid file relay close", http.StatusBadRequest)
			return
		}
		h.closeRoom(sessionID)
		w.WriteHeader(http.StatusNoContent)
	default:
		http.NotFound(w, r)
	}
}

func (h *fileRelayHub) handleSubscribe(w http.ResponseWriter, r *http.Request, sessionID, role string) {
	rm, ok := h.getOrCreateRoom(sessionID)
	if !ok {
		http.Error(w, "File relay capacity reached", http.StatusServiceUnavailable)
		return
	}

	sub := newFileSubscriber()
	var oldSub *fileSubscriber
	var notifyClient *fileSubscriber
	var deviceAlreadyConnected bool

	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		http.Error(w, "File session closed", http.StatusGone)
		return
	}
	switch role {
	case "device":
		oldSub = rm.device
		rm.device = sub
		notifyClient = rm.client
	case "client":
		oldSub = rm.client
		rm.client = sub
		deviceAlreadyConnected = rm.device != nil
	}
	rm.mu.Unlock()

	if oldSub != nil {
		close(oldSub.done)
	}
	if notifyClient != nil {
		notifyClient.pushNonBlocking(relayFrame{
			kind: frameKindText,
			data: []byte(`{"type":"files.peer","peer":"device","connected":true}`),
		})
	}
	if role == "client" && deviceAlreadyConnected {
		sub.pushNonBlocking(relayFrame{
			kind: frameKindText,
			data: []byte(`{"type":"files.peer","peer":"device","connected":true}`),
		})
	}

	defer func() {
		var clientToNotify *fileSubscriber
		rm.mu.Lock()
		switch role {
		case "device":
			if rm.device == sub {
				rm.device = nil
				clientToNotify = rm.client
			}
		case "client":
			if rm.client == sub {
				rm.client = nil
			}
		}
		empty := rm.device == nil && rm.client == nil
		rm.mu.Unlock()

		if clientToNotify != nil {
			clientToNotify.pushNonBlocking(relayFrame{
				kind: frameKindText,
				data: []byte(`{"type":"files.peer","peer":"device","connected":false}`),
			})
		}
		if empty {
			h.mu.Lock()
			if h.rooms[sessionID] == rm {
				rm.mu.Lock()
				stillEmpty := rm.device == nil && rm.client == nil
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
		if err := controller.SetWriteDeadline(time.Now().Add(fileWriteTimeout)); err != nil {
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

	ttlTimer := time.NewTimer(fileStreamTTL)
	defer ttlTimer.Stop()
	pingTicker := time.NewTicker(fileKeepalive)
	defer pingTicker.Stop()

	for {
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
		case frame := <-sub.msgCh:
			if !writeFrame(frame.kind, frame.data) {
				return
			}
		}
	}
}

func (h *fileRelayHub) handlePublish(w http.ResponseWriter, r *http.Request, sessionID, role string) {
	kindHeader := r.Header.Get("X-Fleet-Relay-Kind")
	var frameKind byte
	var maxBytes int64
	switch kindHeader {
	case "binary":
		frameKind = frameKindBinary
		maxBytes = maxFileBinaryBytes
	case "text":
		frameKind = frameKindText
		maxBytes = maxFileTextBytes
	default:
		http.Error(w, "Invalid file relay frame kind", http.StatusBadRequest)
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
		http.Error(w, "File session not connected", http.StatusConflict)
		return
	}

	rm.mu.Lock()
	if rm.closed {
		rm.mu.Unlock()
		http.Error(w, "File session closed", http.StatusGone)
		return
	}
	var target *fileSubscriber
	if role == "device" {
		target = rm.client
	} else {
		target = rm.device
	}
	rm.mu.Unlock()

	if target == nil {
		// Peer not yet attached (or disconnected). Return 409 so callers know the message was not delivered.
		http.Error(w, "File peer not connected", http.StatusConflict)
		return
	}

	// Lossless backpressure: wait up to fileBackpressureTTL for queue space rather than dropping chunks.
	timer := time.NewTimer(fileBackpressureTTL)
	defer timer.Stop()
	select {
	case target.msgCh <- relayFrame{kind: frameKind, data: body}:
		w.WriteHeader(http.StatusNoContent)
	case <-target.done:
		http.Error(w, "File peer disconnected", http.StatusGone)
	case <-r.Context().Done():
		return
	case <-timer.C:
		http.Error(w, "File peer backpressure timeout", http.StatusGatewayTimeout)
	}
}
