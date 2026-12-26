// The private Remote Gateway carries Wake hints only. It has no database
// credentials and cannot issue or acknowledge a device command.
package main

import (
	"context"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"regexp"
	"sync"
	"syscall"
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
	if r.URL.Path == "/healthz" {
		if r.Method != http.MethodGet || r.URL.RawQuery != "" {
			http.Error(w, "Method Not Allowed", http.StatusMethodNotAllowed)
			return
		}
		g.mu.Lock()
		peerCount := len(g.peers)
		g.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(map[string]any{"status": "ok", "wake_peers": peerCount})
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

// runHealthcheck verifies the local TLS listener on /healthz by pinning to the
// gateway's own configured certificate leaf (works with self-signed and IAM CA certs
// inside a minimal scratch container with zero external tools).
func runHealthcheck(address, secret, certPath string) error {
	if len(secret) < 32 || certPath == "" {
		return errors.New("missing gateway token or certificate path")
	}
	pemBytes, err := os.ReadFile(certPath)
	if err != nil {
		return fmt.Errorf("read cert: %w", err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pemBytes) {
		return errors.New("invalid PEM certificate")
	}
	_, port, err := net.SplitHostPort(address)
	if err != nil {
		port = "8443"
	}
	// Pin strictly to the configured certificate file on loopback without trusting arbitrary certs.
	expectedBlock, err := tls.LoadX509KeyPair(certPath, os.Getenv("FLEET_WAKE_GATEWAY_KEY"))
	var expectedLeaf []byte
	if err == nil && len(expectedBlock.Certificate) > 0 {
		expectedLeaf = expectedBlock.Certificate[0]
	}
	tr := &http.Transport{
		TLSClientConfig: &tls.Config{
			MinVersion:         tls.VersionTLS12,
			InsecureSkipVerify: true, // Verified explicitly in VerifyPeerCertificate below.
			VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
				if len(rawCerts) == 0 {
					return errors.New("server presented no certificate")
				}
				if len(expectedLeaf) > 0 && subtle.ConstantTimeCompare(rawCerts[0], expectedLeaf) == 1 {
					return nil
				}
				cert, err := x509.ParseCertificate(rawCerts[0])
				if err != nil {
					return err
				}
				_, err = cert.Verify(x509.VerifyOptions{Roots: pool, CurrentTime: time.Now()})
				return err
			},
		},
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: 3 * time.Second}
	req, err := http.NewRequest(http.MethodGet, "https://127.0.0.1:"+port+"/healthz", nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+secret)
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("unexpected healthz status %d", resp.StatusCode)
	}
	return nil
}

func main() {
	healthcheck := flag.Bool("healthcheck", false, "probe local HTTPS /healthz endpoint and exit")
	flag.Parse()

	secret := os.Getenv("FLEET_WAKE_GATEWAY_TOKEN")
	cert, key := os.Getenv("FLEET_WAKE_GATEWAY_CERT"), os.Getenv("FLEET_WAKE_GATEWAY_KEY")
	address := os.Getenv("FLEET_WAKE_GATEWAY_ADDRESS")
	if address == "" {
		address = ":8443"
	}
	if *healthcheck {
		if err := runHealthcheck(address, secret, cert); err != nil {
			log.Printf("healthcheck failed: %v", err)
			os.Exit(1)
		}
		return
	}
	if len(secret) < 32 || cert == "" || key == "" {
		log.Fatal("private Wake Gateway requires service authentication and TLS")
	}
	server := http.Server{
		Addr:              address,
		Handler:           &gateway{secret: secret, peers: make(map[string]*wakePeer), relay: newRelayHub(), fileRelay: newFileRelayHub()},
		ReadHeaderTimeout: 3 * time.Second,
		IdleTimeout:       20 * time.Second,
		MaxHeaderBytes:    4096,
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		_ = server.Shutdown(shutdownCtx)
	}()
	if err := server.ListenAndServeTLS(cert, key); !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}
