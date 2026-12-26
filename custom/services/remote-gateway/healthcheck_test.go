package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestHealthzAuthAndMethod(t *testing.T) {
	const secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	gw := &gateway{
		secret:    secret,
		peers:     make(map[string]*wakePeer),
		relay:     newRelayHub(),
		fileRelay: newFileRelayHub(),
	}
	srv := httptest.NewTLSServer(gw)
	defer srv.Close()
	client := srv.Client()

	// Unauthenticated request must be denied.
	resp, err := client.Get(srv.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", resp.StatusCode)
	}

	// Authenticated GET /healthz returns 200 JSON.
	req, _ := http.NewRequest(http.MethodGet, srv.URL+"/healthz", nil)
	req.Header.Set("Authorization", "Bearer "+secret)
	resp, err = client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200, got %d", resp.StatusCode)
	}
	var body struct {
		Status    string `json:"status"`
		WakePeers int    `json:"wake_peers"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
		t.Fatalf("decode healthz: %v", err)
	}
	if body.Status != "ok" || body.WakePeers != 0 {
		t.Fatalf("unexpected healthz payload: %+v", body)
	}

	// POST /healthz is rejected with 405.
	postReq, _ := http.NewRequest(http.MethodPost, srv.URL+"/healthz", nil)
	postReq.Header.Set("Authorization", "Bearer "+secret)
	postResp, err := client.Do(postReq)
	if err != nil {
		t.Fatal(err)
	}
	postResp.Body.Close()
	if postResp.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("expected 405 on POST /healthz, got %d", postResp.StatusCode)
	}
}

func TestRunHealthcheckPinnedCert(t *testing.T) {
	const secret = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
	dir := t.TempDir()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "remote-gateway"},
		DNSNames:              []string{"remote-gateway"},
		NotBefore:             time.Now().Add(-time.Minute),
		NotAfter:              time.Now().Add(time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	certPath := filepath.Join(dir, "gw.crt")
	keyPath := filepath.Join(dir, "gw.key")
	if err := os.WriteFile(certPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(keyPath, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER}), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("FLEET_WAKE_GATEWAY_KEY", keyPath)

	gw := &gateway{secret: secret, peers: make(map[string]*wakePeer), relay: newRelayHub(), fileRelay: newFileRelayHub()}
	srv := httptest.NewUnstartedServer(gw)
	srv.TLS = nil
	pair, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	_ = pair
	go func() { _ = srv.Config.ServeTLS(srv.Listener, certPath, keyPath) }()
	defer srv.Close()

	// Wait briefly for listener readiness and verify runHealthcheck succeeds.
	var lastErr error
	for i := 0; i < 20; i++ {
		lastErr = runHealthcheck(srv.Listener.Addr().String(), secret, certPath)
		if lastErr == nil {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if lastErr != nil {
		t.Fatalf("runHealthcheck failed: %v", lastErr)
	}
	// Wrong token must fail.
	if err := runHealthcheck(srv.Listener.Addr().String(), "00000000000000000000000000000000", certPath); err == nil {
		t.Fatal("expected runHealthcheck to fail with wrong token")
	}
}
