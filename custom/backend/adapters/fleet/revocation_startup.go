//go:build fleetembedded

package fleet

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"time"

	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
)

// CheckDPCRevocationStartup is called before Fleet binds its listener. Both
// settings belong to the trusted startup configuration, outside the restored
// database/files. Once configured, a missing or stale input blocks startup.
func CheckDPCRevocationStartup(ctx context.Context, db *sql.DB) error {
	path := os.Getenv("FLEET_DPC_REVOCATION_RECORD")
	pin := os.Getenv("FLEET_DPC_REVOCATION_RECORD_SHA256")
	if path == "" && pin == "" {
		return nil
	}
	pinned, err := hex.DecodeString(pin)
	if path == "" || err != nil || len(pinned) != sha256.Size || db == nil {
		return errors.New("incomplete protected revocation startup configuration")
	}

	const recordPrefix = "v1:"
	const recordSize = len(recordPrefix) + sha256.Size*2 + 1
	file, err := os.Stat(path)
	if err != nil || !file.Mode().IsRegular() {
		return errors.New("protected revocation record unavailable")
	}
	f, err := os.Open(path)
	if err != nil {
		return errors.New("protected revocation record unavailable")
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, int64(recordSize+1)))
	if err != nil || len(raw) != recordSize || !bytes.HasPrefix(raw, []byte(recordPrefix)) || raw[len(raw)-1] != '\n' {
		return errors.New("invalid protected revocation record")
	}
	recordDigest := sha256.Sum256(raw)
	if !bytes.Equal(recordDigest[:], pinned) {
		return errors.New("protected revocation record digest mismatch")
	}
	expected, err := hex.DecodeString(string(raw[len(recordPrefix) : len(raw)-1]))
	if err != nil {
		return errors.New("invalid protected revocation state digest")
	}

	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	state, err := custom.RevocationStateDigest(ctx, db)
	if err != nil {
		return errors.New("protected revocation state could not be verified")
	}
	if !bytes.Equal(state[:], expected) {
		return errors.New("database revocation state does not match the protected record")
	}
	return nil
}
