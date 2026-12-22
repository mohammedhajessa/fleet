package android

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
)

func TestDeviceSignatureProfile(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Unix(1_800_000_000, 0)
	for _, trial := range []struct {
		name        string
		change      func(*http.Request)
		verifyAt    time.Time
		wantSuccess bool
	}{
		{name: "valid RFC 9421 and 9530", verifyAt: now, wantSuccess: true},
		{name: "valid at maximum future skew", verifyAt: now.Add(-30 * time.Second), wantSuccess: true},
		{name: "too far ahead", verifyAt: now.Add(-31 * time.Second)},
		{name: "expiry boundary", verifyAt: now.Add(time.Minute)},
		{name: "wrong authority", change: func(r *http.Request) { r.Host = "other.example" }},
		{name: "wrong path", change: func(r *http.Request) { r.URL.Path += "/different" }},
		{name: "wrong method", change: func(r *http.Request) { r.Method = http.MethodPut }},
		{name: "query not allowed", change: func(r *http.Request) { r.URL.RawQuery = "other=1" }},
		{name: "body mismatch", change: func(r *http.Request) { r.Body = io.NopCloser(strings.NewReader(`{"changed":true}`)) }},
		{name: "duplicate digest", change: func(r *http.Request) { r.Header.Add("Content-Digest", r.Header.Get("Content-Digest")) }},
		{name: "noninteger creation", change: func(r *http.Request) {
			r.Header.Set("Signature-Input", strings.Replace(r.Header.Get("Signature-Input"), "created=1800000000", `created="1800000000"`, 1))
		}},
		{name: "cleartext", change: func(r *http.Request) { r.TLS = nil }},
	} {
		t.Run(trial.name, func(t *testing.T) {
			request := signedTestRequest(t, key, der, now, "dpc.example", prefix+"/heartbeat", `{"test":true}`, [16]byte{})
			if trial.change != nil {
				trial.change(request)
			}
			at := trial.verifyAt
			if at.IsZero() {
				at = now
			}
			proof, err := parseRequestProof(request, at)
			if err == nil {
				err = verifyDeviceSignature(request, proof, der)
			}
			if (err == nil) != trial.wantSuccess {
				t.Fatalf("signature verification success=%v; want %v", err == nil, trial.wantSuccess)
			}
			if trial.wantSuccess {
				body, err := io.ReadAll(request.Body)
				if err != nil || string(body) != `{"test":true}` {
					t.Fatal("verified body was not preserved for the handler")
				}
			}
		})
	}
}

func signedTestRequest(t *testing.T, key *ecdsa.PrivateKey, der []byte, now time.Time, host, path, body string, nonceBytes [16]byte) *http.Request {
	t.Helper()
	request := httptest.NewRequest(http.MethodPost, "https://"+host+path, strings.NewReader(body))
	content := fmt.Sprintf("sha-256=:%s:", base64.StdEncoding.EncodeToString(digest(body)))
	nonce := base64.RawURLEncoding.EncodeToString(nonceBytes[:])
	params := fmt.Sprintf(`("@method" "@authority" "@path" "@query" "content-type" "content-digest");created=%d;expires=%d;nonce="%s";keyid="%x"`,
		now.Unix(), now.Add(time.Minute).Unix(), nonce, sha256.Sum256(der))
	base := fmt.Sprintf("\"@method\": POST\n\"@authority\": %s\n\"@path\": %s\n\"@query\": ?\n\"content-type\": application/json\n\"content-digest\": %s\n\"@signature-params\": %s", host, path, content, params)
	hash := sha256.Sum256([]byte(base))
	r, s, err := ecdsa.Sign(rand.Reader, key, hash[:])
	if err != nil {
		t.Fatal(err)
	}
	// RFC 9421 uses fixed-width r||s, not the ASN.1 signature form.
	var raw [64]byte
	r.FillBytes(raw[:32])
	s.FillBytes(raw[32:])
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Content-Digest", content)
	request.Header.Set("Signature-Input", "dpc="+params)
	request.Header.Set("Signature", "dpc=:"+base64.StdEncoding.EncodeToString(raw[:])+":")
	return request
}

func signedTestGetRequest(t *testing.T, key *ecdsa.PrivateKey, der []byte, now time.Time, host, path string, nonceBytes [16]byte) *http.Request {
	t.Helper()
	request := httptest.NewRequest(http.MethodGet, "https://"+host+path, nil)
	nonce := base64.RawURLEncoding.EncodeToString(nonceBytes[:])
	params := fmt.Sprintf(`("@method" "@authority" "@path" "@query");created=%d;expires=%d;nonce="%s";keyid="%x"`,
		now.Unix(), now.Add(time.Minute).Unix(), nonce, sha256.Sum256(der))
	base := fmt.Sprintf("\"@method\": GET\n\"@authority\": %s\n\"@path\": %s\n\"@query\": ?\n\"@signature-params\": %s", host, path, params)
	hash := sha256.Sum256([]byte(base))
	r, s, err := ecdsa.Sign(rand.Reader, key, hash[:])
	if err != nil {
		t.Fatal(err)
	}
	var raw [64]byte
	r.FillBytes(raw[:32])
	s.FillBytes(raw[32:])
	request.Header.Set("Signature-Input", "dpc="+params)
	request.Header.Set("Signature", "dpc=:"+base64.StdEncoding.EncodeToString(raw[:])+":")
	return request
}

func TestDeviceGetSignatureProfile(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Unix(1_800_000_000, 0)
	for _, trial := range []struct {
		name        string
		change      func(*http.Request)
		verifyAt    time.Time
		wantSuccess bool
	}{
		{name: "valid RFC 9421 GET", verifyAt: now, wantSuccess: true},
		{name: "GET with wrong path", change: func(r *http.Request) { r.URL.Path += "/other" }},
		{name: "GET with query", change: func(r *http.Request) { r.URL.RawQuery = "a=1" }},
		{name: "GET replayed as POST", change: func(r *http.Request) { r.Method = http.MethodPost }},
		{name: "GET with unexpected digest", change: func(r *http.Request) { r.Header.Set("Content-Digest", "sha-256=:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=:") }},
		{name: "GET cleartext", change: func(r *http.Request) { r.TLS = nil }},
	} {
		t.Run(trial.name, func(t *testing.T) {
			req := signedTestGetRequest(t, key, der, now, "dpc.example", prefix+"/catalog", [16]byte{1})
			if trial.change != nil {
				trial.change(req)
			}
			at := trial.verifyAt
			if at.IsZero() {
				at = now
			}
			proof, err := parseRequestProof(req, at)
			if err == nil {
				err = verifyDeviceSignature(req, proof, der)
			}
			if (err == nil) != trial.wantSuccess {
				t.Fatalf("GET signature verification success=%v; want %v", err == nil, trial.wantSuccess)
			}
		})
	}
}

func TestDisableLegacyEnrollment(t *testing.T) {
	h := Handler{DisableLegacyEnrollment: true}
	for _, tc := range []struct {
		name string
		fn   http.HandlerFunc
		path string
	}{
		{"bootstrap", h.BootstrapHTTP, prefix + "/bootstrap"},
		{"enroll", h.EnrollHTTP, prefix + "/enroll"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			w := httptest.NewRecorder()
			tc.fn(w, httptest.NewRequest(http.MethodPost, tc.path, strings.NewReader(`{}`)))
			if w.Code != http.StatusUnauthorized {
				t.Fatalf("%s: status=%d want 401", tc.name, w.Code)
			}
			if w.Header().Get("Date") == "" {
				t.Fatalf("%s: missing Date response header", tc.name)
			}
		})
	}
}

func TestStructured401Codes(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Unix(1_800_000_000, 0)
	req := signedTestRequest(t, key, der, now, "dpc.example", prefix+"/heartbeat", `{}`, [16]byte{2})

	if _, err := parseRequestProof(req, now.Add(-31*time.Second)); !errors.Is(err, ErrClockSkew) || !errors.Is(err, contracts.ErrDenied) {
		t.Fatalf("future skew err=%v; want ErrClockSkew wrapping contracts.ErrDenied", err)
	}
	if _, err := parseRequestProof(req, now.Add(time.Minute)); !errors.Is(err, ErrClockSkew) {
		t.Fatalf("expired err=%v; want ErrClockSkew", err)
	}

	for _, tc := range []struct {
		name     string
		err      error
		wantCode string
	}{
		{"clock_skew", ErrClockSkew, "clock_skew"},
		{"host_revoked", ErrHostRevoked, "host_revoked"},
		{"invalid_signature", ErrInvalidSignature, "invalid_signature"},
		{"generic_denied", contracts.ErrDenied, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			w := httptest.NewRecorder()
			respond(w, nil, tc.err)
			if w.Code != http.StatusUnauthorized {
				t.Fatalf("status=%d want 401", w.Code)
			}
			var body map[string]string
			if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
				t.Fatal(err)
			}
			if body["error"] != "Unauthorized" {
				t.Fatalf("error=%q want Unauthorized", body["error"])
			}
			if body["code"] != tc.wantCode {
				t.Fatalf("code=%q want %q", body["code"], tc.wantCode)
			}
		})
	}
}

func TestRequireKeystoreEnrollment(t *testing.T) {
	h := Handler{RequireKeystoreEnrollment: true}
	w := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "https://dpc.example"+prefix+"/enroll", strings.NewReader(`{"token":"t","device_identifier":"d","assignment_to":"emp1","management_mode":"device_owner"}`))
	h.EnrollHTTP(w, req)
	if w.Code != http.StatusUnauthorized {
		t.Fatalf("unsigned enroll status=%d want 401", w.Code)
	}
	var body map[string]string
	if err := json.Unmarshal(w.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	if body["code"] != "invalid_signature" {
		t.Fatalf("code=%q want invalid_signature", body["code"])
	}

	// Even when RequireKeystoreEnrollment is false, sending public_key without RFC 9421 headers must fail closed.
	hLegacyAllowed := Handler{RequireKeystoreEnrollment: false}
	w2 := httptest.NewRecorder()
	req2 := httptest.NewRequest(http.MethodPost, "https://dpc.example"+prefix+"/enroll", strings.NewReader(`{"token":"t","device_identifier":"d","assignment_to":"emp1","management_mode":"device_owner","public_key":"AAAA"}`))
	hLegacyAllowed.EnrollHTTP(w2, req2)
	if w2.Code != http.StatusUnauthorized {
		t.Fatalf("public_key without signature status=%d want 401", w2.Code)
	}
}

func TestDecodeSignedEnrollProof(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	pubB64 := base64.StdEncoding.EncodeToString(der)
	payload := fmt.Sprintf(`{"token":"tok-1","device_identifier":"dev-1","assignment_to":"emp-1","management_mode":"device_owner","public_key":"%s"}`, pubB64)
	req := signedTestRequest(t, key, der, time.Now(), "dpc.example", prefix+"/enroll", payload, [16]byte{7})
	w := httptest.NewRecorder()
	decoded, gotDer, proof, err := decodeSignedEnrollProof(w, req, maxDeviceRequestBytes)
	if err != nil {
		t.Fatalf("decodeSignedEnrollProof failed: %v", err)
	}
	if decoded.Device != "dev-1" || decoded.Assignment != "emp-1" || len(gotDer) != len(der) || len(proof.keyID) != 32 {
		t.Fatalf("unexpected decoded enroll proof: %+v", decoded)
	}
}


