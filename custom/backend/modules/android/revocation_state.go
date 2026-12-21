package android

import (
	"context"
	"crypto/sha256"
	"database/sql"
)

const revocationScope = `WITH affected AS (
	SELECT operation_id FROM device_key_recoveries
	UNION
	SELECT operation_id FROM device_key_rotations WHERE consumed_at IS NOT NULL
) `

// RevocationStateDigest fingerprints the committed recovery/rotation history
// and the credential state it fences. Read it on the quiesced source to
// publish a protected record or on the reconciled target to verify startup.
// The digest excludes unrelated enrollments, telemetry and command state.
func RevocationStateDigest(ctx context.Context, db *sql.DB) ([32]byte, error) {
	var out [32]byte
	tx, err := db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return out, err
	}
	defer tx.Rollback()

	hash := sha256.New()
	queries := []string{
		`SELECT JSON_ARRAY(HEX(authorization_digest),HEX(operation_id),HEX(challenge_digest),HEX(approved_key_id),
			generation,previous_key_version,approved_by,CAST(approved_at AS CHAR),CAST(expires_at AS CHAR),CAST(consumed_at AS CHAR))
			FROM device_key_recoveries ORDER BY authorization_digest`,
		`SELECT JSON_ARRAY(HEX(previous_key_id),HEX(operation_id),generation,previous_key_version,HEX(replacement_key_id),
			HEX(authorization_digest),HEX(challenge_digest),CAST(authorized_at AS CHAR),CAST(expires_at AS CHAR),CAST(consumed_at AS CHAR))
			FROM device_key_rotations WHERE consumed_at IS NOT NULL ORDER BY previous_key_id`,
		revocationScope + `SELECT JSON_ARRAY(HEX(r.operation_id),r.host_id,HEX(r.proposed_uuid),
			r.team_id,r.generation,r.state,e.released,HEX(e.secret_digest),HEX(e.device_identifier),e.management_mode)
			FROM affected a JOIN reservations r USING(operation_id) JOIN enrollment e USING(operation_id)
			ORDER BY r.operation_id`,
		revocationScope + `SELECT JSON_ARRAY(HEX(k.operation_id),k.key_version,HEX(k.key_id),HEX(k.public_key_der),
			k.trust_level,k.revoked_at IS NOT NULL)
			FROM affected a JOIN device_signing_keys k USING(operation_id) ORDER BY k.operation_id,k.key_version`,
	}
	hash.Write([]byte("fleet-dpc-revocation-state-v1\n"))
	for i, query := range queries {
		hash.Write([]byte{byte(i), '\n'})
		rows, err := tx.QueryContext(ctx, query)
		if err != nil {
			return out, err
		}
		for rows.Next() {
			var row []byte
			if err := rows.Scan(&row); err != nil {
				rows.Close()
				return out, err
			}
			hash.Write(row)
			hash.Write([]byte{'\n'})
		}
		rows.Close()
		if err := rows.Err(); err != nil {
			return out, err
		}
	}
	if err := tx.Commit(); err != nil {
		return out, err
	}
	copy(out[:], hash.Sum(nil))
	return out, nil
}
