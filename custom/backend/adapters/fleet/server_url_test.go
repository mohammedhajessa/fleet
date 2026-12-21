//go:build fleetembedded

package fleet

import "testing"

func TestCanonicalDPCServer(t *testing.T) {
	tests := []struct{ server, prefix, want string }{
		{"https://fleet.example.com/", "", "https://fleet.example.com"},
		{"https://fleet.example.com", "/fleet", "https://fleet.example.com/fleet"},
		{"https://fleet.example.com/fleet/", "/fleet", "https://fleet.example.com/fleet"},
		{"https://fleet.example.com/not-fleet", "/fleet", "https://fleet.example.com/not-fleet/fleet"},
		{"http://127.0.0.1:19184", "", "http://127.0.0.1:19184"},
		{"", "", ""},
		{"/fleet", "", ""},
		{"https://operator@fleet.example.com", "", ""},
		{"https://fleet.example.com/?other=1", "", ""},
		{"https://fleet.example.com/#enroll", "", ""},
	}
	for _, tt := range tests {
		got, err := canonicalDPCServer(tt.server, tt.prefix)
		if got != tt.want || (err != nil) != (tt.want == "") {
			t.Errorf("canonicalDPCServer(%q, %q) = %q, %v; want %q", tt.server, tt.prefix, got, err, tt.want)
		}
	}
}
