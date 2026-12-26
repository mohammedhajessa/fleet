package android

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// Steady-state heartbeat interval aligned with Android v155 WakeTiming (60s)
// so 600+ enrolled devices stay quiet while Wake delivers instant command hints.
const heartbeatIntervalSeconds = 60

var inventorySections = [...]string{"hardware_info", "os_info", "app_inventory"}

type deviceCredential struct {
	Device string `json:"device_identifier"`
	Secret string `json:"secret"`
	signed *signedDevice
}

type heartbeatRequest struct {
	deviceCredential
	DPCVersion        string            `json:"dpc_version"`
	Hardware          json.RawMessage   `json:"hardware_info"`
	OS                json.RawMessage   `json:"os_info"`
	Apps              json.RawMessage   `json:"app_inventory"`
	Capabilities      json.RawMessage   `json:"capabilities"`
	ReportingVersion  int               `json:"inventory_reporting_version"`
	InventoryBaseline       map[string]string `json:"inventory_baseline"`
	SplitProtocol           int               `json:"split_protocol,omitempty"`
	AppliedProfileChecksum  string            `json:"applied_profile_checksum,omitempty"`
	ReadBackProfileChecksum string            `json:"read_back_profile_checksum,omitempty"`
}

type inventoryReporting struct {
	Version     int               `json:"version"`
	Baselines   map[string]string `json:"baselines"`
	RequestFull bool              `json:"request_full"`
}

type heartbeatResponse struct {
	Interval           int                 `json:"heartbeat_interval_seconds"`
	ServerTime         int64               `json:"server_time_unix"`
	HasPendingCommands bool                `json:"has_pending_commands,omitempty"`
	Inventory          *inventoryReporting `json:"inventory_reporting,omitempty"`
	Commands           []deviceCommand     `json:"commands,omitempty"`
}

type inventoryRequest struct {
	deviceCredential
	Hardware          json.RawMessage   `json:"hardware_info"`
	OS                json.RawMessage   `json:"os_info"`
	Apps              json.RawMessage   `json:"app_inventory"`
	ReportingVersion  int               `json:"inventory_reporting_version"`
	InventoryBaseline map[string]string `json:"inventory_baseline"`
}

type inventoryResponse struct {
	Inventory *inventoryReporting `json:"inventory_reporting,omitempty"`
}

type inventorySection struct {
	body []byte
	hash string
}

type inventorySnapshot [len(inventorySections)]inventorySection

func parseObject(raw json.RawMessage) (map[string]any, error) {
	if len(raw) == 0 {
		return nil, nil
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber() // An app version code can exceed the exact float64 range.
	var value map[string]any
	if err := dec.Decode(&value); err != nil {
		return nil, ErrInvalid
	}
	return value, nil // explicit JSON null is equivalent to omission
}

func prepareInventorySections(hw, osRaw, apps json.RawMessage, baselines map[string]string) (inventorySnapshot, error) {
	var out inventorySnapshot
	var allowed int
	for i, raw := range [...]json.RawMessage{hw, osRaw, apps} {
		if hash, ok := baselines[inventorySections[i]]; ok {
			decoded, err := hex.DecodeString(hash)
			if err != nil || len(decoded) != 32 || hex.EncodeToString(decoded) != hash {
				return out, ErrInvalid
			}
			allowed++
		}
		obj, err := parseObject(raw)
		if err != nil {
			return out, err
		}
		if obj == nil {
			continue
		}
		body, err := json.Marshal(obj)
		if err != nil {
			return out, ErrInvalid
		}
		out[i] = inventorySection{body, hex.EncodeToString(digest(string(body)))}
	}
	if allowed != len(baselines) {
		return out, ErrInvalid
	}
	return out, nil
}

func inventoryAckFor(reportingVersion int, baselines map[string]string, snapshot inventorySnapshot, previous [len(inventorySections)]sql.NullString) *inventoryReporting {
	if reportingVersion != 1 {
		return nil
	}
	ack := &inventoryReporting{Version: 1, Baselines: map[string]string{}}
	for i, name := range inventorySections {
		hash := snapshot[i].hash
		if hash == "" {
			hash = previous[i].String
			if baseline, ok := baselines[name]; ok && baseline != hash {
				ack.RequestFull = true
			}
		}
		if hash != "" {
			ack.Baselines[name] = hash
		}
	}
	return ack
}

// Authenticate on the same enrollment row used by transfer and revocation.
// Neither the caller's device ID alone nor a legacy native credential suffices.
func (s Service) lockDevice(ctx context.Context, tx *sql.Tx, c deviceCredential) (op, mode string, h contracts.Host, err error) {
	query := `SELECT r.operation_id,r.host_id,BIN_TO_UUID(r.proposed_uuid),
			r.team_id,r.generation,e.management_mode
		FROM enrollment e JOIN reservations r USING(operation_id)
		WHERE r.state='active' AND NOT e.released AND `
	var row *sql.Row
	if c.signed == nil {
		row = tx.QueryRowContext(ctx, query+`e.live_device=? AND e.secret_digest=?
			AND NOT EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.operation_id=r.operation_id FOR UPDATE)
			AND NOT EXISTS (SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=r.operation_id FOR UPDATE)
			AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE`, c.Device, digest(c.Secret))
	} else {
		row = tx.QueryRowContext(ctx, query+`r.operation_id=? AND r.generation=? AND e.secret_digest IS NULL
			AND EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.key_id=? AND k.operation_id=r.operation_id
				AND k.revoked_at IS NULL AND NOT EXISTS (SELECT 1 FROM device_key_recoveries recovery
					WHERE recovery.operation_id=k.operation_id AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
				FOR UPDATE) FOR UPDATE`, c.signed.operation, c.signed.generation, c.signed.keyID)
	}
	err = row.Scan(&op, &h.ID, &h.UUID, &h.Team, &h.Generation, &mode)
	if errors.Is(err, sql.ErrNoRows) {
		err = contracts.ErrDenied
	}
	if err != nil {
		return "", "", h, err
	}
	err = s.Verify(ctx, h)
	if errors.Is(err, ErrDeleted) {
		if c.signed != nil {
			err = ErrHostRevoked
		} else {
			err = contracts.ErrDenied
		}
	}
	if err != nil {
		return "", "", h, err
	}
	return op, mode, h, nil
}

func validDeviceCredential(c deviceCredential) bool {
	if c.signed != nil {
		return c.Device == "" && c.Secret == ""
	}
	return c.Device != "" && len(c.Device) <= 255 && c.Secret != "" && len(c.Secret) <= 512
}

func ownerObservation(mode string, capabilities map[string]any) *bool {
	if active, ok := capabilities[mode].(bool); ok && validMode(mode) {
		return &active
	}
	return nil
}

func nullableText(s string) any {
	if s == "" {
		return nil
	}
	return s
}

func mergeInventoryBlob(incoming, previous []byte) json.RawMessage {
	if len(incoming) > 0 {
		return json.RawMessage(incoming)
	}
	if len(previous) > 0 {
		return json.RawMessage(previous)
	}
	return nil
}

func (s Service) readPreviousReport(ctx context.Context, tx *sql.Tx, op string) (
	digests [len(inventorySections)]sql.NullString,
	blobs [len(inventorySections)][]byte,
	err error,
) {
	err = tx.QueryRowContext(ctx, `SELECT hardware_digest,os_digest,app_digest,
			hardware_info,os_info,app_inventory
		FROM device_reports WHERE operation_id=?`, op).
		Scan(&digests[0], &digests[1], &digests[2], &blobs[0], &blobs[1], &blobs[2])
	if errors.Is(err, sql.ErrNoRows) {
		err = nil
	}
	return digests, blobs, err
}

func buildProjection(host contracts.Host, mode string, seenAt time.Time, snapshot inventorySnapshot, previous [len(inventorySections)]sql.NullString, blobs [len(inventorySections)][]byte) contracts.DPCInventory {
	changed := func(i int) bool { return snapshot[i].hash != "" && snapshot[i].hash != previous[i].String }
	projection := contracts.DPCInventory{
		Host: host, Mode: mode, SeenAt: seenAt,
		HardwareChanged: changed(0), OSChanged: changed(1), AppsChanged: changed(2),
	}
	if projection.HardwareChanged || projection.OSChanged || projection.AppsChanged {
		// Merge unchanged hardware/OS sections so native vitals see the full snapshot.
		projection.Hardware = mergeInventoryBlob(snapshot[0].body, blobs[0])
		projection.OS = mergeInventoryBlob(snapshot[1].body, blobs[1])
		projection.Apps = mergeInventoryBlob(snapshot[2].body, blobs[2])
	}
	return projection
}

func (s Service) heartbeat(ctx context.Context, req heartbeatRequest) (*heartbeatResponse, error) {
	if !validDeviceCredential(req.deviceCredential) || s.DB == nil || s.Verify == nil {
		return nil, contracts.ErrDenied
	}
	if utf8.RuneCountInString(req.DPCVersion) > 128 {
		return nil, ErrInvalid
	}
	snapshot, err := prepareInventorySections(req.Hardware, req.OS, req.Apps, req.InventoryBaseline)
	if err != nil {
		return nil, err
	}
	capabilities, err := parseObject(req.Capabilities)
	if err != nil {
		return nil, err
	}
	var caps []byte
	if capabilities != nil {
		// Metadata identifying server observations cannot come from the client.
		delete(capabilities, "ownership_reported")
		if kiosk, ok := capabilities["kiosk_state"].(map[string]any); ok {
			delete(kiosk, "received_at")
		}
		caps, err = json.Marshal(capabilities)
		if err != nil {
			return nil, ErrInvalid
		}
	}
	seenAt := time.Now().UTC().Truncate(time.Microsecond)
	reported := snapshot[0].body != nil || snapshot[1].body != nil || snapshot[2].body != nil
	owner := ownerObservation("", capabilities)

	// Phase 1: short custom transaction to authenticate, read prior inventory state,
	// and (for liveness-only beats) persist liveness immediately before releasing the lock.
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	op, mode, host, err := s.lockDevice(ctx, tx, req.deviceCredential)
	if err != nil {
		return nil, err
	}
	owner = ownerObservation(mode, capabilities)
	previous, blobs, err := s.readPreviousReport(ctx, tx, op)
	if err != nil {
		return nil, err
	}
	ack := inventoryAckFor(req.ReportingVersion, req.InventoryBaseline, snapshot, previous)
	projection := buildProjection(host, mode, seenAt, snapshot, previous, blobs)

	var commands []deviceCommand
	var hasPending bool
	if !reported {
		if _, err := tx.ExecContext(ctx, `INSERT INTO device_reports
			(operation_id,last_seen_at,dpc_version,capabilities,owner_observed_at,owner_active)
			VALUES (?,?,?,?,IF(?,?,NULL),?) AS incoming
			ON DUPLICATE KEY UPDATE last_seen_at=incoming.last_seen_at,
			dpc_version=IF(incoming.dpc_version='',device_reports.dpc_version,incoming.dpc_version),
			capabilities=COALESCE(incoming.capabilities,device_reports.capabilities),
			owner_observed_at=COALESCE(incoming.owner_observed_at,device_reports.owner_observed_at),
			owner_active=COALESCE(incoming.owner_active,device_reports.owner_active)`,
			op, seenAt, req.DPCVersion, caps, owner != nil, seenAt, owner); err != nil {
			return nil, err
		}
		if req.SplitProtocol == 1 {
			hasPending, err = hasPendingCommands(ctx, tx, op, host)
		} else {
			commands, err = pendingCommands(ctx, tx, op, host)
			hasPending = len(commands) > 0
		}
		if err != nil {
			return nil, err
		}
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}

	// Phase 2: project into native Fleet outside any fleet_custom FOR UPDATE lock.
	// If projection fails when inventory changed, Phase 3 does not run so the device
	// retries the unacknowledged inventory sections cleanly.
	if s.ProjectInventory != nil {
		if err := s.ProjectInventory(ctx, projection); err != nil {
			return nil, err
		}
	}

	// Phase 3: for legacy monolithic heartbeats that carry inventory sections, commit
	// inventory blobs and digests together (preserving 005_device_reports CHECKs).
	if reported {
		tx2, err := s.DB.BeginTx(ctx, nil)
		if err != nil {
			return nil, err
		}
		defer tx2.Rollback()
		op2, _, host2, err := s.lockDevice(ctx, tx2, req.deviceCredential)
		if err != nil {
			return nil, err
		}
		if _, err := tx2.ExecContext(ctx, `INSERT INTO device_reports
			(operation_id,last_seen_at,inventory_at,dpc_version,hardware_info,os_info,app_inventory,
			hardware_digest,os_digest,app_digest,capabilities,owner_observed_at,owner_active)
			VALUES (?,?,?,?,?,?,?,?,?,?,?,IF(?,?,NULL),?) AS incoming
			ON DUPLICATE KEY UPDATE last_seen_at=incoming.last_seen_at,
			inventory_at=COALESCE(incoming.inventory_at,device_reports.inventory_at),
			dpc_version=IF(incoming.dpc_version='',device_reports.dpc_version,incoming.dpc_version),
			hardware_info=COALESCE(incoming.hardware_info,device_reports.hardware_info),
			os_info=COALESCE(incoming.os_info,device_reports.os_info),
			app_inventory=COALESCE(incoming.app_inventory,device_reports.app_inventory),
			hardware_digest=COALESCE(incoming.hardware_digest,device_reports.hardware_digest),
			os_digest=COALESCE(incoming.os_digest,device_reports.os_digest),
			app_digest=COALESCE(incoming.app_digest,device_reports.app_digest),
			capabilities=COALESCE(incoming.capabilities,device_reports.capabilities),
			owner_observed_at=COALESCE(incoming.owner_observed_at,device_reports.owner_observed_at),
			owner_active=COALESCE(incoming.owner_active,device_reports.owner_active)`,
			op2, seenAt, seenAt, req.DPCVersion, snapshot[0].body, snapshot[1].body, snapshot[2].body,
			nullableText(snapshot[0].hash), nullableText(snapshot[1].hash), nullableText(snapshot[2].hash),
			caps, owner != nil, seenAt, owner); err != nil {
			return nil, err
		}
		if req.SplitProtocol == 1 {
			hasPending, err = hasPendingCommands(ctx, tx2, op2, host2)
		} else {
			commands, err = pendingCommands(ctx, tx2, op2, host2)
			hasPending = len(commands) > 0
		}
		if err != nil {
			return nil, err
		}
		if err := tx2.Commit(); err != nil {
			return nil, err
		}
	}

	if s.OnHeartbeatPolicy != nil {
		if s.OnHeartbeatPolicy(ctx, op, host, req.AppliedProfileChecksum, req.ReadBackProfileChecksum) {
			hasPending = true
		}
	}

	return &heartbeatResponse{
		Interval:           heartbeatIntervalSeconds,
		ServerTime:         seenAt.Unix(),
		HasPendingCommands: hasPending,
		Inventory:          ack,
		Commands:           commands,
	}, nil
}

func (s Service) reportInventory(ctx context.Context, req inventoryRequest) (*inventoryResponse, error) {
	if !validDeviceCredential(req.deviceCredential) || s.DB == nil || s.Verify == nil {
		return nil, contracts.ErrDenied
	}
	snapshot, err := prepareInventorySections(req.Hardware, req.OS, req.Apps, req.InventoryBaseline)
	if err != nil {
		return nil, err
	}
	seenAt := time.Now().UTC().Truncate(time.Microsecond)
	reported := snapshot[0].body != nil || snapshot[1].body != nil || snapshot[2].body != nil

	// Phase 1: short read lock to verify device identity and read prior baselines.
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	op, mode, host, err := s.lockDevice(ctx, tx, req.deviceCredential)
	if err != nil {
		return nil, err
	}
	previous, blobs, err := s.readPreviousReport(ctx, tx, op)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}

	ack := inventoryAckFor(req.ReportingVersion, req.InventoryBaseline, snapshot, previous)
	projection := buildProjection(host, mode, seenAt, snapshot, previous, blobs)

	// Phase 2: project changed sections to native Fleet with no fleet_custom lock held.
	if s.ProjectInventory != nil && (projection.HardwareChanged || projection.OSChanged || projection.AppsChanged) {
		if err := s.ProjectInventory(ctx, projection); err != nil {
			return nil, err
		}
	}

	// Phase 3: persist updated inventory blobs and digests atomically in fleet_custom.
	if reported {
		tx2, err := s.DB.BeginTx(ctx, nil)
		if err != nil {
			return nil, err
		}
		defer tx2.Rollback()
		op2, _, _, err := s.lockDevice(ctx, tx2, req.deviceCredential)
		if err != nil {
			return nil, err
		}
		// Do not advance last_seen_at on split inventory updates: heartbeat is the
		// liveness & owner-observation signal, and advancing last_seen_at past
		// owner_observed_at would invalidate the current heartbeat's owner proof.
		if _, err := tx2.ExecContext(ctx, `INSERT INTO device_reports
			(operation_id,last_seen_at,inventory_at,dpc_version,hardware_info,os_info,app_inventory,
			hardware_digest,os_digest,app_digest)
			VALUES (?,?,?,'',?,?,?,?,?,?) AS incoming
			ON DUPLICATE KEY UPDATE
			inventory_at=incoming.inventory_at,
			hardware_info=COALESCE(incoming.hardware_info,device_reports.hardware_info),
			os_info=COALESCE(incoming.os_info,device_reports.os_info),
			app_inventory=COALESCE(incoming.app_inventory,device_reports.app_inventory),
			hardware_digest=COALESCE(incoming.hardware_digest,device_reports.hardware_digest),
			os_digest=COALESCE(incoming.os_digest,device_reports.os_digest),
			app_digest=COALESCE(incoming.app_digest,device_reports.app_digest)`,
			op2, seenAt, seenAt, snapshot[0].body, snapshot[1].body, snapshot[2].body,
			nullableText(snapshot[0].hash), nullableText(snapshot[1].hash), nullableText(snapshot[2].hash)); err != nil {
			return nil, err
		}
		if err := tx2.Commit(); err != nil {
			return nil, err
		}
		if s.OnDeviceSynced != nil {
			s.OnDeviceSynced(ctx, op2, host)
		}
	}
	return &inventoryResponse{Inventory: ack}, nil
}

func (h Handler) HeartbeatHTTP(w http.ResponseWriter, r *http.Request) {
	var req heartbeatRequest
	r.Body = http.MaxBytesReader(w, r.Body, 1<<20)
	if err := h.decodeDevice(w, r, maxDeviceRequestBytes, &req, &req.deviceCredential); err != nil {
		respond(w, nil, err)
		return
	}
	out, err := h.heartbeat(r.Context(), req)
	respond(w, out, err)
}

func (h Handler) InventoryHTTP(w http.ResponseWriter, r *http.Request) {
	var req inventoryRequest
	if err := h.decodeDevice(w, r, maxDeviceRequestBytes, &req, &req.deviceCredential); err != nil {
		respond(w, nil, err)
		return
	}
	out, err := h.reportInventory(r.Context(), req)
	respond(w, out, err)
}
