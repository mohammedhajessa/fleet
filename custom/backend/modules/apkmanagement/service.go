package apkmanagement

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	// APIPrefix matches the existing Android DPC route namespace.
	APIPrefix = "/api/v1/fleet/android_dpc"

	ScopeGlobal = "global"
	ScopeTeam   = "team"
	ScopeHost   = "host"

	PolicyAvailable   = "available"
	PolicyUnavailable = "unavailable"
	PolicyRequired    = "required"
	PolicyUninstall   = "uninstall"
	PolicyNone        = "none"

	CommandInstallApp   = "install_app"
	CommandUpdateApp    = "update_app"
	CommandUninstallApp = "uninstall_app"
)

var (
	ErrInvalid  = errors.New("invalid APK catalog request")
	ErrNotFound = errors.New("APK catalog item not found")
	ErrConflict = errors.New("an active catalog app already exists for this package")
)

type App struct {
	ID              uint64       `json:"id"`
	PackageName     string       `json:"package_name"`
	AppName         string       `json:"app_name"`
	VersionCode     string       `json:"version_code"`
	RealVersionCode uint64       `json:"real_version_code"`
	VersionName     string       `json:"version_name"`
	FileName        string       `json:"file_name"`
	SHA256          string       `json:"sha256"`
	SizeBytes       uint64       `json:"size_bytes"`
	APKURL          string       `json:"apk_url,omitempty"`
	GlobalPolicy    string       `json:"global_policy"`
	Assignments     []Assignment `json:"assignments,omitempty"`
	CreatedAt       time.Time    `json:"created_at"`
	UpdatedAt       time.Time    `json:"updated_at"`
}

type Assignment struct {
	ID        uint64    `json:"id"`
	AppID     uint64    `json:"app_id"`
	ScopeType string    `json:"scope_type"`
	ScopeID   uint64    `json:"scope_id"`
	Policy    string    `json:"policy"`
	UpdatedBy uint64    `json:"updated_by,omitempty"`
	UpdatedAt time.Time `json:"updated_at"`
}

// CatalogApp matches the exact wire contract consumed by Android DPC
// MainActivity.kt, CatalogPresentation.kt, and CommandExecutor.kt.
type CatalogApp struct {
	ID              uint64 `json:"id"`
	PackageName     string `json:"package_name"`
	AppName         string `json:"app_name"`
	VersionCode     string `json:"version_code"`
	RealVersionCode string `json:"real_version_code"`
	VersionName     string `json:"version_name"`
	FileName        string `json:"file_name"`
	SHA256          string `json:"sha256"`
	SizeBytes       uint64 `json:"size_bytes"`
	APKURL          string `json:"apk_url"`
}

// ObservedApp represents a package reported by the device's app_inventory.
type ObservedApp struct {
	PackageName        string `json:"package_name"`
	CatalogPackageName string `json:"catalog_package_name,omitempty"`
	AppName            string `json:"app_name,omitempty"`
	VersionName        string `json:"version_name,omitempty"`
	VersionCode        uint64 `json:"version_code,omitempty"`
}

// HostApp combines catalog metadata, effective assignment policy, observed
// installed state from device_reports, and the latest durable command state.
type HostApp struct {
	App
	EffectivePolicy      string     `json:"effective_policy"`
	EffectiveScope       string     `json:"effective_scope"`
	HostPolicy           string     `json:"host_policy"`
	TeamPolicy           string     `json:"team_policy"`
	Installed            bool       `json:"installed"`
	InstalledPackageName string     `json:"installed_package_name,omitempty"`
	InstalledVersionCode uint64     `json:"installed_version_code,omitempty"`
	InstalledVersionName string     `json:"installed_version_name,omitempty"`
	UpdateAvailable      bool       `json:"update_available"`
	LastCommandUUID      string     `json:"last_command_uuid,omitempty"`
	LastCommandType      string     `json:"last_command_type,omitempty"`
	LastCommandStatus    string     `json:"last_command_status,omitempty"`
	LastCommandError     string     `json:"last_command_error,omitempty"`
	LastCommandAt        *time.Time `json:"last_command_at,omitempty"`
}

type UploadInput struct {
	AppName      string
	VersionCode  string
	VersionName  string
	FileName     string
	GlobalPolicy string
	ScopeType    string
	ScopeID      uint64
	Policy       string
}

type Service struct {
	DB              *sql.DB
	Store           FileStore
	ServerURL       func(context.Context) (string, error)
	IssueAppCommand func(ctx context.Context, host contracts.Host, cmdType, packageName string, payload json.RawMessage) (contracts.AppCommand, error)
}

func ValidScope(scopeType string, scopeID uint64) bool {
	switch scopeType {
	case ScopeGlobal:
		return scopeID == 0
	case ScopeTeam, ScopeHost:
		return scopeID > 0
	default:
		return false
	}
}

func ValidPolicy(policy string) bool {
	return policy == PolicyAvailable || policy == PolicyUnavailable ||
		policy == PolicyRequired || policy == PolicyUninstall
}

func sanitizeFileName(name, pkg string) string {
	base := filepath.Base(strings.TrimSpace(name))
	if base == "" || base == "." || base == "/" || base == `\` {
		base = pkg + ".apk"
	}
	var b strings.Builder
	for _, r := range base {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') ||
			r == '.' || r == '-' || r == '_' {
			b.WriteRune(r)
		} else {
			b.WriteByte('_')
		}
	}
	clean := strings.Trim(b.String(), ".")
	if clean == "" {
		clean = pkg + ".apk"
	}
	if !strings.HasSuffix(strings.ToLower(clean), ".apk") {
		clean += ".apk"
	}
	if len(clean) > 255 {
		clean = clean[:251] + ".apk"
	}
	return clean
}

// ResolveEffectivePolicy computes the effective policy for a device with
// strict precedence: host > team > global > none.
func ResolveEffectivePolicy(assignments []Assignment, hostID, teamID uint64) (string, string) {
	var globalPolicy, teamPolicy, hostPolicy string
	for _, a := range assignments {
		switch a.ScopeType {
		case ScopeHost:
			if hostID > 0 && a.ScopeID == hostID {
				hostPolicy = a.Policy
			}
		case ScopeTeam:
			if teamID > 0 && a.ScopeID == teamID {
				teamPolicy = a.Policy
			}
		case ScopeGlobal:
			if a.ScopeID == 0 {
				globalPolicy = a.Policy
			}
		}
	}
	if hostPolicy != "" {
		return hostPolicy, ScopeHost
	}
	if teamPolicy != "" {
		return teamPolicy, ScopeTeam
	}
	if globalPolicy != "" {
		return globalPolicy, ScopeGlobal
	}
	return PolicyNone, PolicyNone
}

// ParseInstalledApps extracts observed installed packages from a serialized
// device_reports.app_inventory JSON document. EnrollmentWorker.buildAppInventory
// emits {"apps":[...]}, while older fixtures may emit {"app_inventory":[...]} or
// a bare array [...]. Entries marked hidden=true (BYOD removed apps) are ignored.
// Entries are indexed by both catalog_package_name (when reported) and package_name.
func ParseInstalledApps(appInventoryJSON []byte) map[string]ObservedApp {
	out := make(map[string]ObservedApp)
	trimmed := bytes.TrimSpace(appInventoryJSON)
	if len(trimmed) == 0 || string(trimmed) == "null" {
		return out
	}
	type rawApp struct {
		PackageName        string          `json:"package_name"`
		CatalogPackageName string          `json:"catalog_package_name"`
		AppName            string          `json:"app_name"`
		DisplayName        string          `json:"display_name"`
		VersionName        string          `json:"version_name"`
		VersionCode        json.RawMessage `json:"version_code"`
		Hidden             bool            `json:"hidden"`
	}
	var items []rawApp
	if trimmed[0] == '[' {
		if err := json.Unmarshal(trimmed, &items); err != nil {
			return out
		}
	} else {
		var doc struct {
			Apps         []rawApp `json:"apps"`
			AppInventory []rawApp `json:"app_inventory"`
		}
		if err := json.Unmarshal(trimmed, &doc); err != nil {
			return out
		}
		if len(doc.Apps) > 0 {
			items = doc.Apps
		} else {
			items = doc.AppInventory
		}
	}
	for _, item := range items {
		if item.PackageName == "" || item.Hidden {
			continue
		}
		var vc uint64
		if len(item.VersionCode) > 0 {
			raw := strings.Trim(strings.TrimSpace(string(item.VersionCode)), `"`)
			if parsed, err := strconv.ParseUint(raw, 10, 64); err == nil {
				vc = parsed
			}
		}
		name := item.AppName
		if name == "" {
			name = item.DisplayName
		}
		obs := ObservedApp{
			PackageName:        item.PackageName,
			CatalogPackageName: item.CatalogPackageName,
			AppName:            name,
			VersionName:        item.VersionName,
			VersionCode:        vc,
		}
		out[item.PackageName] = obs
		if item.CatalogPackageName != "" {
			out[item.CatalogPackageName] = obs
		}
	}
	return out
}

func (s Service) apkDownloadURL(ctx context.Context, appID uint64) string {
	if s.ServerURL == nil {
		return fmt.Sprintf("%s/apps/%d/apk", APIPrefix, appID)
	}
	base, err := s.ServerURL(ctx)
	if err != nil || strings.TrimSpace(base) == "" {
		return fmt.Sprintf("%s/apps/%d/apk", APIPrefix, appID)
	}
	return fmt.Sprintf("%s%s/apps/%d/apk", strings.TrimRight(base, "/"), APIPrefix, appID)
}

func unixMicroTime(us int64) time.Time {
	return time.UnixMicro(us).UTC()
}

func (s Service) ListApps(ctx context.Context, query string) ([]App, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	query = strings.TrimSpace(query)
	sqlStmt := `SELECT id,package_name,app_name,version_code,real_version_code,version_name,
		file_name,sha256,size_bytes,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_apps WHERE deleted_at IS NULL`
	var args []any
	if query != "" {
		like := "%" + query + "%"
		sqlStmt += ` AND (app_name LIKE ? OR package_name LIKE ?)`
		args = append(args, like, like)
	}
	sqlStmt += ` ORDER BY app_name ASC, id ASC`
	rows, err := s.DB.QueryContext(ctx, sqlStmt, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	apps := []App{}
	index := map[uint64]int{}
	for rows.Next() {
		var a App
		var createdUS, updatedUS int64
		if err := rows.Scan(&a.ID, &a.PackageName, &a.AppName, &a.VersionCode, &a.RealVersionCode,
			&a.VersionName, &a.FileName, &a.SHA256, &a.SizeBytes, &createdUS, &updatedUS); err != nil {
			return nil, err
		}
		a.CreatedAt = unixMicroTime(createdUS)
		a.UpdatedAt = unixMicroTime(updatedUS)
		a.GlobalPolicy = PolicyNone
		a.APKURL = s.apkDownloadURL(ctx, a.ID)
		index[a.ID] = len(apps)
		apps = append(apps, a)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if len(apps) == 0 {
		return apps, nil
	}
	aRows, err := s.DB.QueryContext(ctx, `SELECT id,app_id,scope_type,scope_id,policy,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_app_assignments WHERE deleted_at IS NULL ORDER BY app_id,scope_type,scope_id`)
	if err != nil {
		return nil, err
	}
	defer aRows.Close()
	for aRows.Next() {
		var asg Assignment
		var updatedUS int64
		if err := aRows.Scan(&asg.ID, &asg.AppID, &asg.ScopeType, &asg.ScopeID,
			&asg.Policy, &asg.UpdatedBy, &updatedUS); err != nil {
			return nil, err
		}
		asg.UpdatedAt = unixMicroTime(updatedUS)
		if pos, ok := index[asg.AppID]; ok {
			apps[pos].Assignments = append(apps[pos].Assignments, asg)
			if asg.ScopeType == ScopeGlobal && asg.ScopeID == 0 {
				apps[pos].GlobalPolicy = asg.Policy
			}
		}
	}
	return apps, aRows.Err()
}

func (s Service) GetApp(ctx context.Context, appID uint64) (App, error) {
	if s.DB == nil {
		return App{}, contracts.ErrDenied
	}
	if appID == 0 {
		return App{}, ErrInvalid
	}
	var a App
	var createdUS, updatedUS int64
	err := s.DB.QueryRowContext(ctx, `SELECT id,package_name,app_name,version_code,real_version_code,version_name,
		file_name,sha256,size_bytes,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_apps WHERE id=? AND deleted_at IS NULL`, appID).Scan(
		&a.ID, &a.PackageName, &a.AppName, &a.VersionCode, &a.RealVersionCode,
		&a.VersionName, &a.FileName, &a.SHA256, &a.SizeBytes, &createdUS, &updatedUS)
	if errors.Is(err, sql.ErrNoRows) {
		return App{}, ErrNotFound
	}
	if err != nil {
		return App{}, err
	}
	a.CreatedAt = unixMicroTime(createdUS)
	a.UpdatedAt = unixMicroTime(updatedUS)
	a.GlobalPolicy = PolicyNone
	a.APKURL = s.apkDownloadURL(ctx, a.ID)
	rows, err := s.DB.QueryContext(ctx, `SELECT id,app_id,scope_type,scope_id,policy,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_app_assignments WHERE app_id=? AND deleted_at IS NULL ORDER BY scope_type,scope_id`, appID)
	if err != nil {
		return App{}, err
	}
	defer rows.Close()
	for rows.Next() {
		var asg Assignment
		var asgUpdatedUS int64
		if err := rows.Scan(&asg.ID, &asg.AppID, &asg.ScopeType, &asg.ScopeID,
			&asg.Policy, &asg.UpdatedBy, &asgUpdatedUS); err != nil {
			return App{}, err
		}
		asg.UpdatedAt = unixMicroTime(asgUpdatedUS)
		a.Assignments = append(a.Assignments, asg)
		if asg.ScopeType == ScopeGlobal && asg.ScopeID == 0 {
			a.GlobalPolicy = asg.Policy
		}
	}
	return a, rows.Err()
}

func (s Service) CreateApp(ctx context.Context, staged StagedAPK, input UploadInput, actorID uint64) (App, error) {
	if s.DB == nil {
		return App{}, contracts.ErrDenied
	}
	if !ValidPackageName(staged.Metadata.PackageName) || !isHex64(staged.SHA256) || staged.SizeBytes == 0 {
		return App{}, ErrInvalid
	}
	appName := strings.TrimSpace(input.AppName)
	if appName == "" {
		appName = staged.Metadata.PackageName
	}
	if utf8.RuneCountInString(appName) > 255 {
		return App{}, ErrInvalid
	}
	versionCode := strings.TrimSpace(input.VersionCode)
	if versionCode == "" {
		versionCode = strconv.FormatUint(staged.Metadata.VersionCode, 10)
	}
	if len(versionCode) > 64 {
		return App{}, ErrInvalid
	}
	versionName := strings.TrimSpace(input.VersionName)
	if versionName == "" {
		versionName = staged.Metadata.VersionName
	}
	if versionName == "" {
		versionName = versionCode
	}
	if utf8.RuneCountInString(versionName) > 128 {
		return App{}, ErrInvalid
	}
	scopeType := strings.TrimSpace(input.ScopeType)
	scopeID := input.ScopeID
	policy := strings.TrimSpace(input.Policy)
	if policy == "" && input.GlobalPolicy != "" {
		scopeType = ScopeGlobal
		scopeID = 0
		policy = strings.TrimSpace(input.GlobalPolicy)
	}
	if policy != "" {
		if scopeType == "" {
			scopeType = ScopeGlobal
			scopeID = 0
		}
		if !ValidScope(scopeType, scopeID) || !ValidPolicy(policy) {
			return App{}, ErrInvalid
		}
	}
	fileName := sanitizeFileName(input.FileName, staged.Metadata.PackageName)

	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return App{}, err
	}
	defer tx.Rollback()

	var existingID uint64
	err = tx.QueryRowContext(ctx, `SELECT id FROM dpc_apps WHERE package_name=? AND deleted_at IS NULL FOR UPDATE`,
		staged.Metadata.PackageName).Scan(&existingID)
	if err == nil {
		return App{}, ErrConflict
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return App{}, err
	}

	res, err := tx.ExecContext(ctx, `INSERT INTO dpc_apps
		(package_name,app_name,version_code,real_version_code,version_name,file_name,sha256,size_bytes,created_by,created_at,updated_at)
		VALUES (?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))`,
		staged.Metadata.PackageName, appName, versionCode, staged.Metadata.VersionCode,
		versionName, fileName, staged.SHA256, staged.SizeBytes, actorID)
	if err != nil {
		return App{}, err
	}
	id, err := res.LastInsertId()
	if err != nil {
		return App{}, err
	}
	if policy != "" {
		_, err = tx.ExecContext(ctx, `INSERT INTO dpc_app_assignments
			(app_id,scope_type,scope_id,policy,updated_by,created_at,updated_at)
			VALUES (?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))`,
			id, scopeType, scopeID, policy, actorID)
		if err != nil {
			return App{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return App{}, err
	}
	if policy == PolicyRequired || policy == PolicyUninstall {
		_ = s.ReconcileAppPolicies(ctx, uint64(id))
	}
	return s.GetApp(ctx, uint64(id))
}

func (s Service) UpdateApp(ctx context.Context, appID uint64, staged *StagedAPK, input UploadInput, actorID uint64) (App, error) {
	if s.DB == nil {
		return App{}, contracts.ErrDenied
	}
	if appID == 0 {
		return App{}, ErrInvalid
	}
	if input.GlobalPolicy != "" && !ValidPolicy(input.GlobalPolicy) {
		return App{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return App{}, err
	}
	defer tx.Rollback()

	var cur App
	err = tx.QueryRowContext(ctx, `SELECT id,package_name,app_name,version_code,real_version_code,version_name,file_name,sha256,size_bytes
		FROM dpc_apps WHERE id=? AND deleted_at IS NULL FOR UPDATE`, appID).Scan(
		&cur.ID, &cur.PackageName, &cur.AppName, &cur.VersionCode, &cur.RealVersionCode,
		&cur.VersionName, &cur.FileName, &cur.SHA256, &cur.SizeBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return App{}, ErrNotFound
	}
	if err != nil {
		return App{}, err
	}

	appName := strings.TrimSpace(input.AppName)
	if appName == "" {
		appName = cur.AppName
	}
	if utf8.RuneCountInString(appName) > 255 {
		return App{}, ErrInvalid
	}
	versionCode := strings.TrimSpace(input.VersionCode)
	versionName := strings.TrimSpace(input.VersionName)
	realVersionCode := cur.RealVersionCode
	fileName := cur.FileName
	digest := cur.SHA256
	sizeBytes := cur.SizeBytes

	if staged != nil {
		if !ValidPackageName(staged.Metadata.PackageName) || !isHex64(staged.SHA256) || staged.SizeBytes == 0 {
			return App{}, ErrInvalid
		}
		realVersionCode = staged.Metadata.VersionCode
		digest = staged.SHA256
		sizeBytes = staged.SizeBytes
		fileName = sanitizeFileName(input.FileName, cur.PackageName)
		if versionCode == "" {
			versionCode = strconv.FormatUint(staged.Metadata.VersionCode, 10)
		}
		if versionName == "" {
			versionName = staged.Metadata.VersionName
		}
	}
	if versionCode == "" {
		versionCode = cur.VersionCode
	}
	if versionName == "" {
		versionName = cur.VersionName
	}
	if len(versionCode) > 64 || utf8.RuneCountInString(versionName) > 128 {
		return App{}, ErrInvalid
	}

	_, err = tx.ExecContext(ctx, `UPDATE dpc_apps SET app_name=?,version_code=?,real_version_code=?,version_name=?,
		file_name=?,sha256=?,size_bytes=?,updated_at=UTC_TIMESTAMP(6) WHERE id=? AND deleted_at IS NULL`,
		appName, versionCode, realVersionCode, versionName, fileName, digest, sizeBytes, appID)
	if err != nil {
		return App{}, err
	}
	if input.GlobalPolicy != "" {
		_, err = tx.ExecContext(ctx, `INSERT INTO dpc_app_assignments
			(app_id,scope_type,scope_id,policy,updated_by,created_at,updated_at,deleted_at)
			VALUES (?,'global',0,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),NULL)
			ON DUPLICATE KEY UPDATE policy=VALUES(policy),updated_by=VALUES(updated_by),
			updated_at=UTC_TIMESTAMP(6),deleted_at=NULL`,
			appID, input.GlobalPolicy, actorID)
		if err != nil {
			return App{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return App{}, err
	}
	if staged != nil || input.GlobalPolicy == PolicyRequired || input.GlobalPolicy == PolicyUninstall {
		_ = s.ReconcileAppPolicies(ctx, appID)
	}
	return s.GetApp(ctx, appID)
}

func (s Service) DeleteApp(ctx context.Context, appID uint64) error {
	if s.DB == nil {
		return contracts.ErrDenied
	}
	if appID == 0 {
		return ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, `UPDATE dpc_apps SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE id=? AND deleted_at IS NULL`, appID)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		return ErrNotFound
	}
	_, err = tx.ExecContext(ctx, `UPDATE dpc_app_assignments SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE app_id=? AND deleted_at IS NULL`, appID)
	if err != nil {
		return err
	}
	return tx.Commit()
}

func (s Service) UpsertAssignment(ctx context.Context, appID uint64, scopeType string, scopeID uint64, policy string, actorID uint64) (Assignment, error) {
	if s.DB == nil {
		return Assignment{}, contracts.ErrDenied
	}
	if appID == 0 || !ValidScope(scopeType, scopeID) || !ValidPolicy(policy) {
		return Assignment{}, ErrInvalid
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return Assignment{}, err
	}
	defer tx.Rollback()
	var exists int
	err = tx.QueryRowContext(ctx, `SELECT 1 FROM dpc_apps WHERE id=? AND deleted_at IS NULL`, appID).Scan(&exists)
	if errors.Is(err, sql.ErrNoRows) {
		return Assignment{}, ErrNotFound
	}
	if err != nil {
		return Assignment{}, err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO dpc_app_assignments
		(app_id,scope_type,scope_id,policy,updated_by,created_at,updated_at,deleted_at)
		VALUES (?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),NULL)
		ON DUPLICATE KEY UPDATE policy=VALUES(policy),updated_by=VALUES(updated_by),
		updated_at=UTC_TIMESTAMP(6),deleted_at=NULL`,
		appID, scopeType, scopeID, policy, actorID)
	if err != nil {
		return Assignment{}, err
	}
	var asg Assignment
	var updatedUS int64
	err = tx.QueryRowContext(ctx, `SELECT id,app_id,scope_type,scope_id,policy,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_app_assignments WHERE app_id=? AND scope_type=? AND scope_id=? AND deleted_at IS NULL`,
		appID, scopeType, scopeID).Scan(&asg.ID, &asg.AppID, &asg.ScopeType, &asg.ScopeID,
		&asg.Policy, &asg.UpdatedBy, &updatedUS)
	if err != nil {
		return Assignment{}, err
	}
	asg.UpdatedAt = unixMicroTime(updatedUS)
	if err := tx.Commit(); err != nil {
		return Assignment{}, err
	}
	if policy == PolicyRequired || policy == PolicyUninstall {
		_ = s.ReconcileAppPolicies(ctx, appID)
	}
	return asg, nil
}

func (s Service) DeleteAssignment(ctx context.Context, appID uint64, scopeType string, scopeID uint64) error {
	if s.DB == nil {
		return contracts.ErrDenied
	}
	if appID == 0 || !ValidScope(scopeType, scopeID) {
		return ErrInvalid
	}
	_, err := s.DB.ExecContext(ctx, `UPDATE dpc_app_assignments
		SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE app_id=? AND scope_type=? AND scope_id=? AND deleted_at IS NULL`,
		appID, scopeType, scopeID)
	if err != nil {
		return err
	}
	// Removing a host/team override may expose an inherited Required or Uninstall policy.
	_ = s.ReconcileAppPolicies(ctx, appID)
	return nil
}

func (s Service) loadScopedAssignments(ctx context.Context, hostID, teamID uint64) (map[uint64][]Assignment, error) {
	rows, err := s.DB.QueryContext(ctx, `SELECT id,app_id,scope_type,scope_id,policy,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01',updated_at)
		FROM dpc_app_assignments WHERE deleted_at IS NULL
		AND ((scope_type='global' AND scope_id=0)
		  OR (scope_type='team' AND scope_id=?)
		  OR (scope_type='host' AND scope_id=?))`, teamID, hostID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	byApp := map[uint64][]Assignment{}
	for rows.Next() {
		var a Assignment
		var updatedUS int64
		if err := rows.Scan(&a.ID, &a.AppID, &a.ScopeType, &a.ScopeID, &a.Policy, &a.UpdatedBy, &updatedUS); err != nil {
			return nil, err
		}
		a.UpdatedAt = unixMicroTime(updatedUS)
		byApp[a.AppID] = append(byApp[a.AppID], a)
	}
	return byApp, rows.Err()
}

// DeviceCatalog returns the self-service catalog apps visible inside the
// Android Fleet DPC app (host > team > global). Only "available" apps are
// shown for manual self-service install; "required" apps are automatically
// installed silently by the server via durable install_app/update_app commands.
func (s Service) DeviceCatalog(ctx context.Context, dev contracts.AuthenticatedDevice) ([]CatalogApp, error) {
	if s.DB == nil || dev.Host.ID == 0 || dev.OperationID == "" {
		return nil, contracts.ErrDenied
	}
	byApp, err := s.loadScopedAssignments(ctx, dev.Host.ID, dev.Host.Team)
	if err != nil {
		return nil, err
	}
	rows, err := s.DB.QueryContext(ctx, `SELECT id,package_name,app_name,version_code,real_version_code,version_name,
		file_name,sha256,size_bytes FROM dpc_apps WHERE deleted_at IS NULL ORDER BY app_name ASC, id ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []CatalogApp{}
	for rows.Next() {
		var id, realVC, size uint64
		var pkg, name, vc, vn, fname, digest string
		if err := rows.Scan(&id, &pkg, &name, &vc, &realVC, &vn, &fname, &digest, &size); err != nil {
			return nil, err
		}
		eff, _ := ResolveEffectivePolicy(byApp[id], dev.Host.ID, dev.Host.Team)
		if eff != PolicyAvailable {
			continue
		}
		out = append(out, CatalogApp{
			ID:              id,
			PackageName:     pkg,
			AppName:         name,
			VersionCode:     vc,
			RealVersionCode: strconv.FormatUint(realVC, 10),
			VersionName:     vn,
			FileName:        fname,
			SHA256:          digest,
			SizeBytes:       size,
			APKURL:          s.apkDownloadURL(ctx, id),
		})
	}
	return out, rows.Err()
}

// AuthorizeDeviceDownload verifies that an authenticated device is permitted to
// download appID (either via effective catalog policy or via an active pending
// install_app/update_app command for this exact host generation).
func (s Service) AuthorizeDeviceDownload(ctx context.Context, dev contracts.AuthenticatedDevice, appID uint64) (App, error) {
	if s.DB == nil || dev.Host.ID == 0 || dev.OperationID == "" {
		return App{}, contracts.ErrDenied
	}
	if appID == 0 {
		return App{}, ErrInvalid
	}
	app, err := s.GetApp(ctx, appID)
	if err != nil {
		return App{}, err
	}
	eff, _ := ResolveEffectivePolicy(app.Assignments, dev.Host.ID, dev.Host.Team)
	if eff == PolicyAvailable || eff == PolicyRequired {
		return app, nil
	}
	// Host-only install/update commands can target an app even when it is not
	// broadly listed in the catalog; authorize only if a matching pending
	// command exists for this exact device generation.
	var allowed bool
	err = s.DB.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM device_commands
		WHERE operation_id=? AND generation=? AND status='pending'
		  AND expires_at>UTC_TIMESTAMP(6)
		  AND command_type IN ('install_app','update_app')
		  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.app_id')) AS UNSIGNED)=?
		  AND LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.sha256')))=LOWER(?))`,
		dev.OperationID, dev.Host.Generation, appID, app.SHA256).Scan(&allowed)
	if err != nil {
		return App{}, err
	}
	if !allowed {
		return App{}, contracts.ErrDenied
	}
	return app, nil
}

type latestAppCommand struct {
	UUID   string
	Type   string
	Status string
	Error  string
	At     time.Time
}

// ListHostApps returns the full per-host view combining catalog apps, effective
// policies, observed installed versions from device_reports, and latest
// install/update/uninstall command outcomes.
func (s Service) ListHostApps(ctx context.Context, host contracts.Host) ([]HostApp, error) {
	if s.DB == nil || host.ID == 0 {
		return nil, contracts.ErrDenied
	}
	apps, err := s.ListApps(ctx, "")
	if err != nil {
		return nil, err
	}
	byApp, err := s.loadScopedAssignments(ctx, host.ID, host.Team)
	if err != nil {
		return nil, err
	}

	var op string
	var invBytes []byte
	err = s.DB.QueryRowContext(ctx, `SELECT r.operation_id, dr.app_inventory
		FROM reservations r LEFT JOIN device_reports dr USING(operation_id)
		WHERE r.host_id=? AND r.proposed_uuid=UUID_TO_BIN(?) AND r.state='active'`,
		host.ID, host.UUID).Scan(&op, &invBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, contracts.ErrDenied
	}
	if err != nil {
		return nil, err
	}
	installed := ParseInstalledApps(invBytes)

	latestCmds := map[string]latestAppCommand{}
	if op != "" {
		cmdRows, err := s.DB.QueryContext(ctx, `SELECT BIN_TO_UUID(command_uuid),command_type,status,
			COALESCE(error_message,''),payload,
			TIMESTAMPDIFF(MICROSECOND,'1970-01-01',COALESCE(resolved_at,created_at))
			FROM device_commands
			WHERE operation_id=? AND generation=?
			  AND command_type IN ('install_app','update_app','uninstall_app')
			ORDER BY created_at DESC LIMIT 200`, op, host.Generation)
		if err != nil {
			return nil, err
		}
		defer cmdRows.Close()
		for cmdRows.Next() {
			var c latestAppCommand
			var payload []byte
			var atUS int64
			if err := cmdRows.Scan(&c.UUID, &c.Type, &c.Status, &c.Error, &payload, &atUS); err != nil {
				return nil, err
			}
			c.At = unixMicroTime(atUS)
			var p struct {
				PackageName string `json:"package_name"`
			}
			if json.Unmarshal(payload, &p) == nil && p.PackageName != "" {
				if _, seen := latestCmds[p.PackageName]; !seen {
					latestCmds[p.PackageName] = c
				}
			}
		}
		if err := cmdRows.Err(); err != nil {
			return nil, err
		}
	}

	out := make([]HostApp, 0, len(apps))
	for _, a := range apps {
		scoped := byApp[a.ID]
		eff, scope := ResolveEffectivePolicy(scoped, host.ID, host.Team)
		ha := HostApp{
			App:             a,
			EffectivePolicy: eff,
			EffectiveScope:  scope,
			HostPolicy:      PolicyNone,
			TeamPolicy:      PolicyNone,
		}
		for _, asg := range scoped {
			if asg.ScopeType == ScopeHost && asg.ScopeID == host.ID {
				ha.HostPolicy = asg.Policy
			} else if asg.ScopeType == ScopeTeam && asg.ScopeID == host.Team {
				ha.TeamPolicy = asg.Policy
			}
		}
		if obs, ok := installed[a.PackageName]; ok {
			ha.Installed = true
			ha.InstalledPackageName = obs.PackageName
			ha.InstalledVersionCode = obs.VersionCode
			ha.InstalledVersionName = obs.VersionName
			if a.RealVersionCode > obs.VersionCode {
				ha.UpdateAvailable = true
			}
		}
		if cmd, ok := latestCmds[a.PackageName]; ok {
			ha.LastCommandUUID = cmd.UUID
			ha.LastCommandType = cmd.Type
			ha.LastCommandStatus = cmd.Status
			ha.LastCommandError = cmd.Error
			at := cmd.At
			ha.LastCommandAt = &at
		}
		out = append(out, ha)
	}
	return out, nil
}

// IssueHostAppAction queues a durable install_app, update_app, or uninstall_app
// command for host against appID, superseding any older pending action for the
// same package.
func (s Service) IssueHostAppAction(ctx context.Context, host contracts.Host, appID uint64, action string) (contracts.AppCommand, error) {
	if s.DB == nil || s.IssueAppCommand == nil {
		return contracts.AppCommand{}, contracts.ErrDenied
	}
	if appID == 0 || (action != CommandInstallApp && action != CommandUpdateApp && action != CommandUninstallApp) {
		return contracts.AppCommand{}, ErrInvalid
	}
	app, err := s.GetApp(ctx, appID)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	var payloadObj map[string]any
	if action == CommandUninstallApp {
		payloadObj = map[string]any{
			"app_id":       app.ID,
			"package_name": app.PackageName,
		}
	} else {
		// Confirm the artifact bytes exist on disk before queueing a download command.
		f, _, err := s.Store.Open(app.SHA256)
		if err != nil {
			return contracts.AppCommand{}, err
		}
		_ = f.Close()
		payloadObj = map[string]any{
			"app_id":       app.ID,
			"package_name": app.PackageName,
			"apk_url":      s.apkDownloadURL(ctx, app.ID),
			"sha256":       app.SHA256,
			"version_code": app.VersionCode,
			"version_name": app.VersionName,
		}
	}
	raw, err := json.Marshal(payloadObj)
	if err != nil {
		return contracts.AppCommand{}, err
	}
	return s.IssueAppCommand(ctx, host, action, app.PackageName, raw)
}

func (s Service) hasActiveOrRecentInstallAttempt(ctx context.Context, op string, generation, appID uint64, sha256 string, includeRecentError bool) (bool, error) {
	query := `SELECT EXISTS(
		SELECT 1 FROM device_commands
		WHERE operation_id=? AND generation=?
		  AND command_type IN ('install_app','update_app')
		  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.app_id')) AS UNSIGNED)=?
		  AND LOWER(JSON_UNQUOTE(JSON_EXTRACT(payload, '$.sha256')))=LOWER(?)
		  AND (
			(status='pending' AND expires_at>UTC_TIMESTAMP(6))`
	if includeRecentError {
		query += ` OR (status='error' AND COALESCE(error_code,'')<>'superseded' AND resolved_at > UTC_TIMESTAMP(6) - INTERVAL 15 MINUTE)`
	}
	query += `))`
	var exists bool
	err := s.DB.QueryRowContext(ctx, query, op, generation, appID, sha256).Scan(&exists)
	return exists, err
}

func (s Service) hasActiveOrRecentUninstallAttempt(ctx context.Context, op string, generation uint64, packageName string, includeRecentError bool) (bool, error) {
	query := `SELECT EXISTS(
		SELECT 1 FROM device_commands
		WHERE operation_id=? AND generation=?
		  AND command_type='uninstall_app'
		  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.package_name'))=?
		  AND (
			(status='pending' AND expires_at>UTC_TIMESTAMP(6))`
	if includeRecentError {
		query += ` OR (status='error' AND COALESCE(error_code,'')<>'superseded' AND resolved_at > UTC_TIMESTAMP(6) - INTERVAL 15 MINUTE)`
	}
	query += `))`
	var exists bool
	err := s.DB.QueryRowContext(ctx, query, op, generation, packageName).Scan(&exists)
	return exists, err
}

func (s Service) hasPendingOrRecentInstallForPackage(ctx context.Context, op string, generation uint64, packageName string) (bool, error) {
	var exists bool
	err := s.DB.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM device_commands
		WHERE operation_id=? AND generation=?
		  AND command_type IN ('install_app','update_app')
		  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.package_name'))=?
		  AND (
			(status='pending' AND expires_at>UTC_TIMESTAMP(6))
			OR (status='acknowledged' AND resolved_at > UTC_TIMESTAMP(6) - INTERVAL 10 MINUTE)
		  ))`, op, generation, packageName).Scan(&exists)
	return exists, err
}

// ReconcileAppPolicies inspects active enrolled DPC hosts and immediately
// queues install_app/update_app (for effective "required") or uninstall_app
// (for effective "uninstall") plus Wake so devices converge immediately.
func (s Service) ReconcileAppPolicies(ctx context.Context, appID uint64) error {
	if s.DB == nil || s.IssueAppCommand == nil || appID == 0 {
		return nil
	}
	app, err := s.GetApp(ctx, appID)
	if err != nil {
		return err
	}

	rows, err := s.DB.QueryContext(ctx, `SELECT r.operation_id,r.host_id,BIN_TO_UUID(r.proposed_uuid),
		r.team_id,r.generation,dr.app_inventory
		FROM reservations r
		JOIN enrollment e USING(operation_id)
		LEFT JOIN device_reports dr USING(operation_id)
		WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released`)
	if err != nil {
		return err
	}
	type candidate struct {
		op        string
		host      contracts.Host
		effective string
		installed map[string]ObservedApp
	}
	var targets []candidate
	for rows.Next() {
		var op string
		var host contracts.Host
		var invBytes []byte
		if err := rows.Scan(&op, &host.ID, &host.UUID, &host.Team, &host.Generation, &invBytes); err != nil {
			_ = rows.Close()
			return err
		}
		eff, _ := ResolveEffectivePolicy(app.Assignments, host.ID, host.Team)
		if eff != PolicyRequired && eff != PolicyUninstall {
			continue
		}
		targets = append(targets, candidate{
			op:        op,
			host:      host,
			effective: eff,
			installed: ParseInstalledApps(invBytes),
		})
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return err
	}
	_ = rows.Close()

	for _, t := range targets {
		obs, isInstalled := t.installed[app.PackageName]
		switch t.effective {
		case PolicyRequired:
			if isInstalled && obs.VersionCode >= app.RealVersionCode {
				continue
			}
			already, err := s.hasActiveOrRecentInstallAttempt(ctx, t.op, t.host.Generation, app.ID, app.SHA256, false)
			if err != nil || already {
				continue
			}
			action := CommandInstallApp
			if isInstalled {
				action = CommandUpdateApp
			}
			_, _ = s.IssueHostAppAction(ctx, t.host, app.ID, action)

		case PolicyUninstall:
			shouldUninstall := isInstalled
			if !shouldUninstall {
				recentInstall, rErr := s.hasPendingOrRecentInstallForPackage(ctx, t.op, t.host.Generation, app.PackageName)
				if rErr == nil && recentInstall {
					shouldUninstall = true
				}
			}
			if !shouldUninstall {
				continue
			}
			already, err := s.hasActiveOrRecentUninstallAttempt(ctx, t.op, t.host.Generation, app.PackageName, false)
			if err != nil || already {
				continue
			}
			_, _ = s.IssueHostAppAction(ctx, t.host, app.ID, CommandUninstallApp)
		}
	}
	return nil
}

// ReconcileDevicePolicies ensures a single active DPC host converges on both
// "required" (auto-install/update) and "uninstall" (auto-uninstall) catalog
// policies based on its latest committed device_reports.app_inventory.
func (s Service) ReconcileDevicePolicies(ctx context.Context, op string, host contracts.Host) {
	if s.DB == nil || s.IssueAppCommand == nil || op == "" || host.ID == 0 {
		return
	}
	byApp, err := s.loadScopedAssignments(ctx, host.ID, host.Team)
	if err != nil || len(byApp) == 0 {
		return
	}
	var invBytes []byte
	err = s.DB.QueryRowContext(ctx, `SELECT app_inventory FROM device_reports WHERE operation_id=?`, op).Scan(&invBytes)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return
	}
	installed := ParseInstalledApps(invBytes)

	rows, err := s.DB.QueryContext(ctx, `SELECT id,package_name,real_version_code,sha256
		FROM dpc_apps WHERE deleted_at IS NULL`)
	if err != nil {
		return
	}
	type enforcedApp struct {
		id              uint64
		packageName     string
		realVersionCode uint64
		sha256          string
		effective       string
	}
	var pendingApps []enforcedApp
	for rows.Next() {
		var ea enforcedApp
		if err := rows.Scan(&ea.id, &ea.packageName, &ea.realVersionCode, &ea.sha256); err != nil {
			_ = rows.Close()
			return
		}
		eff, _ := ResolveEffectivePolicy(byApp[ea.id], host.ID, host.Team)
		if eff != PolicyRequired && eff != PolicyUninstall {
			continue
		}
		ea.effective = eff
		pendingApps = append(pendingApps, ea)
	}
	_ = rows.Close()

	for _, ea := range pendingApps {
		obs, isInstalled := installed[ea.packageName]
		switch ea.effective {
		case PolicyRequired:
			if isInstalled && obs.VersionCode >= ea.realVersionCode {
				continue
			}
			already, err := s.hasActiveOrRecentInstallAttempt(ctx, op, host.Generation, ea.id, ea.sha256, true)
			if err != nil || already {
				continue
			}
			action := CommandInstallApp
			if isInstalled {
				action = CommandUpdateApp
			}
			_, _ = s.IssueHostAppAction(ctx, host, ea.id, action)

		case PolicyUninstall:
			if !isInstalled {
				continue
			}
			already, err := s.hasActiveOrRecentUninstallAttempt(ctx, op, host.Generation, ea.packageName, true)
			if err != nil || already {
				continue
			}
			_, _ = s.IssueHostAppAction(ctx, host, ea.id, CommandUninstallApp)
		}
	}
}

// ReconcileRequiredForDevice delegates to ReconcileDevicePolicies for backwards compatibility.
func (s Service) ReconcileRequiredForDevice(ctx context.Context, op string, host contracts.Host) {
	s.ReconcileDevicePolicies(ctx, op, host)
}

