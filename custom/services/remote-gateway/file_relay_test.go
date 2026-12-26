package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestFileRelayLosslessOrderingAndPresence(t *testing.T) {
	const secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	const sessionID = "22222222-3333-4444-8555-666666666666"

	gw := &gateway{
		secret:    secret,
		peers:     make(map[string]*wakePeer),
		relay:     newRelayHub(),
		fileRelay: newFileRelayHub(),
	}
	srv := httptest.NewTLSServer(gw)
	defer srv.Close()
	client := srv.Client()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	sub := func(role string) *http.Response {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/file-relay/subscribe", nil)
		req.Header.Set("Authorization", "Bearer "+secret)
		req.Header.Set("X-Fleet-Relay-Session", sessionID)
		req.Header.Set("X-Fleet-Relay-Role", role)
		resp, err := client.Do(req)
		if err != nil {
			t.Fatalf("subscribe %s failed: %v", role, err)
		}
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("subscribe %s HTTP %d", role, resp.StatusCode)
		}
		return resp
	}

	pub := func(role, kind string, payload []byte) *http.Response {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/file-relay/publish", bytes.NewReader(payload))
		req.Header.Set("Authorization", "Bearer "+secret)
		req.Header.Set("X-Fleet-Relay-Session", sessionID)
		req.Header.Set("X-Fleet-Relay-Role", role)
		req.Header.Set("X-Fleet-Relay-Kind", kind)
		resp, err := client.Do(req)
		if err != nil {
			t.Fatalf("publish %s failed: %v", role, err)
		}
		return resp
	}

	readFrame := func(r io.Reader) (byte, []byte) {
		var hdr [5]byte
		if _, err := io.ReadFull(r, hdr[:]); err != nil {
			t.Fatalf("readFrame hdr: %v", err)
		}
		n := binary.BigEndian.Uint32(hdr[1:])
		buf := make([]byte, n)
		if n > 0 {
			if _, err := io.ReadFull(r, buf); err != nil {
				t.Fatalf("readFrame body: %v", err)
			}
		}
		return hdr[0], buf
	}

	// Client connects first, then device connects -> client receives keepalive + peer connected notice.
	clientResp := sub("client")
	defer clientResp.Body.Close()
	if k, _ := readFrame(clientResp.Body); k != frameKindKeepalive {
		t.Fatalf("expected initial keepalive on client, got %d", k)
	}

	devResp := sub("device")
	defer devResp.Body.Close()
	if k, _ := readFrame(devResp.Body); k != frameKindKeepalive {
		t.Fatalf("expected initial keepalive on device, got %d", k)
	}

	k, notice := readFrame(clientResp.Body)
	if k != frameKindText || string(notice) != `{"type":"files.peer","peer":"device","connected":true}` {
		t.Fatalf("unexpected device peer notice: kind=%d body=%q", k, string(notice))
	}

	// Publish 10 ordered binary chunks from device -> client; verify strict lossless FIFO order.
	for i := 0; i < 10; i++ {
		chunk := []byte(fmt.Sprintf("chunk-%02d", i))
		resp := pub("device", "binary", chunk)
		resp.Body.Close()
		if resp.StatusCode != http.StatusNoContent {
			t.Fatalf("publish chunk %d returned HTTP %d", i, resp.StatusCode)
		}
	}
	for i := 0; i < 10; i++ {
		want := fmt.Sprintf("chunk-%02d", i)
		fk, got := readFrame(clientResp.Body)
		if fk != frameKindBinary || string(got) != want {
			t.Fatalf("chunk %d mismatch: kind=%d got=%q want=%q", i, fk, string(got), want)
		}
	}

	// Close room terminates both sides cleanly.
	closeReq, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/file-relay/close", nil)
	closeReq.Header.Set("Authorization", "Bearer "+secret)
	closeReq.Header.Set("X-Fleet-Relay-Session", sessionID)
	closeResp, err := client.Do(closeReq)
	if err != nil || closeResp.StatusCode != http.StatusNoContent {
		t.Fatalf("close room failed: err=%v resp=%v", err, closeResp)
	}
	closeResp.Body.Close()
}

func TestFileRelayRoomCapDoesNotAffectVideoRelay(t *testing.T) {
	fh := newFileRelayHub()
	for i := 0; i < maxFileRelayRooms; i++ {
		id := fmt.Sprintf("00000000-0000-4000-8000-%012d", i+1)
		if _, ok := fh.getOrCreateRoom(id); !ok {
			t.Fatalf("expected file room %d to succeed", i)
		}
	}
	if _, ok := fh.getOrCreateRoom("00000000-0000-4000-8000-000000009999"); ok {
		t.Fatal("expected file room cap to reject excess room")
	}

	// Video relay hub remains completely unaffected.
	vh := newRelayHub()
	if _, ok := vh.getOrCreateRoom("11111111-0000-4000-8000-000000000001"); !ok {
		t.Fatal("expected video relay room to remain independent of file relay cap")
	}
}

func TestFileRelayClientReattachPreservesDevice(t *testing.T) {
	const secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	const sessionID = "33333333-4444-4555-8666-777777777777"

	gw := &gateway{
		secret:    secret,
		peers:     make(map[string]*wakePeer),
		relay:     newRelayHub(),
		fileRelay: newFileRelayHub(),
	}
	srv := httptest.NewTLSServer(gw)
	defer srv.Close()
	client := srv.Client()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	sub := func(role string) *http.Response {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/file-relay/subscribe", nil)
		req.Header.Set("Authorization", "Bearer "+secret)
		req.Header.Set("X-Fleet-Relay-Session", sessionID)
		req.Header.Set("X-Fleet-Relay-Role", role)
		resp, err := client.Do(req)
		if err != nil || resp.StatusCode != http.StatusOK {
			t.Fatalf("subscribe %s failed: err=%v resp=%v", role, err, resp)
		}
		return resp
	}
	readFrame := func(r io.Reader) (byte, []byte) {
		var hdr [5]byte
		if _, err := io.ReadFull(r, hdr[:]); err != nil {
			t.Fatalf("readFrame hdr: %v", err)
		}
		n := binary.BigEndian.Uint32(hdr[1:])
		buf := make([]byte, n)
		if n > 0 {
			if _, err := io.ReadFull(r, buf); err != nil {
				t.Fatalf("readFrame body: %v", err)
			}
		}
		return hdr[0], buf
	}

	devResp := sub("device")
	defer devResp.Body.Close()
	readFrame(devResp.Body) // keepalive

	// First client attaches and immediately disconnects (tab navigation).
	c1 := sub("client")
	readFrame(c1.Body) // keepalive
	k, notice := readFrame(c1.Body)
	if k != frameKindText || string(notice) != `{"type":"files.peer","peer":"device","connected":true}` {
		t.Fatalf("c1 expected peer connected notice, got kind=%d %q", k, string(notice))
	}
	c1.Body.Close()

	// Second client reattaches to same room while device stayed connected.
	c2 := sub("client")
	defer c2.Body.Close()
	readFrame(c2.Body) // keepalive
	k, notice = readFrame(c2.Body)
	if k != frameKindText || string(notice) != `{"type":"files.peer","peer":"device","connected":true}` {
		t.Fatalf("c2 expected immediate peer connected notice, got kind=%d %q", k, string(notice))
	}

	// Device -> c2 publish still delivers losslessly.
	req, _ := http.NewRequestWithContext(ctx, http.MethodPost, srv.URL+"/file-relay/publish", bytes.NewReader([]byte("resumed-chunk")))
	req.Header.Set("Authorization", "Bearer "+secret)
	req.Header.Set("X-Fleet-Relay-Session", sessionID)
	req.Header.Set("X-Fleet-Relay-Role", "device")
	req.Header.Set("X-Fleet-Relay-Kind", "binary")
	resp, err := client.Do(req)
	if err != nil || resp.StatusCode != http.StatusNoContent {
		t.Fatalf("publish after reattach failed: err=%v resp=%v", err, resp)
	}
	resp.Body.Close()

	fk, payload := readFrame(c2.Body)
	if fk != frameKindBinary || string(payload) != "resumed-chunk" {
		t.Fatalf("c2 payload mismatch: kind=%d body=%q", fk, string(payload))
	}
}

