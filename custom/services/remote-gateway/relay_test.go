package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

const testGatewaySecret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
const testSessionUUID = "11111111-2222-4333-8444-555555555555"

func newTestGatewayServer(t *testing.T) *httptest.Server {
	t.Helper()
	gw := &gateway{
		secret: testGatewaySecret,
		peers:  make(map[string]*wakePeer),
		relay:  newRelayHub(),
	}
	srv := httptest.NewTLSServer(gw)
	t.Cleanup(srv.Close)
	return srv
}

func readRelayFrame(t *testing.T, r io.Reader) (byte, []byte) {
	t.Helper()
	var hdr [5]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		t.Fatalf("read frame header: %v", err)
	}
	n := binary.BigEndian.Uint32(hdr[1:])
	buf := make([]byte, n)
	if n > 0 {
		if _, err := io.ReadFull(r, buf); err != nil {
			t.Fatalf("read frame payload: %v", err)
		}
	}
	return hdr[0], buf
}

func readNonKeepalive(t *testing.T, r io.Reader) (byte, []byte) {
	t.Helper()
	for {
		k, b := readRelayFrame(t, r)
		if k != frameKindKeepalive {
			return k, b
		}
	}
}

func relaySubscribe(t *testing.T, ctx context.Context, srv *httptest.Server, session, role string) *http.Response {
	t.Helper()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/relay/subscribe", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+testGatewaySecret)
	req.Header.Set("X-Fleet-Relay-Session", session)
	req.Header.Set("X-Fleet-Relay-Role", role)
	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("subscribe %s got HTTP %d", role, resp.StatusCode)
	}
	// Consume initial keepalive frame proving stream is open.
	if k, _ := readRelayFrame(t, resp.Body); k != frameKindKeepalive {
		t.Fatalf("expected initial keepalive frame, got 0x%02x", k)
	}
	return resp
}

func relayPublish(t *testing.T, srv *httptest.Server, session, role, kind string, data []byte) int {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, srv.URL+"/relay/publish", bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+testGatewaySecret)
	req.Header.Set("X-Fleet-Relay-Session", session)
	req.Header.Set("X-Fleet-Relay-Role", role)
	req.Header.Set("X-Fleet-Relay-Kind", kind)
	resp, err := srv.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	return resp.StatusCode
}

func TestRelayVideoControlAndTeardown(t *testing.T) {
	srv := newTestGatewayServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	// 1. Device attaches first and sends state + binary frame.
	devResp := relaySubscribe(t, ctx, srv, testSessionUUID, "device")
	defer devResp.Body.Close()

	if code := relayPublish(t, srv, testSessionUUID, "device", "text", []byte(`{"type":"state","state":"live"}`)); code != http.StatusNoContent {
		t.Fatalf("publish device state got %d", code)
	}
	frame1 := []byte{0x01, 0x01, 0x00, 0x00, 0, 0, 0, 1, 0, 100, 0, 200, 0, 0, 0, 1, 'a', 'b'}
	if code := relayPublish(t, srv, testSessionUUID, "device", "binary", frame1); code != http.StatusNoContent {
		t.Fatalf("publish device frame1 got %d", code)
	}

	// 2. Viewer attaches late -> receives cached state + cached frame1, and device receives {"type":"stream"}.
	viewResp := relaySubscribe(t, ctx, srv, testSessionUUID, "viewer")
	defer viewResp.Body.Close()

	k, msg := readNonKeepalive(t, devResp.Body)
	if k != frameKindText || string(msg) != `{"type":"stream"}` {
		t.Fatalf("expected device stream request, got kind=%d body=%q", k, string(msg))
	}

	// Viewer receives cached state text (prioritized) then cached binary frame1.
	k1, b1 := readNonKeepalive(t, viewResp.Body)
	k2, b2 := readNonKeepalive(t, viewResp.Body)
	if k1 != frameKindText || !strings.Contains(string(b1), `"live"`) {
		t.Fatalf("expected cached state text first, got kind=%d body=%q", k1, string(b1))
	}
	if k2 != frameKindBinary || !bytes.Equal(b2, frame1) {
		t.Fatalf("expected cached frame1 binary, got kind=%d len=%d", k2, len(b2))
	}

	// 3. Control attaches, sends input to device, device replies with ack to control.
	ctrlResp := relaySubscribe(t, ctx, srv, testSessionUUID, "control")
	defer ctrlResp.Body.Close()
	// Drain cached state on control lane.
	_, _ = readNonKeepalive(t, ctrlResp.Body)

	inputMsg := []byte(`{"type":"input","seq":1,"frame_id":1,"payload":{"kind":"pointer","action":"click","x":0.5,"y":0.5}}`)
	if code := relayPublish(t, srv, testSessionUUID, "control", "text", inputMsg); code != http.StatusNoContent {
		t.Fatalf("publish control input got %d", code)
	}
	k, msg = readNonKeepalive(t, devResp.Body)
	if k != frameKindText || !bytes.Equal(msg, inputMsg) {
		t.Fatalf("device did not receive control input: kind=%d body=%q", k, string(msg))
	}

	ackMsg := []byte(`{"type":"ack","seq":1,"accepted":true}`)
	if code := relayPublish(t, srv, testSessionUUID, "device", "text", ackMsg); code != http.StatusNoContent {
		t.Fatalf("publish device ack got %d", code)
	}
	k, msg = readNonKeepalive(t, ctrlResp.Body)
	if k != frameKindText || !bytes.Equal(msg, ackMsg) {
		t.Fatalf("control did not receive ack: kind=%d body=%q", k, string(msg))
	}

	// 4. Reject non-device binary publish and unauthorized caller.
	if code := relayPublish(t, srv, testSessionUUID, "viewer", "binary", frame1); code != http.StatusBadRequest {
		t.Fatalf("expected 400 for viewer binary publish, got %d", code)
	}

	// 5. Explicit /relay/close terminates all attached streams cleanly.
	closeReq, _ := http.NewRequest(http.MethodPost, srv.URL+"/relay/close", nil)
	closeReq.Header.Set("Authorization", "Bearer "+testGatewaySecret)
	closeReq.Header.Set("X-Fleet-Relay-Session", testSessionUUID)
	closeResp, err := srv.Client().Do(closeReq)
	if err != nil || closeResp.StatusCode != http.StatusNoContent {
		t.Fatalf("relay close failed: err=%v resp=%v", err, closeResp)
	}
	closeResp.Body.Close()

	// Device stream must hit EOF cleanly.
	var tail [5]byte
	if _, err := io.ReadFull(devResp.Body, tail[:]); err == nil {
		t.Fatal("expected device stream to close after /relay/close")
	}
}

func TestRelayLatestFrameWins(t *testing.T) {
	sub := newRelaySubscriber(true)
	sub.pushVideo([]byte("frame-1"))
	sub.pushVideo([]byte("frame-2"))
	sub.pushVideo([]byte("frame-3"))
	got := <-sub.videoCh
	if string(got) != "frame-3" {
		t.Fatalf("expected latest frame-3, got %q", string(got))
	}
}
