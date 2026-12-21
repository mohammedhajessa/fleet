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
	"time"

	"github.com/fleetdm/fleet/v4/server/authz"
	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
	"github.com/google/uuid"
)

// A separately verified, operator-published decision authorizes one lab
// recovery. Fleet stores neither the replacement private key nor a bypass
// role; native user authentication and scoped host authorization still apply.
func configuredRecoveryPolicy(authorizeHost func(*http.Request, uint64) (contracts.Host, error)) (
	func(*http.Request, uint64) (custom.DeviceKeyApproval, error), error,
) {
	path := os.Getenv("FLEET_DPC_LAB_RECOVERY_APPROVAL")
	pin := os.Getenv("FLEET_DPC_LAB_RECOVERY_APPROVAL_SHA256")
	pinPath := os.Getenv("FLEET_DPC_LAB_RECOVERY_APPROVAL_PIN_FILE")
	if path == "" && pin == "" && pinPath == "" {
		return nil, nil
	}
	if path == "" || (pin == "") == (pinPath == "") {
		return nil, contracts.ErrDenied
	}
	load := func() (custom.DeviceKeyApproval, error) {
		if pinPath == "" {
			return readRecoveryDecision(path, []byte(pin))
		}
		// The operator publishes both files outside the restore set on
		// read-only mounts. A partial refresh cannot authorize a grant.
		raw, err := readRecoveryFile(pinPath, sha256.Size*2+1)
		if err != nil {
			return custom.DeviceKeyApproval{}, err
		}
		return readRecoveryDecision(path, bytes.TrimSuffix(raw, []byte{'\n'}))
	}
	if pinPath == "" {
		if _, err := load(); err != nil {
			return nil, err
		}
	}
	return func(r *http.Request, hostID uint64) (custom.DeviceKeyApproval, error) {
		actor := authz.UserFromContext(r.Context())
		if actor == nil {
			return custom.DeviceKeyApproval{}, contracts.ErrDenied
		}
		approval, err := load()
		if err != nil || uint64(actor.ID) != approval.ActorID || hostID != approval.Host.ID ||
			!approval.Recovery.ValidAt(time.Now()) {
			return custom.DeviceKeyApproval{}, contracts.ErrDenied
		}
		host, err := authorizeHost(r, hostID)
		if err != nil || host != approval.Host {
			return custom.DeviceKeyApproval{}, contracts.ErrDenied
		}
		return approval, nil
	}, nil
}

func readRecoveryDecision(path string, pin []byte) (custom.DeviceKeyApproval, error) {
	expected, err := hex.DecodeString(string(pin))
	if err != nil || len(expected) != sha256.Size {
		return custom.DeviceKeyApproval{}, contracts.ErrDenied
	}
	data, err := readRecoveryFile(path, 4096)
	sum := sha256.Sum256(data)
	if err != nil || !bytes.Equal(sum[:], expected) {
		return custom.DeviceKeyApproval{}, contracts.ErrDenied
	}
	var decision struct {
		Version     int    `json:"version"`
		Trust       string `json:"trust"`
		HostID      uint64 `json:"host_id"`
		HostUUID    string `json:"host_uuid"`
		TeamID      uint64 `json:"team_id"`
		Generation  uint64 `json:"generation"`
		ActorID     uint64 `json:"actor_id"`
		Fingerprint string `json:"replacement_key_id"`
		custom.SupervisedRecoveryDecision
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&decision); err != nil || decoder.Decode(new(any)) != io.EOF ||
		decision.Version != 1 || decision.Trust != "supervised_limited" || decision.ActorID == 0 ||
		decision.HostID == 0 || decision.Generation == 0 || !decision.ValidAt(decision.IssuedAt) {
		return custom.DeviceKeyApproval{}, contracts.ErrDenied
	}
	hostUUID, err := uuid.Parse(decision.HostUUID)
	if err != nil || hostUUID == uuid.Nil || hostUUID.String() != decision.HostUUID {
		return custom.DeviceKeyApproval{}, contracts.ErrDenied
	}
	keyID, err := hex.DecodeString(decision.Fingerprint)
	if err != nil || len(keyID) != sha256.Size || [32]byte(keyID) == ([32]byte{}) {
		return custom.DeviceKeyApproval{}, contracts.ErrDenied
	}
	approval := custom.DeviceKeyApproval{
		Host:    contracts.Host{ID: decision.HostID, UUID: decision.HostUUID, Team: decision.TeamID, Generation: decision.Generation},
		ActorID: decision.ActorID, KeyID: [32]byte(keyID), Recovery: &decision.SupervisedRecoveryDecision,
	}
	return approval, nil
}

func readRecoveryFile(path string, limit int64) ([]byte, error) {
	info, err := os.Stat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > limit {
		return nil, contracts.ErrDenied
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, contracts.ErrDenied
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if err != nil || int64(len(data)) > limit {
		return nil, contracts.ErrDenied
	}
	return data, nil
}
