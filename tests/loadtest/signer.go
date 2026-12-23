package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	cryptorand "crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"
)

const dpcSignatureLifetime = 60 * time.Second

type deviceKeypair struct {
	privateKey *ecdsa.PrivateKey
	publicDER  []byte
	publicB64  string
	keyID      string
}

func generateDeviceKeypair() (*deviceKeypair, error) {
	priv, err := ecdsa.GenerateKey(elliptic.P256(), cryptorand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate P-256 key: %w", err)
	}
	der, err := x509.MarshalPKIXPublicKey(&priv.PublicKey)
	if err != nil {
		return nil, fmt.Errorf("marshal PKIX public key: %w", err)
	}
	sum := sha256.Sum256(der)
	return &deviceKeypair{
		privateKey: priv,
		publicDER:  der,
		publicB64:  base64.StdEncoding.EncodeToString(der),
		keyID:      hex.EncodeToString(sum[:]),
	}, nil
}

// buildSignedRequest signs a POST or GET request using the exact canonical
// RFC 9421 + RFC 9530 ECDSA P-256 profile verified by
// custom/backend/modules/android/device_signatures.go.
func buildSignedRequest(
	ctx context.Context,
	kp *deviceKeypair,
	now time.Time,
	origin string,
	authority string,
	method string,
	path string,
	body []byte,
) (*http.Request, error) {
	host := strings.ToLower(authority)
	var bodyReader io.Reader
	if method == http.MethodPost {
		bodyReader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, origin+path, bodyReader)
	if err != nil {
		return nil, err
	}
	req.Host = host

	var nonceBytes [16]byte
	if _, err := cryptorand.Read(nonceBytes[:]); err != nil {
		return nil, err
	}
	nonce := base64.RawURLEncoding.EncodeToString(nonceBytes[:])
	created := now.UTC().Truncate(time.Second)
	expires := created.Add(dpcSignatureLifetime)

	var params, base string
	switch method {
	case http.MethodPost:
		bodyHash := sha256.Sum256(body)
		contentDigest := fmt.Sprintf("sha-256=:%s:", base64.StdEncoding.EncodeToString(bodyHash[:]))
		params = fmt.Sprintf(
			`("@method" "@authority" "@path" "@query" "content-type" "content-digest");created=%d;expires=%d;nonce="%s";keyid="%s"`,
			created.Unix(), expires.Unix(), nonce, kp.keyID,
		)
		base = fmt.Sprintf(
			"\"@method\": POST\n\"@authority\": %s\n\"@path\": %s\n\"@query\": ?\n\"content-type\": application/json\n\"content-digest\": %s\n\"@signature-params\": %s",
			host, path, contentDigest, params,
		)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Content-Digest", contentDigest)
	case http.MethodGet:
		params = fmt.Sprintf(
			`("@method" "@authority" "@path" "@query");created=%d;expires=%d;nonce="%s";keyid="%s"`,
			created.Unix(), expires.Unix(), nonce, kp.keyID,
		)
		base = fmt.Sprintf(
			"\"@method\": GET\n\"@authority\": %s\n\"@path\": %s\n\"@query\": ?\n\"@signature-params\": %s",
			host, path, params,
		)
	default:
		return nil, fmt.Errorf("unsupported RFC 9421 method %q", method)
	}

	sigHash := sha256.Sum256([]byte(base))
	r, s, err := ecdsa.Sign(cryptorand.Reader, kp.privateKey, sigHash[:])
	if err != nil {
		return nil, fmt.Errorf("ecdsa sign: %w", err)
	}
	// RFC 9421 uses fixed-width 64-byte IEEE P1363 r||s encoding.
	var raw [64]byte
	r.FillBytes(raw[:32])
	s.FillBytes(raw[32:])
	req.Header.Set("Signature-Input", "dpc="+params)
	req.Header.Set("Signature", "dpc=:"+base64.StdEncoding.EncodeToString(raw[:])+":")
	return req, nil
}
