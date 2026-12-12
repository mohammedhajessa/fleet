// Installed only in a disposable export using Fleet's pinned MySQL driver.
package android

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/go-sql-driver/mysql"
)

func TestEnrollment(t *testing.T) {
	cfg := mysql.NewConfig()
	cfg.User, cfg.Passwd, cfg.Net, cfg.Addr, cfg.DBName = "app", os.Getenv("FIXTURE_PASSWORD"), "unix", "/var/run/mysqld/mysqld.sock", "fleet_custom"
	if cfg.Passwd == "" {
		t.Fatal("missing fixture")
	}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(8)
	apk, err := os.ReadFile("/tmp/fixture.apk")
	if err != nil {
		t.Fatal(err)
	}
	var mu sync.Mutex
	hosts := map[string]contracts.Host{}
	var deleted, offline bool
	var deletedDuring uint64
	ensure := func(_ context.Context, op string, h contracts.Host, i Inventory) (contracts.Host, error) {
		mu.Lock()
		defer mu.Unlock()
		if prior, ok := hosts[op]; ok {
			return prior, nil
		}
		h.ID = uint64(len(hosts) + 1)
		if i.Hostname == "wrong-team" {
			h.Team++
		}
		if i.Hostname == "deleted-during-ensure" {
			deletedDuring = h.ID
		}
		if i.Hostname == "revoked-during-ensure" {
			_, err := db.Exec(`UPDATE enrollment_tokens t JOIN enrollment e ON e.token_digest=t.digest
				SET t.revoked=TRUE WHERE e.operation_id=?`, op)
			if err != nil {
				return contracts.Host{}, err
			}
		}
		hosts[op] = h
		if i.Hostname == "timeout" {
			return contracts.Host{}, context.DeadlineExceeded
		}
		return h, nil
	}
	verify := func(_ context.Context, h contracts.Host) error {
		mu.Lock()
		defer mu.Unlock()
		if offline {
			return context.DeadlineExceeded
		}
		if deleted && h.ID == 1 || h.ID == deletedDuring {
			return ErrDeleted
		}
		for _, v := range hosts {
			if v == h {
				return nil
			}
		}
		return contracts.ErrDenied
	}
	service := Service{DB: db, Server: "https://fixture.invalid", Ensure: ensure, Verify: verify}
	handler := Handler{Service: service, APK: apk,
		BootstrapTeam: func(r *http.Request, s string) (uint64, error) {
			if s != "valid" || r.Header.Get("Fixture-IdP") != "verified" {
				return 0, contracts.ErrDenied
			}
			return 7, nil
		},
		AuthorizeWrite: func(r *http.Request, id uint64) (contracts.Host, error) {
			mu.Lock()
			defer mu.Unlock()
			for _, v := range hosts {
				if v.ID == id && r.Header.Get("Fixture-Role") == "writer" {
					return v, nil
				}
			}
			return contracts.Host{}, contracts.ErrDenied
		}}
	mux := http.NewServeMux()
	if err = handler.Register(t.Context(), mux); err != nil {
		t.Fatal(err)
	}
	call := func(method, path string, input any, role string) *httptest.ResponseRecorder {
		body, _ := json.Marshal(input)
		req := httptest.NewRequest(method, prefix+path, bytes.NewReader(body))
		req.Header.Set("Fixture-Role", role)
		if role != "" {
			req.Header.Set("Fixture-IdP", "verified")
		}
		w := httptest.NewRecorder()
		mux.ServeHTTP(w, req)
		return w
	}
	expect := func(w *httptest.ResponseRecorder, status int) {
		t.Helper()
		if w.Code != status || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("status %d, expected %d", w.Code, status)
		}
		if status != 200 && (strings.Contains(w.Body.String(), "secret") || strings.Contains(w.Body.String(), "token")) {
			t.Fatal("credential in error")
		}
	}
	issue := func(mode, value string) bootstrapResponse {
		w := call("POST", "/bootstrap", bootstrapRequest{"valid", value, mode}, "session")
		expect(w, 200)
		var out bootstrapResponse
		if json.Unmarshal(w.Body.Bytes(), &out) != nil || out.Token == "" || out.Mode != mode || out.Server != service.Server {
			t.Fatal("bootstrap contract")
		}
		return out
	}
	expect(call("POST", "/bootstrap", bootstrapRequest{"valid", "", "device_owner"}, "session"), 400)
	expect(call("POST", "/bootstrap", bootstrapRequest{"valid", "", "profile_owner"}, ""), 401)
	expect(call("POST", "/bootstrap", bootstrapRequest{"bad", "", "profile_owner"}, "session"), 401)
	b := issue("device_owner", "  Room 42  ")
	var qr map[string]any
	if json.Unmarshal([]byte(b.Payload), &qr) != nil {
		t.Fatal("missing provisioning payload")
	}
	fields := qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_EXTRAS_BUNDLE"].(map[string]any)
	download := call("GET", "/apk", nil, "")
	expect(download, 200)
	sum := sha256.Sum256(download.Body.Bytes())
	if fields["assignment_to"] != "Room 42" || fields["enroll_token"] != b.Token ||
		qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"] != base64.RawURLEncoding.EncodeToString(sum[:]) ||
		!bytes.Equal(download.Body.Bytes(), apk) {
		t.Fatal("QR or APK mismatch")
	}
	req := Request{Device: "android-1234", Mode: "device_owner", Assignment: "  Room 42 ", Token: b.Token}
	enroll := func(r Request) *httptest.ResponseRecorder { return call("POST", "/enroll", r, "") }
	for _, value := range []string{"", "a\nb", strings.Repeat("界", 129)} {
		bad := req
		bad.Assignment = value
		expect(enroll(bad), 400)
	}
	results := make(chan *httptest.ResponseRecorder, 6)
	for range cap(results) {
		go func() { results <- enroll(req) }()
	}
	var first Response
	success := 0
	for range cap(results) {
		w := <-results
		if w.Code == 200 {
			success++
			if json.Unmarshal(w.Body.Bytes(), &first) != nil || first.Secret == "" || first.Device != req.Device || first.Mode != req.Mode {
				t.Fatal("response")
			}
		} else {
			expect(w, 409)
		}
	}
	if success != 1 || len(hosts) != 1 {
		t.Fatal("duplicate enrollment")
	}
	var primary contracts.Host
	for _, v := range hosts {
		primary = v
	}
	// Simulate lost reply and restart. Neither original nor fresh token recovers a secret.
	mux = http.NewServeMux()
	if err = handler.Register(t.Context(), mux); err != nil {
		t.Fatal(err)
	}
	expect(enroll(req), 409)
	byod := issue("profile_owner", "")
	if byod.Payload != "" {
		t.Fatal("BYOD payload")
	}
	other := Request{Token: byod.Token, Mode: "profile_owner", Device: req.Device, Assignment: "other"}
	expect(enroll(other), 409)
	other.Device = "android-other"
	other.Assignment = "rÓom 42"
	expect(enroll(other), 409)
	other.Assignment = strings.Repeat("界", 128)
	other.Hostname = "timeout"
	expect(enroll(other), 503)
	expect(enroll(other), 200)
	edit := func(role, v string) *httptest.ResponseRecorder {
		return call("PUT", "/devices/1/assignment", map[string]string{"assignment_to": v}, role)
	}
	expect(edit("observer", "new"), 401)
	expect(edit("writer", other.Assignment), 409)
	expect(edit("writer", " new "), 200)
	expect(edit("writer", "new"), 200)
	var hash []byte
	var uses, pending int
	var value string
	err = db.QueryRow(`SELECT secret_digest,uses,pending,assignment_to FROM enrollment e
		JOIN enrollment_tokens t ON e.token_digest=t.digest WHERE device_identifier=?`, req.Device).Scan(&hash, &uses, &pending, &value)
	if err != nil || !bytes.Equal(hash, digest(first.Secret)) || uses != 1 || pending != 0 || value != "new" {
		t.Fatal("credential or assignment changed unexpectedly")
	}
	wrong := Request{Device: "android-wrong", Assignment: "wrong", Mode: "profile_owner", Token: issue("profile_owner", "").Token}
	wrong.Hostname = "wrong-team"
	expect(enroll(wrong), 409)
	expect(enroll(wrong), 409)
	for _, name := range []string{"deleted-during-ensure", "revoked-during-ensure", "expired"} {
		trial := Request{Device: name, Assignment: name, Mode: "profile_owner", Token: issue("profile_owner", "").Token}
		trial.Hostname = name
		if name == "expired" {
			if _, err := db.Exec("UPDATE enrollment_tokens SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE digest=?", digest(trial.Token)); err != nil {
				t.Fatal(err)
			}
			expect(enroll(trial), 401)
		} else {
			expect(enroll(trial), 409)
		}
		var effects int
		if err := db.QueryRow(`SELECT COUNT(*) FROM enrollment e JOIN reservations r USING(operation_id)
			LEFT JOIN outbox o USING(operation_id) WHERE e.device_identifier=? AND
			(e.secret_digest IS NOT NULL OR r.state='active' OR o.event_id IS NOT NULL)`, name).Scan(&effects); err != nil || effects != 0 {
			t.Fatal("failed activation committed effects")
		}
	}
	if !errors.Is(service.Deleted(t.Context(), primary), contracts.ErrDenied) {
		t.Fatal("live host released")
	}
	offline = true
	if !errors.Is(service.Deleted(t.Context(), primary), contracts.ErrDenied) {
		t.Fatal("outage treated as deletion")
	}
	offline = false
	deleted = true
	if err = service.Deleted(t.Context(), primary); err != nil {
		t.Fatal(err)
	}
	expect(enroll(req), 409)
	req.Token = issue("device_owner", req.Assignment).Token
	w := enroll(req)
	expect(w, 200)
	var replacement Response
	if json.Unmarshal(w.Body.Bytes(), &replacement) != nil || replacement.Secret == "" || replacement.Secret == first.Secret {
		t.Fatal("old credential reused")
	}
	var revoked int
	err = db.QueryRow(`SELECT COUNT(*) FROM reservations JOIN enrollment USING(operation_id)
		WHERE host_id=1 AND state='revoked' AND generation=2 AND released AND secret_digest IS NULL`).Scan(&revoked)
	if err != nil || revoked != 1 {
		t.Fatal("missing tombstone")
	}
}
