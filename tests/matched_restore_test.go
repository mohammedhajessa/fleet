// Installed alongside key_recovery_restore_test.go in the disposable fixture.
package android

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
)

type matchedFixtureCheckpoint struct {
	History         fixtureRecoveryHistory
	Keys            []matchedFixtureKey
	Rotations       []matchedFixtureRotation
	PendingRecovery *fixtureRecoveryRecord
}

type matchedFixtureHead struct {
	Digest          [32]byte
	RotationVersion uint64
	RotationKeyID   []byte
}

// The harness mounts the operator-held current record read-only, outside
// the rollback set containing the dump, checkpoint and its stored witness.
const matchedFixtureCurrentPath = "/run/fleet-restore-current/current.json"

type matchedFixtureCurrent struct {
	Dump [32]byte
	Head matchedFixtureHead
}

func readMatchedFixtureCurrent(dump [32]byte, stored matchedFixtureHead) (matchedFixtureHead, error) {
	raw, err := os.ReadFile(matchedFixtureCurrentPath)
	if err != nil {
		return matchedFixtureHead{}, fmt.Errorf("protected current record unavailable: %w", err)
	}
	var current matchedFixtureCurrent
	if err := json.Unmarshal(raw, &current); err != nil || current.Dump == ([32]byte{}) {
		return matchedFixtureHead{}, errors.New("invalid protected current record")
	}
	if current.Dump != dump {
		return matchedFixtureHead{}, errors.New("protected current record does not match the paired dump")
	}
	head := current.Head
	if stored.Digest != head.Digest || stored.RotationVersion != head.RotationVersion ||
		!bytes.Equal(stored.RotationKeyID, head.RotationKeyID) {
		return matchedFixtureHead{}, errors.New("stored witness does not match the protected current record")
	}
	return head, nil
}

type matchedFixtureKey struct {
	DER       []byte
	Activated string
	RevokedAt *string
}

type matchedFixtureRotation struct {
	Host                                                                             contracts.Host
	Operation, PreviousKeyID, ReplacementKeyID, AuthorizationDigest, ChallengeDigest []byte
	PreviousVersion                                                                  uint64
	AuthorizedAt, ExpiresAt, ConsumedAt, RevokedAt                                   string
	Key                                                                              matchedFixtureKey
}

func captureMatchedRotations(ctx context.Context, db *sql.DB) ([]matchedFixtureRotation, error) {
	rows, err := db.QueryContext(ctx, `SELECT r.host_id,BIN_TO_UUID(r.proposed_uuid),r.team_id,a.generation,
		a.operation_id,a.previous_key_id,a.replacement_key_id,a.authorization_digest,a.challenge_digest,
		a.previous_key_version,a.authorized_at,a.expires_at,a.consumed_at,previous.revoked_at,
		replacement.public_key_der,replacement.activated_at,replacement.revoked_at
		FROM device_key_rotations a JOIN reservations r USING(operation_id)
		JOIN device_signing_keys previous ON previous.key_id=a.previous_key_id
			AND previous.operation_id=a.operation_id AND previous.key_version=a.previous_key_version
		JOIN device_signing_keys replacement ON replacement.key_id=a.replacement_key_id
			AND replacement.operation_id=a.operation_id AND replacement.key_version=a.previous_key_version+1
		WHERE a.consumed_at IS NOT NULL AND previous.revoked_at IS NOT NULL
			AND replacement.trust_level='supervised_limited'
		ORDER BY r.host_id,a.previous_key_version`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var rotations []matchedFixtureRotation
	for rows.Next() {
		var item matchedFixtureRotation
		if err := rows.Scan(&item.Host.ID, &item.Host.UUID, &item.Host.Team, &item.Host.Generation,
			&item.Operation, &item.PreviousKeyID, &item.ReplacementKeyID, &item.AuthorizationDigest, &item.ChallengeDigest,
			&item.PreviousVersion, &item.AuthorizedAt, &item.ExpiresAt, &item.ConsumedAt, &item.RevokedAt,
			&item.Key.DER, &item.Key.Activated, &item.Key.RevokedAt); err != nil {
			return nil, err
		}
		rotations = append(rotations, item)
	}
	return rotations, rows.Err()
}

// TestMatchedRestoreCheckpoint runs outside the Fleet listener. The harness
// creates the restored listener only after this test succeeds.
func TestMatchedRestoreCheckpoint(t *testing.T) {
	role := os.Getenv("FIXTURE_MATCHED_RESTORE_ROLE")
	if role == "" {
		t.Skip("disposable matched restore not configured")
	}
	if role != "source" && role != "target" && role != "publisher" {
		t.Fatal("invalid fixture role")
	}
	ctx, cancel := context.WithTimeout(t.Context(), 15*time.Second)
	defer cancel()
	expectedHost := "fleet-p404-matched-" + role
	if role == "publisher" {
		expectedHost = "fleet-p404-custody-mysql"
	}
	open := func(schema, userEnv, passwordEnv string) *sql.DB {
		t.Helper()
		cfg := mysql.NewConfig()
		cfg.Net, cfg.Addr, cfg.DBName = "unix", "/var/run/mysqld/mysqld.sock", schema
		cfg.User, cfg.Passwd = os.Getenv(userEnv), os.Getenv(passwordEnv)
		if cfg.User == "" || cfg.Passwd == "" {
			t.Fatal("missing disposable database account")
		}
		db, err := sql.Open("mysql", cfg.FormatDSN())
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { _ = db.Close() })
		var server string
		if err := db.QueryRowContext(ctx, `SELECT @@hostname`).Scan(&server); err != nil || server != expectedHost {
			t.Fatal("refusing database outside the disposable fixture")
		}
		return db
	}
	if role == "publisher" {
		reader := open("fleet_custom", "FIXTURE_REVOCATION_READER", "FIXTURE_REVOCATION_READER_PASSWORD")
		printFixtureRevocationRecord(t, ctx, reader)
		return
	}
	core := open("fleet_status_core", "FIXTURE_CORE_READER", "FIXTURE_CORE_READER_PASSWORD")
	custom := open("fleet_status_custom", "FIXTURE_CUSTOM_APP", "FIXTURE_CUSTOM_APP_PASSWORD")
	verifyNative := func(ctx context.Context, host contracts.Host) error {
		var count int
		err := core.QueryRowContext(ctx, `SELECT COUNT(*) FROM hosts
			WHERE id=? AND uuid=? AND COALESCE(team_id,0)=? AND platform='android' AND platform_like='fleet-dpc'
			AND node_key IS NULL AND orbit_node_key IS NULL AND osquery_host_id IS NULL`,
			host.ID, host.UUID, host.Team).Scan(&count)
		if err != nil {
			return err
		}
		if count != 1 {
			return errors.New("restored native binding does not match checkpoint")
		}
		return nil
	}
	var input struct {
		Dump                   [32]byte
		Head                   matchedFixtureHead
		Evidence               []byte
		CaptureRevocationState bool
		Replace                []struct {
			Host         contracts.Host
			Device       string
			Public       []byte
			Operator     uint64
			ApprovalOnly bool
		}
	}
	if err := json.NewDecoder(io.LimitReader(os.Stdin, 64<<10)).Decode(&input); err != nil || input.Dump == ([32]byte{}) {
		t.Fatal("invalid fixture request")
	}
	if role == "source" {
		if input.CaptureRevocationState {
			printFixtureRevocationRecord(t, ctx, custom)
			return
		}
		svc := Service{DB: custom, Verify: verifyNative}
		for _, replacement := range input.Replace {
			fingerprint := sha256.Sum256(replacement.Public)
			grant, err := svc.approveDeviceKeyRecovery(ctx, DeviceKeyApproval{
				Host: replacement.Host, ActorID: replacement.Operator, KeyID: fingerprint,
			})
			if err != nil {
				t.Fatal(err)
			}
			if replacement.ApprovalOnly {
				continue
			}
			// A synthetic approval and software key were selected by this
			// fixture. The restored Fleet listener exercises real wire proof.
			request := keyActivationRequest{Authorization: grant.Authorization, Challenge: grant.Challenge,
				HostUUID: replacement.Host.UUID, EnrolledDeviceID: replacement.Device, Mode: "device_owner"}
			receipt, err := svc.completeDeviceKeyRecovery(ctx, request, replacement.Public, requestProof{
				keyID: fingerprint[:], expires: time.Now().Add(time.Minute),
			})
			if err != nil || receipt.HostUUID != replacement.Host.UUID {
				t.Fatal("source recovery did not preserve the binding", err)
			}
		}
		history, err := captureFixtureRecoveryHistory(ctx, custom, input.Dump)
		if err != nil {
			t.Fatal(err)
		}
		checkpoint := matchedFixtureCheckpoint{History: fixtureRecoveryHistory{Snapshot: history.Snapshot}}
		for _, item := range history.Recoveries {
			if item.ConsumedAt == "" {
				if checkpoint.PendingRecovery != nil {
					t.Fatal("expected only one uncompleted source recovery")
				}
				checkpoint.PendingRecovery = &item
				continue
			}
			var key matchedFixtureKey
			if err := custom.QueryRowContext(ctx, `SELECT public_key_der,activated_at FROM device_signing_keys
				WHERE key_id=? AND operation_id=? AND key_version=? AND revoked_at IS NULL AND trust_level='supervised_limited'`,
				item.ApprovedKeyID, item.Operation, item.PreviousKeyVersion+1).Scan(&key.DER, &key.Activated); err != nil {
				t.Fatal(err)
			}
			checkpoint.History.Recoveries = append(checkpoint.History.Recoveries, item)
			checkpoint.Keys = append(checkpoint.Keys, key)
		}
		if len(checkpoint.History.Recoveries) != 2 || checkpoint.PendingRecovery == nil {
			t.Fatal("expected two completed source recoveries and one uncompleted approval")
		}
		checkpoint.Rotations, err = captureMatchedRotations(ctx, custom)
		if err != nil {
			t.Fatal(err)
		}
		data, err := json.Marshal(checkpoint)
		if err != nil {
			t.Fatal(err)
		}
		fmt.Printf("MATCHED_FIXTURE_EVIDENCE %s\n", data)
		return
	}
	head, err := readMatchedFixtureCurrent(input.Dump, input.Head)
	if err != nil {
		t.Fatal(err)
	}
	if err := reconcileMatchedFixture(ctx, custom, verifyNative, input.Evidence, input.Dump, head); err != nil {
		t.Fatal(err)
	}
}

func printFixtureRevocationRecord(t *testing.T, ctx context.Context, db *sql.DB) {
	t.Helper()
	state, err := RevocationStateDigest(ctx, db)
	if err != nil {
		t.Fatal(err)
	}
	fmt.Printf("MATCHED_FIXTURE_EVIDENCE v1:%x\n", state)
}

func reconcileMatchedFixture(
	ctx context.Context,
	custom *sql.DB,
	verifyNative func(context.Context, contracts.Host) error,
	evidence []byte,
	dump [32]byte,
	head matchedFixtureHead,
) error {
	if head.Digest == ([32]byte{}) || head.RotationVersion < 2 || len(head.RotationKeyID) != 32 {
		return errors.New("missing independently retained rotation head")
	}
	if sha256.Sum256(evidence) != head.Digest {
		return errors.New("revocation checkpoint checksum mismatch")
	}
	var checkpoint matchedFixtureCheckpoint
	if err := json.Unmarshal(evidence, &checkpoint); err != nil ||
		checkpoint.History.Snapshot != dump || len(checkpoint.History.Recoveries) != 2 || len(checkpoint.Keys) != 2 {
		return errors.New("revocation checkpoint does not cover the paired dump")
	}
	if err := verifyMatchedRotationHistory(checkpoint.Rotations, head); err != nil {
		return err
	}
	pending := checkpoint.PendingRecovery
	if pending == nil || pending.HostID == 0 || pending.ConsumedAt != "" {
		return errors.New("revocation checkpoint lacks the uncompleted recovery approval")
	}
	tx, err := custom.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for i, item := range checkpoint.History.Recoveries {
		if err := verifyNative(ctx, contracts.Host{ID: item.HostID, UUID: item.HostUUID, Team: item.Team, Generation: item.Generation}); err != nil {
			return err
		}
		key := checkpoint.Keys[i]
		fingerprint := sha256.Sum256(key.DER)
		if item.ConsumedAt == "" || key.RevokedAt != nil || !bytes.Equal(fingerprint[:], item.ApprovedKeyID) || item.PreviousKeyVersion == ^uint64(0) {
			return errors.New("replacement key does not match completed approval")
		}
		if err := applyFixtureRecoveryRecord(ctx, tx, item); err != nil {
			return err
		}
		if err := applyMatchedKey(ctx, tx, item.ApprovedKeyID, item.Operation, item.PreviousKeyVersion+1, key); err != nil {
			return err
		}
	}
	if err := verifyNative(ctx, checkpoint.Rotations[0].Host); err != nil {
		return err
	}
	for _, rotation := range checkpoint.Rotations {
		if err := applyMatchedRotation(ctx, tx, rotation); err != nil {
			return err
		}
	}
	if err := verifyNative(ctx, contracts.Host{ID: pending.HostID, UUID: pending.HostUUID, Team: pending.Team, Generation: pending.Generation}); err != nil {
		return err
	}
	// Import the approval and its revocation together. A replacement becomes
	// active only upon proof through the normal recovery completion path.
	if err := applyFixtureRecoveryRecord(ctx, tx, *pending); err != nil {
		return err
	}
	return tx.Commit()
}

func verifyMatchedRotationHistory(rotations []matchedFixtureRotation, head matchedFixtureHead) error {
	if len(rotations) == 0 {
		return errors.New("revocation checkpoint lacks rotation history")
	}
	last := rotations[len(rotations)-1]
	if last.PreviousVersion != head.RotationVersion-1 || !bytes.Equal(last.ReplacementKeyID, head.RotationKeyID) ||
		last.Key.RevokedAt != nil {
		return errors.New("revocation checkpoint does not reach the independently retained rotation head")
	}
	// This fixture starts from version 1 and rotates a single binding.
	if uint64(len(rotations)) != head.RotationVersion-1 {
		return errors.New("revocation checkpoint has incomplete rotation history")
	}
	for i, item := range rotations {
		if item.PreviousVersion != uint64(i)+1 || item.Host.ID == 0 || item.Host != last.Host ||
			!bytes.Equal(item.Operation, last.Operation) || item.ConsumedAt == "" || item.RevokedAt == "" {
			return errors.New("revocation checkpoint has disconnected rotation history")
		}
		if i > 0 {
			prior := rotations[i-1]
			if !bytes.Equal(prior.ReplacementKeyID, item.PreviousKeyID) ||
				prior.Key.RevokedAt == nil || *prior.Key.RevokedAt != item.RevokedAt {
				return errors.New("revocation checkpoint has disconnected rotation history")
			}
		}
	}
	return nil
}

func applyMatchedKey(ctx context.Context, tx *sql.Tx, id, operation []byte, version uint64, key matchedFixtureKey) error {
	values := []any{id, operation, version, key.DER, key.Activated, key.RevokedAt}
	if _, err := tx.ExecContext(ctx, `INSERT INTO device_signing_keys
		(key_id,operation_id,key_version,public_key_der,activated_at,revoked_at,trust_level)
		VALUES (?,?,?,?,?,?,'supervised_limited') ON DUPLICATE KEY UPDATE key_id=key_id`, values...); err != nil {
		return err
	}
	var exact bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_signing_keys WHERE key_id=?
		AND operation_id=? AND key_version=? AND public_key_der=? AND activated_at=?
		AND revoked_at <=> ? AND trust_level='supervised_limited')`, values...).Scan(&exact); err != nil {
		return err
	}
	if !exact {
		return errors.New("restored key conflicts with independently retained evidence")
	}
	return nil
}

func applyMatchedRotation(ctx context.Context, tx *sql.Tx, item matchedFixtureRotation) error {
	fingerprint := sha256.Sum256(item.Key.DER)
	if !bytes.Equal(fingerprint[:], item.ReplacementKeyID) || item.PreviousVersion == ^uint64(0) {
		return errors.New("replacement key does not match completed rotation")
	}
	host := item.Host
	var operation []byte
	if err := tx.QueryRowContext(ctx, `SELECT r.operation_id FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.team_id=? AND r.generation=? AND r.proposed_uuid=UUID_TO_BIN(?)
		AND r.state='active' AND NOT e.released AND e.secret_digest IS NULL FOR UPDATE`,
		host.ID, host.Team, host.Generation, host.UUID).Scan(&operation); err != nil {
		return fmt.Errorf("restored rotation scope mismatch: %w", err)
	}
	if !bytes.Equal(operation, item.Operation) {
		return errors.New("restored rotation operation mismatch")
	}
	var revoked sql.NullString
	if err := tx.QueryRowContext(ctx, `SELECT revoked_at FROM device_signing_keys WHERE key_id=?
		AND operation_id=? AND key_version=? AND trust_level='supervised_limited' FOR UPDATE`,
		item.PreviousKeyID, operation, item.PreviousVersion).Scan(&revoked); err != nil {
		return fmt.Errorf("restored predecessor key mismatch: %w", err)
	}
	if revoked.Valid && revoked.String != item.RevokedAt {
		return errors.New("restored predecessor revocation conflicts with completed rotation")
	}
	values := []any{item.PreviousKeyID, operation, host.Generation, item.PreviousVersion, item.ReplacementKeyID,
		item.AuthorizationDigest, item.ChallengeDigest, item.AuthorizedAt, item.ExpiresAt, item.ConsumedAt}
	if _, err := tx.ExecContext(ctx, `INSERT INTO device_key_rotations
		(previous_key_id,operation_id,generation,previous_key_version,replacement_key_id,
		authorization_digest,challenge_digest,authorized_at,expires_at,consumed_at)
		VALUES (?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE previous_key_id=previous_key_id`, values...); err != nil {
		return err
	}
	var exact bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM device_key_rotations WHERE previous_key_id=?
		AND operation_id=? AND generation=? AND previous_key_version=? AND replacement_key_id=?
		AND authorization_digest=? AND challenge_digest=? AND authorized_at=? AND expires_at=? AND consumed_at=?)`,
		values...).Scan(&exact); err != nil {
		return err
	}
	if !exact {
		return errors.New("restored rotation conflicts with independently retained evidence")
	}
	if !revoked.Valid {
		if err := changed(tx.ExecContext(ctx, `UPDATE device_signing_keys SET revoked_at=?
			WHERE key_id=? AND revoked_at IS NULL`, item.RevokedAt, item.PreviousKeyID)); err != nil {
			return err
		}
	}
	return applyMatchedKey(ctx, tx, item.ReplacementKeyID, operation, item.PreviousVersion+1, item.Key)
}
