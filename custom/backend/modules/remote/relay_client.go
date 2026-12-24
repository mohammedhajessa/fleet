package remote

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"
)

const (
	FrameKindText      byte = 0x01
	FrameKindBinary    byte = 0x02
	FrameKindKeepalive byte = 0x03

	maxRelayBinaryFrame = 2 << 20
	maxRelayTextFrame   = 16 << 10
	relayDialTimeout    = 5 * time.Second
)

// RelayClient talks to the private TLS Remote Gateway over internal network
// transport. The Gateway holds zero DB credentials and routes by session UUID.
type RelayClient struct {
	baseURL string
	secret  string
	client  *http.Client
}

func NewRelayClient(address, secret string, transport http.RoundTripper) (*RelayClient, error) {
	u, err := url.Parse(address)
	if err != nil || u.Scheme != "https" || u.Hostname() == "" || u.User != nil ||
		u.ForceQuery || u.RawQuery != "" || u.Fragment != "" || u.Path != "" || len(secret) < 32 {
		return nil, errors.New("invalid private Remote Gateway configuration")
	}
	return &RelayClient{
		baseURL: address,
		secret:  secret,
		client: &http.Client{
			Transport: transport,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}, nil
}

// Subscribe opens a streaming frame channel from the private Remote Gateway
// for the given session UUID and role ("device", "viewer", or "control").
func (c *RelayClient) Subscribe(ctx context.Context, sessionUUID, role string) (io.ReadCloser, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.baseURL+"/relay/subscribe", nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+c.secret)
	req.Header.Set("X-Fleet-Relay-Session", sessionUUID)
	req.Header.Set("X-Fleet-Relay-Role", role)
	resp, err := c.client.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		return nil, fmt.Errorf("remote gateway subscribe returned HTTP %d", resp.StatusCode)
	}
	return resp.Body, nil
}

// Publish sends one framed text or binary message to the session relay room.
func (c *RelayClient) Publish(ctx context.Context, sessionUUID, role string, isBinary bool, payload []byte) error {
	pubCtx, cancel := context.WithTimeout(ctx, relayDialTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(pubCtx, http.MethodPost, c.baseURL+"/relay/publish", bytes.NewReader(payload))
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.secret)
	req.Header.Set("X-Fleet-Relay-Session", sessionUUID)
	req.Header.Set("X-Fleet-Relay-Role", role)
	if isBinary {
		req.Header.Set("X-Fleet-Relay-Kind", "binary")
	} else {
		req.Header.Set("X-Fleet-Relay-Kind", "text")
	}
	resp, err := c.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
	if resp.StatusCode != http.StatusNoContent && resp.StatusCode != http.StatusOK {
		return fmt.Errorf("remote gateway publish returned HTTP %d", resp.StatusCode)
	}
	return nil
}

// CloseRoom immediately terminates all device/viewer/control streams for a session.
func (c *RelayClient) CloseRoom(ctx context.Context, sessionUUID string) error {
	closeCtx, cancel := context.WithTimeout(ctx, relayDialTimeout)
	defer cancel()
	req, err := http.NewRequestWithContext(closeCtx, http.MethodPost, c.baseURL+"/relay/close", nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.secret)
	req.Header.Set("X-Fleet-Relay-Session", sessionUUID)
	resp, err := c.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1024))
	if resp.StatusCode != http.StatusNoContent && resp.StatusCode != http.StatusOK {
		return fmt.Errorf("remote gateway close returned HTTP %d", resp.StatusCode)
	}
	return nil
}

// ReadRelayFrame decodes the next 5-byte framed message from a Subscribe stream.
func ReadRelayFrame(r io.Reader) (byte, []byte, error) {
	var hdr [5]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return 0, nil, err
	}
	kind := hdr[0]
	n := binary.BigEndian.Uint32(hdr[1:])
	switch kind {
	case FrameKindKeepalive:
		if n != 0 {
			return 0, nil, errors.New("invalid keepalive frame length")
		}
		return kind, nil, nil
	case FrameKindText:
		if n > maxRelayTextFrame {
			return 0, nil, errors.New("text relay frame exceeds limit")
		}
	case FrameKindBinary:
		if n > maxRelayBinaryFrame {
			return 0, nil, errors.New("binary relay frame exceeds limit")
		}
	default:
		return 0, nil, errors.New("unknown relay frame kind")
	}
	buf := make([]byte, n)
	if n > 0 {
		if _, err := io.ReadFull(r, buf); err != nil {
			return 0, nil, err
		}
	}
	return kind, buf, nil
}
