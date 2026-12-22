package apkmanagement

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

// Handler exposes HTTP endpoints for APK catalog administration, per-host app
// actions, and device-authenticated catalog/APK retrieval. Every authorization
// decision is injected by the Fleet adapter so role checks stay authoritative.
type Handler struct {
	Service

	AuthorizeCatalogRead  func(*http.Request) error
	AuthorizeCatalogWrite func(*http.Request) (uint64, error)
	AuthorizeTeamWrite    func(*http.Request, uint64) (uint64, error)
	AuthorizeHostRead     func(*http.Request, uint64) (contracts.Host, error)
	AuthorizeHostWrite    func(*http.Request, uint64) (contracts.Host, uint64, error)
	AuthenticateDevice    func(http.ResponseWriter, *http.Request) (contracts.AuthenticatedDevice, error)
}

func (h Handler) Valid() error {
	if h.DB == nil || h.Store.Dir == "" || h.AuthorizeCatalogRead == nil || h.AuthorizeCatalogWrite == nil ||
		h.AuthorizeHostRead == nil || h.AuthorizeHostWrite == nil || h.AuthenticateDevice == nil {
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

func writeError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, contracts.ErrDenied):
		writeJSON(w, http.StatusForbidden, map[string]string{"error": "access denied"})
	case errors.Is(err, ErrNotFound), errors.Is(err, ErrArtifactMissing):
		writeJSON(w, http.StatusNotFound, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrConflict):
		writeJSON(w, http.StatusConflict, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrTooLarge):
		writeJSON(w, http.StatusRequestEntityTooLarge, map[string]string{"error": err.Error()})
	case errors.Is(err, ErrInvalid), errors.Is(err, ErrInvalidAPK):
		writeJSON(w, http.StatusBadRequest, map[string]string{"error": err.Error()})
	default:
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
		return ErrInvalid
	}
	if err := dec.Decode(&struct{}{}); err != io.EOF {
		return ErrInvalid
	}
	return nil
}

func (h Handler) parseUploadMultipart(w http.ResponseWriter, r *http.Request, requireFile bool) (*StagedAPK, UploadInput, error) {
	// Cap total multipart body to max APK size + 2 MiB metadata overhead.
	r.Body = http.MaxBytesReader(w, r.Body, h.Store.maxSize()+(2<<20))
	mr, err := r.MultipartReader()
	if err != nil {
		return nil, UploadInput{}, ErrInvalid
	}
	var input UploadInput
	var staged *StagedAPK
	for {
		part, err := mr.NextPart()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			if strings.Contains(err.Error(), "http: request body too large") {
				return nil, UploadInput{}, ErrTooLarge
			}
			return nil, UploadInput{}, ErrInvalid
		}
		name := part.FormName()
		if name == "apk" || name == "file" {
			if staged != nil {
				_ = part.Close()
				return nil, UploadInput{}, ErrInvalid
			}
			input.FileName = part.FileName()
			res, storeErr := h.Store.Store(part)
			_ = part.Close()
			if storeErr != nil {
				return nil, UploadInput{}, storeErr
			}
			staged = &res
			continue
		}
		valBytes, readErr := io.ReadAll(io.LimitReader(part, 4096))
		_ = part.Close()
		if readErr != nil {
			return nil, UploadInput{}, ErrInvalid
		}
		val := strings.TrimSpace(string(valBytes))
		switch name {
		case "app_name":
			input.AppName = val
		case "version_code":
			input.VersionCode = val
		case "version_name":
			input.VersionName = val
		case "global_policy":
			input.GlobalPolicy = val
		case "scope_type":
			input.ScopeType = val
		case "scope_id":
			if val != "" {
				parsed, parseErr := strconv.ParseUint(val, 10, 64)
				if parseErr != nil {
					return nil, UploadInput{}, ErrInvalid
				}
				input.ScopeID = parsed
			}
		case "policy":
			input.Policy = val
		}
	}
	if requireFile && staged == nil {
		return nil, UploadInput{}, ErrInvalid
	}
	return staged, input, nil
}

// ListAppsHTTP serves GET /api/v1/fleet/android_dpc/apps?query=...
func (h Handler) ListAppsHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeCatalogRead == nil || h.AuthorizeCatalogRead(r) != nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	apps, err := h.ListApps(r.Context(), r.URL.Query().Get("query"))
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"apps": apps})
}

// GetAppHTTP serves GET /api/v1/fleet/android_dpc/apps/{app_id}
func (h Handler) GetAppHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeCatalogRead == nil || h.AuthorizeCatalogRead(r) != nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	app, err := h.GetApp(r.Context(), id)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"app": app})
}

// CreateAppHTTP serves POST /api/v1/fleet/android_dpc/apps (Global Admin/Maintainer only).
func (h Handler) CreateAppHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeCatalogWrite == nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	actorID, err := h.AuthorizeCatalogWrite(r)
	if err != nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	staged, input, err := h.parseUploadMultipart(w, r, true)
	if err != nil {
		writeError(w, err)
		return
	}
	app, err := h.CreateApp(r.Context(), *staged, input, actorID)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"app": app})
}

// UpdateAppHTTP serves PUT /api/v1/fleet/android_dpc/apps/{app_id} (Global Admin/Maintainer only).
func (h Handler) UpdateAppHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeCatalogWrite == nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	actorID, err := h.AuthorizeCatalogWrite(r)
	if err != nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	var staged *StagedAPK
	var input UploadInput
	if strings.HasPrefix(strings.ToLower(r.Header.Get("Content-Type")), "multipart/form-data") {
		staged, input, err = h.parseUploadMultipart(w, r, false)
		if err != nil {
			writeError(w, err)
			return
		}
	} else {
		var body struct {
			AppName      string `json:"app_name"`
			VersionCode  string `json:"version_code"`
			VersionName  string `json:"version_name"`
			GlobalPolicy string `json:"global_policy"`
		}
		if err := decodeJSON(w, r, 64<<10, &body); err != nil {
			writeError(w, err)
			return
		}
		input = UploadInput{
			AppName:      body.AppName,
			VersionCode:  body.VersionCode,
			VersionName:  body.VersionName,
			GlobalPolicy: body.GlobalPolicy,
		}
	}
	app, err := h.UpdateApp(r.Context(), id, staged, input, actorID)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"app": app})
}

// DeleteAppHTTP serves DELETE /api/v1/fleet/android_dpc/apps/{app_id} (Global Admin/Maintainer only).
func (h Handler) DeleteAppHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthorizeCatalogWrite == nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	if _, err := h.AuthorizeCatalogWrite(r); err != nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	id, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	if err := h.DeleteApp(r.Context(), id); err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

func (h Handler) authorizeScopeWrite(r *http.Request, scopeType string, scopeID uint64) (uint64, error) {
	if !ValidScope(scopeType, scopeID) {
		return 0, ErrInvalid
	}
	switch scopeType {
	case ScopeGlobal:
		if h.AuthorizeCatalogWrite == nil {
			return 0, contracts.ErrDenied
		}
		return h.AuthorizeCatalogWrite(r)
	case ScopeTeam:
		if h.AuthorizeTeamWrite == nil {
			return 0, contracts.ErrDenied
		}
		return h.AuthorizeTeamWrite(r, scopeID)
	case ScopeHost:
		if h.AuthorizeHostWrite == nil {
			return 0, contracts.ErrDenied
		}
		_, actorID, err := h.AuthorizeHostWrite(r, scopeID)
		return actorID, err
	default:
		return 0, ErrInvalid
	}
}

// UpsertAssignmentHTTP serves PUT /api/v1/fleet/android_dpc/apps/{app_id}/assignments.
func (h Handler) UpsertAssignmentHTTP(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	var body struct {
		ScopeType string `json:"scope_type"`
		ScopeID   uint64 `json:"scope_id"`
		Policy    string `json:"policy"`
	}
	if err := decodeJSON(w, r, 16<<10, &body); err != nil {
		writeError(w, err)
		return
	}
	if !ValidScope(body.ScopeType, body.ScopeID) || !ValidPolicy(body.Policy) {
		writeError(w, ErrInvalid)
		return
	}
	actorID, err := h.authorizeScopeWrite(r, body.ScopeType, body.ScopeID)
	if err != nil {
		writeError(w, err)
		return
	}
	asg, err := h.UpsertAssignment(r.Context(), id, body.ScopeType, body.ScopeID, body.Policy, actorID)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"assignment": asg})
}

// DeleteAssignmentHTTP serves DELETE /api/v1/fleet/android_dpc/apps/{app_id}/assignments?scope_type=...&scope_id=...
func (h Handler) DeleteAssignmentHTTP(w http.ResponseWriter, r *http.Request) {
	id, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	scopeType := strings.TrimSpace(r.URL.Query().Get("scope_type"))
	scopeIDRaw := strings.TrimSpace(r.URL.Query().Get("scope_id"))
	var scopeID uint64
	if scopeIDRaw != "" {
		scopeID, err = strconv.ParseUint(scopeIDRaw, 10, 64)
		if err != nil {
			writeError(w, ErrInvalid)
			return
		}
	}
	if !ValidScope(scopeType, scopeID) {
		writeError(w, ErrInvalid)
		return
	}
	if _, err := h.authorizeScopeWrite(r, scopeType, scopeID); err != nil {
		writeError(w, err)
		return
	}
	if err := h.DeleteAssignment(r.Context(), id, scopeType, scopeID); err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"deleted": true})
}

// ListHostAppsHTTP serves GET /api/v1/fleet/android_dpc/hosts/{host_id}/apps.
func (h Handler) ListHostAppsHTTP(w http.ResponseWriter, r *http.Request) {
	hostID, err := parseID(r.PathValue("host_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	if h.AuthorizeHostRead == nil {
		writeError(w, contracts.ErrDenied)
		return
	}
	host, err := h.AuthorizeHostRead(r, hostID)
	if err != nil || host.ID != hostID {
		writeError(w, contracts.ErrDenied)
		return
	}
	apps, err := h.ListHostApps(r.Context(), host)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"apps": apps})
}

// HostAppActionHTTP serves POST /api/v1/fleet/android_dpc/hosts/{host_id}/apps/{app_id}/install
// and /uninstall.
func (h Handler) HostAppActionHTTP(action string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		hostID, err := parseID(r.PathValue("host_id"))
		if err != nil {
			writeError(w, err)
			return
		}
		appID, err := parseID(r.PathValue("app_id"))
		if err != nil {
			writeError(w, err)
			return
		}
		if h.AuthorizeHostWrite == nil {
			writeError(w, contracts.ErrDenied)
			return
		}
		host, _, err := h.AuthorizeHostWrite(r, hostID)
		if err != nil || host.ID != hostID {
			writeError(w, contracts.ErrDenied)
			return
		}
		effectiveAction := action
		if action == CommandInstallApp && r.ContentLength > 0 {
			var body struct {
				Action string `json:"action"`
			}
			if err := decodeJSON(w, r, 4<<10, &body); err != nil {
				writeError(w, err)
				return
			}
			if body.Action == CommandUpdateApp || body.Action == CommandInstallApp {
				effectiveAction = body.Action
			} else if body.Action != "" {
				writeError(w, ErrInvalid)
				return
			}
		}
		cmd, err := h.IssueHostAppAction(r.Context(), host, appID, effectiveAction)
		if err != nil {
			writeError(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"command": cmd})
	}
}

// DeviceCatalogHTTP serves GET /api/v1/fleet/android_dpc/catalog for an
// authenticated Android DPC device (RFC 9421 GET signature or legacy secret).
func (h Handler) DeviceCatalogHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthenticateDevice == nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "access denied"})
		return
	}
	dev, err := h.AuthenticateDevice(w, r)
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "access denied"})
		return
	}
	apps, err := h.DeviceCatalog(r.Context(), dev)
	if err != nil {
		writeError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"apps": apps})
}

// DeviceDownloadAPKHTTP serves GET /api/v1/fleet/android_dpc/apps/{app_id}/apk
// with strong ETag and HTTP Range/If-Range resume support via http.ServeContent.
func (h Handler) DeviceDownloadAPKHTTP(w http.ResponseWriter, r *http.Request) {
	if h.AuthenticateDevice == nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "access denied"})
		return
	}
	dev, err := h.AuthenticateDevice(w, r)
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"error": "access denied"})
		return
	}
	appID, err := parseID(r.PathValue("app_id"))
	if err != nil {
		writeError(w, err)
		return
	}
	app, err := h.AuthorizeDeviceDownload(r.Context(), dev, appID)
	if err != nil {
		writeError(w, err)
		return
	}
	file, info, err := h.Store.Open(app.SHA256)
	if err != nil {
		writeError(w, err)
		return
	}
	defer file.Close()

	// Strong quoted ETag matches Android ApkDownload.kt (which rejects weak W/ ETags).
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", `attachment; filename="`+sanitizeFileName(app.FileName, app.PackageName)+`"`)
	w.Header().Set("ETag", `"`+app.SHA256+`"`)
	w.Header().Set("Accept-Ranges", "bytes")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, app.FileName, info.ModTime(), file)
}
