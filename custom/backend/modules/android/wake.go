package android

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/gorilla/websocket"
)

const (
	WakePath         = "/remote/ws/wake"
	WakeRegisterPath = WakePath + "/register"
	wakeLeaseTTL     = 30 * time.Second
	wakeSessionTTL   = 180 * time.Second
	wakeIOTimeout    = 3 * time.Second
	wakeCapacity     = 8192
)

type wakeLease struct {
	device    *signedDevice
	authority string
	expires   time.Time
}

// Wake bridges authenticated public device sessions to the private Gateway.
// The Gateway receives a scoped routing key, never a public credential.
type Wake struct {
	url       string
	secret    string
	client    *http.Client
	kick      chan struct{}
	mu        sync.Mutex
	leases    map[string]wakeLease
	byDevice  map[string]string
	nextSweep time.Time
}

func NewWake(address, secret string, transport http.RoundTripper) (*Wake, error) {
	u, err := url.Parse(address)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil ||
		u.ForceQuery || u.RawQuery != "" || u.Fragment != "" || u.Path != "" || len(secret) < 32 {
		return nil, fmt.Errorf("invalid private Wake Gateway configuration")
	}
	return &Wake{
		url: address, secret: secret, kick: make(chan struct{}, 1), leases: make(map[string]wakeLease),
		byDevice: make(map[string]string),
		client: &http.Client{Transport: transport, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}},
	}, nil
}

func (s Service) wakeHost(ctx context.Context, device *signedDevice) (contracts.Host, error) {
	ctx, cancel := context.WithTimeout(ctx, wakeIOTimeout)
	defer cancel()
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.Host{}, err
	}
	defer tx.Rollback()
	_, _, host, err := s.lockDevice(ctx, tx, deviceCredential{signed: device})
	return host, err
}

func (h Handler) WakeRegisterHTTP(w http.ResponseWriter, r *http.Request) {
	if h.Wake == nil || r.TLS == nil || r.URL.RawQuery != "" || r.URL.ForceQuery ||
		r.Header.Get("Authorization") != "" || r.Header.Get("Origin") != "" {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	device, err := h.authenticateSignature(w, r, 1024)
	if err != nil {
		respond(w, nil, err)
		return
	}
	var body map[string]any
	if err := decode(w, r, &body); err != nil || body == nil || len(body) != 0 {
		respond(w, nil, ErrInvalid)
		return
	}
	if _, err := h.wakeHost(r.Context(), device); err != nil {
		respond(w, nil, err)
		return
	}
	var random [32]byte
	rand.Read(random[:])
	token := hex.EncodeToString(random[:])
	now := time.Now()
	wake := h.Wake
	wake.mu.Lock()
	if !now.Before(wake.nextSweep) {
		wake.nextSweep = now.Add(time.Second)
		for key, lease := range wake.leases {
			if !now.Before(lease.expires) {
				wake.deleteLease(key, lease)
			}
		}
	}
	if old, ok := wake.byDevice[device.operation]; ok {
		wake.deleteLease(old, wake.leases[old])
	}
	if len(wake.leases) >= wakeCapacity {
		wake.mu.Unlock()
		http.Error(w, "Wake temporarily unavailable", http.StatusServiceUnavailable)
		return
	}
	id := string(digest(token))
	wake.leases[id] = wakeLease{device: device, authority: r.Host, expires: now.Add(wakeLeaseTTL)}
	wake.byDevice[device.operation] = id
	wake.mu.Unlock()
	respond(w, map[string]any{"version": 1, "token": token, "path": WakePath, "expires_in_seconds": int(wakeSessionTTL.Seconds())}, nil)
}

// deleteLease requires the lease mutex.
func (w *Wake) deleteLease(id string, lease wakeLease) {
	delete(w.byDevice, lease.device.operation)
	delete(w.leases, id)
}

func (h Handler) WakeConnectHTTP(w http.ResponseWriter, r *http.Request) {
	if h.Wake == nil || r.TLS == nil || r.URL.RawQuery != "" || r.URL.ForceQuery || r.Header.Get("Origin") != "" ||
		!websocket.IsWebSocketUpgrade(r) {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
	if !ok || len(token) != 64 {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	id := string(digest(token))
	wake := h.Wake
	wake.mu.Lock()
	lease, found := wake.leases[id]
	if found && lease.authority == r.Host {
		wake.deleteLease(id, lease)
	}
	wake.mu.Unlock()
	if !found || lease.authority != r.Host || !time.Now().Before(lease.expires) {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), wakeSessionTTL)
	defer cancel()
	host, err := h.wakeHost(ctx, lease.device)
	if err != nil {
		respond(w, nil, err)
		return
	}
	// Bound admission separately from the lifetime of the streaming response.
	admission := time.AfterFunc(wakeIOTimeout, cancel)
	reply, err := wake.gateway(ctx, "/wake/subscribe", wakeScope(host.UUID, host.Generation))
	admission.Stop()
	if err != nil {
		http.Error(w, "Wake temporarily unavailable", http.StatusServiceUnavailable)
		return
	}
	defer reply.Close()
	upgrader := websocket.Upgrader{HandshakeTimeout: wakeIOTimeout}
	socket, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer socket.Close()
	socket.SetReadLimit(128)
	socket.SetReadDeadline(time.Now().Add(60 * time.Second))
	socket.SetPongHandler(func(string) error {
		return socket.SetReadDeadline(time.Now().Add(60 * time.Second))
	})
	go func() {
		// Device data frames are outside the Wake protocol.
		_, _, _ = socket.ReadMessage()
		cancel()
	}()
	signal := make(chan string)
	go func() {
		defer close(signal)
		lines := bufio.NewScanner(reply)
		lines.Buffer(make([]byte, 32), 32)
		for lines.Scan() {
			select {
			case signal <- lines.Text():
			case <-ctx.Done():
				return
			}
		}
	}()
	tick := time.NewTicker(20 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
			if _, err := h.wakeHost(ctx, lease.device); err != nil {
				return
			}
			if err := socket.WriteControl(websocket.PingMessage, nil, time.Now().Add(wakeIOTimeout)); err != nil {
				return
			}
		case kind, open := <-signal:
			if !open || (kind != "ready" && kind != "wake") {
				return
			}
			if _, err := h.wakeHost(ctx, lease.device); err != nil {
				return
			}
			socket.SetWriteDeadline(time.Now().Add(wakeIOTimeout))
			if err := socket.WriteJSON(map[string]any{"version": 1, "type": kind}); err != nil {
				return
			}
		}
	}
}

func wakeScope(uuid string, generation uint64) string {
	return fmt.Sprintf("%s:%d", uuid, generation)
}

func (w *Wake) gateway(ctx context.Context, path, scope string) (io.ReadCloser, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, w.url+path, nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Authorization", "Bearer "+w.secret)
	request.Header.Set("X-Fleet-Wake-Scope", scope)
	response, err := w.client.Do(request)
	if err != nil {
		return nil, err
	}
	if response.StatusCode != http.StatusOK && response.StatusCode != http.StatusNoContent {
		response.Body.Close()
		return nil, fmt.Errorf("private Wake Gateway returned HTTP %d", response.StatusCode)
	}
	return response.Body, nil
}
