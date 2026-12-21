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
	"sync/atomic"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
)

func TestKotlinTrustedEnrollmentInterop(t *testing.T) {
	testKotlinKeyLifecycle(t, false)
}

func TestKotlinKeyRecoveryInterop(t *testing.T) {
	testKotlinKeyLifecycle(t, true)
}

func testKotlinKeyLifecycle(t *testing.T, recovery bool) {
	t.Helper()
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
	device, completePath, approvalPath, interopMode := "kotlin-trusted-enrollment", "/trusted_enrollment/complete", "/trusted_enrollment/prepare", "trusted"
	assignment := "Kotlin trusted fixture"
	hostID := uint64(8201)
	if recovery {
		device, completePath, approvalPath, interopMode = "kotlin-existing-device", "/key_recovery/complete", "/key_recovery/approve", "recovery"
		assignment = "Kotlin existing recovery fixture"
		hostID = 8202
	}
	var enrolled contracts.Host
	var pendingCommand string
	var creations, lostStatus atomic.Int32
	var approvedKey atomic.Pointer[[32]byte]
	service := Service{
		DB: db, Server: "https://fixture.invalid",
		Ensure: func(ctx context.Context, op string, host contracts.Host, _ Inventory) (contracts.Host, error) {
			creations.Add(1)
			host.ID = hostID
			if recovery {
				enrolled = host
			}
			return host, changed(db.ExecContext(ctx, `UPDATE reservations SET host_id=? WHERE operation_id=? AND host_id IS NULL`, host.ID, op))
		},
		Verify: func(_ context.Context, host contracts.Host) error {
			if host.ID != hostID || host.Team != 7 || host.Generation != 1 || host.UUID == "" {
				return contracts.ErrDenied
			}
			return nil
		},
	}
	handler := Handler{
		Service: service, APK: []byte("fixture"),
		BootstrapTeam:  func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
		AuthorizeWrite: func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied },
		AuthorizeTrustedEnrollment: func(r *http.Request) (TrustedEnrollmentApproval, error) {
			keyID := approvedKey.Load()
			if r.Header.Get("Authorization") != "Bearer synthetic-operator" || keyID == nil {
				return TrustedEnrollmentApproval{}, contracts.ErrDenied
			}
			return TrustedEnrollmentApproval{ActorID: 73, TeamID: 7, Device: device,
				Assignment: assignment, Mode: "device_owner", KeyID: *keyID}, nil
		},
	}
	if recovery {
		const token = "synthetic-kotlin-recovery-enrollment"
		if _, err := db.ExecContext(ctx, `INSERT INTO enrollment_tokens (digest,team_id,max_uses) VALUES (?,7,1)`, digest(token)); err != nil {
			t.Fatal(err)
		}
		if _, err := service.Enroll(ctx, Request{Token: token, Device: device, Assignment: assignment, Mode: "device_owner"}); err != nil {
			t.Fatal(err)
		}
		command, err := service.issueCommand(ctx, enrolled, nil)
		if err != nil {
			t.Fatal(err)
		}
		pendingCommand = command.UUID
		handler.AuthorizeTrustedEnrollment = nil
		handler.AuthorizeKeyRecovery = func(r *http.Request, id uint64) (DeviceKeyApproval, error) {
			keyID := approvedKey.Load()
			if r.Header.Get("Authorization") != "Bearer synthetic-operator" || keyID == nil || id != enrolled.ID {
				return DeviceKeyApproval{}, contracts.ErrDenied
			}
			return DeviceKeyApproval{ActorID: 73, Host: enrolled, KeyID: *keyID}, nil
		}
	}
	mux := http.NewServeMux()
	if err := handler.Register(ctx, mux); err != nil {
		t.Fatal(err)
	}
	listener := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != prefix+completePath {
			mux.ServeHTTP(w, r)
			return
		}
		recorder := httptest.NewRecorder()
		mux.ServeHTTP(recorder, r)
		lostStatus.Store(int32(recorder.Code))
		if recorder.Code != http.StatusOK {
			w.WriteHeader(recorder.Code)
			return
		}
		if connection, _, err := w.(http.Hijacker).Hijack(); err == nil {
			_ = connection.Close()
		}
	}))
	defer listener.Close()

	dir := t.TempDir()
	certPath, journal := filepath.Join(dir, "listener.pem"), filepath.Join(dir, "journal.json")
	if err := os.WriteFile(certPath, pem.EncodeToMemory(&pem.Block{
		Type: "CERTIFICATE", Bytes: listener.Certificate().Raw,
	}), 0600); err != nil {
		t.Fatal(err)
	}
	args := []string{"-cp", classpath, "com.fleet.dpc.DpcSignedInterop", listener.URL, certPath, interopMode, journal}
	if recovery {
		args = append(args, device, pendingCommand)
	}
	cmd := exec.CommandContext(ctx, java, args...)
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
		t.Fatalf("Kotlin draft failed: %v %s", lines.Err(), stderr.String())
	}
	spki, err := base64.StdEncoding.Strict().DecodeString(lines.Text())
	if err != nil {
		t.Fatal("Kotlin fixture did not provide its SPKI")
	}
	independentKey := sha256.Sum256(spki)
	approvedKey.Store(&independentKey)
	var input *bytes.Reader
	if recovery {
		input = bytes.NewReader(fmt.Appendf(nil, `{"host_id":%d}`, enrolled.ID))
	} else {
		input = bytes.NewReader(nil)
	}
	approval, err := http.NewRequestWithContext(ctx, http.MethodPost, listener.URL+prefix+approvalPath, input)
	if err != nil {
		t.Fatal(err)
	}
	approval.Header.Set("Authorization", "Bearer synthetic-operator")
	response, err := listener.Client().Do(approval)
	if err != nil {
		t.Fatal(err)
	}
	var grant trustedEnrollmentGrant
	err = json.NewDecoder(response.Body).Decode(&grant)
	_ = response.Body.Close()
	if err != nil || response.StatusCode != http.StatusOK {
		t.Fatal("fixture approval failed:", response.StatusCode, err)
	}
	if recovery && grant.HostUUID != enrolled.UUID {
		t.Fatal("grant changed the enrolled host UUID")
	}
	if err := json.NewEncoder(stdin).Encode(grant); err != nil {
		t.Fatal(err)
	}
	if !lines.Scan() || lines.Text() != "Pending binding recovered from disk; grant and challenge were not persisted" {
		t.Fatal("Kotlin runner did not preserve the pending binding")
	}
	t.Log(lines.Text())
	if lostStatus.Load() != http.StatusOK {
		t.Fatalf("the lost response did not follow a successful commit: %d", lostStatus.Load())
	}
	if _, err := fmt.Fprintln(stdin, "resume"); err != nil {
		t.Fatal(err)
	}
	if !lines.Scan() || lines.Text() != "Signed confirmation promoted the original binding without another activation or key generation" {
		t.Fatal("Kotlin runner did not confirm the original binding")
	}
	t.Log(lines.Text())
	ledger := "device_key_activations"
	if recovery {
		ledger = "device_key_recoveries"
	}
	var intact bool
	err = db.QueryRowContext(ctx, `SELECT r.state='active' AND r.proposed_uuid=UUID_TO_BIN(?)
		AND r.host_id=? AND r.team_id=7 AND r.generation=1 AND e.assignment_to=? AND e.management_mode='device_owner'
		AND t.uses=1 AND t.pending=0 AND a.consumed_at IS NOT NULL AND e.secret_digest IS NULL AND k.key_id=?
		AND NOT EXISTS (SELECT 1 FROM device_reports dr WHERE dr.operation_id=r.operation_id)
		AND (SELECT COUNT(*) FROM device_request_replays rp WHERE rp.key_id=k.key_id)=1
		FROM reservations r JOIN enrollment e USING(operation_id) JOIN enrollment_tokens t ON t.digest=e.token_digest
		JOIN `+ledger+` a USING(operation_id) JOIN device_signing_keys k USING(operation_id)
		WHERE e.live_device=?`, grant.HostUUID, hostID, assignment, independentKey[:], device).Scan(&intact)
	if err != nil || !intact || creations.Load() != 1 {
		t.Fatal("confirmation changed report, key, host or token state:", err)
	}
	t.Log("MySQL: original host, key and token use confirmed; no heartbeat report or command dispatch")
	if recovery {
		if _, err := fmt.Fprintln(stdin, "report"); err != nil {
			t.Fatal(err)
		}
		if !lines.Scan() || lines.Text() != "Replacement key reported and received work queued before recovery" {
			t.Fatal("replacement key did not resume management and retrieve the original command")
		}
		t.Log(lines.Text())
	}
	_ = stdin.Close()
	for lines.Scan() {
		t.Log(lines.Text())
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("Kotlin HTTPS runner: %v %s", err, stderr.String())
	}
	if err := lines.Err(); err != nil {
		t.Fatal(err)
	}
}

func TestTrustedPendingEnrollment(t *testing.T) {
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd = "app", os.Getenv("FIXTURE_PASSWORD")
	cfg.Net, cfg.Addr, cfg.DBName = "unix", "/var/run/mysqld/mysqld.sock", "fleet_custom"
	if name := os.Getenv("FIXTURE_DATABASE"); name != "" {
		cfg.DBName, cfg.User = name, os.Getenv("FIXTURE_USER")
	}
	if cfg.User == "" || cfg.Passwd == "" {
		t.Fatal("missing disposable schema")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	ctx := t.Context()
	var nativeCreates atomic.Uint64
	var pauseUntil atomic.Int64
	svc := Service{DB: db, Server: "https://trusted.fixture.invalid"}
	// Model the production adapter's reservation lock and durable native-host
	// association. The fixture never contacts a retained Fleet host.
	svc.Ensure = func(ctx context.Context, op string, host contracts.Host, _ Inventory) (contracts.Host, error) {
		tx, err := db.BeginTx(ctx, nil)
		if err != nil {
			return host, err
		}
		defer tx.Rollback()
		err = tx.QueryRowContext(ctx, `SELECT COALESCE(host_id,0) FROM reservations
			WHERE operation_id=? AND state='reserved' AND generation=? AND proposed_uuid=UUID_TO_BIN(?) AND team_id=?
			FOR UPDATE`, op, host.Generation, host.UUID, host.Team).Scan(&host.ID)
		if errors.Is(err, sql.ErrNoRows) {
			return host, contracts.ErrDenied
		}
		if err != nil {
			return host, err
		}
		if host.ID == 0 {
			host.ID = 8100 + nativeCreates.Add(1)
			if err := changed(tx.ExecContext(ctx, `UPDATE reservations SET host_id=? WHERE operation_id=?`, host.ID, op)); err != nil {
				return host, err
			}
		}
		return host, tx.Commit()
	}
	svc.Verify = func(ctx context.Context, host contracts.Host) error {
		if until := pauseUntil.Swap(0); until != 0 {
			timer := time.NewTimer(time.Until(time.Unix(0, until)) + 10*time.Millisecond)
			defer timer.Stop()
			select {
			case <-timer.C:
			case <-ctx.Done():
				return ctx.Err()
			}
		}
		if host.ID <= 8100 || host.Team != 7 || host.Generation != 1 || host.UUID == "" {
			return contracts.ErrDenied
		}
		return nil
	}
	newKey := func() (*ecdsa.PrivateKey, []byte, [32]byte) {
		t.Helper()
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
		if err != nil {
			t.Fatal(err)
		}
		return key, der, sha256.Sum256(der)
	}
	firstKey, firstDER, firstID := newKey()
	secondKey, secondDER, secondID := newKey()
	const firstDevice, secondDevice = "trusted-enrollment-first", "trusted-enrollment-second"
	approvals := map[string]TrustedEnrollmentApproval{
		"first":       {TeamID: 7, ActorID: 92, Device: firstDevice, Assignment: "Trust fixture first", Mode: "device_owner", KeyID: firstID},
		"replacement": {TeamID: 7, ActorID: 92, Device: firstDevice, Assignment: "Trust fixture first", Mode: "device_owner", KeyID: secondID},
		"second":      {TeamID: 7, ActorID: 92, Device: secondDevice, Assignment: "Trust fixture second", Mode: "device_owner", KeyID: secondID},
	}
	handler := Handler{
		Service: svc, APK: []byte("fixture"),
		BootstrapTeam:  func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
		AuthorizeWrite: func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied },
		AuthorizeSupervisedKey: func(*http.Request, uint64) (DeviceKeyApproval, error) {
			return DeviceKeyApproval{}, contracts.ErrDenied
		},
		AuthorizeTrustedEnrollment: func(r *http.Request) (TrustedEnrollmentApproval, error) {
			approval, known := approvals[r.Header.Get("X-Fixture-Approval")]
			if !known || r.Header.Get("Authorization") != "Bearer synthetic-operator" {
				return TrustedEnrollmentApproval{}, contracts.ErrDenied
			}
			return approval, nil
		},
	}
	const completePath = prefix + "/trusted_enrollment/complete"
	mux := http.NewServeMux()
	if err := handler.Register(ctx, mux); err != nil {
		t.Fatal(err)
	}
	var loseReply atomic.Bool
	var lostStatus atomic.Int32
	listener := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != completePath || !loseReply.CompareAndSwap(true, false) {
			mux.ServeHTTP(w, r)
			return
		}
		recorder := httptest.NewRecorder()
		mux.ServeHTTP(recorder, r)
		lostStatus.Store(int32(recorder.Code))
		if connection, _, err := w.(http.Hijacker).Hijack(); err == nil {
			_ = connection.Close()
		}
	}))
	t.Cleanup(listener.Close)
	client := listener.Client()
	client.Timeout = 7 * time.Second
	authority := strings.TrimPrefix(listener.URL, "https://")
	expect := func(request *http.Request, status int, output any) {
		t.Helper()
		request.RequestURI = ""
		response, err := client.Do(request)
		if err != nil {
			t.Fatalf("%s: %v", request.URL.Path, err)
		}
		defer response.Body.Close()
		if response.StatusCode != status {
			t.Fatalf("%s: status=%d want %d", request.URL.Path, response.StatusCode, status)
		}
		if output != nil && json.NewDecoder(response.Body).Decode(output) != nil {
			t.Fatal("invalid fixture response")
		}
	}
	prepare := func(approval string, authenticated bool, status int) (grant trustedEnrollmentGrant) {
		t.Helper()
		request := httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/trusted_enrollment/prepare", nil)
		if authenticated {
			request.Header.Set("Authorization", "Bearer synthetic-operator")
		}
		request.Header.Set("X-Fixture-Approval", approval)
		expect(request, status, &grant)
		return grant
	}
	signedComplete := func(path string, grant trustedEnrollmentGrant, key *ecdsa.PrivateKey, der []byte, at time.Time, nonce byte) *http.Request {
		t.Helper()
		body, err := json.Marshal(keyActivationRequest{
			Authorization: grant.Authorization, Challenge: grant.Challenge, PublicKey: base64.StdEncoding.EncodeToString(der),
		})
		if err != nil {
			t.Fatal(err)
		}
		return signedTestRequest(t, key, der, at, authority, path, string(body), [16]byte{nonce})
	}
	assertState := func(device string, grant trustedEnrollmentGrant, active bool, hostID uint64) {
		t.Helper()
		var ok bool
		err := db.QueryRowContext(ctx, `SELECT BIN_TO_UUID(r.proposed_uuid)=? AND r.team_id=7 AND r.generation=1
			AND COALESCE(r.host_id,0)=? AND e.secret_digest IS NULL AND NOT e.released AND a.approved_by=92
			AND a.authorization_digest=e.token_digest AND a.authorization_digest=? AND a.challenge_digest=?
			AND (r.state='active')=? AND t.max_uses=1 AND t.uses=? AND t.pending=1-t.uses AND NOT t.revoked
			AND (a.consumed_at IS NOT NULL)=? AND (k.key_id IS NOT NULL)=? AND (o.event_id IS NOT NULL)=?
			FROM enrollment e JOIN reservations r USING(operation_id) JOIN enrollment_tokens t ON t.digest=e.token_digest
			JOIN device_key_activations a USING(operation_id)
			LEFT JOIN device_signing_keys k ON k.active_operation=r.operation_id AND k.key_id=a.approved_key_id
			LEFT JOIN outbox o ON o.event_id=r.operation_id AND o.generation=r.generation
			WHERE e.device_identifier=?`, grant.HostUUID, hostID, digest(grant.Authorization), digest(grant.Challenge),
			active, active, active, active, active, device).Scan(&ok)
		if err != nil || !ok {
			t.Fatal("unexpected pending or committed state:", err)
		}
	}
	legacyRequest := func(grant trustedEnrollmentGrant) *http.Request {
		body, _ := json.Marshal(Request{Token: grant.Authorization, Device: firstDevice,
			Assignment: approvals["first"].Assignment, Mode: "device_owner"})
		return httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/enroll", strings.NewReader(string(body)))
	}

	prepare("first", false, http.StatusUnauthorized)
	first := prepare("first", true, http.StatusOK)
	prepare("first", true, http.StatusConflict)
	prepare("replacement", true, http.StatusConflict)
	expect(legacyRequest(first), http.StatusUnauthorized, nil)
	expect(signedComplete(prefix+"/key_activation/complete", first, firstKey, firstDER, time.Now(), 1), http.StatusUnauthorized, nil)
	expect(signedComplete(completePath, first, secondKey, secondDER, time.Now(), 2), http.StatusUnauthorized, nil)
	wrongChallenge := trustedEnrollmentGrant{keyActivationGrant: keyActivationGrant{
		Authorization: first.Authorization, Challenge: randomText(),
	}}
	expect(signedComplete(completePath, wrongChallenge, firstKey, firstDER, time.Now(), 3), http.StatusUnauthorized, nil)
	expect(signedTestRequest(t, firstKey, firstDER, time.Now(), authority, prefix+"/heartbeat", `{}`, [16]byte{4}),
		http.StatusUnauthorized, nil)
	assertState(firstDevice, first, false, 0)
	if nativeCreates.Load() != 0 {
		t.Fatal("native host created before approved proof")
	}
	t.Log("Pending reservation rejects legacy enrollment, recovery route, substituted key, wrong challenge and normal management")

	expires := time.Now().Truncate(time.Second).Add(3 * time.Second)
	pauseUntil.Store(expires.UnixNano())
	expect(signedComplete(completePath, first, firstKey, firstDER, expires.Add(-time.Minute), 5), http.StatusUnauthorized, nil)
	assertState(firstDevice, first, false, 8101)
	t.Log("Proof expired after native association; Custom rolled back key, outbox, activation and both token transitions")

	loseReply.Store(true)
	request := signedComplete(completePath, first, firstKey, firstDER, time.Now(), 6)
	request.RequestURI = ""
	response, err := client.Do(request)
	if err == nil {
		_ = response.Body.Close()
		t.Fatal("fixture did not lose the successful HTTP reply")
	}
	if lostStatus.Load() != http.StatusOK {
		t.Fatalf("completion did not commit before losing its reply: %d", lostStatus.Load())
	}
	assertState(firstDevice, first, true, 8101)
	expect(signedComplete(completePath, first, firstKey, firstDER, time.Now(), 7), http.StatusUnauthorized, nil)
	expect(signedTestRequest(t, firstKey, firstDER, time.Now(), authority, prefix+"/heartbeat", `{}`, [16]byte{8}),
		http.StatusOK, nil)
	expect(legacyRequest(first), http.StatusUnauthorized, nil)
	prepare("first", true, http.StatusConflict)
	if nativeCreates.Load() != 1 {
		t.Fatal("retry created another native host")
	}
	t.Log("Retry reused the original host; lost success reconciled by signed heartbeat without issuing another key or consuming again")

	second := prepare("second", true, http.StatusOK)
	_, err = db.ExecContext(ctx, `UPDATE device_key_activations a JOIN enrollment e USING(operation_id)
		JOIN enrollment_tokens t ON t.digest=e.token_digest
		SET a.approved_at=UTC_TIMESTAMP(6)-INTERVAL 2 MINUTE,a.expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE,
			t.expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE
		WHERE e.live_device=?`, secondDevice)
	if err != nil {
		t.Fatal(err)
	}
	renewed := prepare("second", true, http.StatusOK)
	if renewed.HostUUID != second.HostUUID || renewed.Authorization == second.Authorization || renewed.Challenge == second.Challenge {
		t.Fatal("renewal must replace the expired authorization without changing the reservation")
	}
	expect(signedComplete(completePath, second, secondKey, secondDER, time.Now(), 9), http.StatusUnauthorized, nil)
	statuses := make(chan int, 8)
	var group sync.WaitGroup
	for i := range cap(statuses) {
		request := signedComplete(completePath, renewed, secondKey, secondDER, time.Now(), byte(20+i))
		request.RequestURI = ""
		group.Go(func() {
			response, err := client.Do(request)
			if err != nil {
				t.Error(err)
				return
			}
			defer response.Body.Close()
			statuses <- response.StatusCode
		})
	}
	group.Wait()
	close(statuses)
	var committed int
	for status := range statuses {
		switch status {
		case http.StatusOK:
			committed++
		case http.StatusUnauthorized, http.StatusConflict:
		default:
			t.Fatalf("unexpected concurrent completion status: %d", status)
		}
	}
	if committed != 1 || nativeCreates.Load() != 2 {
		t.Fatalf("concurrent completions committed=%d native hosts=%d", committed, nativeCreates.Load())
	}
	assertState(secondDevice, renewed, true, 8102)
	t.Log("Expired authorization replaced on the same reservation; 1 of 8 concurrent completions committed")
}
