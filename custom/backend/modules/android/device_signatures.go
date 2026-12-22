package android

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/x509"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/remitly-oss/httpsig-go"
)

var (
	// Structured 401 failure classes wrap contracts.ErrDenied so existing
	// errors.Is(..., contracts.ErrDenied) checks continue to match.
	ErrClockSkew        = fmt.Errorf("%w: clock_skew", contracts.ErrDenied)
	ErrHostRevoked      = fmt.Errorf("%w: host_revoked", contracts.ErrDenied)
	ErrInvalidSignature = fmt.Errorf("%w: invalid_signature", contracts.ErrDenied)
)

func deniedCode(err error) string {
	switch {
	case errors.Is(err, ErrClockSkew):
		return "clock_skew"
	case errors.Is(err, ErrHostRevoked):
		return "host_revoked"
	case errors.Is(err, ErrInvalidSignature):
		return "invalid_signature"
	default:
		return ""
	}
}

const (
	signatureLabel      = "dpc"
	signatureLifetime   = 90 * time.Second
	signatureFutureSkew = 30 * time.Second
)

var (
	// Canonical RFC 9421 profiles: no optional components, parameters,
	// algorithms or labels. Check structured field types before handing
	// them to the shared verifier, which assumes typed signature metadata.
	signatureInputPost = regexp.MustCompile(`^dpc=\("@method" "@authority" "@path" "@query" "content-type" "content-digest"\);created=([1-9][0-9]{0,11});expires=([1-9][0-9]{0,11});nonce="([A-Za-z0-9_-]{22})";keyid="([a-f0-9]{64})"$`)
	signatureInputGet  = regexp.MustCompile(`^dpc=\("@method" "@authority" "@path" "@query"\);created=([1-9][0-9]{0,11});expires=([1-9][0-9]{0,11});nonce="([A-Za-z0-9_-]{22})";keyid="([a-f0-9]{64})"$`)
	signatureField     = regexp.MustCompile(`^dpc=:[A-Za-z0-9+/]{86}==:$`)
	digestField        = regexp.MustCompile(`^sha-256=:[A-Za-z0-9+/]{43}=:$`)
)

type requestProof struct {
	keyID   []byte
	nonce   []byte
	expires time.Time
	hasBody bool
}

func signatureHeadersPresent(r *http.Request) bool {
	return len(r.Header.Values("Signature")) != 0 || len(r.Header.Values("Signature-Input")) != 0 ||
		len(r.Header.Values("Content-Digest")) != 0
}

func parseRequestProof(r *http.Request, now time.Time) (requestProof, error) {
	input := r.Header.Values("Signature-Input")
	sig := r.Header.Values("Signature")
	content := r.Header.Values("Content-Digest")
	contentType := r.Header.Values("Content-Type")
	if r.TLS == nil || r.Host == "" || r.Host != strings.ToLower(r.Host) ||
		r.URL.EscapedPath() != r.URL.Path || r.URL.ForceQuery || r.URL.RawQuery != "" ||
		len(r.Header.Values("Content-Encoding")) != 0 ||
		len(input) != 1 || len(input[0]) > 300 ||
		len(sig) != 1 || !signatureField.MatchString(sig[0]) {
		return requestProof{}, ErrInvalidSignature
	}
	var fields []string
	var hasBody bool
	switch r.Method {
	case http.MethodPost:
		if len(content) != 1 || !digestField.MatchString(content[0]) ||
			len(contentType) != 1 || contentType[0] != "application/json" {
			return requestProof{}, ErrInvalidSignature
		}
		fields = signatureInputPost.FindStringSubmatch(input[0])
		hasBody = true
	case http.MethodGet:
		if len(content) != 0 || len(contentType) != 0 || r.ContentLength > 0 {
			return requestProof{}, ErrInvalidSignature
		}
		fields = signatureInputGet.FindStringSubmatch(input[0])
		hasBody = false
	default:
		return requestProof{}, ErrInvalidSignature
	}
	if fields == nil {
		return requestProof{}, ErrInvalidSignature
	}
	createdSeconds, _ := strconv.ParseInt(fields[1], 10, 64) // bounded decimal by profile
	expiresSeconds, _ := strconv.ParseInt(fields[2], 10, 64)
	created := time.Unix(createdSeconds, 0)
	expires := time.Unix(expiresSeconds, 0)
	if !expires.After(created) || expires.Sub(created) > signatureLifetime {
		return requestProof{}, ErrInvalidSignature
	}
	if created.After(now.Add(signatureFutureSkew)) || !expires.After(now) {
		return requestProof{}, ErrClockSkew
	}
	nonce, err := base64.RawURLEncoding.Strict().DecodeString(fields[3])
	if err != nil {
		return requestProof{}, ErrInvalidSignature
	}
	keyID, _ := hex.DecodeString(fields[4]) // canonical 32-byte fingerprint by profile
	return requestProof{keyID: keyID, nonce: nonce, expires: expires, hasBody: hasBody}, nil
}

type devicePublicKey struct {
	httpsig.KeySpec
}

func (key devicePublicKey) FetchByKeyID(_ context.Context, _ http.Header, id string) (httpsig.KeySpecer, error) {
	if id != key.KeyID {
		return nil, ErrInvalidSignature
	}
	return key.KeySpec, nil
}

func (devicePublicKey) Fetch(context.Context, http.Header, httpsig.MetadataProvider) (httpsig.KeySpecer, error) {
	return nil, ErrInvalidSignature
}

func verifyDeviceSignature(r *http.Request, proof requestProof, der []byte) error {
	fingerprint := sha256.Sum256(der)
	id := hex.EncodeToString(proof.keyID)
	if id != hex.EncodeToString(fingerprint[:]) {
		return ErrInvalidSignature
	}
	public, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return ErrInvalidSignature
	}
	key, ok := public.(*ecdsa.PublicKey)
	if !ok || key.Curve != elliptic.P256() {
		return ErrInvalidSignature
	}
	required := httpsig.Fields("@method", "@authority", "@path", "@query")
	if proof.hasBody {
		required = httpsig.Fields("@method", "@authority", "@path", "@query", "content-type", "content-digest")
	}
	result, err := httpsig.Verify(r, devicePublicKey{httpsig.KeySpec{
		KeyID: id, Algo: httpsig.Algo_ECDSA_P256_SHA256, PubKey: key,
	}}, httpsig.VerifyProfile{
		SignatureLabel:         signatureLabel,
		AllowedAlgorithms:      []httpsig.Algorithm{httpsig.Algo_ECDSA_P256_SHA256},
		RequiredFields:         required,
		RequiredMetadata:       []httpsig.Metadata{httpsig.MetaCreated, httpsig.MetaExpires, httpsig.MetaNonce, httpsig.MetaKeyID},
		DisableTimeEnforcement: true, // stricter creation/expiry rules applied before key lookup and nonce reservation
	})
	if err != nil || !result.Verified {
		return ErrInvalidSignature
	}
	return nil
}

type signedDevice struct {
	keyID      []byte
	operation  string
	generation uint64
}

func (s Service) authenticateSignature(w http.ResponseWriter, r *http.Request, maxBody int64) (*signedDevice, error) {
	proof, err := parseRequestProof(r, time.Now())
	if err != nil {
		return nil, err
	}
	if s.DB == nil {
		return nil, contracts.ErrDenied
	}
	ctx := r.Context()
	var device signedDevice
	var der []byte
	var state string
	var released, secretNil, superseded bool
	var revokedAt sql.NullTime
	err = s.DB.QueryRowContext(ctx, `SELECT k.operation_id,r.generation,k.public_key_der,
			r.state,e.released,e.secret_digest IS NULL,k.revoked_at,
			EXISTS (SELECT 1 FROM device_key_recoveries recovery
				WHERE recovery.operation_id=k.operation_id AND recovery.previous_key_version>=k.key_version)
			OR EXISTS (SELECT 1 FROM device_key_rotations rotation
				WHERE rotation.operation_id=k.operation_id AND rotation.previous_key_version>=k.key_version
				AND rotation.consumed_at IS NOT NULL)
		FROM device_signing_keys k JOIN reservations r USING(operation_id) JOIN enrollment e USING(operation_id)
		WHERE k.key_id=?`,
		proof.keyID).Scan(&device.operation, &device.generation, &der, &state, &released, &secretNil, &revokedAt, &superseded)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrInvalidSignature
	}
	if err != nil {
		return nil, err
	}
	if proof.hasBody {
		r.Body = http.MaxBytesReader(w, r.Body, maxBody)
	}
	// Verify cryptographic possession BEFORE revealing whether the key/host is revoked,
	// preventing unauthenticated key-ID enumeration.
	if err := verifyDeviceSignature(r, proof, der); err != nil {
		return nil, err
	}
	if state == "revoked" || released || revokedAt.Valid {
		return nil, ErrHostRevoked
	}
	if state != "active" || !secretNil || superseded {
		return nil, contracts.ErrDenied
	}
	// Commit replay protection before any business effects, including native
	// Fleet writes that would survive a rollback of the Custom transaction.
	result, err := s.DB.ExecContext(ctx, `INSERT INTO device_request_replays(key_id,nonce,expires_at)
		SELECT ?,?,? FROM DUAL WHERE UTC_TIMESTAMP(6) < ?`,
		proof.keyID, proof.nonce, proof.expires.UTC(), proof.expires.UTC())
	if err != nil {
		if errors.Is(conflict(err), ErrRecovery) {
			return nil, ErrInvalidSignature
		}
		return nil, err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return nil, err
	}
	if n != 1 {
		return nil, ErrInvalidSignature
	}
	device.keyID = proof.keyID
	return &device, nil
}

// decodeSignedEnrollProof verifies a self-signed RFC 9421 POST /enroll payload
// proving the enrolling device controls the Keystore private key for public_key.
func decodeSignedEnrollProof(w http.ResponseWriter, r *http.Request, maxBody int64) (Request, []byte, requestProof, error) {
	var req Request
	proof, err := parseRequestProof(r, time.Now())
	if err != nil {
		return req, nil, proof, err
	}
	if !proof.hasBody {
		return req, nil, proof, ErrInvalidSignature
	}
	r.Body = http.MaxBytesReader(w, r.Body, maxBody)
	body, err := io.ReadAll(r.Body)
	if err != nil {
		return req, nil, proof, ErrInvalid
	}
	dec := json.NewDecoder(bytes.NewReader(body))
	if dec.Decode(&req) != nil || dec.Decode(new(any)) != io.EOF {
		return req, nil, proof, ErrInvalid
	}
	der, err := base64.StdEncoding.Strict().DecodeString(req.PublicKey)
	if err != nil || len(der) == 0 || len(der) > 128 {
		return req, nil, proof, ErrInvalid
	}
	r.Body = io.NopCloser(bytes.NewReader(body))
	if err := verifyDeviceSignature(r, proof, der); err != nil {
		return req, nil, proof, err
	}
	return req, der, proof, nil
}

// PurgeDeviceReplays removes only expired records, with a retention margin for
// small server/DB clock corrections. Receipt creation also checks the DB clock.
func (s Service) PurgeDeviceReplays(ctx context.Context) error {
	_, err := s.DB.ExecContext(ctx, `DELETE FROM device_request_replays
		WHERE expires_at < UTC_TIMESTAMP(6)-INTERVAL 5 MINUTE ORDER BY expires_at LIMIT 1000`)
	return err
}

// AuthenticateDeviceGet verifies a device-originated GET request (such as
// /catalog or /apps/{app_id}/apk) using either the canonical RFC 9421 GET
// signature profile or legacy X-Fleet-DPC-Device-Identifier + Bearer secret
// headers for pre-Keystore devices.
func (h Handler) AuthenticateDeviceGet(w http.ResponseWriter, r *http.Request) (contracts.AuthenticatedDevice, error) {
	if h.DB == nil || h.Verify == nil {
		return contracts.AuthenticatedDevice{}, contracts.ErrDenied
	}
	var cred deviceCredential
	if signatureHeadersPresent(r) {
		signed, err := h.authenticateSignature(w, r, 0)
		if err != nil {
			return contracts.AuthenticatedDevice{}, err
		}
		cred.signed = signed
	} else {
		deviceID := strings.TrimSpace(r.Header.Get("X-Fleet-DPC-Device-Identifier"))
		authzHeader := strings.TrimSpace(r.Header.Get("Authorization"))
		secret := ""
		if len(authzHeader) > 7 && strings.EqualFold(authzHeader[:7], "Bearer ") {
			secret = strings.TrimSpace(authzHeader[7:])
		}
		cred.Device = deviceID
		cred.Secret = secret
		if !validDeviceCredential(cred) {
			return contracts.AuthenticatedDevice{}, contracts.ErrDenied
		}
	}
	tx, err := h.DB.BeginTx(r.Context(), nil)
	if err != nil {
		return contracts.AuthenticatedDevice{}, err
	}
	defer tx.Rollback()
	op, _, host, err := h.lockDevice(r.Context(), tx, cred)
	if err != nil {
		return contracts.AuthenticatedDevice{}, err
	}
	if err := tx.Commit(); err != nil {
		return contracts.AuthenticatedDevice{}, err
	}
	return contracts.AuthenticatedDevice{OperationID: op, Host: host}, nil
}

