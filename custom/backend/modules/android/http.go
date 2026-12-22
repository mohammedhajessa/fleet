package android

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"strconv"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

const prefix = "/api/v1/fleet/android_dpc"
const maxDeviceRequestBytes = 8 << 20

type Handler struct {
	Service
	// Trusted Fleet callbacks validate enroll secret, team, required IdP session
	// and APK publication, and authorize host writes through the Fleet session.
	BootstrapTeam  func(*http.Request, string) (uint64, error)
	AuthorizeRead  func(*http.Request, uint64) (contracts.Host, error)
	AuthorizeWrite func(*http.Request, uint64) (contracts.Host, error)
	APK            []byte
	// Online relocation needs configuration-write authority and a pinned
	// public verification key in addition to the normal host write check.
	AuthorizeConfigWrite func(*http.Request) error
	ConfigUpdateKey      *ecdsa.PublicKey
	EnableKeyRotation         bool
	DisableLegacyEnrollment   bool
	RequireKeystoreEnrollment bool
	// Optional trust-policy seam. Only a composition with an authenticated
	// operator and independent verification of the exact host/key may set it.
	AuthorizeSupervisedKey func(*http.Request, uint64) (DeviceKeyApproval, error)
	// Supplies independently approved identity and key for a new reservation.
	AuthorizeTrustedEnrollment func(*http.Request) (TrustedEnrollmentApproval, error)
	// Authorization must independently verify operator, host and replacement key.
	AuthorizeKeyRecovery func(*http.Request, uint64) (DeviceKeyApproval, error)
}

type bootstrapRequest struct {
	Secret     string `json:"enroll_secret"`
	Assignment string `json:"assignment_to"`
	Mode       string `json:"management_mode"`
}

type bootstrapResponse struct {
	Token   string    `json:"enrollment_token"`
	Server  string    `json:"server_url"`
	APK     string    `json:"apk_url"`
	Mode    string    `json:"management_mode"`
	Expires time.Time `json:"expires_at"`
	Payload string    `json:"provisioning_payload,omitempty"`
}

func (h Handler) bootstrap(r *http.Request, b bootstrapRequest) (*bootstrapResponse, error) {
	if !validMode(b.Mode) || b.Secret == "" {
		return nil, ErrInvalid
	}
	if b.Mode == "device_owner" || b.Assignment != "" {
		v, err := assignment(b.Assignment)
		if err != nil {
			return nil, err
		}
		b.Assignment = v
	}
	team, err := h.BootstrapTeam(r, b.Secret)
	if err != nil {
		return nil, err
	}
	server, err := h.serverURL(r.Context())
	if err != nil {
		return nil, err
	}
	response := &bootstrapResponse{Token: randomText(), Server: server, APK: server + prefix + "/apk",
		Mode: b.Mode, Expires: time.Now().UTC().Add(time.Hour).Truncate(time.Second)}
	if b.Mode == "device_owner" {
		hash := sha256.Sum256(h.APK)
		payload, err := json.Marshal(map[string]any{
			"android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT":                 "com.fleet.dpc/.feature.devicepolicy.FleetDeviceAdminReceiver",
			"android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": response.APK,
			"android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM":          base64.RawURLEncoding.EncodeToString(hash[:]),
			"android.app.extra.PROVISIONING_DEVICE_ADMIN_EXTRAS_BUNDLE": map[string]string{
				"fleet_server_url": server, "enroll_token": response.Token, "management_mode": b.Mode, "assignment_to": b.Assignment},
		})
		if err != nil {
			return nil, err
		}
		response.Payload = string(payload)
	}
	_, err = h.DB.ExecContext(r.Context(), `INSERT INTO enrollment_tokens(digest,team_id,expires_at,max_uses)
		VALUES(?,?,?,1)`, digest(response.Token), team, response.Expires.Format("2006-01-02 15:04:05"))
	if err != nil {
		return nil, err
	}
	return response, nil
}

func decode(w http.ResponseWriter, r *http.Request, v any) error {
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxDeviceRequestBytes))
	if dec.Decode(v) != nil || dec.Decode(new(any)) != io.EOF {
		return ErrInvalid
	}
	return nil
}

// Never fall back to the legacy credential if a request attempts to use
// message signatures. Only the server can attach a verified signing identity.
func (h Handler) decodeDevice(w http.ResponseWriter, r *http.Request, maxBody int64, v any, cred *deviceCredential) error {
	var signed *signedDevice
	if signatureHeadersPresent(r) {
		var err error
		signed, err = h.authenticateSignature(w, r, maxBody)
		if err != nil {
			return err
		}
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBody)
	if err := decode(w, r, v); err != nil {
		return err
	}
	cred.signed = signed
	return nil
}

func respond(w http.ResponseWriter, value any, err error) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	if w.Header().Get("Date") == "" {
		w.Header().Set("Date", time.Now().UTC().Format(http.TimeFormat))
	}
	if err != nil {
		code := http.StatusServiceUnavailable
		switch {
		case errors.Is(err, contracts.ErrDenied):
			code = http.StatusUnauthorized
		case errors.Is(err, ErrInvalid):
			code = http.StatusBadRequest
		case errors.Is(err, ErrRecovery), errors.Is(err, errConfigPending):
			code = http.StatusConflict
		}
		w.WriteHeader(code)
		payload := map[string]string{"error": http.StatusText(code)}
		if code == http.StatusUnauthorized {
			if reason := deniedCode(err); reason != "" {
				payload["code"] = reason
			}
		}
		value = payload
	}
	_ = json.NewEncoder(w).Encode(value)
}

// Path is the fixed prefix for DPC routes.
const Path = prefix

// VerifyBindingPath is the signed, read-only endpoint relocation probe.
const VerifyBindingPath = Path + "/binding/verify"

func (h Handler) Valid() error {
	if h.DB == nil || h.Ensure == nil || h.Verify == nil || h.BootstrapTeam == nil ||
		h.AuthorizeWrite == nil || (h.Server == "" && h.ServerURL == nil) || len(h.APK) == 0 {
		return contracts.ErrDenied
	}
	return nil
}

// BootstrapHTTP is mounted inside Fleet's authenticated setup-gated router.
func (h Handler) BootstrapHTTP(w http.ResponseWriter, r *http.Request) {
	if h.DisableLegacyEnrollment {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	var b bootstrapRequest
	if err := decode(w, r, &b); err != nil {
		respond(w, nil, err)
		return
	}
	out, err := h.bootstrap(r, b)
	respond(w, out, err)
}

func (h Handler) EnrollHTTP(w http.ResponseWriter, r *http.Request) {
	if h.DisableLegacyEnrollment {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	if signatureHeadersPresent(r) {
		req, der, proof, err := decodeSignedEnrollProof(w, r, maxDeviceRequestBytes)
		if err != nil {
			respond(w, nil, err)
			return
		}
		out, err := h.EnrollWithKey(r.Context(), req, der, proof)
		respond(w, out, err)
		return
	}
	if h.RequireKeystoreEnrollment {
		respond(w, nil, ErrInvalidSignature)
		return
	}
	var req Request
	if err := decode(w, r, &req); err != nil {
		respond(w, nil, err)
		return
	}
	// Never fall back to issuing a static secret when the caller supplied a public key without valid proof.
	if req.PublicKey != "" {
		respond(w, nil, ErrInvalidSignature)
		return
	}
	out, err := h.Enroll(r.Context(), req)
	respond(w, out, err)
}

func (h Handler) APKHTTP(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", `attachment; filename="fleet-dpc.apk"`)
	w.Header().Set("Content-Length", strconv.Itoa(len(h.APK)))
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(h.APK)
}

func (h Handler) AssignmentHTTP(w http.ResponseWriter, r *http.Request) {
	id, err := strconv.ParseUint(r.PathValue("host_id"), 10, 64)
	if err != nil || id == 0 {
		respond(w, nil, ErrInvalid)
		return
	}
	host, err := h.AuthorizeWrite(r, id)
	if err != nil || host.ID != id {
		respond(w, nil, contracts.ErrDenied)
		return
	}
	var req struct {
		Assignment string `json:"assignment_to"`
	}
	if err = decode(w, r, &req); err != nil {
		respond(w, nil, err)
		return
	}
	v, err := assignment(req.Assignment)
	if err == nil {
		err = h.assign(r.Context(), host, v)
	}
	respond(w, map[string]any{"device": map[string]any{"host_id": id, "assignment_to": v}}, err)
}

// Register binds only DPC paths inside the setup-gated Fleet router.
func (h Handler) Register(ctx context.Context, mux *http.ServeMux) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if mux == nil {
		return contracts.ErrDenied
	}
	if err := h.Valid(); err != nil {
		return err
	}
	if !h.DisableLegacyEnrollment {
		mux.HandleFunc("POST "+prefix+"/bootstrap", h.BootstrapHTTP)
		mux.HandleFunc("POST "+prefix+"/enroll", h.EnrollHTTP)
	}
	mux.HandleFunc("POST "+prefix+"/heartbeat", h.HeartbeatHTTP)
	mux.HandleFunc("POST "+prefix+"/inventory", h.InventoryHTTP)
	mux.HandleFunc("GET "+prefix+"/commands/pending", h.PendingCommandsHTTP)
	mux.HandleFunc("POST "+prefix+"/results", h.ResultsHTTP)
	mux.HandleFunc("POST "+VerifyBindingPath, h.VerifyBindingHTTP)
	if h.EnableKeyRotation {
		mux.HandleFunc("POST "+KeyRotationPreparePath, h.PrepareRotationHTTP)
		mux.HandleFunc("POST "+KeyRotationCompletePath, h.CompleteRotationHTTP)
	}
	mux.HandleFunc("POST "+prefix+"/commands", h.IssueCommandHTTP)
	mux.HandleFunc("GET "+prefix+"/apk", h.APKHTTP)
	mux.HandleFunc("PUT "+prefix+"/devices/{host_id}/assignment", h.AssignmentHTTP)
	if h.Wake != nil {
		mux.HandleFunc("POST "+WakeRegisterPath, h.WakeRegisterHTTP)
		mux.HandleFunc("GET "+WakePath, h.WakeConnectHTTP)
	}
	if h.AuthorizeSupervisedKey != nil {
		mux.HandleFunc("POST "+prefix+"/key_activation/approve", h.approveDeviceKeyHTTP)
		mux.HandleFunc("POST "+prefix+"/key_activation/complete", h.activateDeviceKeyHTTP)
	}
	if h.AuthorizeTrustedEnrollment != nil {
		mux.HandleFunc("POST "+prefix+"/trusted_enrollment/prepare", h.PrepareTrustedEnrollmentHTTP)
		mux.HandleFunc("POST "+prefix+"/trusted_enrollment/complete", h.CompleteTrustedEnrollmentHTTP)
		mux.HandleFunc("POST "+prefix+"/trusted_enrollment/confirm", h.ConfirmDeviceKeyHTTP)
	}
	if h.AuthorizeKeyRecovery != nil {
		mux.HandleFunc("POST "+KeyRecoveryApprovePath, h.ApproveDeviceKeyRecoveryHTTP)
		mux.HandleFunc("POST "+KeyRecoveryCompletePath, h.CompleteDeviceKeyRecoveryHTTP)
		mux.HandleFunc("POST "+KeyRecoveryConfirmPath, h.ConfirmDeviceKeyHTTP)
	}
	return nil
}
