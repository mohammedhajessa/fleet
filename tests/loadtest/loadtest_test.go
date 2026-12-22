package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/base64"
	"math/big"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"
)

var (
	rePostInput = regexp.MustCompile(`^dpc=\("@method" "@authority" "@path" "@query" "content-type" "content-digest"\);created=([1-9][0-9]{0,11});expires=([1-9][0-9]{0,11});nonce="([A-Za-z0-9_-]{22})";keyid="([a-f0-9]{64})"$`)
	reGetInput  = regexp.MustCompile(`^dpc=\("@method" "@authority" "@path" "@query"\);created=([1-9][0-9]{0,11});expires=([1-9][0-9]{0,11});nonce="([A-Za-z0-9_-]{22})";keyid="([a-f0-9]{64})"$`)
	reSig       = regexp.MustCompile(`^dpc=:([A-Za-z0-9+/]{86}==):$`)
	reDigest    = regexp.MustCompile(`^sha-256=:([A-Za-z0-9+/]{43}=):$`)
)

func TestBuildSignedRequestMatchesDeviceSignaturesProfile(t *testing.T) {
	kp, err := generateDeviceKeypair()
	if err != nil {
		t.Fatal(err)
	}
	now := time.Unix(1_800_000_000, 0)

	t.Run("POST canonical profile", func(t *testing.T) {
		body := []byte(`{"split_protocol":1}`)
		req, err := buildSignedRequest(context.Background(), kp, now, "https://localhost:19194", "localhost:19194", http.MethodPost, dpcPrefix+"/heartbeat", body)
		if err != nil {
			t.Fatal(err)
		}
		sigIn := req.Header.Get("Signature-Input")
		if !rePostInput.MatchString(sigIn) {
			t.Fatalf("POST Signature-Input does not match canonical regex: %s", sigIn)
		}
		digestHdr := req.Header.Get("Content-Digest")
		if !reDigest.MatchString(digestHdr) {
			t.Fatalf("POST Content-Digest does not match regex: %s", digestHdr)
		}
		sigHdr := req.Header.Get("Signature")
		matches := reSig.FindStringSubmatch(sigHdr)
		if matches == nil {
			t.Fatalf("POST Signature does not match regex: %s", sigHdr)
		}
		rawSig, err := base64.StdEncoding.DecodeString(matches[1])
		if err != nil || len(rawSig) != 64 {
			t.Fatalf("invalid raw signature length %d", len(rawSig))
		}
		params := strings.TrimPrefix(sigIn, "dpc=")
		base := "\"@method\": POST\n\"@authority\": localhost:19194\n\"@path\": " + dpcPrefix + "/heartbeat\n\"@query\": ?\n\"content-type\": application/json\n\"content-digest\": " + digestHdr + "\n\"@signature-params\": " + params
		sum := sha256.Sum256([]byte(base))
		r := new(big.Int).SetBytes(rawSig[:32])
		s := new(big.Int).SetBytes(rawSig[32:])
		if !ecdsa.Verify(&kp.privateKey.PublicKey, sum[:], r, s) {
			t.Fatal("ECDSA P-256 verification failed for signed POST")
		}
	})

	t.Run("GET canonical profile", func(t *testing.T) {
		req, err := buildSignedRequest(context.Background(), kp, now, "https://localhost:19194", "localhost:19194", http.MethodGet, dpcPrefix+"/commands/pending", nil)
		if err != nil {
			t.Fatal(err)
		}
		sigIn := req.Header.Get("Signature-Input")
		if !reGetInput.MatchString(sigIn) {
			t.Fatalf("GET Signature-Input does not match canonical regex: %s", sigIn)
		}
		if req.Header.Get("Content-Digest") != "" || req.Header.Get("Content-Type") != "" {
			t.Fatal("GET must not carry Content-Digest or Content-Type")
		}
		matches := reSig.FindStringSubmatch(req.Header.Get("Signature"))
		if matches == nil {
			t.Fatalf("GET Signature does not match regex: %s", req.Header.Get("Signature"))
		}
		rawSig, _ := base64.StdEncoding.DecodeString(matches[1])
		params := strings.TrimPrefix(sigIn, "dpc=")
		base := "\"@method\": GET\n\"@authority\": localhost:19194\n\"@path\": " + dpcPrefix + "/commands/pending\n\"@query\": ?\n\"@signature-params\": " + params
		sum := sha256.Sum256([]byte(base))
		r := new(big.Int).SetBytes(rawSig[:32])
		s := new(big.Int).SetBytes(rawSig[32:])
		if !ecdsa.Verify(&kp.privateKey.PublicKey, sum[:], r, s) {
			t.Fatal("ECDSA P-256 verification failed for signed GET")
		}
	})
}

func TestEvaluateD053Gates(t *testing.T) {
	passing := &loadReport{
		Devices:               600,
		IssuedCommands:        40,
		AckedCommands:         40,
		LostCommands:          0,
		SteadyHeartbeatRatePS: 9.2,
		ExpectedHBRatePS:      9.09,
		ProfilePhase: &profilePhaseReport{
			TargetDevices:      600,
			AckedDevices:       600,
			ConvergenceSeconds: 42.1,
			SummaryVerified:    600,
		},
		Operations: map[string]opSummary{
			"heartbeat":                {Count: 1800, P99Ms: 145.0},
			"deliver_wake_available":   {Count: 24, P95Ms: 820.0},
			"deliver_wake_unavailable": {Count: 16, P95Ms: 58000.0},
		},
		Resources: &resourceSummary{
			Samples:        60,
			HostCPUP95Pct:  48.5,
			HostCPUPeakPct: 62.0,
			HostRAMPeakPct: 54.0,
		},
	}
	gates, ok := evaluateD053Gates(passing)
	if !ok {
		t.Fatalf("expected all D-053 gates to pass, got: %+v", gates)
	}

	// Verify heartbeat p99 > 1000ms fails.
	failingHB := *passing
	failingHB.Operations = map[string]opSummary{
		"heartbeat":              {Count: 100, P99Ms: 1250.0},
		"deliver_wake_available": {Count: 20, P95Ms: 500.0},
	}
	if _, ok := evaluateD053Gates(&failingHB); ok {
		t.Fatal("expected heartbeat p99 > 1000ms to fail D-053 gate")
	}

	// Verify heartbeat storm fails.
	storm := *passing
	storm.SteadyHeartbeatRatePS = 120.0
	if _, ok := evaluateD053Gates(&storm); ok {
		t.Fatal("expected heartbeat storm to fail D-053 gate")
	}
}

func TestParseResourceStats(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "stats.jsonl")
	data := strings.Join([]string{
		`{"timestamp":"2026-12-22T20:00:00Z","host_cpu_pct":22.5,"host_ram_pct":41.0,"mysql_threads_connected":18,"containers_cpu_pct":{"fleet":15.2,"mysql":6.1},"containers_mem_mib":{"fleet":210.5,"mysql":480.0}}`,
		`{"timestamp":"2026-12-22T20:00:05Z","host_cpu_pct":55.0,"host_ram_pct":44.2,"mysql_threads_connected":24,"containers_cpu_pct":{"fleet":39.0,"mysql":14.5},"containers_mem_mib":{"fleet":245.0,"mysql":512.0}}`,
	}, "\n") + "\n"
	if err := os.WriteFile(p, []byte(data), 0o600); err != nil {
		t.Fatal(err)
	}
	res, err := parseResourceStats(p)
	if err != nil {
		t.Fatal(err)
	}
	if res.Samples != 2 || res.HostCPUPeakPct != 55.0 || res.HostRAMPeakPct != 44.2 || res.MySQLPeakThreads != 24 {
		t.Fatalf("unexpected resource summary: %+v", res)
	}
	if res.ContainerPeakCPUPct["fleet"] != 39.0 || res.ContainerPeakMemMiB["mysql"] != 512.0 {
		t.Fatalf("unexpected container peaks: %+v", res)
	}
}
