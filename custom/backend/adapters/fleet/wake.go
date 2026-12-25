//go:build fleetembedded

package fleet

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net/http"
	"os"
	"strings"

	custom "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/android"
	filemod "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/filemanagement"
	remotemod "github.com/fleetdm/fleet/v4/server/fleetcustom/modules/remote"
)

// MountDPCWake sends the custom non-API WebSocket paths (Wake + Remote Control +
// Remote File Management) through Fleet's setup-gated API handler. The outer
// Fleet mux strips its URL prefix before calling root.
func MountDPCWake(root *http.ServeMux, api http.Handler, prefix string) {
	api = restoreDPCPathPrefix(api, prefix)
	root.Handle(custom.WakeRegisterPath, api)
	root.Handle(custom.WakePath, api)
	root.Handle(remotemod.DeviceWSPath, api)
	root.Handle(remotemod.ViewerWSPath, api)
	root.Handle(remotemod.ControlWSPath, api)
	root.Handle(filemod.DeviceWSPath, api)
	root.Handle(filemod.ClientWSPath, api)
}

func restoreDPCPathPrefix(next http.Handler, prefix string) http.Handler {
	prefix = strings.TrimRight(prefix, "/")
	if prefix == "" {
		return next
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// RFC 9421 verification must see the path the device signed.
		request := r.Clone(r.Context())
		request.URL.Path = prefix + r.URL.Path
		if r.URL.RawPath != "" {
			request.URL.RawPath = prefix + r.URL.RawPath
		}
		next.ServeHTTP(w, request)
	})
}

func gatewayTransport() (*http.Transport, error) {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = nil
	if path := os.Getenv("FLEET_WAKE_GATEWAY_CA"); path != "" {
		pem, err := os.ReadFile(path)
		roots := x509.NewCertPool()
		if err != nil || !roots.AppendCertsFromPEM(pem) {
			return nil, errors.New("invalid private Wake Gateway trust anchor")
		}
		transport.TLSClientConfig = &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
	}
	return transport, nil
}

func configuredWake() (*custom.Wake, error) {
	address := os.Getenv("FLEET_WAKE_GATEWAY_URL")
	if address == "" {
		return nil, nil
	}
	transport, err := gatewayTransport()
	if err != nil {
		return nil, err
	}
	return custom.NewWake(address, os.Getenv("FLEET_WAKE_GATEWAY_TOKEN"), transport)
}

func configuredRemoteRelay() (*remotemod.RelayClient, error) {
	address := os.Getenv("FLEET_WAKE_GATEWAY_URL")
	if address == "" {
		return nil, nil
	}
	transport, err := gatewayTransport()
	if err != nil {
		return nil, err
	}
	return remotemod.NewRelayClient(address, os.Getenv("FLEET_WAKE_GATEWAY_TOKEN"), transport)
}

func configuredFileRelay() (*filemod.RelayClient, error) {
	address := os.Getenv("FLEET_WAKE_GATEWAY_URL")
	if address == "" {
		return nil, nil
	}
	transport, err := gatewayTransport()
	if err != nil {
		return nil, err
	}
	return filemod.NewRelayClient(address, os.Getenv("FLEET_WAKE_GATEWAY_TOKEN"), transport)
}
