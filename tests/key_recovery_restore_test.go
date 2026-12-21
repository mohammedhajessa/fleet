// Installed only in a disposable export using Fleet's pinned MySQL driver.
package android

import (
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
	"errors"
	"fmt"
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
)

func TestKeyRecoveryAcrossFullCustomRestore(t *testing.T) {
	sourceDB, restoreDB := os.Getenv("FIXTURE_DATABASE"), os.Getenv("FIXTURE_RESTORE_DATABASE")
	if sourceDB == "" || restoreDB == "" {
		t.Skip("two disposable schemas not provided")
	}
	if !strings.HasPrefix(sourceDB, "dpc_restore_source_") || !strings.HasPrefix(restoreDB, "dpc_restore_target_") {
		t.Fatal("expected scoped disposable restore schemas")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 30*time.Second)
	defer cancel()
	open := func(name, user, password string) (*sql.DB, *mysql.Config) {
		t.Helper()
		if user == "" || password == "" {
			t.Fatal("missing disposable schema credentials")
		}
		cfg := mysql.NewConfig()
		cfg.User, cfg.Passwd = user, password
		cfg.Net, cfg.Addr, cfg.DBName = "unix", "/var/run/mysqld/mysqld.sock", name
		db, err := sql.Open("mysql", cfg.FormatDSN())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = db.Close() })
		return db, cfg
	}
	source, sourceConfig := open(sourceDB, os.Getenv("FIXTURE_USER"), os.Getenv("FIXTURE_PASSWORD"))
	restored, restoreConfig := open(restoreDB, os.Getenv("FIXTURE_RESTORE_USER"), os.Getenv("FIXTURE_RESTORE_PASSWORD"))
	mysqlTool := func(cfg *mysql.Config, tool string, input []byte, args ...string) []byte {
		t.Helper()
		cmd := exec.CommandContext(ctx, tool, append([]string{"--socket=" + cfg.Addr, "--user=" + cfg.User}, args...)...)
		cmd.Env = append(os.Environ(), "MYSQL_PWD="+cfg.Passwd)
		cmd.Stdin = bytes.NewReader(input)
		output, err := cmd.Output()
		if err != nil {
			t.Fatalf("%s: %v", tool, err)
		}
		return output
	}

	bindings := make(map[uint64]contracts.Host)
	service := Service{
		DB: source, Server: "https://restore.fixture.invalid",
		Verify: func(_ context.Context, h contracts.Host) error {
			if bindings[h.ID] != h {
				return contracts.ErrDenied
			}
			return nil
		},
	}
	enroll := func(id uint64, device string) *Response {
		t.Helper()
		service.Ensure = func(_ context.Context, _ string, h contracts.Host, _ Inventory) (contracts.Host, error) {
			h.ID = id
			bindings[id] = h
			return h, nil
		}
		if _, err := source.ExecContext(ctx, `INSERT INTO enrollment_tokens (digest,team_id,max_uses) VALUES (?,7,1)`, digest(device)); err != nil {
			t.Fatal(err)
		}
		result, err := service.Enroll(ctx, Request{Token: device, Device: device, Assignment: device, Mode: "device_owner"})
		if err != nil {
			t.Fatal(err)
		}
		return result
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
	const legacyID, signedID, controlID = 8601, 8602, 8603
	legacy := enroll(legacyID, "restore-legacy")
	signed := enroll(signedID, "restore-signed")
	control := enroll(controlID, "restore-control")
	oldKey, oldDER, oldKeyID := newKey()
	bind := func() error {
		tx, err := source.BeginTx(ctx, nil)
		if err != nil {
			return err
		}
		defer tx.Rollback()
		var operation string
		if err := tx.QueryRowContext(ctx, `SELECT operation_id FROM reservations WHERE host_id=?`, signedID).Scan(&operation); err != nil {
			return err
		}
		if err := bindFirstDeviceKey(ctx, tx, operation, oldDER, requestProof{keyID: oldKeyID[:]}); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `UPDATE enrollment SET secret_digest=NULL WHERE operation_id=?`, operation); err != nil {
			return err
		}
		return tx.Commit()
	}
	if err := bind(); err != nil {
		t.Fatal(err)
	}
	listen := func(svc Service) *httptest.Server {
		t.Helper()
		handler := Handler{
			Service: svc, APK: []byte("fixture"),
			BootstrapTeam:  func(*http.Request, string) (uint64, error) { return 0, contracts.ErrDenied },
			AuthorizeWrite: func(*http.Request, uint64) (contracts.Host, error) { return contracts.Host{}, contracts.ErrDenied },
			AuthorizeKeyRecovery: func(*http.Request, uint64) (DeviceKeyApproval, error) {
				return DeviceKeyApproval{}, contracts.ErrDenied
			},
		}
		mux := http.NewServeMux()
		if err := handler.Register(ctx, mux); err != nil {
			t.Fatal(err)
		}
		listener := httptest.NewTLSServer(mux)
		t.Cleanup(listener.Close)
		return listener
	}
	expect := func(listener *httptest.Server, request *http.Request, status int) {
		t.Helper()
		request.RequestURI = ""
		response, err := listener.Client().Do(request)
		if err != nil {
			t.Fatal(err)
		}
		defer response.Body.Close()
		if response.StatusCode != status {
			t.Fatalf("%s: status=%d want %d", request.URL.Path, response.StatusCode, status)
		}
	}
	credentialRequest := func(listener *httptest.Server, device *Response) *http.Request {
		t.Helper()
		body, err := json.Marshal(deviceCredential{Device: device.Device, Secret: device.Secret})
		if err != nil {
			t.Fatal(err)
		}
		return httptest.NewRequest(http.MethodPost, listener.URL+prefix+"/heartbeat", bytes.NewReader(body))
	}
	proofRequest := func(listener *httptest.Server, route, body string, key *ecdsa.PrivateKey, der []byte, nonce byte) *http.Request {
		t.Helper()
		return signedTestRequest(t, key, der, time.Now(), strings.TrimPrefix(listener.URL, "https://"), prefix+route, body, [16]byte{nonce})
	}
	active := listen(service)
	expect(active, credentialRequest(active, legacy), http.StatusOK)
	expect(active, proofRequest(active, "/heartbeat", `{}`, oldKey, oldDER, 1), http.StatusOK)
	expect(active, credentialRequest(active, control), http.StatusOK)
	backup := mysqlTool(sourceConfig, "mysqldump", nil, "--single-transaction", "--skip-comments", "--no-tablespaces",
		"--skip-triggers", "--skip-add-locks", "--skip-disable-keys", "--hex-blob", "--set-gtid-purged=OFF", sourceConfig.DBName)
	if len(backup) == 0 {
		t.Fatal("empty pre-recovery snapshot")
	}
	snapshotDigest := sha256.Sum256(backup)

	for _, item := range []struct {
		id     uint64
		device string
	}{{legacyID, legacy.Device}, {signedID, signed.Device}} {
		key, der, keyID := newKey()
		host := bindings[item.id]
		grant, err := service.approveDeviceKeyRecovery(ctx, DeviceKeyApproval{Host: host, ActorID: 83, KeyID: keyID})
		if err != nil {
			t.Fatal(err)
		}
		body, err := json.Marshal(keyActivationRequest{
			Authorization: grant.Authorization, Challenge: grant.Challenge, PublicKey: base64.StdEncoding.EncodeToString(der),
			HostUUID: host.UUID, EnrolledDeviceID: item.device, Mode: "device_owner",
		})
		if err != nil {
			t.Fatal(err)
		}
		expect(active, proofRequest(active, "/key_recovery/complete", string(body), key, der, byte(item.id)), http.StatusOK)
	}
	active.Close()
	evidence, err := captureFixtureRecoveryHistory(ctx, source, snapshotDigest)
	if err != nil || len(evidence.Recoveries) != 2 {
		t.Fatalf("capture independent revocation evidence: %v", err)
	}
	retained, err := json.Marshal(evidence)
	if err != nil {
		t.Fatal(err)
	}
	checkpointDigest := sha256.Sum256(retained)
	evidencePath := filepath.Join(t.TempDir(), "post-recovery.json")
	if err := os.WriteFile(evidencePath, retained, 0600); err != nil {
		t.Fatal(err)
	}
	mysqlTool(restoreConfig, "mysql", backup, restoreConfig.DBName)
	var rolledBack bool
	err = restored.QueryRowContext(ctx, `SELECT
		(SELECT COUNT(*) FROM device_key_recoveries)=0
		AND (SELECT COUNT(*) FROM enrollment WHERE secret_digest IS NOT NULL)=2
		AND (SELECT COUNT(*) FROM device_signing_keys WHERE revoked_at IS NULL AND key_id=?)=1
		AND (SELECT COUNT(*) FROM device_signing_keys)=1`, oldKeyID[:]).Scan(&rolledBack)
	if err != nil || !rolledBack {
		t.Fatalf("pre-recovery data was not restored: %v", err)
	}
	t.Log("Full Custom dump restored into a separate schema: old legacy digest and active signing key returned; recovery ledger was empty")

	restoredService := service
	restoredService.DB = restored
	resume := func(path string) (*httptest.Server, error) {
		if err := reconcileFixtureRecoveryHistory(ctx, restored, path, snapshotDigest, checkpointDigest); err != nil {
			return nil, err
		}
		return listen(restoredService), nil
	}
	if listener, err := resume(filepath.Join(t.TempDir(), "missing.json")); err == nil || listener != nil {
		t.Fatal("restored service started without retained evidence")
	}
	tampered := filepath.Join(t.TempDir(), "tampered.json")
	if err := os.WriteFile(tampered, append(bytes.Clone(retained), ' '), 0600); err != nil {
		t.Fatal(err)
	}
	if listener, err := resume(tampered); err == nil || listener != nil {
		t.Fatal("restored service started with altered evidence")
	}
	// Force one retained row to disagree with the restored binding. The other
	// row must not survive the failed reconciliation transaction.
	if _, err := restored.ExecContext(ctx, `UPDATE reservations SET generation=2 WHERE host_id=?`, signedID); err != nil {
		t.Fatal(err)
	}
	if listener, err := resume(evidencePath); err == nil || listener != nil {
		t.Fatal("restored service started with a mismatched scope")
	}
	var rows int
	if err := restored.QueryRowContext(ctx, `SELECT COUNT(*) FROM device_key_recoveries`).Scan(&rows); err != nil || rows != 0 {
		t.Fatalf("failed reconciliation committed part of the evidence: rows=%d err=%v", rows, err)
	}
	if _, err := restored.ExecContext(ctx, `UPDATE reservations SET generation=1 WHERE host_id=?`, signedID); err != nil {
		t.Fatal(err)
	}
	if err := reconcileFixtureRecoveryHistory(ctx, restored, evidencePath, snapshotDigest, checkpointDigest); err != nil {
		t.Fatal(err)
	}
	started, err := resume(evidencePath)
	if err != nil {
		t.Fatalf("reconciling the exact same evidence was not idempotent: %v", err)
	}
	expect(started, credentialRequest(started, legacy), http.StatusUnauthorized)
	expect(started, proofRequest(started, "/heartbeat", `{}`, oldKey, oldDER, 2), http.StatusUnauthorized)
	expect(started, credentialRequest(started, control), http.StatusOK)
	t.Log("Missing, altered and wrong-scope evidence kept the listener offline; verified reconciliation denied both restored credentials and preserved unrelated access")
}

type fixtureRecoveryHistory struct {
	Snapshot   [32]byte
	Recoveries []fixtureRecoveryRecord
}

type fixtureRecoveryRecord struct {
	Operation, AuthorizationDigest, ChallengeDigest, ApprovedKeyID []byte
	HostUUID, ApprovedAt, ExpiresAt, ConsumedAt                    string
	HostID, Team, Generation, PreviousKeyVersion, Actor            uint64
}

func captureFixtureRecoveryHistory(ctx context.Context, db *sql.DB, snapshot [32]byte) (fixtureRecoveryHistory, error) {
	history := fixtureRecoveryHistory{Snapshot: snapshot}
	rows, err := db.QueryContext(ctx, `SELECT a.operation_id,a.authorization_digest,a.challenge_digest,a.approved_key_id,
		BIN_TO_UUID(r.proposed_uuid),a.approved_at,a.expires_at,a.consumed_at,
		r.host_id,r.team_id,a.generation,a.previous_key_version,a.approved_by
		FROM device_key_recoveries a JOIN reservations r USING(operation_id)
		ORDER BY r.host_id,a.approved_at,a.authorization_digest`)
	if err != nil {
		return history, err
	}
	defer rows.Close()
	for rows.Next() {
		var item fixtureRecoveryRecord
		var consumedAt sql.NullString
		if err := rows.Scan(&item.Operation, &item.AuthorizationDigest, &item.ChallengeDigest, &item.ApprovedKeyID,
			&item.HostUUID, &item.ApprovedAt, &item.ExpiresAt, &consumedAt,
			&item.HostID, &item.Team, &item.Generation, &item.PreviousKeyVersion, &item.Actor); err != nil {
			return history, err
		}
		item.ConsumedAt = consumedAt.String
		history.Recoveries = append(history.Recoveries, item)
	}
	return history, rows.Err()
}

// Fixture-only offline reconciliation. The expected digests are retained
// independently of the SQL dump and evidence file. Only completed recoveries
// can be imported, so replaying the evidence cannot reissue an approval.
func reconcileFixtureRecoveryHistory(ctx context.Context, db *sql.DB, path string, snapshot, checkpoint [32]byte) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if sha256.Sum256(data) != checkpoint {
		return errors.New("revocation evidence checksum mismatch")
	}
	var history fixtureRecoveryHistory
	if err := json.Unmarshal(data, &history); err != nil {
		return err
	}
	if history.Snapshot != snapshot || len(history.Recoveries) == 0 {
		return errors.New("revocation evidence does not cover the restored snapshot")
	}
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, item := range history.Recoveries {
		if item.ConsumedAt == "" {
			return errors.New("unconsumed recovery cannot be imported by the completed-only fixture")
		}
		if err := applyFixtureRecoveryRecord(ctx, tx, item); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func applyFixtureRecoveryRecord(ctx context.Context, tx *sql.Tx, item fixtureRecoveryRecord) error {
	var operation []byte
	if err := tx.QueryRowContext(ctx, `SELECT r.operation_id FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.team_id=? AND r.generation=? AND r.proposed_uuid=UUID_TO_BIN(?)
		AND r.state='active' AND NOT e.released FOR UPDATE`, item.HostID, item.Team, item.Generation, item.HostUUID).Scan(&operation); err != nil {
		return fmt.Errorf("restored enrollment scope mismatch: %w", err)
	}
	if !bytes.Equal(operation, item.Operation) {
		return errors.New("restored enrollment operation mismatch")
	}
	var consumedAt any = item.ConsumedAt
	if item.ConsumedAt == "" {
		// The approved-but-uncompleted fixture must restore a fenced
		// enrollment at the exact pre-approval key version.
		var matches bool
		if err := tx.QueryRowContext(ctx, `SELECT COALESCE(MAX(key_version),0)=?
			AND NOT EXISTS (SELECT 1 FROM device_signing_keys WHERE key_id=?)
			FROM device_signing_keys WHERE operation_id=?`,
			item.PreviousKeyVersion, item.ApprovedKeyID, operation).Scan(&matches); err != nil {
			return err
		}
		if !matches {
			return errors.New("restored key lineage conflicts with uncompleted recovery")
		}
		consumedAt = nil
	}
	values := []any{item.AuthorizationDigest, operation, item.ChallengeDigest, item.ApprovedKeyID, item.Generation,
		item.PreviousKeyVersion, item.Actor, item.ApprovedAt, item.ExpiresAt, consumedAt}
	if _, err := tx.ExecContext(ctx, `INSERT INTO device_key_recoveries
		(authorization_digest,operation_id,challenge_digest,approved_key_id,generation,previous_key_version,approved_by,approved_at,expires_at,consumed_at)
		VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE authorization_digest=authorization_digest`, values...); err != nil {
		return err
	}
	var exact bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_key_recoveries WHERE authorization_digest=?
		AND operation_id=? AND challenge_digest=? AND approved_key_id=? AND generation=? AND previous_key_version=?
		AND approved_by=? AND approved_at=? AND expires_at=? AND consumed_at <=> ?)`, values...).Scan(&exact); err != nil {
		return err
	}
	if !exact {
		return errors.New("restored history conflicts with independently retained evidence")
	}
	if _, err := tx.ExecContext(ctx, `UPDATE enrollment SET secret_digest=NULL
		WHERE operation_id=? AND secret_digest IS NOT NULL`, operation); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `UPDATE device_signing_keys SET revoked_at=GREATEST(activated_at,?)
		WHERE operation_id=? AND key_version<=? AND revoked_at IS NULL`, item.ApprovedAt, operation, item.PreviousKeyVersion)
	return err
}
