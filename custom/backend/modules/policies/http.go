package policies

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// Handler exposes HTTP endpoints for Android DPC configuration profiles.
// Authorization callbacks are injected by the Fleet adapter so native Fleet roles
// stay authoritative; every denial returns 403 Forbidden (never 401) so Fleet's
// frontend never clears an authenticated operator's session.
type Handler struct {
	Service

	AuthorizeRead        func(*http.Request) error
	AuthorizeGlobalWrite func(*http.Request) (uint64, error)
	AuthorizeTeamWrite   func(*http.Request, uint64) (uint64, error)
	AuthorizeHostRead    func(*http.Request, uint64) (contracts.Host, error)
	AuthorizeHostWrite   func(*http.Request, uint64) (contracts.Host, uint64, error)
	LogError             func(context.Context, string, error)
}

func (h Handler) Valid() error {
	if h.DB == nil || h.AuthorizeRead == nil || h.AuthorizeGlobalWrite == nil ||
		h.AuthorizeTeamWrite == nil || h.AuthorizeHostRead == nil || h.AuthorizeHostWrite == nil {
		return contracts.ErrDenied
	}
	return nil
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Date", time.Now().UTC().Format(http.TimeFormat))
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func (h Handler) writeError(w http.ResponseWriter, r *http.Request, err error) {
	var ctx context.Context
	var op string
	if r != nil {
		ctx = r.Context()
		op = r.Method + " " + r.URL.Path
	} else {
		ctx = context.Background()
	}
	switch {
	case errors.Is(err, contracts.ErrDenied):
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "access denied"})
	case errors.Is(err, ErrNotFound):
		writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrConflict), errors.Is(err, ErrProfileConflict):
		writeJSON(w, http.StatusConflict, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrInvalid):
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
	default:
		if h.LogError != nil {
			h.LogError(ctx, op, err)
		}
		writeJSON(w, http.StatusInternalServerError, map[string]string{"error": "internal error"})
	}
}

func parseID(raw string) (uint64, error) {
	id, err := strconv.ParseUint(strings.TrimSpace(raw), 10, 64)
	if err != nil || id == 0 {
		return 0, ErrInvalid
	}
	return id, nil
}

func decodeJSON(w http.ResponseWriter, r *http.Request, maxBytes int64, dst any) error {
	r.Body = http.MaxBytesReader(w, r.Body, maxBytes)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return invalidErr("invalid JSON request body")
	}
	if err := dec.Decode(&struct{}{}); err != io.EOF {
		return invalidErr("unexpected trailing JSON data")
	}
	return nil
}

func (h Handler) authorizeTargetMutation(r *http.Request, scopeType string, scopeID uint64) (uint64, error) {
	switch strings.TrimSpace(scopeType) {
	case ScopeGlobal:
		return h.AuthorizeGlobalWrite(r)
	case ScopeTeam:
		return h.AuthorizeTeamWrite(r, scopeID)
	case ScopeHost:
		_, actorID, err := h.AuthorizeHostWrite(r, scopeID)
		return actorID, err
	default:
		return 0, invalidErr("scope_type must be global, team, or host")
	}
}

// ListProfilesHTTP serves GET /api/v1/fleet/android_dpc/profiles?team_id=...
func (h Handler) ListProfilesHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeRead == nil || h.AuthorizeRead(r) != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	var teamFilter uint64
	if raw := strings.TrimSpace(r.URL.Query().Get("team_id")); raw != "" {
		parsed, err := strconv.ParseUint(raw, 10, 64)
		if err != nil {
			h.writeError(w, r, invalidErr("team_id must be a nonnegative integer"))
			return
		}
		teamFilter = parsed
	}
	profiles, err := h.ListProfiles(r.Context(), teamFilter)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profiles": profiles})
}

// GetProfileHTTP serves GET /api/v1/fleet/android_dpc/profiles/{profile_id}
func (h Handler) GetProfileHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeRead == nil || h.AuthorizeRead(r) != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	profile, err := h.GetProfile(r.Context(), id)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
}

// CreateProfileHTTP serves POST /api/v1/fleet/android_dpc/profiles
func (h Handler) CreateProfileHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeGlobalWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	actorID, err := h.AuthorizeGlobalWrite(r)
	if err != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	var req ProfileInput
	if err := decodeJSON(w, r, 1<<20, &req); err != nil {
		h.writeError(w, r, err)
		return
	}
	profile, err := h.CreateProfile(r.Context(), req, actorID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"profile": profile})
}

// UpdateProfileHTTP serves PUT /api/v1/fleet/android_dpc/profiles/{profile_id}
func (h Handler) UpdateProfileHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeGlobalWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	actorID, err := h.AuthorizeGlobalWrite(r)
	if err != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	var req ProfileInput
	if err := decodeJSON(w, r, 1<<20, &req); err != nil {
		h.writeError(w, r, err)
		return
	}
	profile, err := h.UpdateProfile(r.Context(), id, req, actorID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
}

// DeleteProfileHTTP serves DELETE /api/v1/fleet/android_dpc/profiles/{profile_id}
func (h Handler) DeleteProfileHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeGlobalWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	if _, err := h.AuthorizeGlobalWrite(r); err != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	if err := h.DeleteProfile(r.Context(), id); err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

// UpsertTargetHTTP serves PUT /api/v1/fleet/android_dpc/profiles/{profile_id}/targets
func (h Handler) UpsertTargetHTTP(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	var req TargetInput
	if err := decodeJSON(w, r, 64<<10, &req); err != nil {
		h.writeError(w, r, err)
		return
	}
	actorID, err := h.authorizeTargetMutation(r, req.ScopeType, req.ScopeID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	profile, err := h.UpsertTarget(r.Context(), id, req.ScopeType, req.ScopeID, req.Mode, actorID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
}

// DeleteTargetHTTP serves DELETE /api/v1/fleet/android_dpc/profiles/{profile_id}/targets?scope_type=...&scope_id=...
func (h Handler) DeleteTargetHTTP(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	scopeType := strings.TrimSpace(r.URL.Query().Get("scope_type"))
	var scopeID uint64
	if raw := strings.TrimSpace(r.URL.Query().Get("scope_id")); raw != "" {
		parsed, parseErr := strconv.ParseUint(raw, 10, 64)
		if parseErr != nil {
			h.writeError(w, r, invalidErr("scope_id must be a nonnegative integer"))
			return
		}
		scopeID = parsed
	}
	if _, err := h.authorizeTargetMutation(r, scopeType, scopeID); err != nil {
		h.writeError(w, r, err)
		return
	}
	profile, err := h.DeleteTarget(r.Context(), id, scopeType, scopeID)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile": profile})
}

// ResendProfileHTTP serves POST /api/v1/fleet/android_dpc/profiles/{profile_id}/resend
func (h Handler) ResendProfileHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeGlobalWrite == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	if _, err := h.AuthorizeGlobalWrite(r); err != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("profile_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	pushed, err := h.ResendProfile(r.Context(), id)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"pushed_hosts": pushed})
}

// SummaryHTTP serves GET /api/v1/fleet/android_dpc/profiles/summary?team_id=...
func (h Handler) SummaryHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeRead == nil || h.AuthorizeRead(r) != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	var teamFilter uint64
	if raw := strings.TrimSpace(r.URL.Query().Get("team_id")); raw != "" {
		parsed, err := strconv.ParseUint(raw, 10, 64)
		if err != nil {
			h.writeError(w, r, invalidErr("team_id must be a nonnegative integer"))
			return
		}
		teamFilter = parsed
	}
	summary, err := h.Summary(r.Context(), teamFilter)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"summary": summary})
}

// ListHostStatesHTTP serves GET /api/v1/fleet/android_dpc/profiles/hosts?team_id=...&status=...
func (h Handler) ListHostStatesHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeRead == nil || h.AuthorizeRead(r) != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	var teamFilter uint64
	if raw := strings.TrimSpace(r.URL.Query().Get("team_id")); raw != "" {
		parsed, err := strconv.ParseUint(raw, 10, 64)
		if err != nil {
			h.writeError(w, r, invalidErr("team_id must be a nonnegative integer"))
			return
		}
		teamFilter = parsed
	}
	statusFilter := strings.TrimSpace(r.URL.Query().Get("status"))
	if statusFilter != "" && statusFilter != "verified" && statusFilter != "verifying" &&
		statusFilter != "pending" && statusFilter != "failed" && statusFilter != "none" {
		h.writeError(w, r, invalidErr("status must be verified, verifying, pending, failed, or none"))
		return
	}
	hosts, err := h.ListHostStates(r.Context(), teamFilter, statusFilter)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"hosts": hosts})
}

// HostProfileStatusHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/profile-status
func (h Handler) HostProfileStatusHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeHostRead == nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	hostID, err := parseID(r.PathValue("host_id"))
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	host, err := h.AuthorizeHostRead(r, hostID)
	if err != nil {
		h.writeError(w, r, contracts.ErrDenied)
		return
	}
	state, err := h.GetHostProfileStatus(r.Context(), host)
	if err != nil {
		h.writeError(w, r, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"profile_status": state})
}
