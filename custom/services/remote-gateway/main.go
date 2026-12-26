// The private Remote Gateway carries Wake hints only. It has no database
// credentials and cannot issue or acknowledge a device command.
package main

import (
	"crypto/subtle"
	"errors"
	"log"
	"net/http"
	"os"
	"regexp"
	"sync"
	"time"
)

const (
	maxWakePeers  = 8192
	wakeStreamTTL = 185 * time.Second
)

var scopePattern = regexp.MustCompile(`^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}:[1-9][0-9]{0,19}$`)

type wakePeer struct {
	hint chan struct{}
	done chan struct{}
}

type gateway struct {
	secret    string
	mu        sync.Mutex
	peers     map[string]*wakePeer
	relay     *relayHub
	fileRelay *fileRelayHub
}

func (g *gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	if r.TLS == nil || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+g.secret)) != 1 {
		http.Error(w, "Unauthorized", http.StatusUnauthorized)
		return
	}
	if len(r.URL.Path) >= 7 && r.URL.Path[:7] == "/relay/" {
		g.relay.handleHTTP(w, r)
		return
	}
	if len(r.URL.Path) >= 12 && r.URL.Path[:12] == "/file-relay/" {
		g.fileRelay.handleHTTP(w, r)
		return
	}
	scope := r.Header.Get("X-Fleet-Wake-Scope")
	if r.Method != http.MethodPost || r.ContentLength != 0 || r.URL.RawQuery != "" || !scopePattern.MatchString(scope) {
		http.Error(w, "Invalid Wake request", http.StatusBadRequest)
		return
	}
	switch r.URL.Path {
	case "/wake/subscribe":
		g.subscribe(w, r, scope)
	case "/wake/signal":
		g.mu.Lock()
		if peer := g.peers[scope]; peer != nil {
			select {
			case peer.hint <- struct{}{}:
			default: // Coalesce hints for slow readers.
			}
		}
		g.mu.Unlock()
		w.WriteHeader(http.StatusNoContent)
	default:
		http.NotFound(w, r)
	}
}

func (g *gateway) subscribe(w http.ResponseWriter, r *http.Request, scope string) {
	peer := &wakePeer{hint: make(chan struct{}, 1), done: make(chan struct{})}
	g.mu.Lock()
	if old := g.peers[scope]; old != nil {
		close(old.done)
	} else if len(g.peers) >= maxWakePeers {
		g.mu.Unlock()
		http.Error(w, "Wake temporarily unavailable", http.StatusServiceUnavailable)
		return
	}
	g.peers[scope] = peer
	g.mu.Unlock()
	defer func() {
		g.mu.Lock()
		if g.peers[scope] == peer {
			delete(g.peers, scope)
		}
		g.mu.Unlock()
	}()
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	controller := http.NewResponseController(w)
	send := func(message string) bool {
		if err := controller.SetWriteDeadline(time.Now().Add(3 * time.Second)); err != nil {
			return false
		}
		_, err := w.Write([]byte(message + "\n"))
		if err != nil || controller.Flush() != nil {
			return false
		}
		// Deadlines protect writes, not the idle interval between hints.
		return controller.SetWriteDeadline(time.Time{}) == nil
	}
	if !send("ready") {
		return
	}
	timeout := time.NewTimer(wakeStreamTTL)
	defer timeout.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case <-peer.done:
			return
		case <-timeout.C:
			return
		case <-peer.hint:
			if !send("wake") {
				return
			}
		}
	}
}

func main() {
	secret := os.Getenv("FLEET_WAKE_GATEWAY_TOKEN")
	cert, key := os.Getenv("FLEET_WAKE_GATEWAY_CERT"), os.Getenv("FLEET_WAKE_GATEWAY_KEY")
	if len(secret) < 32 || cert == "" || key == "" {
		log.Fatal("private Wake Gateway requires service authentication and TLS")
	}
	address := os.Getenv("FLEET_WAKE_GATEWAY_ADDRESS")
	if address == "" {
		address = ":8443"
	}
	server := http.Server{
		Addr:    address,
		Handler: &gateway{secret: secret, peers: make(map[string]*wakePeer), relay: newRelayHub(), fileRelay: newFileRelayHub()},
		ReadHeaderTimeout: 3 * time.Second, IdleTimeout: 20 * time.Second, MaxHeaderBytes: 4096,
	}
	if err := server.ListenAndServeTLS(cert, key); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}
