package android

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const dpcPackageName = "com.fleet.dpc"

var (
	validAndroidIdentifierRe = regexp.MustCompile(`^[A-Za-z_][A-Za-z_0-9]*(\.[A-Za-z_][A-Za-z_0-9]*)+$`)

	ErrProtectedPackage = errors.New("cannot suspend or disable the Fleet DPC management package")
)

// ValidAndroidPackageName validates an Android application package identifier.
func ValidAndroidPackageName(name string) bool {
	return len(name) > 0 && len(name) <= 255 && validAndroidIdentifierRe.MatchString(name)
}

// ValidAndroidPermissionName validates an Android runtime permission name.
func ValidAndroidPermissionName(name string) bool {
	return len(name) > 0 && len(name) <= 255 && validAndroidIdentifierRe.MatchString(name)
}

// IsProtectedManagementPackage returns true for packages that must never be
// hidden, suspended, or disabled remotely to avoid management lockout.
func IsProtectedManagementPackage(packageName string) bool {
	return strings.EqualFold(strings.TrimSpace(packageName), dpcPackageName)
}

// DeviceApp represents an installed (or hidden) application reported by the
// Android DPC in device_reports.app_inventory, enriched with its latest command.
type DeviceApp struct {
	PackageName          string            `json:"package_name"`
	DisplayName          string            `json:"display_name"`
	VersionName          string            `json:"version_name"`
	VersionCode          uint64            `json:"version_code"`
	ManagedByFleet       bool              `json:"managed_by_fleet"`
	CatalogPackageName   string            `json:"catalog_package_name,omitempty"`
	Hidden               *bool             `json:"hidden,omitempty"`
	Enabled              *bool             `json:"enabled,omitempty"`
	Suspended            *bool             `json:"suspended,omitempty"`
	RequestedPermissions []string          `json:"requested_permissions,omitempty"`
	PermissionStates     map[string]string `json:"permission_states,omitempty"`
	LastCommandUUID      string            `json:"last_command_uuid,omitempty"`
	LastCommandType      string            `json:"last_command_type,omitempty"`
	LastCommandStatus    string            `json:"last_command_status,omitempty"`
	LastCommandError     string            `json:"last_command_error,omitempty"`
	LastCommandAt        *time.Time        `json:"last_command_at,omitempty"`
}

// DeviceCommandRecord summarizes a durable command queued for a DPC host.
type DeviceCommandRecord struct {
	UUID         string          `json:"command_uuid"`
	CommandType  string          `json:"command_type"`
	Payload      json.RawMessage `json:"payload,omitempty"`
	Status       string          `json:"status"`
	ErrorCode    string          `json:"error_code,omitempty"`
	ErrorMessage string          `json:"error_message,omitempty"`
	CreatedAt    time.Time       `json:"created_at"`
	ResolvedAt   *time.Time      `json:"resolved_at,omitempty"`
}

type rawDeviceInventoryApp struct {
	PackageName          string            `json:"package_name"`
	DisplayName          string            `json:"display_name"`
	AppName              string            `json:"app_name"`
	VersionName          string            `json:"version_name"`
	VersionCode          json.RawMessage   `json:"version_code"`
	ManagedByFleet       bool              `json:"managed_by_fleet"`
	CatalogPackageName   string            `json:"catalog_package_name"`
	Hidden               *bool             `json:"hidden"`
	Enabled              *bool             `json:"enabled"`
	Suspended            *bool             `json:"suspended"`
	RequestedPermissions []string          `json:"requested_permissions"`
	PermissionStates     map[string]string `json:"permission_states"`
}

// ParseDeviceAppInventory parses device_reports.app_inventory into full
// DeviceApp records (preserving hidden, suspended, enabled, and permission states).
func ParseDeviceAppInventory(raw []byte) []DeviceApp {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return []DeviceApp{}
	}
	var items []rawDeviceInventoryApp
	if strings.HasPrefix(trimmed, "[") {
		_ = json.Unmarshal([]byte(trimmed), &items)
	} else {
		var wrapper struct {
			Apps         []rawDeviceInventoryApp `json:"apps"`
			AppInventory []rawDeviceInventoryApp `json:"app_inventory"`
		}
		if json.Unmarshal([]byte(trimmed), &wrapper) == nil {
			if len(wrapper.Apps) > 0 {
				items = wrapper.Apps
			} else {
				items = wrapper.AppInventory
			}
		}
	}
	seen := make(map[string]int, len(items))
	out := make([]DeviceApp, 0, len(items))
	for _, item := range items {
		pkg := strings.TrimSpace(item.PackageName)
		if pkg == "" {
			continue
		}
		var vc uint64
		if len(item.VersionCode) > 0 {
			clean := strings.Trim(strings.TrimSpace(string(item.VersionCode)), `"`)
			if parsed, err := strconv.ParseUint(clean, 10, 64); err == nil {
				vc = parsed
			}
		}
		name := strings.TrimSpace(item.DisplayName)
		if name == "" {
			name = strings.TrimSpace(item.AppName)
		}
		if name == "" {
			name = pkg
		}
		var perms []string
		if len(item.RequestedPermissions) > 0 {
			perms = make([]string, 0, len(item.RequestedPermissions))
			for _, p := range item.RequestedPermissions {
				p = strings.TrimSpace(p)
				if p != "" {
					perms = append(perms, p)
				}
			}
			sort.Strings(perms)
		}
		var states map[string]string
		if len(item.PermissionStates) > 0 {
			states = make(map[string]string, len(item.PermissionStates))
			for k, v := range item.PermissionStates {
				k = strings.TrimSpace(k)
				if k != "" {
					states[k] = strings.TrimSpace(v)
				}
			}
		}
		app := DeviceApp{
			PackageName:          pkg,
			DisplayName:          name,
			VersionName:          strings.TrimSpace(item.VersionName),
			VersionCode:          vc,
			ManagedByFleet:       item.ManagedByFleet,
			CatalogPackageName:   strings.TrimSpace(item.CatalogPackageName),
			Hidden:               item.Hidden,
			Enabled:              item.Enabled,
			Suspended:            item.Suspended,
			RequestedPermissions: perms,
			PermissionStates:     states,
		}
		if idx, exists := seen[pkg]; exists {
			out[idx] = app
		} else {
			seen[pkg] = len(out)
			out = append(out, app)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		li := strings.ToLower(out[i].DisplayName)
		lj := strings.ToLower(out[j].DisplayName)
		if li != lj {
			return li < lj
		}
		return out[i].PackageName < out[j].PackageName
	})
	return out
}

type latestControlCommand struct {
	UUID   string
	Type   string
	Status string
	Error  string
	At     time.Time
}

// ListDeviceApps returns all apps reported in device_reports.app_inventory for
// an active DPC host, enriched with the most recent app-control command per package.
func (s Service) ListDeviceApps(ctx context.Context, host contracts.Host, query string) ([]DeviceApp, error) {
	if s.DB == nil || host.ID == 0 {
		return nil, contracts.ErrDenied
	}
	var op string
	var invBytes []byte
	err := s.DB.QueryRowContext(ctx, `SELECT r.operation_id, dr.app_inventory
		FROM reservations r LEFT JOIN device_reports dr USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.state='active'`,
		host.ID, host.UUID).Scan(&op, &invBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	apps := ParseDeviceAppInventory(invBytes)

	latest := map[string]latestControlCommand{}
	if op != "" {
		rows, qErr := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(command_uuid),command_type,status,
			COALESCE(error_message,''),payload,
			TIMESTAMPDIFF(MICROSECOND,'1970-01-01',COALESCE(resolved_at,created_at))
			FROM device_commands
			WHERE operation_id=? AND generation=?
			  AND command_type IN (
				'set_app_hidden','set_app_suspended','set_app_enabled',
				'launch_app','set_app_permission',
				'install_app','update_app','uninstall_app'
			  )
			ORDER BY created_at DESC LIMIT 250`, op, host.Generation)
		if qErr != nil {
			return nil, qErr
		}
		defer rows.Close()
		for rows.Next() {
			var c latestControlCommand
			var payload []byte
			var atUS int64
			if err := rows.Scan(&c.UUID, &c.Type, &c.Status, &c.Error, &payload, &atUS); err != nil {
				return nil, err
			}
			c.At = time.UnixMicro(atUS).UTC()
			var p struct {
				PackageName string `json:"package_name"`
			}
			if json.Unmarshal(payload, &p) == nil && p.PackageName != "" {
				if _, exists := latest[p.PackageName]; !exists {
					latest[p.PackageName] = c
				}
			}
		}
		if err := rows.Err(); err != nil {
			return nil, err
		}
	}

	needle := strings.ToLower(strings.TrimSpace(query))
	filtered := make([]DeviceApp, 0, len(apps))
	for _, app := range apps {
		if needle != "" &&
			!strings.Contains(strings.ToLower(app.DisplayName), needle) &&
			!strings.Contains(strings.ToLower(app.PackageName), needle) {
			continue
		}
		if cmd, ok := latest[app.PackageName]; ok {
			app.LastCommandUUID = cmd.UUID
			app.LastCommandType = cmd.Type
			app.LastCommandStatus = cmd.Status
			app.LastCommandError = cmd.Error
			at := cmd.At
			app.LastCommandAt = &at
		}
		filtered = append(filtered, app)
	}
	return filtered, nil
}

// ListHostCommands returns recent durable device_commands for an active DPC host.
func (s Service) ListHostCommands(ctx context.Context, host contracts.Host, limit int) ([]DeviceCommandRecord, error) {
	if s.DB == nil || host.ID == 0 {
		return nil, contracts.ErrDenied
	}
	if limit <= 0 {
		limit = 30
	}
	if limit > 100 {
		limit = 100
	}
	var op string
	err := s.DB.QueryRowContext(ctx, `SELECT operation_id FROM reservations
		WHERE host_id=? AND proposed_uuid=UUID_TO_BIN(?) AND state='active'`,
		host.ID, host.UUID).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	rows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(command_uuid),command_type,payload,status,
		COALESCE(error_code,''),COALESCE(error_message,''),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',resolved_at)
		FROM device_commands
		WHERE operation_id=? AND generation=?
		ORDER BY created_at DESC LIMIT ?`, op, host.Generation, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []DeviceCommandRecord{}
	for rows.Next() {
		var rec DeviceCommandRecord
		var payload []byte
		var createdUS int64
		var resolvedUS sql.NullInt64
		if err := rows.Scan(&rec.UUID, &rec.CommandType, &payload, &rec.Status,
			&rec.ErrorCode, &rec.ErrorMessage, &createdUS, &resolvedUS); err != nil {
			return nil, err
		}
		if len(payload) > 0 {
			rec.Payload = append(json.RawMessage(nil), payload...)
		}
		rec.CreatedAt = time.UnixMicro(createdUS).UTC()
		if resolvedUS.Valid {
			t := time.UnixMicro(resolvedUS.Int64).UTC()
			rec.ResolvedAt = &t
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

type controlCommandSpec struct {
	CommandType     string
	Payload         json.RawMessage
	SupersedePkg    string
	SupersedeByType bool
	ExpiryInterval  string
}

func buildDeviceAppControlSpec(action, packageName, permission, permState string) (controlCommandSpec, error) {
	action = strings.TrimSpace(strings.ToLower(action))
	packageName = strings.TrimSpace(packageName)
	if !ValidAndroidPackageName(packageName) {
		return controlCommandSpec{}, ErrInvalid
	}
	var cmdType string
	var payloadObj map[string]any
	var supersedePkg string

	switch action {
	case "hide", "unhide":
		// Android DPC safely hides/unhides com.fleet.dpc by toggling only its
		// MainActivity launcher component with DONT_KILL_APP, keeping
		// HeartbeatService and WakeConnection active in the background.
		cmdType = "set_app_hidden"
		payloadObj = map[string]any{
			"package_name": packageName,
			"hidden":       action == "hide",
		}
		supersedePkg = packageName
	case "suspend", "unsuspend":
		if IsProtectedManagementPackage(packageName) {
			return controlCommandSpec{}, ErrProtectedPackage
		}
		cmdType = "set_app_suspended"
		payloadObj = map[string]any{
			"package_name": packageName,
			"suspended":    action == "suspend",
		}
		supersedePkg = packageName
	case "disable", "enable":
		if IsProtectedManagementPackage(packageName) {
			return controlCommandSpec{}, ErrProtectedPackage
		}
		cmdType = "set_app_enabled"
		payloadObj = map[string]any{
			"package_name": packageName,
			"enabled":      action == "enable",
		}
		supersedePkg = packageName
	case "launch":
		cmdType = "launch_app"
		payloadObj = map[string]any{
			"package_name": packageName,
		}
		supersedePkg = packageName
	case "set_permission":
		permission = strings.TrimSpace(permission)
		permState = strings.TrimSpace(strings.ToLower(permState))
		if !ValidAndroidPermissionName(permission) {
			return controlCommandSpec{}, ErrInvalid
		}
		if permState != "grant" && permState != "deny" && permState != "reset" {
			return controlCommandSpec{}, ErrInvalid
		}
		cmdType = "set_app_permission"
		payloadObj = map[string]any{
			"package_name": packageName,
			"permission":   permission,
			"state":        permState,
		}
	default:
		return controlCommandSpec{}, ErrInvalid
	}

	raw, err := json.Marshal(payloadObj)
	if err != nil {
		return controlCommandSpec{}, err
	}
	return controlCommandSpec{
		CommandType:    cmdType,
		Payload:        raw,
		SupersedePkg:   supersedePkg,
		ExpiryInterval: "24 HOUR",
	}, nil
}

func buildDeviceActionSpec(action, policy string, confirmWipe bool, wipeExternal *bool) (controlCommandSpec, error) {
	action = strings.TrimSpace(strings.ToLower(action))
	var cmdType string
	var payloadObj map[string]any
	expiry := "1 HOUR"

	switch action {
	case "lock":
		cmdType = "lock"
		payloadObj = map[string]any{}
	case "reboot":
		cmdType = "reboot"
		payloadObj = map[string]any{}
	case "wipe":
		if !confirmWipe {
			return controlCommandSpec{}, ErrInvalid
		}
		cmdType = "wipe"
		wipeExt := true
		if wipeExternal != nil {
			wipeExt = *wipeExternal
		}
		payloadObj = map[string]any{
			"wipe_external_storage": wipeExt,
		}
	case "set_permission_policy":
		policy = strings.TrimSpace(strings.ToLower(policy))
		if policy != "auto_grant" && policy != "auto_deny" && policy != "prompt" {
			return controlCommandSpec{}, ErrInvalid
		}
		cmdType = "set_permission_policy"
		payloadObj = map[string]any{
			"policy": policy,
		}
		expiry = "24 HOUR"
	default:
		return controlCommandSpec{}, ErrInvalid
	}

	raw, err := json.Marshal(payloadObj)
	if err != nil {
		return controlCommandSpec{}, err
	}
	return controlCommandSpec{
		CommandType:     cmdType,
		Payload:         raw,
		SupersedeByType: true,
		ExpiryInterval:  expiry,
	}, nil
}

// IssueDeviceControlCommand queues a durable app-control or device-action
// command for an active enrolled DPC host and triggers Wake.
func (s Service) IssueDeviceControlCommand(ctx context.Context, host contracts.Host, spec controlCommandSpec) (contracts.AppCommand, error) {
	if s.DB == nil || s.Verify == nil || host.ID == 0 || spec.CommandType == "" || len(spec.Payload) == 0 {
		return contracts.AppCommand{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	defer tx.Rollback()

	var op string
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op)
	if errors.Is(err, sql.ErrNoRows) {
		return contracts.AppCommand{}, contracts.ErrDenied
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return contracts.AppCommand{}, contracts.ErrDenied
		}
		return contracts.AppCommand{}, err
	}

	if spec.SupersedePkg != "" {
		_, err = tx.ExecContext(ctx, `UPDATE device_commands
			SET status='error',error_code='superseded',error_message='Superseded by newer device app control',resolved_at=UTC_TIMESTAMP(6)
			WHERE operation_id=? AND generation=? AND status='pending'
			AND command_type=? AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.package_name'))=?`,
			op, host.Generation, spec.CommandType, spec.SupersedePkg)
		if err != nil {
			return contracts.AppCommand{}, err
		}
	} else if spec.SupersedeByType {
		_, err = tx.ExecContext(ctx, `UPDATE device_commands
			SET status='error',error_code='superseded',error_message='Superseded by newer device action',resolved_at=UTC_TIMESTAMP(6)
			WHERE operation_id=? AND generation=? AND status='pending' AND command_type=?`,
			op, host.Generation, spec.CommandType)
		if err != nil {
			return contracts.AppCommand{}, err
		}
	}

	expiryExpr := "UTC_TIMESTAMP(6)+INTERVAL 24 HOUR"
	if spec.ExpiryInterval == "1 HOUR" {
		expiryExpr = "UTC_TIMESTAMP(6)+INTERVAL 1 HOUR"
	}
	uuid := commandUUID()
	_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
		(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
		VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6),`+expiryExpr+`)`,
		uuid, op, host.Generation, spec.CommandType, string(spec.Payload))
	if err == nil && s.Wake != nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
			VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, uuid)
	}
	if err != nil {
		return contracts.AppCommand{}, err
	}
	if err := tx.Commit(); err != nil {
		return contracts.AppCommand{}, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return contracts.AppCommand{UUID: uuid, Host: host.UUID, Type: spec.CommandType, Status: "pending"}, nil
}

func buildBulkPermissionPayloads(app DeviceApp, mode string) ([]json.RawMessage, error) {
	if !ValidAndroidPackageName(app.PackageName) {
		return nil, ErrInvalid
	}
	if mode != "lock_all_permissions" && mode != "unlock_all_permissions" {
		return nil, ErrInvalid
	}
	if len(app.RequestedPermissions) == 0 {
		return nil, ErrInvalid
	}
	payloads := make([]json.RawMessage, 0, len(app.RequestedPermissions))
	for _, perm := range app.RequestedPermissions {
		if !ValidAndroidPermissionName(perm) {
			continue
		}
		state := "reset"
		if mode == "lock_all_permissions" {
			if strings.EqualFold(app.PermissionStates[perm], "granted") {
				state = "grant"
			} else {
				state = "deny"
			}
		}
		raw, err := json.Marshal(map[string]any{
			"package_name": app.PackageName,
			"permission":   perm,
			"state":        state,
		})
		if err != nil {
			return nil, err
		}
		payloads = append(payloads, raw)
	}
	if len(payloads) == 0 {
		return nil, ErrInvalid
	}
	return payloads, nil
}

// IssueBulkAppPermissions atomically queues set_app_permission commands for
// every runtime permission reported by packageName on host, locking them as
// POLICY_FIXED ("grant"/"deny") or resetting them to user-editable ("reset").
func (s Service) IssueBulkAppPermissions(ctx context.Context, host contracts.Host, packageName, mode string) ([]contracts.AppCommand, error) {
	packageName = strings.TrimSpace(packageName)
	if s.DB == nil || s.Verify == nil || host.ID == 0 || !ValidAndroidPackageName(packageName) {
		return nil, ErrInvalid
	}
	if mode != "lock_all_permissions" && mode != "unlock_all_permissions" {
		return nil, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	var op string
	var invBytes []byte
	err = tx.QueryRowContext(ctx, `SELECT r.operation_id, dr.app_inventory
		FROM reservations r JOIN enrollment e USING(operation_id)
		LEFT JOIN device_reports dr USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.team_id=? AND r.generation=?
		AND r.state='active' AND NOT e.released AND ((e.secret_digest IS NOT NULL AND NOT EXISTS (
			SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=r.operation_id
				AND rotation.consumed_at IS NOT NULL FOR UPDATE)) OR EXISTS (
			SELECT 1 FROM device_signing_keys k WHERE k.active_operation=r.operation_id AND NOT EXISTS (
				SELECT 1 FROM device_key_recoveries recovery WHERE recovery.operation_id=k.operation_id
				AND recovery.previous_key_version>=k.key_version FOR UPDATE)
				AND NOT EXISTS (SELECT 1 FROM device_key_rotations rotation WHERE rotation.operation_id=k.operation_id
					AND rotation.previous_key_version>=k.key_version AND rotation.consumed_at IS NOT NULL FOR UPDATE)
			FOR UPDATE)) FOR UPDATE`,
		host.ID, host.UUID, host.Team, host.Generation).Scan(&op, &invBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	if err = s.Verify(ctx, host); err != nil {
		if errors.Is(err, ErrDeleted) {
			return nil, contracts.ErrDenied
		}
		return nil, err
	}

	var target *DeviceApp
	for _, app := range ParseDeviceAppInventory(invBytes) {
		if app.PackageName == packageName {
			copyApp := app
			target = &copyApp
			break
		}
	}
	if target == nil {
		return nil, ErrInvalid
	}
	payloads, err := buildBulkPermissionPayloads(*target, mode)
	if err != nil {
		return nil, err
	}

	// Supersede any older still-pending permission commands for this package.
	_, err = tx.ExecContext(ctx, `UPDATE device_commands
		SET status='error',error_code='superseded',error_message='Superseded by bulk permission policy update',resolved_at=UTC_TIMESTAMP(6)
		WHERE operation_id=? AND generation=? AND status='pending'
		AND command_type='set_app_permission'
		AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.package_name'))=?`,
		op, host.Generation, packageName)
	if err != nil {
		return nil, err
	}

	cmds := make([]contracts.AppCommand, 0, len(payloads))
	for i, raw := range payloads {
		uuid := commandUUID()
		_, err = tx.ExecContext(ctx, `INSERT INTO device_commands
			(command_uuid,operation_id,generation,command_type,payload,created_at,expires_at)
			VALUES (UUID_TO_BIN(?),?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 24 HOUR)`,
			uuid, op, host.Generation, "set_app_permission", string(raw))
		if err != nil {
			return nil, err
		}
		if i == 0 && s.Wake != nil {
			_, err = tx.ExecContext(ctx, `INSERT INTO device_command_wakes (command_uuid,next_attempt,expires_at)
				VALUES (UUID_TO_BIN(?),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 2 MINUTE)`, uuid)
			if err != nil {
				return nil, err
			}
		}
		cmds = append(cmds, contracts.AppCommand{
			UUID:   uuid,
			Host:   host.UUID,
			Type:   "set_app_permission",
			Status: "pending",
		})
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	if s.Wake != nil {
		select {
		case s.Wake.kick <- struct{}{}:
		default:
		}
	}
	return cmds, nil
}

func parseHostPathID(r *http.Request) (uint64, error) {
	id, err := strconv.ParseUint(strings.TrimSpace(r.PathValue("host_id")), 10, 64)
	if err != nil || id == 0 {
		return 0, ErrInvalid
	}
	return id, nil
}

func respondOperator(w http.ResponseWriter, body any, err error) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	switch {
	case err == nil:
		w.WriteHeader(http.StatusOK)
		_ = json.NewEncoder(w).Encode(body)
	case errors.Is(err, contracts.ErrDenied):
		w.WriteHeader(http.StatusForbidden)
		_ = json.NewEncoder(w).Encode(map[string]string{"error": "access denied"})
	case errors.Is(err, ErrProtectedPackage):
		w.WriteHeader(http.StatusBadRequest)
		_ = json.NewEncoder(w).Encode(map[string]string{"error": err.Error()})
	case errors.Is(err, ErrInvalid):
		w.WriteHeader(http.StatusBadRequest)
		_ = json.NewEncoder(w).Encode(map[string]string{"error": "invalid request"})
	default:
		w.WriteHeader(http.StatusInternalServerError)
		_ = json.NewEncoder(w).Encode(map[string]string{"error": "internal error"})
	}
}

// ListDeviceAppsHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/device-apps.
func (h Handler) ListDeviceAppsHTTP(w http.ResponseWriter, r *http.Request) {
	hostID, err := parseHostPathID(r)
	if err != nil {
		respondOperator(w, nil, ErrInvalid)
		return
	}
	if h.AuthorizeRead == nil {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	host, err := h.AuthorizeRead(r, hostID)
	if err != nil || host.ID != hostID {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	apps, err := h.ListDeviceApps(r.Context(), host, r.URL.Query().Get("query"))
	respondOperator(w, map[string]any{"apps": apps}, err)
}

type deviceAppActionRequest struct {
	Action      string `json:"action"`
	PackageName string `json:"package_name"`
	Permission  string `json:"permission,omitempty"`
	State       string `json:"state,omitempty"`
}

// DeviceAppActionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/device-apps/action.
func (h Handler) DeviceAppActionHTTP(w http.ResponseWriter, r *http.Request) {
	hostID, err := parseHostPathID(r)
	if err != nil {
		respondOperator(w, nil, ErrInvalid)
		return
	}
	if h.AuthorizeWrite == nil {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	host, err := h.AuthorizeWrite(r, hostID)
	if err != nil || host.ID != hostID {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	var req deviceAppActionRequest
	if err := decode(w, r, &req); err != nil {
		respondOperator(w, nil, err)
		return
	}
	action := strings.TrimSpace(strings.ToLower(req.Action))
	if action == "lock_all_permissions" || action == "unlock_all_permissions" {
		cmds, err := h.IssueBulkAppPermissions(r.Context(), host, req.PackageName, action)
		respondOperator(w, map[string]any{"commands": cmds, "count": len(cmds)}, err)
		return
	}
	spec, err := buildDeviceAppControlSpec(req.Action, req.PackageName, req.Permission, req.State)
	if err != nil {
		respondOperator(w, nil, err)
		return
	}
	cmd, err := h.IssueDeviceControlCommand(r.Context(), host, spec)
	respondOperator(w, map[string]any{"command": cmd}, err)
}

type deviceActionRequest struct {
	Action              string `json:"action"`
	Policy              string `json:"policy,omitempty"`
	ConfirmWipe         bool   `json:"confirm_wipe,omitempty"`
	WipeExternalStorage *bool  `json:"wipe_external_storage,omitempty"`
}

// DeviceActionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/device-actions.
func (h Handler) DeviceActionHTTP(w http.ResponseWriter, r *http.Request) {
	hostID, err := parseHostPathID(r)
	if err != nil {
		respondOperator(w, nil, ErrInvalid)
		return
	}
	if h.AuthorizeWrite == nil {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	host, err := h.AuthorizeWrite(r, hostID)
	if err != nil || host.ID != hostID {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	var req deviceActionRequest
	if err := decode(w, r, &req); err != nil {
		respondOperator(w, nil, err)
		return
	}
	spec, err := buildDeviceActionSpec(req.Action, req.Policy, req.ConfirmWipe, req.WipeExternalStorage)
	if err != nil {
		respondOperator(w, nil, err)
		return
	}
	cmd, err := h.IssueDeviceControlCommand(r.Context(), host, spec)
	respondOperator(w, map[string]any{"command": cmd}, err)
}

// ListHostCommandsHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/commands.
func (h Handler) ListHostCommandsHTTP(w http.ResponseWriter, r *http.Request) {
	hostID, err := parseHostPathID(r)
	if err != nil {
		respondOperator(w, nil, ErrInvalid)
		return
	}
	if h.AuthorizeRead == nil {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	host, err := h.AuthorizeRead(r, hostID)
	if err != nil || host.ID != hostID {
		respondOperator(w, nil, contracts.ErrDenied)
		return
	}
	limit := 30
	if raw := strings.TrimSpace(r.URL.Query().Get("limit")); raw != "" {
		if parsed, parseErr := strconv.Atoi(raw); parseErr == nil && parsed > 0 {
			limit = parsed
		}
	}
	commands, err := h.ListHostCommands(r.Context(), host, limit)
	respondOperator(w, map[string]any{"commands": commands}, err)
}
