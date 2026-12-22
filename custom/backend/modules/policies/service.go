package policies

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const (
	ScopeGlobal = "global"
	ScopeTeam   = "team"
	ScopeHost   = "host"

	ModeInclude = "include"
	ModeExclude = "exclude"

	StatusNone     = "none"
	StatusPending  = "pending"
	StatusVerified = "verified"
	StatusFailed   = "failed"
	StatusConflict = "conflict"

	// driftRepairCooldown prevents back-to-back apply_profile loops during
	// heartbeat reconciliation so 600+ devices stay quiet and stable.
	driftRepairCooldown = 10 * time.Minute
)

// ProfileTarget binds a profile to all devices (global), a Fleet (team), or a specific host.
type ProfileTarget struct {
	ID        uint64    `json:"id"`
	ProfileID uint64    `json:"profile_id"`
	ScopeType string    `json:"scope_type"`
	ScopeID   uint64    `json:"scope_id"`
	Mode      string    `json:"mode"`
	UpdatedBy uint64    `json:"updated_by"`
	CreatedAt time.Time `json:"created_at"`
	UpdatedAt time.Time `json:"updated_at"`
}

// TargetInput defines a target binding submitted by an operator.
type TargetInput struct {
	ScopeType string `json:"scope_type"`
	ScopeID   uint64 `json:"scope_id"`
	Mode      string `json:"mode"`
}

// Profile is a managed Android DPC configuration profile stored in fleet_custom.
type Profile struct {
	ID          uint64          `json:"id"`
	Name        string          `json:"name"`
	Description string          `json:"description"`
	ProfileJSON json.RawMessage `json:"profile_json"`
	Checksum    string          `json:"checksum"`
	Enabled     bool            `json:"enabled"`
	CreatedBy   uint64          `json:"created_by"`
	UpdatedBy   uint64          `json:"updated_by"`
	CreatedAt   time.Time       `json:"created_at"`
	UpdatedAt   time.Time       `json:"updated_at"`
	Targets     []ProfileTarget `json:"targets"`
}

// ProfileInput carries operator input for creating or updating a profile.
type ProfileInput struct {
	Name        string          `json:"name"`
	Description string          `json:"description"`
	ProfileJSON json.RawMessage `json:"profile_json"`
	Enabled     *bool           `json:"enabled,omitempty"`
	Targets     []TargetInput   `json:"targets,omitempty"`
}

// ProfileRef identifies one profile contributing to a host's merged desired policy.
type ProfileRef struct {
	ID       uint64 `json:"id"`
	Name     string `json:"name"`
	Checksum string `json:"checksum"`
}

// HostProfileState represents the live profile verification state for one DPC host.
type HostProfileState struct {
	HostID           uint64          `json:"host_id"`
	Generation       uint64          `json:"generation"`
	Status           string          `json:"status"`
	DesiredChecksum  string          `json:"desired_checksum"`
	ReportedChecksum string          `json:"reported_checksum"`
	ReadBackChecksum string          `json:"read_back_checksum"`
	DesiredProfile   json.RawMessage `json:"desired_profile,omitempty"`
	Verification     json.RawMessage `json:"verification,omitempty"`
	LastCommandUUID  string          `json:"last_command_uuid,omitempty"`
	LastError        string          `json:"last_error,omitempty"`
	UpdatedAt        *time.Time      `json:"updated_at,omitempty"`
	AppliedProfiles  []ProfileRef    `json:"applied_profiles"`
}

// ProfileSummary aggregates verification counts across active DPC hosts.
type ProfileSummary struct {
	TotalHosts int `json:"total_hosts"`
	Verified   int `json:"verified"`
	Verifying  int `json:"verifying"`
	Pending    int `json:"pending"`
	Failed     int `json:"failed"`
	Conflict   int `json:"conflict"`
	None       int `json:"none"`
}

// Service owns Android DPC configuration profiles, targeting, reconciliation, and OS verification state.
type Service struct {
	DB                  *sql.DB
	IssueProfileCommand func(context.Context, contracts.Host, json.RawMessage) (contracts.AppCommand, error)
	LogError            func(context.Context, string, error)
}

func isDuplicateErr(err error) bool {
	if err == nil {
		return false
	}
	msg := err.Error()
	return strings.Contains(msg, "1062") || strings.Contains(msg, "Duplicate entry")
}

func normalizeScopeTarget(scopeType string, scopeID uint64, mode string) (string, uint64, string, error) {
	scopeType = strings.TrimSpace(scopeType)
	mode = strings.TrimSpace(mode)
	if mode == "" {
		mode = ModeInclude
	}
	if mode != ModeInclude && mode != ModeExclude {
		return "", 0, "", invalidErr("mode must be include or exclude")
	}
	switch scopeType {
	case ScopeGlobal:
		if scopeID != 0 {
			return "", 0, "", invalidErr("global target requires scope_id=0")
		}
		if mode != ModeInclude {
			return "", 0, "", invalidErr("global target only supports mode=include")
		}
	case ScopeTeam, ScopeHost:
		if scopeID == 0 {
			return "", 0, "", invalidErr("%s target requires positive scope_id", scopeType)
		}
	default:
		return "", 0, "", invalidErr("scope_type must be global, team, or host")
	}
	return scopeType, scopeID, mode, nil
}

func validateNameAndDesc(name, desc string) (string, string, error) {
	name = strings.TrimSpace(name)
	desc = strings.TrimSpace(desc)
	if name == "" || !utf8.ValidString(name) || utf8.RuneCountInString(name) > 255 {
		return "", "", invalidErr("name must be 1..255 valid UTF-8 characters")
	}
	if !utf8.ValidString(desc) || utf8.RuneCountInString(desc) > 1024 {
		return "", "", invalidErr("description must be at most 1024 valid UTF-8 characters")
	}
	return name, desc, nil
}

func normalizeChecksum(s string) string {
	s = strings.ToLower(strings.TrimSpace(s))
	if len(s) != 64 {
		return ""
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
			return ""
		}
	}
	return s
}

func truncateText(s string, maxRunes int) string {
	if utf8.RuneCountInString(s) <= maxRunes {
		return s
	}
	out := make([]rune, 0, maxRunes)
	for _, r := range s {
		if len(out) >= maxRunes {
			break
		}
		out = append(out, r)
	}
	return string(out)
}

func (s Service) loadTargetsMap(ctx context.Context) (map[uint64][]ProfileTarget, error) {
	rows, err := s.DB.QueryContext(ctx, `SELECT id,profile_id,scope_type,scope_id,mode,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_profile_targets WHERE deleted_at IS NULL ORDER BY profile_id ASC, id ASC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[uint64][]ProfileTarget{}
	for rows.Next() {
		var t ProfileTarget
		var createdUS, updatedUS int64
		if err := rows.Scan(&t.ID, &t.ProfileID, &t.ScopeType, &t.ScopeID, &t.Mode, &t.UpdatedBy, &createdUS, &updatedUS); err != nil {
			return nil, err
		}
		t.CreatedAt = time.UnixMicro(createdUS).UTC()
		t.UpdatedAt = time.UnixMicro(updatedUS).UTC()
		out[t.ProfileID] = append(out[t.ProfileID], t)
	}
	return out, rows.Err()
}

// ListProfiles returns all non-deleted configuration profiles with their active targets.
// If teamIDFilter > 0, includes profiles targeting that team or global.
func (s Service) ListProfiles(ctx context.Context, teamIDFilter uint64) ([]Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	targetsMap, err := s.loadTargetsMap(ctx)
	if err != nil {
		return nil, err
	}
	rows, err := s.DB.QueryContext(ctx, `SELECT id,name,description,profile_json,checksum,enabled,
		created_by,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_profiles WHERE deleted_at IS NULL ORDER BY id DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	profiles := []Profile{}
	for rows.Next() {
		var p Profile
		var rawJSON []byte
		var createdUS, updatedUS int64
		if err := rows.Scan(&p.ID, &p.Name, &p.Description, &rawJSON, &p.Checksum, &p.Enabled,
			&p.CreatedBy, &p.UpdatedBy, &createdUS, &updatedUS); err != nil {
			return nil, err
		}
		p.ProfileJSON = json.RawMessage(rawJSON)
		p.CreatedAt = time.UnixMicro(createdUS).UTC()
		p.UpdatedAt = time.UnixMicro(updatedUS).UTC()
		p.Targets = targetsMap[p.ID]
		if p.Targets == nil {
			p.Targets = []ProfileTarget{}
		}
		if teamIDFilter > 0 {
			matched := false
			for _, t := range p.Targets {
				if t.ScopeType == ScopeGlobal || (t.ScopeType == ScopeTeam && t.ScopeID == teamIDFilter) {
					matched = true
					break
				}
			}
			if !matched {
				continue
			}
		}
		profiles = append(profiles, p)
	}
	return profiles, rows.Err()
}

// GetProfile returns a single non-deleted profile and its active targets.
func (s Service) GetProfile(ctx context.Context, id uint64) (*Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	if id == 0 {
		return nil, ErrNotFound
	}
	var p Profile
	var rawJSON []byte
	var createdUS, updatedUS int64
	err := s.DB.QueryRowContext(ctx, `SELECT id,name,description,profile_json,checksum,enabled,
		created_by,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_profiles WHERE id=? AND deleted_at IS NULL`, id).Scan(
		&p.ID, &p.Name, &p.Description, &rawJSON, &p.Checksum, &p.Enabled,
		&p.CreatedBy, &p.UpdatedBy, &createdUS, &updatedUS)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	p.ProfileJSON = json.RawMessage(rawJSON)
	p.CreatedAt = time.UnixMicro(createdUS).UTC()
	p.UpdatedAt = time.UnixMicro(updatedUS).UTC()

	rows, err := s.DB.QueryContext(ctx, `SELECT id,profile_id,scope_type,scope_id,mode,updated_by,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',created_at),
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_profile_targets WHERE profile_id=? AND deleted_at IS NULL ORDER BY id ASC`, id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	p.Targets = []ProfileTarget{}
	for rows.Next() {
		var t ProfileTarget
		var tCreatedUS, tUpdatedUS int64
		if err := rows.Scan(&t.ID, &t.ProfileID, &t.ScopeType, &t.ScopeID, &t.Mode, &t.UpdatedBy, &tCreatedUS, &tUpdatedUS); err != nil {
			return nil, err
		}
		t.CreatedAt = time.UnixMicro(tCreatedUS).UTC()
		t.UpdatedAt = time.UnixMicro(tUpdatedUS).UTC()
		p.Targets = append(p.Targets, t)
	}
	return &p, rows.Err()
}

// CreateProfile validates, persists, optionally binds initial targets, and reconciles active hosts.
func (s Service) CreateProfile(ctx context.Context, input ProfileInput, actorID uint64) (*Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	name, desc, err := validateNameAndDesc(input.Name, input.Description)
	if err != nil {
		return nil, err
	}
	canonical, checksum, err := ValidateProfileJSON(input.ProfileJSON)
	if err != nil {
		return nil, err
	}
	enabled := true
	if input.Enabled != nil {
		enabled = *input.Enabled
	}
	// Pre-validate initial targets before opening the transaction.
	normTargets := make([]TargetInput, 0, len(input.Targets))
	for _, t := range input.Targets {
		st, sid, mode, tErr := normalizeScopeTarget(t.ScopeType, t.ScopeID, t.Mode)
		if tErr != nil {
			return nil, tErr
		}
		normTargets = append(normTargets, TargetInput{ScopeType: st, ScopeID: sid, Mode: mode})
	}

	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	res, err := tx.ExecContext(ctx, `INSERT INTO dpc_profiles
		(name,description,profile_json,checksum,enabled,created_by,updated_by,created_at,updated_at)
		VALUES (?,?,?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))`,
		name, desc, string(canonical), checksum, enabled, actorID, actorID)
	if err != nil {
		if isDuplicateErr(err) {
			return nil, ErrConflict
		}
		return nil, err
	}
	id, err := res.LastInsertId()
	if err != nil {
		return nil, err
	}
	for _, t := range normTargets {
		if _, err := tx.ExecContext(ctx, `INSERT INTO dpc_profile_targets
			(profile_id,scope_type,scope_id,mode,updated_by,created_at,updated_at,deleted_at)
			VALUES (?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),NULL)
			ON DUPLICATE KEY UPDATE mode=VALUES(mode),updated_by=VALUES(updated_by),
			updated_at=UTC_TIMESTAMP(6),deleted_at=NULL`,
			id, t.ScopeType, t.ScopeID, t.Mode, actorID); err != nil {
			return nil, err
		}
	}
	if err := tx.Commit(); err != nil {
		return nil, err
	}
	if len(normTargets) > 0 && enabled {
		s.ReconcileAllHosts(ctx, false)
	}
	return s.GetProfile(ctx, uint64(id))
}

// UpdateProfile updates an existing profile's name, description, JSON, or enabled state and reconciles hosts.
func (s Service) UpdateProfile(ctx context.Context, id uint64, input ProfileInput, actorID uint64) (*Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	existing, err := s.GetProfile(ctx, id)
	if err != nil {
		return nil, err
	}
	name := existing.Name
	if strings.TrimSpace(input.Name) != "" {
		name = input.Name
	}
	desc := input.Description
	name, desc, err = validateNameAndDesc(name, desc)
	if err != nil {
		return nil, err
	}
	canonical := existing.ProfileJSON
	checksum := existing.Checksum
	if len(input.ProfileJSON) > 0 {
		canonical, checksum, err = ValidateProfileJSON(input.ProfileJSON)
		if err != nil {
			return nil, err
		}
	}
	enabled := existing.Enabled
	if input.Enabled != nil {
		enabled = *input.Enabled
	}

	res, err := s.DB.ExecContext(ctx, `UPDATE dpc_profiles
		SET name=?,description=?,profile_json=?,checksum=?,enabled=?,updated_by=?,updated_at=UTC_TIMESTAMP(6)
		WHERE id=? AND deleted_at IS NULL`,
		name, desc, string(canonical), checksum, enabled, actorID, id)
	if err != nil {
		if isDuplicateErr(err) {
			return nil, ErrConflict
		}
		return nil, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return nil, ErrNotFound
	}
	s.ReconcileAllHosts(ctx, false)
	return s.GetProfile(ctx, id)
}

// DeleteProfile soft-deletes a profile and its targets, then reconciles hosts (pushing clear if needed).
func (s Service) DeleteProfile(ctx context.Context, id uint64) error {
	if s.DB == nil {
		return contracts.ErrDenied
	}
	if id == 0 {
		return ErrNotFound
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	res, err := tx.ExecContext(ctx, `UPDATE dpc_profiles SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE id=? AND deleted_at IS NULL`, id)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	if _, err := tx.ExecContext(ctx, `UPDATE dpc_profile_targets SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE profile_id=? AND deleted_at IS NULL`, id); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.ReconcileAllHosts(ctx, false)
	return nil
}

// UpsertTarget adds or updates a target binding for a profile and reconciles active hosts.
func (s Service) UpsertTarget(ctx context.Context, profileID uint64, scopeType string, scopeID uint64, mode string, actorID uint64) (*Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	if _, err := s.GetProfile(ctx, profileID); err != nil {
		return nil, err
	}
	st, sid, m, err := normalizeScopeTarget(scopeType, scopeID, mode)
	if err != nil {
		return nil, err
	}
	if _, err := s.DB.ExecContext(ctx, `INSERT INTO dpc_profile_targets
		(profile_id,scope_type,scope_id,mode,updated_by,created_at,updated_at,deleted_at)
		VALUES (?,?,?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),NULL)
		ON DUPLICATE KEY UPDATE mode=VALUES(mode),updated_by=VALUES(updated_by),
		updated_at=UTC_TIMESTAMP(6),deleted_at=NULL`,
		profileID, st, sid, m, actorID); err != nil {
		return nil, err
	}
	s.ReconcileAllHosts(ctx, false)
	return s.GetProfile(ctx, profileID)
}

// DeleteTarget soft-deletes a target binding and reconciles active hosts.
func (s Service) DeleteTarget(ctx context.Context, profileID uint64, scopeType string, scopeID uint64) (*Profile, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	if _, err := s.GetProfile(ctx, profileID); err != nil {
		return nil, err
	}
	st := strings.TrimSpace(scopeType)
	if st != ScopeGlobal && st != ScopeTeam && st != ScopeHost {
		return nil, invalidErr("scope_type must be global, team, or host")
	}
	if _, err := s.DB.ExecContext(ctx, `UPDATE dpc_profile_targets
		SET deleted_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
		WHERE profile_id=? AND scope_type=? AND scope_id=? AND deleted_at IS NULL`,
		profileID, st, scopeID); err != nil {
		return nil, err
	}
	s.ReconcileAllHosts(ctx, false)
	return s.GetProfile(ctx, profileID)
}

// ResendProfile forces a fresh apply_profile generation push to every host targeted by profileID.
func (s Service) ResendProfile(ctx context.Context, profileID uint64) (int, error) {
	if s.DB == nil {
		return 0, contracts.ErrDenied
	}
	p, err := s.GetProfile(ctx, profileID)
	if err != nil {
		return 0, err
	}
	hosts, err := s.listActiveHosts(ctx)
	if err != nil {
		return 0, err
	}
	pushed := 0
	for _, ah := range hosts {
		if !ProfileAppliesToHost(p.Targets, ah.host.ID, ah.host.Team) {
			continue
		}
		if s.ReconcileHost(ctx, ah.op, ah.host, true) {
			pushed++
		}
	}
	return pushed, nil
}

// Summary aggregates profile verification statuses across active DPC hosts (optionally filtered by teamID).
func (s Service) Summary(ctx context.Context, teamIDFilter uint64) (ProfileSummary, error) {
	if s.DB == nil {
		return ProfileSummary{}, contracts.ErrDenied
	}
	var out ProfileSummary
	query := `SELECT COALESCE(ps.status, 'none'), COALESCE(ps.desired_checksum, ''), COALESCE(ps.read_back_checksum, '')
		FROM reservations r
		JOIN enrollment e USING(operation_id)
		LEFT JOIN dpc_host_profile_states ps USING(operation_id)
		WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released`
	args := []any{}
	if teamIDFilter > 0 {
		query += " AND r.team_id=?"
		args = append(args, teamIDFilter)
	}
	rows, err := s.DB.QueryContext(ctx, query, args...)
	if err != nil {
		return out, err
	}
	defer rows.Close()
	for rows.Next() {
		var status, desired, readBack string
		if err := rows.Scan(&status, &desired, &readBack); err != nil {
			return out, err
		}
		out.TotalHosts++
		switch status {
		case StatusVerified:
			out.Verified++
		case StatusPending:
			if desired != "" && desired != EmptyPolicySHA256 && readBack == desired {
				out.Verifying++
			} else {
				out.Pending++
			}
		case StatusFailed:
			out.Failed++
		case StatusConflict:
			out.Conflict++
		default:
			out.None++
		}
	}
	return out, rows.Err()
}

// HostProfileSummaryRow describes one active DPC host's profile compliance for status drill-down.
type HostProfileSummaryRow struct {
	HostID          uint64       `json:"host_id"`
	TeamID          uint64       `json:"team_id"`
	AssignmentTo    string       `json:"assignment_to"`
	Status          string       `json:"status"`
	Generation      uint64       `json:"generation"`
	LastError       string       `json:"last_error,omitempty"`
	UpdatedAt       *time.Time   `json:"updated_at,omitempty"`
	AppliedProfiles []ProfileRef `json:"applied_profiles"`
}

// ListHostStates lists active DPC hosts with their normalized aggregate status
// (verified, verifying, pending, failed, none), optionally filtered by teamID and status.
func (s Service) ListHostStates(ctx context.Context, teamIDFilter uint64, statusFilter string) ([]HostProfileSummaryRow, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	statusFilter = strings.ToLower(strings.TrimSpace(statusFilter))
	allProfiles, err := s.ListProfiles(ctx, 0)
	if err != nil {
		return nil, err
	}
	query := `SELECT r.host_id, r.team_id, e.assignment_to,
		COALESCE(ps.status, 'none'), COALESCE(ps.profile_generation, 0),
		COALESCE(ps.desired_checksum, ''), COALESCE(ps.read_back_checksum, ''),
		COALESCE(ps.last_error, ''),
		IF(ps.updated_at IS NULL, NULL, TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ps.updated_at))
		FROM reservations r
		JOIN enrollment e USING(operation_id)
		LEFT JOIN dpc_host_profile_states ps USING(operation_id)
		WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released`
	args := []any{}
	if teamIDFilter > 0 {
		query += " AND r.team_id=?"
		args = append(args, teamIDFilter)
	}
	query += " ORDER BY r.host_id ASC LIMIT 500"

	rows, err := s.DB.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := []HostProfileSummaryRow{}
	for rows.Next() {
		var item HostProfileSummaryRow
		var rawStatus, desired, readBack string
		var updatedUS sql.NullInt64
		if err := rows.Scan(&item.HostID, &item.TeamID, &item.AssignmentTo,
			&rawStatus, &item.Generation, &desired, &readBack, &item.LastError, &updatedUS); err != nil {
			return nil, err
		}
		aggStatus := rawStatus
		switch rawStatus {
		case StatusPending:
			if desired != "" && desired != EmptyPolicySHA256 && readBack == desired {
				aggStatus = "verifying"
			}
		case StatusConflict:
			aggStatus = StatusFailed
		}
		if statusFilter != "" && aggStatus != statusFilter {
			continue
		}
		item.Status = aggStatus
		if updatedUS.Valid {
			t := time.UnixMicro(updatedUS.Int64).UTC()
			item.UpdatedAt = &t
		}
		item.AppliedProfiles = []ProfileRef{}
		for _, p := range allProfiles {
			if p.Enabled && ProfileAppliesToHost(p.Targets, item.HostID, item.TeamID) {
				item.AppliedProfiles = append(item.AppliedProfiles, ProfileRef{
					ID: p.ID, Name: p.Name, Checksum: p.Checksum,
				})
			}
		}
		out = append(out, item)
	}
	return out, rows.Err()
}

// GetHostProfileStatus returns the active profile state and contributing profiles for one DPC host.
func (s Service) GetHostProfileStatus(ctx context.Context, host contracts.Host) (*HostProfileState, error) {
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	allProfiles, err := s.ListProfiles(ctx, 0)
	if err != nil {
		return nil, err
	}
	applied := []ProfileRef{}
	for _, p := range allProfiles {
		if !p.Enabled {
			continue
		}
		if ProfileAppliesToHost(p.Targets, host.ID, host.Team) {
			applied = append(applied, ProfileRef{ID: p.ID, Name: p.Name, Checksum: p.Checksum})
		}
	}
	state := &HostProfileState{
		HostID:          host.ID,
		Status:          StatusNone,
		DesiredChecksum: EmptyPolicySHA256,
		AppliedProfiles: applied,
	}

	var desiredJSON, verificationJSON []byte
	var updatedUS sql.NullInt64
	err = s.DB.QueryRowContext(ctx, `SELECT ps.profile_generation,ps.status,ps.desired_checksum,
		ps.reported_checksum,ps.read_back_checksum,ps.desired_profile_json,ps.verification_json,
		COALESCE(BIN_TO_UUID(ps.last_command_uuid),''),ps.last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',ps.updated_at)
		FROM reservations r
		JOIN dpc_host_profile_states ps USING(operation_id)
		WHERE r.host_id=? AND r.state='active' LIMIT 1`, host.ID).Scan(
		&state.Generation, &state.Status, &state.DesiredChecksum,
		&state.ReportedChecksum, &state.ReadBackChecksum, &desiredJSON, &verificationJSON,
		&state.LastCommandUUID, &state.LastError, &updatedUS)
	if errors.Is(err, sql.ErrNoRows) {
		return state, nil
	}
	if err != nil {
		return nil, err
	}
	if len(desiredJSON) > 0 {
		state.DesiredProfile = json.RawMessage(desiredJSON)
	}
	if len(verificationJSON) > 0 {
		state.Verification = json.RawMessage(verificationJSON)
	}
	if updatedUS.Valid {
		t := time.UnixMicro(updatedUS.Int64).UTC()
		state.UpdatedAt = &t
	}
	return state, nil
}

type activeHostRow struct {
	op   string
	host contracts.Host
}

func (s Service) listActiveHosts(ctx context.Context) ([]activeHostRow, error) {
	rows, err := s.DB.QueryContext(ctx, `SELECT r.operation_id,r.host_id,BIN_TO_UUID(r.proposed_uuid),r.team_id,r.generation
		FROM reservations r JOIN enrollment e USING(operation_id)
		WHERE r.state='active' AND r.host_id IS NOT NULL AND NOT e.released`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []activeHostRow{}
	for rows.Next() {
		var row activeHostRow
		if err := rows.Scan(&row.op, &row.host.ID, &row.host.UUID, &row.host.Team, &row.host.Generation); err != nil {
			return nil, err
		}
		out = append(out, row)
	}
	return out, rows.Err()
}

// ReconcileAllHosts evaluates merged policies for all active DPC hosts and pushes apply_profile when needed.
func (s Service) ReconcileAllHosts(ctx context.Context, forceResend bool) {
	if s.DB == nil || s.IssueProfileCommand == nil {
		return
	}
	hosts, err := s.listActiveHosts(ctx)
	if err != nil {
		s.logErr(ctx, "list_active_hosts", err)
		return
	}
	for _, ah := range hosts {
		s.ReconcileHost(ctx, ah.op, ah.host, forceResend)
	}
}

type hostStateRow struct {
	exists           bool
	generation       uint64
	desiredChecksum  string
	reportedChecksum string
	readBackChecksum string
	status           string
	lastError        string
	updatedAt        time.Time
}

func (s Service) readHostState(ctx context.Context, op string) (hostStateRow, error) {
	var row hostStateRow
	var updatedUS int64
	err := s.DB.QueryRowContext(ctx, `SELECT profile_generation,desired_checksum,reported_checksum,
		read_back_checksum,status,last_error,
		TIMESTAMPDIFF(MICROSECOND,'1970-01-01 00:00:00',updated_at)
		FROM dpc_host_profile_states WHERE operation_id=?`, op).Scan(
		&row.generation, &row.desiredChecksum, &row.reportedChecksum,
		&row.readBackChecksum, &row.status, &row.lastError, &updatedUS)
	if errors.Is(err, sql.ErrNoRows) {
		return row, nil
	}
	if err != nil {
		return row, err
	}
	row.exists = true
	row.updatedAt = time.UnixMicro(updatedUS).UTC()
	return row, nil
}

func (s Service) hasPendingOrRecentProfileCmd(ctx context.Context, op string, gen uint64, cooldown time.Duration) bool {
	var exists bool
	secs := int64(cooldown.Seconds())
	if secs <= 0 {
		secs = int64(driftRepairCooldown.Seconds())
	}
	err := s.DB.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM device_commands
		WHERE operation_id=? AND generation=? AND command_type='apply_profile'
		AND ((status='pending' AND expires_at>UTC_TIMESTAMP(6))
			OR created_at > UTC_TIMESTAMP(6) - INTERVAL ? SECOND))`,
		op, gen, secs).Scan(&exists)
	return err == nil && exists
}

func (s Service) hasAnyEnabledProfiles(ctx context.Context) bool {
	var exists bool
	err := s.DB.QueryRowContext(ctx, `SELECT EXISTS(
		SELECT 1 FROM dpc_profiles WHERE deleted_at IS NULL AND enabled=TRUE)`).Scan(&exists)
	return err == nil && exists
}

// profileMatchesDevice reports whether the device's reported or read-back
// checksum already matches the desired policy state.
// Android DPC v155 clears applied_profile_checksum and reports ONLY
// read_back_profile_checksum during policy_verification_pending (e.g. Managed
// Browser), and reports "" or EmptyPolicySHA256 when cleared.
func profileMatchesDevice(desired, reported, readBack, status string) bool {
	if desired == "" || desired == EmptyPolicySHA256 {
		if status == StatusNone {
			return reported == "" || reported == EmptyPolicySHA256
		}
		return reported == EmptyPolicySHA256 || (reported == "" && readBack == "")
	}
	if reported == desired {
		return readBack == "" || readBack == desired
	}
	// policy_verification_pending stores readBack == desired and applied == "".
	if readBack == desired {
		return true
	}
	return false
}

// shouldPushProfile decides whether ReconcileHost should issue a new
// apply_profile command. Operator mutations (fromHeartbeat == false) push
// immediately when desired_checksum changes or forceResend is true.
// Passive heartbeats (fromHeartbeat == true) enforce driftRepairCooldown and
// recent-command suppression so 600+ devices can never enter a re-push storm.
func shouldPushProfile(
	existing hostStateRow,
	desiredChecksum string,
	forceResend bool,
	fromHeartbeat bool,
	hasPendingOrRecentCmd bool,
	now time.Time,
) bool {
	if !existing.exists {
		return desiredChecksum != EmptyPolicySHA256
	}
	if existing.desiredChecksum != desiredChecksum {
		return true
	}
	if existing.status == StatusConflict {
		return true
	}
	if forceResend {
		return desiredChecksum != EmptyPolicySHA256 ||
			(existing.reportedChecksum != "" && existing.reportedChecksum != EmptyPolicySHA256)
	}
	if profileMatchesDevice(desiredChecksum, existing.reportedChecksum, existing.readBackChecksum, existing.status) {
		return false
	}
	if hasPendingOrRecentCmd {
		return false
	}
	if fromHeartbeat {
		if !existing.updatedAt.IsZero() && now.Sub(existing.updatedAt) < driftRepairCooldown {
			return false
		}
	} else if existing.status == StatusFailed && !existing.updatedAt.IsZero() && now.Sub(existing.updatedAt) < driftRepairCooldown {
		return false
	}
	return true
}

// ReconcileHost computes the desired merged policy for one host and pushes apply_profile if needed.
// Returns true if a new apply_profile command was queued.
func (s Service) ReconcileHost(ctx context.Context, op string, host contracts.Host, forceResend bool) bool {
	return s.reconcileHost(ctx, op, host, forceResend, false)
}

func (s Service) reconcileHost(ctx context.Context, op string, host contracts.Host, forceResend, fromHeartbeat bool) bool {
	if s.DB == nil || s.IssueProfileCommand == nil || op == "" || host.ID == 0 {
		return false
	}
	profiles, err := s.ListProfiles(ctx, 0)
	if err != nil {
		s.logErr(ctx, "reconcile_list_profiles", err)
		return false
	}
	applicable := make([]NamedProfile, 0, len(profiles))
	for _, p := range profiles {
		if !p.Enabled {
			continue
		}
		if ProfileAppliesToHost(p.Targets, host.ID, host.Team) {
			applicable = append(applicable, NamedProfile{ID: p.ID, Name: p.Name, JSON: p.ProfileJSON})
		}
	}
	sort.Slice(applicable, func(i, j int) bool { return applicable[i].ID < applicable[j].ID })

	existing, err := s.readHostState(ctx, op)
	if err != nil {
		s.logErr(ctx, "reconcile_read_state", err)
		return false
	}

	desiredJSON, desiredChecksum, mergeErr := MergeProfiles(applicable)
	if mergeErr != nil {
		keepChecksum := existing.desiredChecksum
		if keepChecksum == "" {
			keepChecksum = EmptyPolicySHA256
		}
		_, upsertErr := s.DB.ExecContext(ctx, `INSERT INTO dpc_host_profile_states
			(operation_id,host_id,profile_generation,desired_checksum,desired_profile_json,
			reported_checksum,read_back_checksum,status,last_error,updated_at)
			VALUES (?,?,?,?,NULL,'','',?,?,UTC_TIMESTAMP(6))
			ON DUPLICATE KEY UPDATE host_id=VALUES(host_id),status='conflict',
			last_error=VALUES(last_error),updated_at=UTC_TIMESTAMP(6)`,
			op, host.ID, existing.generation, keepChecksum, StatusConflict, truncateText(mergeErr.Error(), 1024))
		if upsertErr != nil {
			s.logErr(ctx, "reconcile_save_conflict", upsertErr)
		}
		return false
	}

	// Never-managed host with no applicable profiles: nothing to push.
	if !existing.exists && desiredChecksum == EmptyPolicySHA256 {
		return false
	}

	hasRecent := false
	if existing.exists && existing.desiredChecksum == desiredChecksum && existing.status != StatusConflict && !forceResend {
		hasRecent = s.hasPendingOrRecentProfileCmd(ctx, op, host.Generation, driftRepairCooldown)
	}
	if !shouldPushProfile(existing, desiredChecksum, forceResend, fromHeartbeat, hasRecent, time.Now().UTC()) {
		return false
	}

	nextGen := existing.generation + 1
	wireProfile := json.RawMessage("null")
	var desiredJSONParam any
	if desiredChecksum != EmptyPolicySHA256 && len(desiredJSON) > 0 {
		wireProfile = json.RawMessage(desiredJSON)
		desiredJSONParam = string(desiredJSON)
	}
	payloadBytes, err := json.Marshal(struct {
		Checksum   string          `json:"checksum"`
		Generation uint64          `json:"generation"`
		Profile    json.RawMessage `json:"profile"`
	}{
		Checksum:   desiredChecksum,
		Generation: nextGen,
		Profile:    wireProfile,
	})
	if err != nil {
		s.logErr(ctx, "reconcile_marshal_payload", err)
		return false
	}

	cmd, err := s.IssueProfileCommand(ctx, host, payloadBytes)
	if err != nil {
		s.logErr(ctx, "reconcile_issue_command", err)
		return false
	}

	_, err = s.DB.ExecContext(ctx, `INSERT INTO dpc_host_profile_states
		(operation_id,host_id,profile_generation,desired_checksum,desired_profile_json,
		reported_checksum,read_back_checksum,status,last_command_uuid,last_error,updated_at)
		VALUES (?,?,?,?,?,'','',?,UUID_TO_BIN(?),'',UTC_TIMESTAMP(6))
		ON DUPLICATE KEY UPDATE host_id=VALUES(host_id),profile_generation=VALUES(profile_generation),
		desired_checksum=VALUES(desired_checksum),desired_profile_json=VALUES(desired_profile_json),
		status='pending',last_command_uuid=VALUES(last_command_uuid),last_error='',updated_at=UTC_TIMESTAMP(6)`,
		op, host.ID, nextGen, desiredChecksum, desiredJSONParam, StatusPending, cmd.UUID)
	if err != nil {
		s.logErr(ctx, "reconcile_upsert_pending", err)
	}
	return true
}

// HandleHeartbeatChecksum uses a 1-row primary-key fast path for 600+ devices:
// it updates reported/read-back checksums (including clearing stale checksums
// when the device reports "") and only runs drift repair outside the 10-minute
// cooldown window. Returns true only when a brand-new apply_profile was queued.
func (s Service) HandleHeartbeatChecksum(ctx context.Context, op string, host contracts.Host, appliedChecksum, readBackChecksum string) bool {
	if s.DB == nil || op == "" || host.ID == 0 {
		return false
	}
	applied := normalizeChecksum(appliedChecksum)
	readBack := normalizeChecksum(readBackChecksum)

	existing, err := s.readHostState(ctx, op)
	if err != nil {
		s.logErr(ctx, "heartbeat_read_state", err)
		return false
	}

	if !existing.exists {
		// Fast path for newly enrolled or unmanaged hosts: skip ListProfiles when
		// no enabled profiles exist at all.
		if !s.hasAnyEnabledProfiles(ctx) {
			return false
		}
		return s.reconcileHost(ctx, op, host, false, true)
	}

	nextStatus := existing.status
	nextErr := existing.lastError
	if existing.status != StatusConflict {
		if existing.desiredChecksum == EmptyPolicySHA256 {
			if applied == EmptyPolicySHA256 || (applied == "" && readBack == "" && existing.status == StatusNone) {
				nextStatus = StatusNone
				nextErr = ""
			}
		} else if applied != "" && applied == existing.desiredChecksum {
			if readBack == "" || readBack == existing.desiredChecksum {
				nextStatus = StatusVerified
				nextErr = ""
			}
		}
	}

	// Always persist changed checksums (including clearing to "" after reset/clear)
	// without bumping updated_at when only settling an already-matched state.
	if applied != existing.reportedChecksum || readBack != existing.readBackChecksum || nextStatus != existing.status {
		if _, err := s.DB.ExecContext(ctx, `UPDATE dpc_host_profile_states
			SET reported_checksum=?,read_back_checksum=?,status=?,last_error=?,updated_at=UTC_TIMESTAMP(6)
			WHERE operation_id=?`,
			applied, readBack, nextStatus, nextErr, op); err != nil {
			s.logErr(ctx, "heartbeat_update_state", err)
		}
		existing.reportedChecksum = applied
		existing.readBackChecksum = readBack
		existing.status = nextStatus
		existing.lastError = nextErr
	}

	// Fast path: if the device already matches desired_checksum (verified,
	// settled read-back, or cleanly cleared), return immediately without
	// querying dpc_profiles or dpc_profile_targets.
	if existing.status == StatusConflict ||
		profileMatchesDevice(existing.desiredChecksum, existing.reportedChecksum, existing.readBackChecksum, existing.status) {
		return false
	}

	// Anti-storm guard: never run drift reconciliation inside the cooldown window.
	if !existing.updatedAt.IsZero() && time.Since(existing.updatedAt) < driftRepairCooldown {
		return false
	}
	if s.hasPendingOrRecentProfileCmd(ctx, op, host.Generation, driftRepairCooldown) {
		return false
	}

	return s.reconcileHost(ctx, op, host, false, true)
}

// HandleProfileResult persists the device's apply_profile command outcome and OS read-back
// policy_verification JSON after /results commits.
func (s Service) HandleProfileResult(ctx context.Context, op string, host contracts.Host, cmdUUID, status, errorCode, errorMessage string, verification json.RawMessage) {
	if s.DB == nil || op == "" || host.ID == 0 {
		return
	}
	existing, err := s.readHostState(ctx, op)
	if err != nil || !existing.exists {
		return
	}

	var verificationParam any
	var verifiedChecksum string
	if len(verification) > 0 {
		var obj map[string]any
		if json.Unmarshal(verification, &obj) == nil && obj != nil {
			verificationParam = string(verification)
			if cs, ok := obj["checksum"].(string); ok {
				verifiedChecksum = normalizeChecksum(cs)
			}
		}
	}

	nextStatus := existing.status
	nextReported := existing.reportedChecksum
	nextReadBack := existing.readBackChecksum
	nextErr := ""

	switch {
	case status == "acknowledged" && errorCode == "policy_verification_pending":
		nextStatus = StatusPending
		// Android DPC stores read_back_config_checksum = checksum and clears
		// applied_config_checksum when verification is pending (e.g. Chrome).
		// Record readBackChecksum so heartbeat recognizes it as settled.
		if verifiedChecksum != "" {
			nextReadBack = verifiedChecksum
		} else {
			nextReadBack = existing.desiredChecksum
		}
		nextReported = ""
		nextErr = truncateText(errorMessage, 1024)
	case status == "acknowledged":
		if existing.desiredChecksum == EmptyPolicySHA256 {
			nextStatus = StatusNone
			nextReported = EmptyPolicySHA256
			nextReadBack = EmptyPolicySHA256
		} else {
			nextStatus = StatusVerified
			if verifiedChecksum != "" {
				nextReported = verifiedChecksum
				nextReadBack = verifiedChecksum
			} else {
				nextReported = existing.desiredChecksum
				nextReadBack = existing.desiredChecksum
			}
		}
	default:
		nextStatus = StatusFailed
		msg := strings.TrimSpace(errorMessage)
		if msg == "" {
			msg = strings.TrimSpace(errorCode)
		}
		if msg == "" {
			msg = "Device failed to apply profile"
		}
		nextErr = truncateText(msg, 1024)
	}

	if _, err := s.DB.ExecContext(ctx, `UPDATE dpc_host_profile_states
		SET status=?,reported_checksum=?,read_back_checksum=?,
		verification_json=COALESCE(?,verification_json),
		last_command_uuid=COALESCE(UUID_TO_BIN(?),last_command_uuid),
		last_error=?,updated_at=UTC_TIMESTAMP(6)
		WHERE operation_id=?`,
		nextStatus, nextReported, nextReadBack, verificationParam, cmdUUID, nextErr, op); err != nil {
		s.logErr(ctx, "profile_result_update", err)
	}
}

func (s Service) logErr(ctx context.Context, op string, err error) {
	if s.LogError != nil && err != nil {
		s.LogError(ctx, op, err)
	}
}
