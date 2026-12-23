package remote

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/gorilla/websocket"
)

func TestValidQualityAndGatewayURL(t *testing.T) {
	for _, tc := range []struct {
		in       string
		want     string
		adaptive bool
		ok       bool
	}{
		{"", QualityBalanced, true, true},
		{"auto", QualityBalanced, true, true},
		{"AUTO", QualityBalanced, true, true},
		{"low", QualityLow, false, true},
		{"BALANCED", QualityBalanced, false, true},
		{"high", QualityHigh, false, true},
		{"ultra", "", false, false},
	} {
		got, adaptive, err := validQuality(tc.in)
		if (err == nil) != tc.ok || got != tc.want || adaptive != tc.adaptive {
			t.Fatalf("validQuality(%q) = (%q, %v, %v), want (%q, %v, ok=%v)", tc.in, got, adaptive, err, tc.want, tc.adaptive, tc.ok)
		}
	}

	got, err := deviceGatewayURL("https://fleet.example.com:8443/sub/")
	if err != nil || got != "wss://fleet.example.com:8443/sub/remote/ws/device" {
		t.Fatalf("unexpected deviceGatewayURL: %q err=%v", got, err)
	}
	if _, err := deviceGatewayURL("ftp://fleet.example.com"); err == nil {
		t.Fatal("expected unsupported scheme to fail")
	}
}

func TestSameOriginAllowed(t *testing.T) {
	mk := func(host, origin string, useTLS bool) *http.Request {
		r := httptest.NewRequest(http.MethodGet, "https://"+host+ViewerWSPath, nil)
		r.Host = host
		if origin != "" {
			r.Header.Set("Origin", origin)
		}
		if useTLS {
			r.TLS = &tls.ConnectionState{}
		} else {
			r.TLS = nil
		}
		return r
	}
	if !sameOriginAllowed(mk("localhost:19184", "https://localhost:19184", true)) {
		t.Fatal("expected matching HTTPS origin to pass")
	}
	if sameOriginAllowed(mk("localhost:19184", "http://localhost:19184", true)) {
		t.Fatal("expected HTTP origin on TLS request to fail")
	}
	if sameOriginAllowed(mk("localhost:19184", "https://evil.example", true)) {
		t.Fatal("expected cross-site origin to fail")
	}
	if sameOriginAllowed(mk("localhost:19184", "", true)) {
		t.Fatal("expected missing Origin header to fail")
	}
}

func TestOperatorAuthzReturns403(t *testing.T) {
	h := Handler{
		AuthorizeHostRead: func(*http.Request, uint64) (contracts.Host, error) {
			return contracts.Host{}, contracts.ErrDenied
		},
		AuthorizeHostWrite: func(*http.Request, uint64) (contracts.Host, uint64, error) {
			return contracts.Host{}, 0, contracts.ErrDenied
		},
	}

	for _, tc := range []struct {
		name    string
		method  string
		path    string
		handler http.HandlerFunc
		hostID  string
		sessID  string
	}{
		{"start", http.MethodPost, "/api/v1/fleet/android_dpc/hosts/5/remote/sessions", h.StartSessionHTTP, "5", ""},
		{"list", http.MethodGet, "/api/v1/fleet/android_dpc/hosts/5/remote/sessions", h.ListHostSessionsHTTP, "5", ""},
		{"stop", http.MethodPost, "/api/v1/fleet/android_dpc/hosts/5/remote/sessions/" + newUUIDv4() + "/stop", h.StopSessionHTTP, "5", newUUIDv4()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			req := httptest.NewRequest(tc.method, tc.path, strings.NewReader(`{}`))
			req.SetPathValue("host_id", tc.hostID)
			if tc.sessID != "" {
				req.SetPathValue("session_uuid", tc.sessID)
			}
			rec := httptest.NewRecorder()
			tc.handler(rec, req)
			if rec.Code != http.StatusForbidden {
				t.Fatalf("%s returned HTTP %d, want 403", tc.name, rec.Code)
			}
		})
	}
}

func TestRelayClientRoundTripAndInvalidFrames(t *testing.T) {
	const secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	sessUUID := newUUIDv4()
	frameBytes := []byte{0x01, 0x01, 0x00, 0x00, 0, 0, 0, 7, 0x04, 0x38, 0x09, 0x60, 0, 0, 0, 1, 0xDE, 0xAD}
	var gotPublish []byte
	var closed bool

	gw := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+secret {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		if r.Header.Get("X-Fleet-Relay-Session") != sessUUID {
			http.Error(w, "bad session", http.StatusBadRequest)
			return
		}
		switch r.URL.Path {
		case "/relay/subscribe":
			w.WriteHeader(http.StatusOK)
			writeFrame := func(kind byte, data []byte) {
				var hdr [5]byte
				hdr[0] = kind
				binary.BigEndian.PutUint32(hdr[1:], uint32(len(data)))
				_, _ = w.Write(hdr[:])
				_, _ = w.Write(data)
			}
			writeFrame(FrameKindKeepalive, nil)
			writeFrame(FrameKindText, []byte(`{"type":"state","state":"live"}`))
			writeFrame(FrameKindBinary, frameBytes)
		case "/relay/publish":
			gotPublish, _ = io.ReadAll(r.Body)
			w.WriteHeader(http.StatusNoContent)
		case "/relay/close":
			closed = true
			w.WriteHeader(http.StatusNoContent)
		default:
			http.NotFound(w, r)
		}
	}))
	defer gw.Close()

	client, err := NewRelayClient(gw.URL, secret, gw.Client().Transport)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	stream, err := client.Subscribe(ctx, sessUUID, "viewer")
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()

	k, b, err := ReadRelayFrame(stream)
	if err != nil || k != FrameKindKeepalive || len(b) != 0 {
		t.Fatalf("frame 1 mismatch: k=%d len=%d err=%v", k, len(b), err)
	}
	k, b, err = ReadRelayFrame(stream)
	if err != nil || k != FrameKindText || string(b) != `{"type":"state","state":"live"}` {
		t.Fatalf("frame 2 mismatch: k=%d body=%q err=%v", k, string(b), err)
	}
	k, b, err = ReadRelayFrame(stream)
	if err != nil || k != FrameKindBinary || !bytes.Equal(b, frameBytes) {
		t.Fatalf("frame 3 mismatch: k=%d len=%d err=%v", k, len(b), err)
	}

	input, _ := json.Marshal(map[string]any{"type": "nav", "action": "home"})
	if err := client.Publish(ctx, sessUUID, "control", false, input); err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(gotPublish, input) {
		t.Fatalf("publish body mismatch: %q", string(gotPublish))
	}
	if err := client.CloseRoom(ctx, sessUUID); err != nil || !closed {
		t.Fatalf("close room failed: err=%v closed=%v", err, closed)
	}
}

func TestViewerWSRejectsCrossOriginBeforeAuth(t *testing.T) {
	h := Handler{}
	srv := httptest.NewTLSServer(http.HandlerFunc(h.ViewerWSHTTP))
	defer srv.Close()

	wsURL := "wss" + strings.TrimPrefix(srv.URL, "https") + ViewerWSPath + "?token=" + newTokenHex()
	dialer := websocket.Dialer{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}
	_, resp, err := dialer.Dial(wsURL, http.Header{"Origin": {"https://attacker.invalid"}})
	if err == nil {
		t.Fatal("expected cross-origin viewer WS dial to fail")
	}
	if resp == nil || (resp.StatusCode != http.StatusForbidden && resp.StatusCode != http.StatusUnauthorized) {
		t.Fatalf("expected 401/403 on cross-origin viewer WS, got %v", resp)
	}
}
