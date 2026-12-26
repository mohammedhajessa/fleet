// Minimal zero-dependency HTTPS /healthz probe for the Fleet production container.
// Compiled statically (CGO_ENABLED=0) so the Fleet runtime image does not need curl/wget.
package main

import (
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"time"
)

func main() {
	addr := os.Getenv("FLEET_SERVER_ADDRESS")
	if addr == "" {
		addr = "0.0.0.0:8080"
	}
	_, port, err := net.SplitHostPort(addr)
	if err != nil {
		port = "8080"
	}
	certPath := os.Getenv("FLEET_SERVER_CERT")
	if certPath == "" {
		certPath = "/opt/fleet/tls/server.crt"
	}
	pemBytes, err := os.ReadFile(certPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "fleet-healthcheck: read cert: %v\n", err)
		os.Exit(1)
	}
	var expectedLeaf []byte
	for rest := pemBytes; len(rest) > 0; {
		var block *pem.Block
		block, rest = pem.Decode(rest)
		if block == nil {
			break
		}
		if block.Type == "CERTIFICATE" {
			expectedLeaf = block.Bytes
			break
		}
	}
	if len(expectedLeaf) == 0 {
		fmt.Fprintln(os.Stderr, "fleet-healthcheck: no CERTIFICATE block in FLEET_SERVER_CERT")
		os.Exit(1)
	}
	tr := &http.Transport{
		TLSClientConfig: &tls.Config{
			MinVersion:         tls.VersionTLS12,
			InsecureSkipVerify: true, // Strictly pinned to the mounted server leaf cert below.
			VerifyPeerCertificate: func(rawCerts [][]byte, _ [][]*x509.Certificate) error {
				if len(rawCerts) == 0 {
					return errors.New("server presented no certificate")
				}
				if subtle.ConstantTimeCompare(rawCerts[0], expectedLeaf) != 1 {
					return errors.New("presented certificate does not match FLEET_SERVER_CERT")
				}
				return nil
			},
		},
	}
	defer tr.CloseIdleConnections()
	client := &http.Client{Transport: tr, Timeout: 4 * time.Second}
	resp, err := client.Get("https://127.0.0.1:" + port + "/healthz")
	if err != nil {
		fmt.Fprintf(os.Stderr, "fleet-healthcheck: %v\n", err)
		os.Exit(1)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		fmt.Fprintf(os.Stderr, "fleet-healthcheck: unexpected HTTP %d\n", resp.StatusCode)
		os.Exit(1)
	}
}
