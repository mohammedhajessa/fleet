//go:build fleetembedded

package fleet

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/authz"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
)

// An independently published lab decision authorizes a new, unassigned
// Device Owner enrollment. The request body cannot select the device or key.
func configuredTrustedEnrollment(authorize func(*http.Request) error) func(*http.Request) (custom.TrustedEnrollmentApproval, error) {
	path := os.Getenv("FLEET_DPC_LAB_ENROLLMENT_APPROVAL")
	pinPath := os.Getenv("FLEET_DPC_LAB_ENROLLMENT_APPROVAL_PIN_FILE")
	if path == "" || pinPath == "" {
		return nil
	}
	return func(r *http.Request) (custom.TrustedEnrollmentApproval, error) {
		var approval custom.TrustedEnrollmentApproval
		actor := authz.UserFromContext(r.Context())
		if actor == nil || authorize(r) != nil {
			return approval, contracts.ErrDenied
		}
		pin, err := readRecoveryFile(pinPath, sha256.Size*2+1)
		if err != nil {
			return approval, err
		}
		expected, err := hex.DecodeString(string(bytes.TrimSuffix(pin, []byte{'\n'})))
		if err != nil || len(expected) != sha256.Size {
			return approval, contracts.ErrDenied
		}
		data, err := readRecoveryFile(path, 4096)
		sum := sha256.Sum256(data)
		if err != nil || !bytes.Equal(sum[:], expected) {
			return approval, contracts.ErrDenied
		}
		var decision struct {
			Version    int       `json:"version"`
			Trust      string    `json:"trust"`
			ActorID    uint64    `json:"actor_id"`
			Device     string    `json:"enrollment_id"`
			Assignment string    `json:"assignment_to"`
			KeyID      string    `json:"key_id"`
			IssuedAt   time.Time `json:"issued_at"`
			ExpiresAt  time.Time `json:"expires_at"`
		}
		decoder := json.NewDecoder(bytes.NewReader(data))
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&decision); err != nil || decoder.Decode(new(any)) != io.EOF {
			return approval, contracts.ErrDenied
		}
		now := time.Now()
		if decision.Version != 1 || decision.Trust != "supervised_limited" || decision.ActorID != uint64(actor.ID) ||
			strings.TrimSpace(decision.Assignment) == "" || decision.IssuedAt.After(now) ||
			!decision.ExpiresAt.After(now) || decision.ExpiresAt.Sub(decision.IssuedAt) > 5*time.Minute {
			return approval, contracts.ErrDenied
		}
		keyID, err := hex.DecodeString(decision.KeyID)
		if err != nil || len(keyID) != sha256.Size || [32]byte(keyID) == ([32]byte{}) {
			return approval, contracts.ErrDenied
		}
		return custom.TrustedEnrollmentApproval{
			ActorID: decision.ActorID, Device: decision.Device, Assignment: decision.Assignment,
			Mode: "device_owner", KeyID: [32]byte(keyID),
			Inventory: custom.Inventory{Hostname: decision.Assignment},
		}, nil
	}
}
