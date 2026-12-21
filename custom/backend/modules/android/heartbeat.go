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

// f71cb963 advertises five seconds. The v152 client separately schedules
// healthy wake, degraded polling and retry backoff; the wire value is not a
// measurement of any of those cadences.
const heartbeatIntervalSeconds = 5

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
	InventoryBaseline map[string]string `json:"inventory_baseline"`
}

type inventoryReporting struct {
	Version     int               `json:"version"`
	Baselines   map[string]string `json:"baselines"`
	RequestFull bool              `json:"request_full"`
}

type heartbeatResponse struct {
	Interval   int                 `json:"heartbeat_interval_seconds"`
	ServerTime int64               `json:"server_time_unix"`
	Inventory  *inventoryReporting `json:"inventory_reporting,omitempty"`
	Commands   []deviceCommand     `json:"commands,omitempty"`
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

func prepareInventory(req heartbeatRequest) (inventorySnapshot, error) {
	var out inventorySnapshot
	var allowed int
	for i, raw := range [...]json.RawMessage{req.Hardware, req.OS, req.Apps} {
		if hash, ok := req.InventoryBaseline[inventorySections[i]]; ok {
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
	if allowed != len(req.InventoryBaseline) {
		return out, ErrInvalid
	}
	return out, nil
}

func inventoryAck(req heartbeatRequest, snapshot inventorySnapshot, previous [len(inventorySections)]sql.NullString) *inventoryReporting {
	if req.ReportingVersion != 1 {
		return nil
	}
	ack := &inventoryReporting{Version: 1, Baselines: map[string]string{}}
	for i, name := range inventorySections {
		hash := snapshot[i].hash
		if hash == "" {
			hash = previous[i].String
			if baseline, ok := req.InventoryBaseline[name]; ok && baseline != hash {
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
		err = contracts.ErrDenied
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

func (s Service) heartbeat(ctx context.Context, req heartbeatRequest) (*heartbeatResponse, error) {
	if !validDeviceCredential(req.deviceCredential) || s.DB == nil || s.Verify == nil {
		return nil, contracts.ErrDenied
	}
	if utf8.RuneCountInString(req.DPCVersion) > 128 {
		return nil, ErrInvalid
	}
	snapshot, err := prepareInventory(req)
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
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	op, mode, host, err := s.lockDevice(ctx, tx, req.deviceCredential)
	if err != nil {
		return nil, err
	}
	var previous [len(inventorySections)]sql.NullString
	err = tx.QueryRowContext(ctx, `SELECT hardware_digest,os_digest,app_digest
		FROM device_reports WHERE operation_id=?`, op).Scan(&previous[0], &previous[1], &previous[2])
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return nil, err
	}
	ack := inventoryAck(req, snapshot, previous)
	seenAt := time.Now().UTC().Truncate(time.Microsecond)
	reported := snapshot[0].body != nil || snapshot[1].body != nil || snapshot[2].body != nil
	owner := ownerObservation(mode, capabilities)
	_, err = tx.ExecContext(ctx, `INSERT INTO device_reports
		(operation_id,last_seen_at,inventory_at,dpc_version,hardware_info,os_info,app_inventory,
		hardware_digest,os_digest,app_digest,capabilities,owner_observed_at,owner_active)
		VALUES (?,?,IF(?,?,NULL),?,?,?,?,?,?,?,?,IF(?,?,NULL),?) AS incoming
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
		op, seenAt, reported, seenAt, req.DPCVersion, snapshot[0].body, snapshot[1].body, snapshot[2].body,
		nullableText(snapshot[0].hash), nullableText(snapshot[1].hash), nullableText(snapshot[2].hash), caps, owner != nil, seenAt, owner)
	if err != nil {
		return nil, err
	}
	commands, err := pendingCommands(ctx, tx, op, host)
	if err != nil {
		return nil, err
	}
	if s.ProjectInventory != nil {
		changed := func(i int) bool { return snapshot[i].hash != "" && snapshot[i].hash != previous[i].String }
		projection := contracts.DPCInventory{Host: host, Mode: mode, SeenAt: seenAt,
			HardwareChanged: changed(0), OSChanged: changed(1), AppsChanged: changed(2)}
		if projection.HardwareChanged || projection.OSChanged || projection.AppsChanged {
			// Read both hardware and OS when either changes: some native
			// vitals depend on their merged snapshot.
			if err := tx.QueryRowContext(ctx, `SELECT hardware_info,os_info,app_inventory FROM device_reports
				WHERE operation_id=?`, op).Scan((*[]byte)(&projection.Hardware), (*[]byte)(&projection.OS), (*[]byte)(&projection.Apps)); err != nil {
				return nil, err
			}
		}
		// Serialize projection with the enrollment and inventory baseline.
		// No report acknowledgment follows a failed projection; the device
		// will retry the same sections and the Fleet writes are repeat-safe.
		if err := s.ProjectInventory(ctx, projection); err != nil {
			return nil, err
		}
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	return &heartbeatResponse{Interval: heartbeatIntervalSeconds, ServerTime: seenAt.Unix(), Inventory: ack, Commands: commands}, nil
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
