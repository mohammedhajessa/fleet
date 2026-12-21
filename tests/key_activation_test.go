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
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
)

func TestChallengeBasedKeyActivation(t *testing.T) {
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
	execute := func(statement string, args ...any) {
		t.Helper()
		if _, err := db.ExecContext(ctx, statement, args...); err != nil {
			t.Fatal("fixture SQL failed:", err)
		}
	}
	const firstHost, secondHost, thirdHost = 7101, 7102, 7103
	bindings := make(map[uint64]contracts.Host)
	svc := Service{DB: db, Server: "https://activation.fixture.invalid"}
	svc.Verify = func(_ context.Context, host contracts.Host) error {
		if bindings[host.ID] != host {
			return contracts.ErrDenied
		}
		return nil
	}
	legacy := make(map[uint64]*Response)
	for _, id := range []uint64{firstHost, secondHost, thirdHost} {
		svc.Ensure = func(_ context.Context, _ string, host contracts.Host, _ Inventory) (contracts.Host, error) {
			host.ID = id
			bindings[id] = host
			return host, nil
		}
		name := fmt.Sprintf("key-activation-fixture-%d", id)
		execute(`INSERT INTO enrollment_tokens (digest,team_id) VALUES (?,7)`, digest(name))
		enrolled, err := svc.Enroll(ctx, Request{Token: name, Device: name, Assignment: name, Mode: "device_owner"})
		if err != nil {
			t.Fatal("synthetic enrollment failed:", err)
		}
		legacy[id] = enrolled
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
	key, der, keyID := newKey()
	otherKey, otherDER, otherKeyID := newKey()
	approvedKeys := map[uint64][32]byte{firstHost: keyID, secondHost: keyID, thirdHost: otherKeyID}
	handler := Handler{
		Service: svc, APK: []byte("fixture"),
		BootstrapTeam:  func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
		AuthorizeWrite: func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied },
	}
	unconfigured := http.NewServeMux()
	if err := handler.Register(ctx, unconfigured); err != nil {
		t.Fatal(err)
	}
	record := httptest.NewRecorder()
	unconfigured.ServeHTTP(record, httptest.NewRequest(http.MethodPost, "https://fixture.invalid"+prefix+"/key_activation/complete", nil))
	if record.Code != http.StatusNotFound {
		t.Fatal("activation route exposed without an approved supervised policy")
	}
	handler.AuthorizeSupervisedKey = func(r *http.Request, id uint64) (DeviceKeyApproval, error) {
		fingerprint, approved := approvedKeys[id] // separate from caller JSON and the proof
		if !approved || r.Header.Get("Authorization") != "Bearer synthetic-operator" {
			return DeviceKeyApproval{}, contracts.ErrDenied
		}
		return DeviceKeyApproval{Host: bindings[id], ActorID: 73, KeyID: fingerprint}, nil
	}
	handler.AuthorizeKeyRecovery = func(r *http.Request, id uint64) (DeviceKeyApproval, error) {
		fingerprint, approved := approvedKeys[id]
		if !approved || r.Header.Get("Authorization") != "Bearer synthetic-recovery-operator" {
			return DeviceKeyApproval{}, contracts.ErrDenied
		}
		return DeviceKeyApproval{Host: bindings[id], ActorID: 83, KeyID: fingerprint}, nil
	}
	mux := http.NewServeMux()
	if err := handler.Register(ctx, mux); err != nil {
		t.Fatal(err)
	}
	listener := httptest.NewTLSServer(mux)
	t.Cleanup(listener.Close)
	client := listener.Client()
	client.Timeout = 5 * time.Second
	authority := strings.TrimPrefix(listener.URL, "https://")
	type reply struct {
		status int
		body   json.RawMessage
	}
	call := func(request *http.Request) (reply, error) {
		request.RequestURI = "" // convert a signed httptest request to a client request
		response, err := client.Do(request)
		if err != nil {
			return reply{}, err
		}
		defer response.Body.Close()
		var body json.RawMessage
		err = json.NewDecoder(response.Body).Decode(&body)
		return reply{status: response.StatusCode, body: body}, err
	}
	expect := func(request *http.Request, status int) json.RawMessage {
		t.Helper()
		response, err := call(request)
		if err != nil || response.status != status {
			t.Fatalf("%s: status=%d want %d, err=%v", request.URL.Path, response.status, status, err)
		}
		return response.body
	}
	approve := func(id uint64, authorized bool, status int) (grant keyActivationGrant) {
		t.Helper()
		request, err := http.NewRequest(http.MethodPost, listener.URL+prefix+"/key_activation/approve",
			strings.NewReader(fmt.Sprintf(`{"host_id":%d}`, id)))
		if err != nil {
			t.Fatal(err)
		}
		if authorized {
			request.Header.Set("Authorization", "Bearer synthetic-operator")
		}
		response := expect(request, status)
		if status == http.StatusOK && json.Unmarshal(response, &grant) != nil {
			t.Fatal("approval response missing")
		}
		return grant
	}
	requestProof := func(path, body string, key *ecdsa.PrivateKey, der []byte, nonce byte) *http.Request {
		t.Helper()
		return signedTestRequest(t, key, der, time.Now(), authority, prefix+path, body, [16]byte{nonce})
	}
	complete := func(path string, payload keyActivationRequest, key *ecdsa.PrivateKey, der []byte, nonce byte) *http.Request {
		t.Helper()
		payload.PublicKey = base64.StdEncoding.EncodeToString(der)
		body, err := json.Marshal(payload)
		if err != nil {
			t.Fatal(err)
		}
		return requestProof(path, string(body), key, der, nonce)
	}
	activate := func(grant keyActivationGrant, key *ecdsa.PrivateKey, der []byte, nonce byte) *http.Request {
		t.Helper()
		return complete("/key_activation/complete", keyActivationRequest{Authorization: grant.Authorization, Challenge: grant.Challenge}, key, der, nonce)
	}
	assertPending := func(id uint64) {
		t.Helper()
		var legacyRetained, unconsumed, noActiveKey bool
		err := db.QueryRowContext(ctx, `SELECT e.secret_digest IS NOT NULL,a.consumed_at IS NULL,
			NOT EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.operation_id=r.operation_id)
			FROM reservations r JOIN enrollment e USING(operation_id) JOIN device_key_activations a USING(operation_id)
			WHERE r.host_id=?`, id).Scan(&legacyRetained, &unconsumed, &noActiveKey)
		if err != nil || !legacyRetained || !unconsumed || !noActiveKey {
			t.Fatal("unsuccessful activation mutated credential or grant", err)
		}
	}

	approve(firstHost, false, http.StatusUnauthorized)
	approve(9000, true, http.StatusUnauthorized)
	first := approve(firstHost, true, http.StatusOK)
	pending, err := svc.issueCommand(ctx, bindings[firstHost], nil)
	if err != nil {
		t.Fatal("queue existing work:", err)
	}
	approve(firstHost, true, http.StatusConflict)
	expect(requestProof("/heartbeat", `{}`, key, der, 10), http.StatusUnauthorized)
	wrongChallenge := first
	wrongChallenge.Challenge = randomText()
	expect(activate(wrongChallenge, key, der, 11), http.StatusUnauthorized)
	noGrant := first
	noGrant.Authorization = legacy[firstHost].Secret
	expect(activate(noGrant, key, der, 12), http.StatusUnauthorized)
	expect(activate(first, otherKey, otherDER, 13), http.StatusUnauthorized)
	expect(activate(first, otherKey, der, 14), http.StatusUnauthorized)
	assertPending(firstHost)
	t.Log("Approval, current challenge, one-time authorization and approved key possession required")

	responses := make(chan reply, 8)
	var group sync.WaitGroup
	for i := range cap(responses) {
		request := activate(first, key, der, byte(20+i))
		group.Go(func() {
			response, err := call(request)
			if err != nil {
				t.Error("concurrent activation request failed:", err)
			}
			responses <- response
		})
	}
	group.Wait()
	close(responses)
	var accepted int
	for response := range responses {
		switch response.status {
		case http.StatusOK:
			accepted++
			var receipt keyActivationReceipt
			if json.Unmarshal(response.body, &receipt) != nil ||
				receipt.HostUUID != bindings[firstHost].UUID || receipt.KeyID != hex.EncodeToString(keyID[:]) {
				t.Fatal("activation response did not confirm the intended binding")
			}
		case http.StatusUnauthorized:
		default:
			t.Fatalf("unexpected activation status %d", response.status)
		}
	}
	if accepted != 1 {
		t.Fatalf("accepted %d concurrent activations; want 1", accepted)
	}
	expect(activate(first, key, der, 30), http.StatusUnauthorized)
	var report heartbeatResponse
	if err := json.Unmarshal(expect(requestProof("/heartbeat", `{}`, key, der, 31), http.StatusOK), &report); err != nil ||
		len(report.Commands) != 1 || report.Commands[0].UUID != pending.UUID {
		t.Fatal("new key did not retrieve the existing durable command")
	}
	legacyBody, _ := json.Marshal(deviceCredential{Device: legacy[firstHost].Device, Secret: legacy[firstHost].Secret})
	expect(httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/heartbeat", strings.NewReader(string(legacyBody))), http.StatusUnauthorized)
	var bindingIntact bool
	host := bindings[firstHost]
	err = db.QueryRowContext(ctx, `SELECT r.state='active' AND r.generation=? AND r.team_id=? AND r.proposed_uuid=UUID_TO_BIN(?)
		AND e.assignment_to=? AND e.secret_digest IS NULL AND t.uses=1
		AND a.approved_by=73 AND a.consumed_at IS NOT NULL AND a.authorization_digest=? AND a.challenge_digest=?
		AND k.key_id=? AND k.key_version=1 AND k.trust_level='supervised_limited' AND k.revoked_at IS NULL
		FROM reservations r JOIN enrollment e USING(operation_id) JOIN enrollment_tokens t ON t.digest=e.token_digest
		JOIN device_key_activations a USING(operation_id) JOIN device_signing_keys k USING(operation_id)
		WHERE r.host_id=?`, host.Generation, host.Team, host.UUID, legacy[firstHost].Device,
		digest(first.Authorization), digest(first.Challenge), keyID[:], host.ID).Scan(&bindingIntact)
	if err != nil || !bindingIntact {
		t.Fatal("lost authority, identity, enrollment or activation audit", err)
	}
	t.Log("1 of 8 concurrent activations committed; replay denied; signed heartbeat retrieved the original command; legacy credential denied")

	second := approve(secondHost, true, http.StatusOK)
	execute(`UPDATE device_key_activations a JOIN reservations r USING(operation_id)
		SET a.approved_at=UTC_TIMESTAMP(6)-INTERVAL 2 MINUTE,a.expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE
		WHERE r.host_id=?`, secondHost)
	expect(activate(second, key, der, 32), http.StatusUnauthorized)
	reissued := approve(secondHost, true, http.StatusOK)
	expect(activate(second, key, der, 33), http.StatusUnauthorized)
	expect(activate(reissued, key, der, 34), http.StatusConflict)
	assertPending(secondHost)
	t.Log("Expired grants refused and replaceable; duplicate key binding rolls back consumption and credential change")

	third := approve(thirdHost, true, http.StatusOK)
	moved := bindings[thirdHost]
	moved.Team, moved.Generation = 8, 2
	execute(`UPDATE reservations SET team_id=?,generation=? WHERE host_id=?`, moved.Team, moved.Generation, thirdHost)
	bindings[thirdHost] = moved
	expect(activate(third, otherKey, otherDER, 35), http.StatusUnauthorized)
	assertPending(thirdHost)
	t.Log("Approval from a prior team generation cannot activate after a transfer")

	recoverKey := func(id uint64, operator string, status int) (grant trustedEnrollmentGrant) {
		t.Helper()
		request, err := http.NewRequest(http.MethodPost, listener.URL+prefix+"/key_recovery/approve",
			strings.NewReader(fmt.Sprintf(`{"host_id":%d}`, id)))
		if err != nil {
			t.Fatal(err)
		}
		request.Header.Set("Authorization", "Bearer "+operator)
		if body := expect(request, status); status == http.StatusOK && json.Unmarshal(body, &grant) != nil {
			t.Fatal("recovery approval response missing")
		}
		return grant
	}
	recoveryProof := func(grant trustedEnrollmentGrant, localDevice string, key *ecdsa.PrivateKey, der []byte, nonce byte) *http.Request {
		t.Helper()
		return complete("/key_recovery/complete", keyActivationRequest{
			Authorization: grant.Authorization, Challenge: grant.Challenge,
			HostUUID: grant.HostUUID, EnrolledDeviceID: localDevice, Mode: "device_owner",
		}, key, der, nonce)
	}
	replacement, replacementDER, replacementID := newKey()
	approvedKeys[firstHost] = replacementID
	recoverKey(firstHost, "synthetic-operator", http.StatusUnauthorized)
	expect(requestProof("/heartbeat", `{}`, key, der, 40), http.StatusOK)
	recovery := recoverKey(firstHost, "synthetic-recovery-operator", http.StatusOK)
	recoverKey(firstHost, "synthetic-recovery-operator", http.StatusConflict)
	expect(requestProof("/heartbeat", `{}`, key, der, 41), http.StatusUnauthorized)
	execute(`UPDATE device_signing_keys SET revoked_at=NULL WHERE key_id=?`, keyID[:])
	expect(requestProof("/heartbeat", `{}`, key, der, 52), http.StatusUnauthorized)
	execute(`UPDATE device_signing_keys SET revoked_at=UTC_TIMESTAMP(6) WHERE key_id=?`, keyID[:])
	expect(requestProof("/heartbeat", `{}`, replacement, replacementDER, 42), http.StatusUnauthorized)
	expect(recoveryProof(recovery, legacy[firstHost].Device, key, der, 43), http.StatusUnauthorized)
	expect(recoveryProof(recovery, legacy[secondHost].Device, replacement, replacementDER, 53), http.StatusUnauthorized)
	expect(recoveryProof(recovery, legacy[firstHost].Device, replacement, replacementDER, 44), http.StatusOK)
	expect(recoveryProof(recovery, legacy[firstHost].Device, replacement, replacementDER, 45), http.StatusUnauthorized)
	confirmation := fmt.Sprintf(`{"host_uuid":%q}`, recovery.HostUUID)
	expect(requestProof("/key_recovery/confirm", confirmation, key, der, 46), http.StatusUnauthorized)
	expect(requestProof("/key_recovery/confirm", confirmation, replacement, replacementDER, 47), http.StatusOK)
	approvedKeys[firstHost] = keyID
	recoverKey(firstHost, "synthetic-recovery-operator", http.StatusConflict)
	if err := json.Unmarshal(expect(requestProof("/heartbeat", `{}`, replacement, replacementDER, 48), http.StatusOK), &report); err != nil ||
		len(report.Commands) != 1 || report.Commands[0].UUID != pending.UUID {
		t.Fatal("replacement key did not retrieve the existing command")
	}
	var versionsIntact bool
	err = db.QueryRowContext(ctx, `SELECT old.key_version=1 AND old.revoked_at IS NOT NULL
		AND new.key_version=2 AND new.revoked_at IS NULL AND a.previous_key_version=1
		AND a.approved_by=83 AND a.consumed_at IS NOT NULL AND t.uses=1
		AND r.generation=? AND r.team_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND e.assignment_to=?
		FROM reservations r JOIN enrollment e USING(operation_id) JOIN enrollment_tokens t ON t.digest=e.token_digest
		JOIN device_key_recoveries a USING(operation_id)
		JOIN device_signing_keys old ON old.operation_id=r.operation_id AND old.key_id=?
		JOIN device_signing_keys new ON new.operation_id=r.operation_id AND new.key_id=?
		WHERE r.host_id=?`, host.Generation, host.Team, host.UUID, legacy[firstHost].Device,
		keyID[:], replacementID[:], firstHost).Scan(&versionsIntact)
	if err != nil || !versionsIntact {
		t.Fatal("key recovery changed the enrollment or lost the revocation or approval audit:", err)
	}
	t.Log("Independent signed-key recovery revoked version 1 before proof, confirmed version 2 and preserved the original command and host")

	approvedKeys[thirdHost] = otherKeyID
	legacyRecovery := recoverKey(thirdHost, "synthetic-recovery-operator", http.StatusOK)
	legacyCredential := legacy[thirdHost]
	legacyBody, _ = json.Marshal(deviceCredential{Device: legacyCredential.Device, Secret: legacyCredential.Secret})
	pollThird := func(status int) {
		t.Helper()
		expect(httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/heartbeat", strings.NewReader(string(legacyBody))), status)
	}
	pollThird(http.StatusUnauthorized)
	// A mismatched restore of the old digest cannot enable legacy access while the
	// authoritative recovery ledger is still present.
	execute(`UPDATE enrollment e JOIN reservations r USING(operation_id) SET e.secret_digest=? WHERE r.host_id=?`,
		digest(legacyCredential.Secret), thirdHost)
	pollThird(http.StatusUnauthorized)
	expect(activate(third, otherKey, otherDER, 49), http.StatusUnauthorized)
	execute(`UPDATE device_key_recoveries a JOIN reservations r USING(operation_id)
		SET a.approved_at=UTC_TIMESTAMP(6)-INTERVAL 2 MINUTE,a.expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 MINUTE
		WHERE r.host_id=?`, thirdHost)
	expect(recoveryProof(legacyRecovery, legacyCredential.Device, otherKey, otherDER, 50), http.StatusUnauthorized)
	pollThird(http.StatusUnauthorized)
	reissuedRecovery := recoverKey(thirdHost, "synthetic-recovery-operator", http.StatusOK)
	expect(recoveryProof(reissuedRecovery, legacyCredential.Device, otherKey, otherDER, 51), http.StatusOK)
	pollThird(http.StatusUnauthorized)
	t.Log("Legacy recovery fenced the retired digest before proof, denied a mismatched restore, and renewed an expired approval without reopening legacy access")
}
