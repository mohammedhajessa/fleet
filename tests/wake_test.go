// Installed only in a disposable export using Fleet's pinned MySQL driver.
package android

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
	"github.com/gorilla/websocket"
)

func TestAuthenticatedWakeAndPollingFallback(t *testing.T) {
	binary := os.Getenv("FIXTURE_WAKE_GATEWAY")
	if binary == "" {
		t.Skip("private Gateway executable not provided")
	}
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd = os.Getenv("FIXTURE_USER"), os.Getenv("FIXTURE_PASSWORD")
	cfg.Net, cfg.Addr, cfg.DBName = "unix", "/var/run/mysqld/mysqld.sock", os.Getenv("FIXTURE_DATABASE")
	if !strings.HasPrefix(cfg.DBName, "dpc_wake_") || cfg.User == "" || cfg.Passwd == "" {
		t.Fatal("expected scoped disposable Wake database")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()

	// Use a real Gateway process and a validating TLS client, with no database
	// environment or access passed to Gateway.
	trust := httptest.NewTLSServer(http.NotFoundHandler())
	certificate := trust.TLS.Certificates[0]
	transport := trust.Client().Transport.(*http.Transport).Clone()
	trust.Close()
	pkcs8, err := x509.MarshalPKCS8PrivateKey(certificate.PrivateKey)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	certFile, keyFile := filepath.Join(dir, "gateway.pem"), filepath.Join(dir, "gateway-key.pem")
	for path, document := range map[string]*pem.Block{
		certFile: {Type: "CERTIFICATE", Bytes: certificate.Certificate[0]},
		keyFile:  {Type: "PRIVATE KEY", Bytes: pkcs8},
	} {
		if err := os.WriteFile(path, pem.EncodeToMemory(document), 0600); err != nil {
			t.Fatal(err)
		}
	}
	reserved, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := reserved.Addr().String()
	_ = reserved.Close()
	private := "https://" + address
	serviceToken := randomText()
	startGateway := func() func() {
		t.Helper()
		proc := exec.CommandContext(ctx, binary)
		proc.Env = []string{
			"FLEET_WAKE_GATEWAY_ADDRESS=" + address, "FLEET_WAKE_GATEWAY_TOKEN=" + serviceToken,
			"FLEET_WAKE_GATEWAY_CERT=" + certFile, "FLEET_WAKE_GATEWAY_KEY=" + keyFile,
		}
		if err := proc.Start(); err != nil {
			t.Fatal(err)
		}
		stop := func() { _ = proc.Process.Kill(); _ = proc.Wait() }
		t.Cleanup(stop)
		probe := &http.Client{Transport: transport, Timeout: 500 * time.Millisecond}
		deadline := time.Now().Add(4 * time.Second)
		for time.Now().Before(deadline) {
			response, err := probe.Post(private+"/wake/signal", "text/plain", nil)
			if err == nil {
				response.Body.Close()
				if response.StatusCode != http.StatusUnauthorized {
					t.Fatal("private Gateway did not require a separate service credential")
				}
				return stop
			}
			time.Sleep(25 * time.Millisecond)
		}
		t.Fatal("private Gateway did not start")
		return nil
	}
	stopGateway := startGateway()
	wake, err := NewWake(private, serviceToken, transport)
	if err != nil {
		t.Fatal(err)
	}

	type device struct {
		host contracts.Host
		key  *ecdsa.PrivateKey
		der  []byte
	}
	devices := make(map[uint64]device)
	svc := Service{DB: db, Server: "https://wake.fixture.invalid", Wake: wake}
	svc.Verify = func(_ context.Context, h contracts.Host) error {
		if devices[h.ID].host != h {
			return contracts.ErrDenied
		}
		return nil
	}
	for _, hostID := range []uint64{8701, 8702} {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
		if err != nil {
			t.Fatal(err)
		}
		entry := device{key: key, der: der}
		keyID := sha256.Sum256(der)
		svc.Ensure = func(_ context.Context, _ string, h contracts.Host, _ Inventory) (contracts.Host, error) {
			h.ID = hostID
			entry.host = h
			devices[hostID] = entry
			return h, nil
		}
		name := fmt.Sprintf("signed-wake-fixture-%d", hostID)
		if _, err := db.ExecContext(ctx, `INSERT INTO enrollment_tokens (digest,team_id,max_uses) VALUES (?,7,1)`, digest(name)); err != nil {
			t.Fatal(err)
		}
		if _, err := svc.Enroll(ctx, Request{Token: name, Device: name, Assignment: name, Mode: "device_owner"}); err != nil {
			t.Fatal(err)
		}
		if _, err := db.ExecContext(ctx, `INSERT INTO device_signing_keys
			(key_id,operation_id,key_version,public_key_der,trust_level,activated_at)
			SELECT ?,operation_id,1,?,'supervised_limited',UTC_TIMESTAMP(6) FROM reservations WHERE host_id=?`,
			keyID[:], der, hostID); err != nil {
			t.Fatal(err)
		}
		if _, err := db.ExecContext(ctx, `UPDATE enrollment e JOIN reservations r USING(operation_id)
			SET e.secret_digest=NULL WHERE r.host_id=?`, hostID); err != nil {
			t.Fatal(err)
		}
	}
	handler := Handler{
		Service: svc, APK: []byte("fixture"),
		BootstrapTeam: func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
		AuthorizeWrite: func(r *http.Request, id uint64) (contracts.Host, error) {
			if r.Header.Get("Authorization") != "Bearer synthetic-operator" || devices[id].host.ID == 0 {
				return contracts.Host{}, contracts.ErrDenied
			}
			return devices[id].host, nil
		},
	}
	mux := http.NewServeMux()
	if err := handler.Register(ctx, mux); err != nil {
		t.Fatal(err)
	}
	public := httptest.NewTLSServer(mux)
	defer public.Close()
	finished := make(chan struct{})
	go func() { defer close(finished); svc.RunWake(ctx) }()
	defer func() { cancel(); <-finished }()
	client := public.Client()
	client.Timeout = 5 * time.Second
	authority := strings.TrimPrefix(public.URL, "https://")
	route := "wss://" + authority + WakePath
	dialer := websocket.Dialer{
		TLSClientConfig:  client.Transport.(*http.Transport).TLSClientConfig.Clone(),
		HandshakeTimeout: 5 * time.Second,
	}
	send := func(r *http.Request, status int, out any) {
		t.Helper()
		r.RequestURI = ""
		response, err := client.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		defer response.Body.Close()
		if response.StatusCode != status {
			t.Fatalf("%s HTTP %d, want %d", r.URL.Path, response.StatusCode, status)
		}
		if out != nil {
			if err := json.NewDecoder(response.Body).Decode(out); err != nil {
				t.Fatal(err)
			}
		} else {
			_, _ = io.Copy(io.Discard, response.Body)
		}
	}
	signed := func(id uint64, path, body string, nonce byte) *http.Request {
		d := devices[id]
		return signedTestRequest(t, d.key, d.der, time.Now(), authority, path, body, [16]byte{nonce})
	}
	connect := func(id uint64, nonce byte) (*websocket.Conn, string) {
		t.Helper()
		var lease struct {
			Token string `json:"token"`
			Path  string `json:"path"`
		}
		send(signed(id, WakeRegisterPath, `{}`, nonce), http.StatusOK, &lease)
		if lease.Path != WakePath || len(lease.Token) != 64 {
			t.Fatal("invalid public Wake lease response")
		}
		connection, _, err := dialer.DialContext(ctx, route, http.Header{"Authorization": {"Bearer " + lease.Token}})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = connection.Close() })
		return connection, lease.Token
	}
	readSignal := func(connection *websocket.Conn, kind string) {
		t.Helper()
		connection.SetReadDeadline(time.Now().Add(7 * time.Second))
		var frame struct {
			Version int    `json:"version"`
			Type    string `json:"type"`
		}
		if err := connection.ReadJSON(&frame); err != nil || frame.Version != 1 || frame.Type != kind {
			t.Fatalf("Wake %s not received: %v", kind, err)
		}
	}
	issue := func() string {
		t.Helper()
		r := httptest.NewRequest(http.MethodPost, public.URL+prefix+"/commands", strings.NewReader(`{"host_id":8701,"command_type":"inventory"}`))
		r.Header.Set("Authorization", "Bearer synthetic-operator")
		var response struct {
			Command deviceCommand `json:"command"`
		}
		send(r, http.StatusOK, &response)
		return response.Command.UUID
	}
	pending := func(id uint64, nonce byte) []deviceCommand {
		t.Helper()
		var response heartbeatResponse
		send(signed(id, prefix+"/heartbeat", `{}`, nonce), http.StatusOK, &response)
		return response.Commands
	}
	ack := func(id string, nonce byte) {
		t.Helper()
		body := fmt.Sprintf(`{"results":[{"command_uuid":%q,"status":"acknowledged"}]}`, id)
		send(signed(8701, prefix+"/results", body, nonce), http.StatusOK, nil)
	}

	send(httptest.NewRequest(http.MethodPost, public.URL+WakeRegisterPath, strings.NewReader(`{}`)), http.StatusUnauthorized, nil)
	connection, token := connect(8701, 1)
	readSignal(connection, "ready")
	send(signed(8701, WakeRegisterPath, `{}`, 1), http.StatusUnauthorized, nil)
	reused, response, err := dialer.DialContext(ctx, route, http.Header{"Authorization": {"Bearer " + token}})
	if reused != nil {
		reused.Close()
	}
	if response != nil {
		defer response.Body.Close()
	}
	if err == nil || response == nil || response.StatusCode != http.StatusUnauthorized {
		t.Fatal("Wake lease could be used twice")
	}
	other, _ := connect(8702, 2)
	readSignal(other, "ready")

	first := issue()
	readSignal(connection, "wake")
	var committed bool
	if err := db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM device_commands
		WHERE command_uuid=UUID_TO_BIN(?) AND status='pending')`, first).Scan(&committed); err != nil || !committed {
		t.Fatal("Wake arrived without a committed command", err)
	}
	if commands := pending(8701, 3); len(commands) != 1 || commands[0].UUID != first {
		t.Fatal("Wake did not reconcile the committed command")
	}
	if commands := pending(8702, 4); len(commands) != 0 {
		t.Fatal("unrelated device could retrieve another device's command")
	}
	other.SetReadDeadline(time.Now().Add(150 * time.Millisecond))
	if _, _, err := other.ReadMessage(); err == nil {
		t.Fatal("unrelated device received another device's Wake hint")
	}
	ack(first, 5)
	t.Log("Signed registration, replay rejection, single-use WSS lease, scoped hint and MySQL commit verified with separate Gateway TLS process")

	stopGateway()
	second := issue()
	if first == second {
		t.Fatal("replacement command did not receive a new UUID")
	}
	var retried bool
	for deadline := time.Now().Add(4 * time.Second); time.Now().Before(deadline) && !retried; {
		if err := db.QueryRowContext(ctx, `SELECT w.next_attempt>c.created_at+INTERVAL 1 SECOND
			FROM device_command_wakes w JOIN device_commands c USING(command_uuid) WHERE command_uuid=UUID_TO_BIN(?)`,
			second).Scan(&retried); err != nil {
			t.Fatal("command intent was not retained while the Gateway was down", err)
		}
		if !retried {
			time.Sleep(25 * time.Millisecond)
		}
	}
	if !retried {
		t.Fatal("outbox worker did not attempt delivery during the outage")
	}
	for _, nonce := range []byte{6, 7} {
		if commands := pending(8701, nonce); len(commands) != 1 || commands[0].UUID != second {
			t.Fatal("signed HTTPS did not recover the same command with Gateway stopped")
		}
	}
	startGateway()
	resumed, _ := connect(8701, 8)
	readSignal(resumed, "ready")
	readSignal(resumed, "wake")
	ack(second, 9)
	if commands := pending(8701, 10); len(commands) != 0 {
		t.Fatal("acknowledged command was delivered again")
	}
	t.Log("Gateway stopped: command and wake intent committed; two signed HTTPS polls returned the same UUID; reconnect signaled the pending intent")

	var lease struct {
		Token string `json:"token"`
	}
	send(signed(8701, WakeRegisterPath, `{}`, 11), http.StatusOK, &lease)
	if _, err := db.ExecContext(ctx, `UPDATE device_signing_keys k JOIN reservations r USING(operation_id)
		SET k.revoked_at=UTC_TIMESTAMP(6) WHERE r.host_id=8701 AND k.revoked_at IS NULL`); err != nil {
		t.Fatal(err)
	}
	send(signed(8701, WakeRegisterPath, `{}`, 12), http.StatusUnauthorized, nil)
	stale, reply, err := dialer.DialContext(ctx, route, http.Header{"Authorization": {"Bearer " + lease.Token}})
	if stale != nil {
		stale.Close()
	}
	if reply != nil {
		reply.Body.Close()
	}
	if err == nil || reply == nil || reply.StatusCode != http.StatusUnauthorized {
		t.Fatal("revoked key redeemed a previously issued lease")
	}
	t.Log("Retired signing key could neither register nor redeem a previously issued lease")
}
