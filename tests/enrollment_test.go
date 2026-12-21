// Installed only in a disposable export using Fleet's pinned MySQL driver.
package android

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
)

func TestKotlinSignedDeviceInterop(t *testing.T) {
	java, classpath := os.Getenv("DPC_INTEROP_JAVA"), os.Getenv("DPC_INTEROP_CLASSPATH")
	if java == "" || classpath == "" {
		t.Skip("Kotlin interop runner not provided")
	}
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd = os.Getenv("FIXTURE_USER"), os.Getenv("FIXTURE_PASSWORD")
	cfg.Net, cfg.Addr, cfg.DBName = "unix", "/var/run/mysqld/mysqld.sock", os.Getenv("FIXTURE_DATABASE")
	if cfg.User == "" || cfg.Passwd == "" || cfg.DBName == "" {
		t.Fatal("missing disposable database fixture")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	execute := func(sql string, args ...any) {
		t.Helper()
		if _, err := db.ExecContext(ctx, sql, args...); err != nil {
			t.Fatal("fixture SQL failed:", err)
		}
	}
	const token = "kotlin-signature-interop-fixture"
	execute(`INSERT INTO enrollment_tokens (digest, team_id) VALUES (?,7)`, digest(token))
	var host contracts.Host
	svc := Service{
		DB: db, Server: "https://fixture.invalid",
		Ensure: func(_ context.Context, _ string, h contracts.Host, _ Inventory) (contracts.Host, error) {
			h.ID = 480
			host = h
			return h, nil
		},
		Verify: func(_ context.Context, h contracts.Host) error {
			if h != host {
				return contracts.ErrDenied
			}
			return nil
		},
	}
	enrolled, err := svc.Enroll(ctx, Request{Token: token, Device: "kotlin-interop",
		Mode: "device_owner", Assignment: "Kotlin signing fixture"})
	if err != nil {
		t.Fatal("fixture enrollment:", err)
	}
	handler := Handler{
		Service: svc, APK: []byte("fixture"),
		BootstrapTeam:  func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
		AuthorizeWrite: func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied },
	}
	mux := http.NewServeMux()
	if err := handler.Register(ctx, mux); err != nil {
		t.Fatal(err)
	}
	listener := httptest.NewTLSServer(mux)
	defer listener.Close()
	certPath := filepath.Join(t.TempDir(), "listener.pem")
	if err := os.WriteFile(certPath, pem.EncodeToMemory(&pem.Block{
		Type: "CERTIFICATE", Bytes: listener.Certificate().Raw,
	}), 0600); err != nil {
		t.Fatal(err)
	}
	cmd := exec.CommandContext(ctx, java, "-cp", classpath, "com.fleet.dpc.DpcSignedInterop", listener.URL, certPath)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	stdin, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	var stderr bytes.Buffer
	cmd.Stderr = &stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	}()
	lines := bufio.NewScanner(stdout)
	if !lines.Scan() {
		_ = cmd.Wait()
		t.Fatalf("Kotlin key generation failed: %v %s", lines.Err(), stderr.String())
	}
	der, err := base64.StdEncoding.Strict().DecodeString(lines.Text())
	if err != nil {
		t.Fatal("fixture provided invalid public key encoding")
	}
	pub, err := x509.ParsePKIXPublicKey(der)
	key, ok := pub.(*ecdsa.PublicKey)
	if err != nil || !ok || key.Curve != elliptic.P256() {
		t.Fatal("fixture did not generate a P-256 public key")
	}
	fingerprint := sha256.Sum256(der)
	execute(`UPDATE enrollment SET secret_digest=NULL WHERE live_device=?`, enrolled.Device)
	execute(`INSERT INTO device_signing_keys(key_id,operation_id,key_version,public_key_der,trust_level,activated_at)
		SELECT ?,operation_id,1,?,'supervised_limited',UTC_TIMESTAMP(6) FROM reservations WHERE host_id=?`,
		fingerprint[:], der, host.ID)
	command, err := svc.issueCommand(ctx, host, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := fmt.Fprintln(stdin, "ready"); err != nil {
		t.Fatal(err)
	}
	if err := stdin.Close(); err != nil {
		t.Fatal(err)
	}
	for lines.Scan() {
		t.Log(lines.Text())
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("Kotlin HTTPS runner: %v %s", err, stderr.String())
	}
	if err := lines.Err(); err != nil {
		t.Fatal(err)
	}
	var result, label string
	var replayCount int
	if err := db.QueryRowContext(ctx, `SELECT dc.status,dr.os_info->>'$.label',
		(SELECT COUNT(*) FROM device_request_replays WHERE key_id=?)
		FROM device_commands dc JOIN device_reports dr USING(operation_id)
		WHERE dc.command_uuid=UUID_TO_BIN(?)`, fingerprint[:], command.UUID).Scan(&result, &label, &replayCount); err != nil {
		t.Fatal(err)
	}
	if result != "acknowledged" || label != "اختبار" || replayCount != 3 {
		t.Fatalf("unexpected result, UTF-8 inventory or replay state (receipts=%d)", replayCount)
	}
	t.Log("MySQL: UTF-8 report and command acknowledgment committed; three distinct request nonces")
}

func TestSignedDeviceRequests(t *testing.T) {
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr, cfg.DBName = "app", os.Getenv("FIXTURE_PASSWORD"), "unix", "/var/run/mysqld/mysqld.sock", "fleet_custom"
	if cfg.Passwd == "" {
		t.Fatal("missing fixture")
	}
	if name := os.Getenv("FIXTURE_DATABASE"); name != "" {
		cfg.DBName = name
		cfg.User = os.Getenv("FIXTURE_USER")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	ctx := t.Context()
	exec := func(statement string, args ...any) {
		t.Helper()
		if _, err := db.ExecContext(ctx, statement, args...); err != nil {
			t.Fatal("fixture SQL failed:", err)
		}
	}
	const token = "signed-request-fixture-token"
	exec(`INSERT INTO enrollment_tokens (digest, team_id) VALUES (?,7)`, digest(token))
	var host contracts.Host
	svc := Service{
		DB: db, Server: "https://dpc.example",
		Ensure: func(_ context.Context, _ string, h contracts.Host, _ Inventory) (contracts.Host, error) {
			h.ID = 479
			host = h
			return h, nil
		},
		Verify: func(_ context.Context, h contracts.Host) error {
			if h != host {
				return contracts.ErrDenied
			}
			return nil
		},
	}
	legacy, err := svc.Enroll(ctx, Request{Token: token, Device: "signed-request-fixture",
		Mode: "device_owner", Assignment: "Signed request fixture"})
	if err != nil {
		t.Fatal("seed enrollment:", err)
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	keyID := sha256.Sum256(der)
	// Fixture only: inject an already approved key, without exposing an
	// enrollment/rotation endpoint or trusting caller-supplied key metadata.
	exec(`INSERT INTO device_signing_keys(key_id,operation_id,key_version,public_key_der,trust_level,activated_at)
		SELECT ?,operation_id,1,?,'supervised_limited',UTC_TIMESTAMP(6) FROM reservations WHERE host_id=?`, keyID[:], der, host.ID)
	exec(`UPDATE enrollment SET secret_digest=NULL WHERE live_device=?`, legacy.Device)
	handler := Handler{Service: svc}
	mux := http.NewServeMux()
	mux.HandleFunc("POST "+prefix+"/heartbeat", handler.HeartbeatHTTP)
	mux.HandleFunc("POST "+prefix+"/results", handler.ResultsHTTP)
	listener := httptest.NewTLSServer(mux)
	t.Cleanup(listener.Close)
	client := listener.Client()
	client.Timeout = 5 * time.Second
	call := func(r *http.Request) int {
		req, err := http.NewRequestWithContext(ctx, r.Method, r.URL.String(), r.Body)
		if err != nil {
			t.Error("construct TLS fixture request:", err)
			return 0
		}
		req.Header = r.Header
		response, err := client.Do(req)
		if err != nil {
			t.Error("TLS fixture request:", err)
			return 0
		}
		_ = response.Body.Close()
		return response.StatusCode
	}
	now := time.Now()
	authority := strings.TrimPrefix(listener.URL, "https://")
	signed := func(path, body string, nonce byte) *http.Request {
		return signedTestRequest(t, key, der, now, authority, prefix+path, body, [16]byte{nonce})
	}

	var concurrent sync.WaitGroup
	statuses := make(chan int, 8)
	for range cap(statuses) {
		request := signed("/heartbeat", `{"inventory_reporting_version":1}`, 1)
		concurrent.Go(func() { statuses <- call(request) })
	}
	concurrent.Wait()
	close(statuses)
	var accepted int
	for status := range statuses {
		switch status {
		case http.StatusOK:
			accepted++
		case http.StatusUnauthorized:
		default:
			t.Fatalf("unexpected concurrent response: %d", status)
		}
	}
	if accepted != 1 {
		t.Fatalf("committed %d requests for one nonce", accepted)
	}
	queue, err := svc.issueCommand(ctx, host, nil)
	if err != nil {
		t.Fatal("signed device command:", err)
	}
	result := `{"results":[{"command_uuid":"` + queue.UUID + `","status":"acknowledged"}]}`
	if code := call(signed("/results", result, 2)); code != http.StatusOK {
		t.Fatalf("signed result: %d", code)
	}
	if code := call(signed("/results", result, 2)); code != http.StatusUnauthorized {
		t.Fatalf("replayed signed result: %d", code)
	}
	if code := call(signed("/results", result, 3)); code != http.StatusOK {
		t.Fatalf("new proof for idempotent result: %d", code)
	}
	var status string
	if err = db.QueryRowContext(ctx, `SELECT status FROM device_commands WHERE command_uuid=UUID_TO_BIN(?)`, queue.UUID).Scan(&status); err != nil || status != "acknowledged" {
		t.Fatal("signed result not persisted:", err)
	}
	legacyBody, _ := json.Marshal(deviceCredential{Device: legacy.Device, Secret: legacy.Secret})
	r := httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/heartbeat", bytes.NewReader(legacyBody))
	if code := call(r); code != http.StatusUnauthorized {
		t.Fatalf("legacy credential after binding: %d", code)
	}
	exec(`UPDATE device_signing_keys SET revoked_at=UTC_TIMESTAMP(6) WHERE key_id=?`, keyID[:])
	if code := call(signed("/heartbeat", `{}`, 4)); code != http.StatusUnauthorized {
		t.Fatalf("revoked key response: %d", code)
	}
	// A partial restore with the key history intact must not reenable legacy
	// reporting, even if stale enrollment data contains a legacy digest.
	exec(`UPDATE enrollment SET secret_digest=? WHERE live_device=?`, digest(legacy.Secret), legacy.Device)
	r = httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/heartbeat", bytes.NewReader(legacyBody))
	if code := call(r); code != http.StatusUnauthorized {
		t.Fatalf("legacy credential after partial restore: %d", code)
	}
	expiredNonce := [16]byte{5}
	exec(`INSERT INTO device_request_replays (key_id,nonce,expires_at)
		VALUES (?,?,UTC_TIMESTAMP(6)-INTERVAL 6 MINUTE)`, keyID[:], expiredNonce[:])
	if err := svc.PurgeDeviceReplays(ctx); err != nil {
		t.Fatal("expire replay records:", err)
	}
	var replays int
	if err = db.QueryRowContext(ctx, `SELECT COUNT(*) FROM device_request_replays WHERE key_id=?`, keyID[:]).Scan(&replays); err != nil || replays != 3 {
		t.Fatal("purge removed incorrect replay records:", err)
	}
}

func TestHeartbeatPersistence(t *testing.T) {
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr, cfg.DBName = "app", os.Getenv("FIXTURE_PASSWORD"), "unix", "/var/run/mysqld/mysqld.sock", "fleet_custom"
	if cfg.Passwd == "" {
		t.Fatal("missing fixture")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := t.Context()
	if _, err := db.ExecContext(ctx, `INSERT INTO enrollment_tokens (digest, team_id) VALUES (?,7)`, digest("fixture-token")); err != nil {
		t.Fatal("seed token:", err)
	}
	team := uint64(7)
	var expected contracts.Host
	s := Service{
		DB: db, Server: "https://fixture.invalid",
		Ensure: func(_ context.Context, _ string, h contracts.Host, _ Inventory) (contracts.Host, error) {
			h.ID = 400
			expected = h
			return h, nil
		},
		Verify: func(_ context.Context, h contracts.Host) error {
			if h != expected || h.Team != team {
				return contracts.ErrDenied
			}
			return nil
		},
	}
	registered, err := s.Enroll(ctx, Request{Token: "fixture-token", Device: "heartbeat-fixture",
		Mode: "device_owner", Assignment: "Heartbeat fixture"})
	if err != nil {
		t.Fatal("enrollment fixture failed:", err)
	}
	handler := Handler{Service: s}
	call := func(req heartbeatRequest, code int) heartbeatResponse {
		t.Helper()
		wire, err := json.Marshal(req)
		if err != nil {
			t.Fatal("fixture encoding")
		}
		w := httptest.NewRecorder()
		handler.HeartbeatHTTP(w, httptest.NewRequest(http.MethodPost, Path+"/heartbeat", bytes.NewReader(wire)))
		if w.Code != code || w.Header().Get("Cache-Control") != "no-store" ||
			strings.Contains(w.Body.String(), registered.Secret) {
			t.Fatalf("unexpected heartbeat response status: %d != %d (or redaction/cache failure)", w.Code, code)
		}
		var out heartbeatResponse
		if code == 200 && json.Unmarshal(w.Body.Bytes(), &out) != nil {
			t.Fatal("invalid acknowledgement")
		}
		return out
	}
	credential := deviceCredential{Device: registered.Device, Secret: registered.Secret}
	req := heartbeatRequest{deviceCredential: credential, ReportingVersion: 1, DPCVersion: "1.0.0"}
	req.Hardware = json.RawMessage(`{"model":"fixture","cpu_count":8}`)
	req.OS = json.RawMessage(`{"android_version":"16","adb_enabled":false}`)
	req.Apps = json.RawMessage(`{"apps":[{"version_code":9007199254740993}]}`)
	req.Capabilities = json.RawMessage(`{"device_owner":false,"ownership_reported":true}`)
	wrong := req
	wrong.Device = "other-device"
	call(wrong, 401)
	wrong = req
	wrong.Secret = "wrong"
	call(wrong, 401)
	bad := req
	bad.InventoryBaseline = map[string]string{"app_inventory": "invalid"}
	call(bad, 400)
	var count int
	if err := db.QueryRowContext(ctx, `SELECT COUNT(*) FROM device_reports`).Scan(&count); err != nil || count != 0 {
		t.Fatal("denied requests mutated report store", err)
	}
	full := call(req, 200)
	if full.Interval != 5 || full.Inventory == nil || full.Inventory.RequestFull || len(full.Inventory.Baselines) != 3 {
		t.Fatal("missing full persisted acknowledgement")
	}
	lastSeen, inventoryAt, ownershipAt, model, appCode, version := "", "", "", "", "", ""
	var owner int
	var noClientMarker bool
	check := func() {
		t.Helper()
		if err := db.QueryRowContext(ctx, `SELECT last_seen_at, inventory_at, owner_observed_at, owner_active,
			hardware_info->>'$.model',app_inventory->>'$.apps[0].version_code',dpc_version,
			capabilities->'$.ownership_reported' IS NULL FROM device_reports`).Scan(
			&lastSeen, &inventoryAt, &ownershipAt, &owner, &model, &appCode, &version, &noClientMarker); err != nil {
			t.Fatal("read back report:", err)
		}
		if model != "fixture" || appCode != "9007199254740993" || version != "1.0.0" || owner != 0 || !noClientMarker {
			t.Fatal("report field or explicit false was lost")
		}
	}
	check()
	firstSeen, firstInventory, firstOwner := lastSeen, inventoryAt, ownershipAt
	delta := heartbeatRequest{deviceCredential: credential, ReportingVersion: 1, InventoryBaseline: full.Inventory.Baselines}
	// Recreate the handler; persisted baselines are the only source of truth.
	handler = Handler{Service: s}
	omitted := call(delta, 200)
	if omitted.Inventory == nil || omitted.Inventory.RequestFull || len(omitted.Inventory.Baselines) != 3 {
		t.Fatal("omitted sections lost a committed baseline")
	}
	check()
	if inventoryAt != firstInventory || ownershipAt != firstOwner || lastSeen <= firstSeen {
		t.Fatal("omitted inventory or owner state refreshed the wrong clock")
	}
	delta.InventoryBaseline["os_info"] = strings.Repeat("a", 64)
	stale := call(delta, 200)
	if stale.Inventory == nil || !stale.Inventory.RequestFull || stale.Inventory.Baselines["os_info"] == delta.InventoryBaseline["os_info"] {
		t.Fatal("stale omission not resynchronized")
	}
	check()
	if inventoryAt != firstInventory || ownershipAt != firstOwner {
		t.Fatal("stale delta changed inventory or ownership clocks")
	}
	team = 2
	call(req, 401)
	check()
	if ownershipAt != firstOwner {
		t.Fatal("team mismatch refreshed owner state")
	}
	team = 7
	post := func(path string, body any) *httptest.ResponseRecorder {
		t.Helper()
		wire, err := json.Marshal(body)
		if err != nil {
			t.Fatal("fixture encoding")
		}
		r := httptest.NewRequest(http.MethodPost, Path+path, bytes.NewReader(wire))
		w := httptest.NewRecorder()
		if path == "/commands" {
			handler.IssueCommandHTTP(w, r)
		} else {
			handler.ResultsHTTP(w, r)
		}
		return w
	}
	inventory := issueCommandRequest{HostID: expected.ID, Type: "inventory"}
	handler.AuthorizeWrite = func(*http.Request, uint64) (contracts.Host, error) {
		return contracts.Host{}, contracts.ErrDenied
	}
	if w := post("/commands", inventory); w.Code != 401 {
		t.Fatalf("unauthorized command returned %d", w.Code)
	}
	handler.AuthorizeWrite = func(*http.Request, uint64) (contracts.Host, error) { return expected, nil }
	if w := post("/commands", issueCommandRequest{HostID: expected.ID, Type: "wipe"}); w.Code != 400 {
		t.Fatal("command owned by a later slice was enabled")
	}
	var issued map[string]deviceCommand
	if w := post("/commands", inventory); w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &issued) != nil ||
		!validCommandUUID(issued["command"].UUID) {
		t.Fatalf("inventory issuance returned %d", w.Code)
	}
	id := issued["command"].UUID
	if w := post("/commands", inventory); w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &issued) != nil ||
		issued["command"].UUID != id {
		t.Fatal("repeated refresh created duplicate pending work")
	}
	handler = Handler{Service: s} // Delivery is independent of the issuing handler or wake.
	if beat := call(req, 200); len(beat.Commands) != 1 || beat.Commands[0].UUID != id {
		t.Fatal("heartbeat did not offer committed work")
	}
	if beat := call(req, 200); len(beat.Commands) != 1 || beat.Commands[0].UUID != id {
		t.Fatal("an offer without results lost the command")
	}
	result := commandResultsRequest{deviceCredential: credential, Results: []commandResult{{UUID: id, Status: "acknowledged"}}}
	result.Device = "wrong-device"
	if w := post("/results", result); w.Code != 401 {
		t.Fatal("wrong device could report a result")
	}
	result.Device = credential.Device
	result.Results = append(result.Results, commandResult{UUID: commandUUID(), Status: "acknowledged"})
	if w := post("/results", result); w.Code != 401 {
		t.Fatal("unbound command UUID did not fence the result batch")
	}
	if beat := call(req, 200); len(beat.Commands) != 1 {
		t.Fatal("rejected result batch partially mutated the queue")
	}
	result.Results = result.Results[:1]
	if w := post("/results", result); w.Code != 200 {
		t.Fatalf("valid result returned %d", w.Code)
	}
	result.Results[0].Status = "error"
	result.Results[0].Code = "late"
	if w := post("/results", result); w.Code != 200 {
		t.Fatal("terminal result was not replay-safe")
	}
	var status string
	if err := db.QueryRowContext(ctx, `SELECT status FROM device_commands WHERE command_uuid=UUID_TO_BIN(?)`, id).Scan(&status); err != nil ||
		status != "acknowledged" || len(call(req, 200).Commands) != 0 {
		t.Fatal("first terminal outcome did not survive replay or was reoffered", err)
	}
}

func TestEnrollment(t *testing.T) {
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr, cfg.DBName = "app", os.Getenv("FIXTURE_PASSWORD"), "unix", "/var/run/mysqld/mysqld.sock", "fleet_custom"
	if cfg.Passwd == "" {
		t.Fatal("missing fixture")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(8)
	apk, err := os.ReadFile("/tmp/fixture.apk")
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	hosts := map[string]contracts.Host{}
	var deleted, offline bool
	var deletedDuring uint64
	ensure := func(_ context.Context, op string, h contracts.Host, i Inventory) (contracts.Host, error) {
		mu.Lock()
		defer mu.Unlock()
		if prior, ok := hosts[op]; ok {
			return prior, nil
		}
		h.ID = uint64(len(hosts) + 1)
		if i.Hostname == "wrong-team" {
			h.Team++
		}
		if i.Hostname == "deleted-during-ensure" {
			deletedDuring = h.ID
		}
		if i.Hostname == "revoked-during-ensure" {
			_, err := db.Exec(`UPDATE enrollment_tokens t JOIN enrollment e ON e.token_digest=t.digest
				SET t.revoked=TRUE WHERE e.operation_id=?`, op)
			if err != nil {
				return contracts.Host{}, err
			}
		}
		hosts[op] = h
		if i.Hostname == "timeout" {
			return contracts.Host{}, context.DeadlineExceeded
		}
		return h, nil
	}
	verify := func(_ context.Context, h contracts.Host) error {
		mu.Lock()
		defer mu.Unlock()
		if offline {
			return context.DeadlineExceeded
		}
		if deleted && h.ID == 1 || h.ID == deletedDuring {
			return ErrDeleted
		}
		for _, v := range hosts {
			if v == h {
				return nil
			}
		}
		return contracts.ErrDenied
	}
	service := Service{DB: db, Server: "https://fixture.invalid", Ensure: ensure, Verify: verify}
	handler := Handler{Service: service, APK: apk,
		BootstrapTeam: func(r *http.Request, s string) (uint64, error) {
			if s != "valid" || r.Header.Get("Fixture-IdP") != "verified" {
				return 0, contracts.ErrDenied
			}
			return 7, nil
		},
		AuthorizeWrite: func(r *http.Request, id uint64) (contracts.Host, error) {
			mu.Lock()
			defer mu.Unlock()
			for _, v := range hosts {
				if v.ID == id && r.Header.Get("Fixture-Role") == "writer" {
					return v, nil
				}
			}
			return contracts.Host{}, contracts.ErrDenied
		}}
	mux := http.NewServeMux()
	if err = handler.Register(t.Context(), mux); err != nil {
		t.Fatal(err)
	}
	call := func(method, path string, input any, role string) *httptest.ResponseRecorder {
		body, _ := json.Marshal(input)
		req := httptest.NewRequest(method, prefix+path, bytes.NewReader(body))
		req.Header.Set("Fixture-Role", role)
		if role != "" {
			req.Header.Set("Fixture-IdP", "verified")
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		return w
	}
	expect := func(w *httptest.ResponseRecorder, status int) {
		t.Helper()
		if w.Code != status || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("status %d, expected %d", w.Code, status)
		}
		if status != 200 && (strings.Contains(w.Body.String(), "secret") || strings.Contains(w.Body.String(), "token")) {
			t.Fatal("credential in error")
		}
	}
	issue := func(mode, value string) bootstrapResponse {
		w := call("POST", "/bootstrap", bootstrapRequest{"valid", value, mode}, "session")
		expect(w, 200)
		var out bootstrapResponse
		if json.Unmarshal(w.Body.Bytes(), &out) != nil || out.Token == "" || out.Mode != mode || out.Server != service.Server {
			t.Fatal("bootstrap contract")
		}
		return out
	}
	expect(call("POST", "/bootstrap", bootstrapRequest{"valid", "", "device_owner"}, "session"), 400)
	expect(call("POST", "/bootstrap", bootstrapRequest{"valid", "", "profile_owner"}, ""), 401)
	expect(call("POST", "/bootstrap", bootstrapRequest{"bad", "", "profile_owner"}, "session"), 401)
	b := issue("device_owner", "  Room 42  ")
	var qr map[string]any
	if json.Unmarshal([]byte(b.Payload), &qr) != nil {
		t.Fatal("missing provisioning payload")
	}
	fields := qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_EXTRAS_BUNDLE"].(map[string]any)
	download := call("GET", "/apk", nil, "")
	expect(download, 200)
	sum := sha256.Sum256(download.Body.Bytes())
	if fields["assignment_to"] != "Room 42" || fields["enroll_token"] != b.Token ||
		qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"] != base64.RawURLEncoding.EncodeToString(sum[:]) ||
		!bytes.Equal(download.Body.Bytes(), apk) {
		t.Fatal("QR or APK mismatch")
	}
	req := Request{Device: "android-1234", Mode: "device_owner", Assignment: "  Room 42 ", Token: b.Token}
	enroll := func(r Request) *httptest.ResponseRecorder { return call("POST", "/enroll", r, "") }
	for _, value := range []string{"", "a\nb", strings.Repeat("界", 129)} {
		bad := req
		bad.Assignment = value
		expect(enroll(bad), 400)
	}
	results := make(chan *httptest.ResponseRecorder, 6)
	for range cap(results) {
		go func() { results <- enroll(req) }()
	}
	var first Response
	success := 0
	for range cap(results) {
		w := <-results
		if w.Code == 200 {
			success++
			if json.Unmarshal(w.Body.Bytes(), &first) != nil || first.Secret == "" || first.Device != req.Device || first.Mode != req.Mode {
				t.Fatal("response")
			}
		} else {
			expect(w, 409)
		}
	}
	if success != 1 || len(hosts) != 1 {
		t.Fatal("duplicate enrollment")
	}
	var primary contracts.Host
	for _, v := range hosts {
		primary = v
	}
	// Simulate lost reply and restart. Neither original nor fresh token recovers a secret.
	mux = http.NewServeMux()
	if err = handler.Register(t.Context(), mux); err != nil {
		t.Fatal(err)
	}
	expect(enroll(req), 409)
	byod := issue("profile_owner", "")
	if byod.Payload != "" {
		t.Fatal("BYOD payload")
	}
	other := Request{Token: byod.Token, Mode: "profile_owner", Device: req.Device, Assignment: "other"}
	expect(enroll(other), 409)
	other.Device = "android-other"
	other.Assignment = "rÓom 42"
	expect(enroll(other), 409)
	other.Assignment = strings.Repeat("界", 128)
	other.Hostname = "timeout"
	expect(enroll(other), 503)
	expect(enroll(other), 200)
	edit := func(role, v string) *httptest.ResponseRecorder {
		return call("PUT", "/devices/1/assignment", map[string]string{"assignment_to": v}, role)
	}
	expect(edit("observer", "new"), 401)
	expect(edit("writer", other.Assignment), 409)
	expect(edit("writer", " new "), 200)
	expect(edit("writer", "new"), 200)
	var hash []byte
	var uses, pending int
	var value string
	err = db.QueryRow(`SELECT secret_digest,uses,pending,assignment_to FROM enrollment e
		JOIN enrollment_tokens t ON e.token_digest=t.digest WHERE device_identifier=?`, req.Device).Scan(&hash, &uses, &pending, &value)
	if err != nil || !bytes.Equal(hash, digest(first.Secret)) || uses != 1 || pending != 0 || value != "new" {
		t.Fatal("credential or assignment changed unexpectedly")
	}
	wrong := Request{Device: "android-wrong", Assignment: "wrong", Mode: "profile_owner", Token: issue("profile_owner", "").Token}
	wrong.Hostname = "wrong-team"
	expect(enroll(wrong), 409)
	expect(enroll(wrong), 409)
	for _, name := range []string{"deleted-during-ensure", "revoked-during-ensure", "expired"} {
		trial := Request{Device: name, Assignment: name, Mode: "profile_owner", Token: issue("profile_owner", "").Token}
		trial.Hostname = name
		if name == "expired" {
			if _, err := db.Exec("UPDATE enrollment_tokens SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE digest=?", digest(trial.Token)); err != nil {
				t.Fatal(err)
			}
			expect(enroll(trial), 401)
		} else {
			expect(enroll(trial), 409)
		}
		var effects int
		if err := db.QueryRow(`SELECT COUNT(*) FROM enrollment e JOIN reservations r USING(operation_id)
			LEFT JOIN outbox o USING(operation_id) WHERE e.device_identifier=? AND
			(e.secret_digest IS NOT NULL OR r.state='active' OR o.event_id IS NOT NULL)`, name).Scan(&effects); err != nil || effects != 0 {
			t.Fatal("failed activation committed effects")
		}
	}
	if !errors.Is(service.Deleted(t.Context(), primary), contracts.ErrDenied) {
		t.Fatal("live host released")
	}
	offline = true
	if !errors.Is(service.Deleted(t.Context(), primary), contracts.ErrDenied) {
		t.Fatal("outage treated as deletion")
	}
	offline = false
	deleted = true
	if err = service.Deleted(t.Context(), primary); err != nil {
		t.Fatal(err)
	}
	expect(enroll(req), 409)
	req.Token = issue("device_owner", req.Assignment).Token
	w := enroll(req)
	expect(w, 200)
	var replacement Response
	if json.Unmarshal(w.Body.Bytes(), &replacement) != nil || replacement.Secret == "" || replacement.Secret == first.Secret {
		t.Fatal("old credential reused")
	}
	var revoked int
	err = db.QueryRow(`SELECT COUNT(*) FROM reservations JOIN enrollment USING(operation_id)
		WHERE host_id=1 AND state='revoked' AND generation=2 AND released AND secret_digest IS NULL`).Scan(&revoked)
	if err != nil || revoked != 1 {
		t.Fatal("missing tombstone")
	}
}
