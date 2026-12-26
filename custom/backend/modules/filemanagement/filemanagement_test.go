package filemanagement

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/fleetdm/fleet/v4/server/fleetcustom/contracts"
	"github.com/gorilla/websocket"
)

func TestDeviceGatewayURL(t *testing.T) {
	got, err := deviceGatewayURL("https://fleet.example.com:8443/sub/")
	if err != nil || got != "wss://fleet.example.com:8443/sub/remote/ws/files/device" {
		t.Fatalf("unexpected deviceGatewayURL: %q err=%v", got, err)
	}
	if _, err := deviceGatewayURL("ftp://fleet.example.com"); err == nil {
		t.Fatal("expected unsupported scheme to fail")
	}
}

func TestInspectClientFileOpAuditAndSizeCap(t *testing.T) {
	reqID, ev, path, sz, rej := inspectClientFileOp([]byte(`{"request_id":"r1","type":"files.upload.start","path":"/storage/emulated/0/Download/a.bin","size":4096}`))
	if rej != "" || reqID != "r1" || ev != "upload" || path != "/storage/emulated/0/Download/a.bin" || sz != 4096 {
		t.Fatalf("unexpected upload inspect: reqID=%q ev=%q path=%q sz=%d rej=%q", reqID, ev, path, sz, rej)
	}

	_, _, _, _, rej = inspectClientFileOp([]byte(`{"request_id":"r2","type":"files.upload.start","path":"/storage/emulated/0/big.iso","size":999999999}`))
	if rej == "" {
		t.Fatal("expected >512MiB upload to be rejected")
	}

	_, ev, path, _, rej = inspectClientFileOp([]byte(`{"request_id":"r3","type":"files.mkdir","path":"/storage/emulated/0","name":"Reports"}`))
	if rej != "" || ev != "mkdir" || path != "/storage/emulated/0/Reports" {
		t.Fatalf("unexpected mkdir inspect: ev=%q path=%q rej=%q", ev, path, rej)
	}

	_, ev, _, _, rej = inspectClientFileOp([]byte(`{"request_id":"r4","type":"files.list","path":"/storage/emulated/0"}`))
	if rej != "" || ev != "" {
		t.Fatalf("read-only files.list should not fail or trigger mutation audit: ev=%q rej=%q", ev, rej)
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
		{"start", http.MethodPost, "/api/v1/fleet/android_dpc/hosts/6/files/sessions", h.StartSessionHTTP, "6", ""},
		{"list", http.MethodGet, "/api/v1/fleet/android_dpc/hosts/6/files/sessions", h.ListHostSessionsHTTP, "6", ""},
		{"reattach", http.MethodPost, "/api/v1/fleet/android_dpc/hosts/6/files/sessions/" + newUUIDv4() + "/reattach", h.ReattachSessionHTTP, "6", newUUIDv4()},
		{"stop", http.MethodPost, "/api/v1/fleet/android_dpc/hosts/6/files/sessions/" + newUUIDv4() + "/stop", h.StopSessionHTTP, "6", newUUIDv4()},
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

func TestFileRelayClientRoundTrip(t *testing.T) {
	const secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	sessUUID := newUUIDv4()
	chunk := []byte{0x00, 0x00, 0x00, 0x02, '{', '}', 0xCA, 0xFE}
	var gotPub []byte
	var closed bool

	gw := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer "+secret || r.Header.Get("X-Fleet-Relay-Session") != sessUUID {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		switch r.URL.Path {
		case "/file-relay/subscribe":
			w.WriteHeader(http.StatusOK)
			writeFrame := func(kind byte, data []byte) {
				var hdr [5]byte
				hdr[0] = kind
				binary.BigEndian.PutUint32(hdr[1:], uint32(len(data)))
				_, _ = w.Write(hdr[:])
				_, _ = w.Write(data)
			}
			writeFrame(FrameKindKeepalive, nil)
			writeFrame(FrameKindText, []byte(`{"type":"files.peer","peer":"device","connected":true}`))
			writeFrame(FrameKindBinary, chunk)
		case "/file-relay/publish":
			gotPub, _ = io.ReadAll(r.Body)
			w.WriteHeader(http.StatusNoContent)
		case "/file-relay/close":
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

	stream, err := client.Subscribe(ctx, sessUUID, "client")
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Close()

	k, b, err := ReadRelayFrame(stream)
	if err != nil || k != FrameKindKeepalive || len(b) != 0 {
		t.Fatalf("keepalive mismatch: k=%d err=%v", k, err)
	}
	k, b, err = ReadRelayFrame(stream)
	if err != nil || k != FrameKindText || !strings.Contains(string(b), `"files.peer"`) {
		t.Fatalf("peer notice mismatch: k=%d body=%q err=%v", k, string(b), err)
	}
	k, b, err = ReadRelayFrame(stream)
	if err != nil || k != FrameKindBinary || !bytes.Equal(b, chunk) {
		t.Fatalf("chunk mismatch: k=%d err=%v", k, err)
	}

	if err := client.Publish(ctx, sessUUID, "client", true, chunk); err != nil || !bytes.Equal(gotPub, chunk) {
		t.Fatalf("publish mismatch: err=%v", err)
	}
	if err := client.CloseRoom(ctx, sessUUID); err != nil || !closed {
		t.Fatalf("close room failed: err=%v closed=%v", err, closed)
	}
}

func TestClientWSRejectsCrossOriginBeforeAuth(t *testing.T) {
	h := Handler{}
	srv := httptest.NewTLSServer(http.HandlerFunc(h.ClientWSHTTP))
	defer srv.Close()

	wsURL := "wss" + strings.TrimPrefix(srv.URL, "https") + ClientWSPath + "?token=" + newTokenHex()
	dialer := websocket.Dialer{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}
	_, resp, err := dialer.Dial(wsURL, http.Header{"Origin": {"https://evil.invalid"}})
	if err == nil {
		t.Fatal("expected cross-origin file client WS dial to fail")
	}
	if resp == nil || (resp.StatusCode != http.StatusForbidden && resp.StatusCode != http.StatusUnauthorized) {
		t.Fatalf("expected 401/403 on cross-origin file WS, got %v", resp)
	}
}

func TestGraceTrackerExpiryAndReattachCancel(t *testing.T) {
	gt := NewGraceTracker(40 * time.Millisecond)
	s1 := newUUIDv4()
	expired := make(chan struct{}, 1)

	// Client connects, then leaves -> grace fires after TTL.
	gt.ClientConnected(s1)
	gt.ClientDisconnected(s1, func() { expired <- struct{}{} })
	select {
	case <-expired:
	case <-time.After(500 * time.Millisecond):
		t.Fatal("expected grace timer to expire after client disconnect")
	}

	// Client connects, leaves, and reattaches before TTL -> grace must NOT fire.
	s2 := newUUIDv4()
	expired2 := make(chan struct{}, 1)
	gt.ClientConnected(s2)
	gt.ClientDisconnected(s2, func() { expired2 <- struct{}{} })
	time.Sleep(10 * time.Millisecond)
	gt.ClientConnected(s2)
	time.Sleep(80 * time.Millisecond)
	select {
	case <-expired2:
		t.Fatal("grace timer fired despite client reattaching within window")
	default:
	}

	// Overlapping client reconnect (c2 connects before c1 disconnects) must NOT schedule grace.
	s3 := newUUIDv4()
	expired3 := make(chan struct{}, 1)
	gt.ClientConnected(s3) // c1
	gt.ClientConnected(s3) // c2
	gt.ClientDisconnected(s3, func() { expired3 <- struct{}{} }) // c1 exits late
	time.Sleep(80 * time.Millisecond)
	select {
	case <-expired3:
		t.Fatal("grace timer fired while second client socket was still active")
	default:
	}
}

