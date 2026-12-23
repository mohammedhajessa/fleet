// Standalone D-053 progressive 50 / 200 / 600-device load & scale test harness
// for Fleet Platform's Keystore RFC 9421 split-protocol Android DPC stack.
package main

import (
	"bufio"
	"bytes"
	"context"
	cryptorand "crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"math"
	"math/rand/v2"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

const (
	dpcPrefix        = "/api/v1/fleet/android_dpc"
	wakeRegisterPath = "/remote/ws/wake/register"
	wakeWSPath       = "/remote/ws/wake"
)

// Approved D-053 acceptance limits (project-control/DECISIONS.md).
const (
	limitHeartbeatP99Ms    = 1000.0
	limitWakeDeliveryP95Ms = 5000.0
	limitPollDeliveryP95Ms = 75000.0
	limitHostCPUPct        = 70.0
	limitHostRAMPct        = 75.0
)

type config struct {
	Origin            string
	Authority         string
	CAPath            string
	OperatorToken     string
	Devices           int
	AppsPerDevice     int
	EnrollConcurrency int
	Ramp              time.Duration
	HeartbeatInterval time.Duration
	HeartbeatJitter   time.Duration
	InventoryInterval time.Duration
	WakeWindow        time.Duration
	PollWindow        time.Duration
	RoundInterval     time.Duration
	CommandsPerRound  int
	GatewayContainer  string
	StatsFile         string
	ReportOut         string
	SkipProfilePhase  bool
	SkipOutagePhase   bool
}

type simDevice struct {
	index        int
	deviceID     string
	assignmentTo string
	keypair      *deviceKeypair
	hostID       uint64
	hostUUID     string

	wakeCh       chan struct{}
	wakeReady    atomic.Int64
	initialInvOK atomic.Bool

	mu              sync.Mutex
	baselines       map[string]string
	appliedChecksum string
	readBackCheck   string
	ackedCommands   map[string]bool
}

type opMetrics struct {
	latenciesMs []float64
	statuses    map[int]int
	bytesOut    int64
	bytesIn     int64
}

type opSummary struct {
	Count        int         `json:"count"`
	StatusCounts map[int]int `json:"status_counts"`
	P50Ms        float64     `json:"p50_ms"`
	P95Ms        float64     `json:"p95_ms"`
	P99Ms        float64     `json:"p99_ms"`
	MaxMs        float64     `json:"max_ms"`
	BytesOut     int64       `json:"bytes_out"`
	BytesIn      int64       `json:"bytes_in"`
}

type cmdRecord struct {
	hostID    uint64
	hostUUID  string
	cmdType   string
	phase     string
	issuedAt  time.Time
	firstSeen time.Time
	ackedAt   time.Time
	trigger   string
}

type resourceSample struct {
	Timestamp         string             `json:"timestamp"`
	HostCPUPct        float64            `json:"host_cpu_pct"`
	HostRAMPct        float64            `json:"host_ram_pct"`
	MySQLThreads      int                `json:"mysql_threads_connected"`
	ContainersCPUPct  map[string]float64 `json:"containers_cpu_pct"`
	ContainersMemMiB  map[string]float64 `json:"containers_mem_mib"`
}

type resourceSummary struct {
	Samples             int                `json:"samples"`
	HostCPUP95Pct       float64            `json:"host_cpu_p95_pct"`
	HostCPUPeakPct      float64            `json:"host_cpu_peak_pct"`
	HostRAMPeakPct      float64            `json:"host_ram_peak_pct"`
	MySQLPeakThreads    int                `json:"mysql_peak_threads"`
	ContainerPeakCPUPct map[string]float64 `json:"container_peak_cpu_pct"`
	ContainerPeakMemMiB map[string]float64 `json:"container_peak_mem_mib"`
}

type gateResult struct {
	Name   string `json:"name"`
	Limit  string `json:"limit"`
	Actual string `json:"actual"`
	Passed bool   `json:"passed"`
}

type profilePhaseReport struct {
	ProfileID          uint64  `json:"profile_id"`
	Checksum           string  `json:"checksum"`
	TargetDevices      int     `json:"target_devices"`
	AckedDevices       int     `json:"acked_devices"`
	ConvergenceSeconds float64 `json:"convergence_seconds"`
	SummaryVerified    int     `json:"summary_verified"`
	SummaryVerifying   int     `json:"summary_verifying"`
	SummaryPending     int     `json:"summary_pending"`
	SummaryFailed      int     `json:"summary_failed"`
}

type loadReport struct {
	Decision              string               `json:"decision"`
	Devices               int                  `json:"devices"`
	AppsPerDevice         int                  `json:"apps_per_device"`
	DurationSeconds       float64              `json:"duration_seconds"`
	EnrollSeconds         float64              `json:"enroll_seconds"`
	InitialConvergeSec    float64              `json:"initial_converge_seconds"`
	ReconnectBurstSec     float64              `json:"reconnect_burst_seconds,omitempty"`
	SteadyHeartbeatRatePS float64              `json:"steady_heartbeat_rate_per_sec"`
	ExpectedHBRatePS      float64              `json:"expected_heartbeat_rate_per_sec"`
	IssuedCommands        int                  `json:"issued_commands"`
	AckedCommands         int                  `json:"acked_commands"`
	LostCommands          int                  `json:"lost_commands"`
	ProfilePhase          *profilePhaseReport  `json:"profile_phase,omitempty"`
	Operations            map[string]opSummary `json:"operations"`
	Resources             *resourceSummary     `json:"resources,omitempty"`
	Gates                 []gateResult         `json:"gates"`
	AllGatesPassed        bool                 `json:"all_gates_passed"`
	Problems              []string             `json:"problems"`
}

type harness struct {
	cfg           config
	client        *http.Client
	dialer        websocket.Dialer
	operatorToken string
	enrollSecret  string

	mu            sync.Mutex
	metrics       map[string]*opMetrics
	commands      map[string]*cmdRecord
	problems      []string
	steadyHBCount atomic.Int64
	steadyActive  atomic.Bool
}

func main() {
	var cfg config
	flag.StringVar(&cfg.Origin, "origin", "https://localhost:19194", "Fleet HTTPS origin (https://localhost:<port>)")
	flag.StringVar(&cfg.CAPath, "ca", "", "Path to lab CA PEM certificate")
	flag.StringVar(&cfg.OperatorToken, "operator-token", "", "Optional existing Fleet admin token (runs /api/v1/setup if empty)")
	flag.IntVar(&cfg.Devices, "devices", 50, "Number of synthetic Keystore DPC devices (50, 200, or 600)")
	flag.IntVar(&cfg.AppsPerDevice, "apps", 25, "Number of synthetic apps per device inventory")
	flag.IntVar(&cfg.EnrollConcurrency, "enroll-concurrency", 4, "Concurrent Keystore enrollments during ramp-up")
	flag.DurationVar(&cfg.Ramp, "ramp", 0, "Staggered device startup spread (0 = auto: 20s/35s/60s)")
	flag.DurationVar(&cfg.HeartbeatInterval, "heartbeat-interval", 60*time.Second, "Normal device heartbeat interval")
	flag.DurationVar(&cfg.HeartbeatJitter, "heartbeat-jitter", 12*time.Second, "Random per-heartbeat jitter")
	flag.DurationVar(&cfg.InventoryInterval, "inventory-interval", 15*time.Minute, "Periodic inventory refresh interval")
	flag.DurationVar(&cfg.WakeWindow, "wake-window", 3*time.Minute, "Steady-state + Wake command delivery window")
	flag.DurationVar(&cfg.PollWindow, "poll-window", 3*time.Minute, "Gateway-stopped HTTPS polling fallback window")
	flag.DurationVar(&cfg.RoundInterval, "round-interval", 15*time.Second, "Interval between operator command rounds")
	flag.IntVar(&cfg.CommandsPerRound, "commands-per-round", 4, "Devices targeted per operator command round")
	flag.StringVar(&cfg.GatewayContainer, "gateway-container", "", "Docker container name of remote-gateway for outage/reconnect phase")
	flag.StringVar(&cfg.StatsFile, "stats-file", "", "Optional JSONL resource sample file written by runner script")
	flag.StringVar(&cfg.ReportOut, "report-out", "", "Optional output path for JSON summary report")
	flag.BoolVar(&cfg.SkipProfilePhase, "skip-profile-phase", false, "Skip D-061 global profile push phase")
	flag.BoolVar(&cfg.SkipOutagePhase, "skip-outage-phase", false, "Skip remote-gateway outage/reconnect phase")
	flag.Parse()

	if cfg.CAPath == "" {
		fatalf("missing required --ca flag")
	}
	if cfg.Devices < 1 || cfg.Devices > 2000 {
		fatalf("--devices must be between 1 and 2000")
	}
	u, err := url.Parse(strings.TrimRight(cfg.Origin, "/"))
	if err != nil || u.Scheme != "https" || u.Host == "" {
		fatalf("invalid HTTPS --origin %q", cfg.Origin)
	}
	cfg.Origin = u.Scheme + "://" + u.Host
	cfg.Authority = strings.ToLower(u.Host)
	if cfg.Ramp == 0 {
		switch {
		case cfg.Devices <= 50:
			cfg.Ramp = 20 * time.Second
		case cfg.Devices <= 200:
			cfg.Ramp = 35 * time.Second
		default:
			cfg.Ramp = 60 * time.Second
		}
	}

	h, err := newHarness(cfg)
	if err != nil {
		fatalf("init harness: %v", err)
	}

	report, err := h.execute(context.Background())
	if err != nil {
		fmt.Fprintf(os.Stderr, "LOADTEST ERROR: %v\n", err)
	}
	if report != nil {
		printSummaryTable(report)
		if cfg.ReportOut != "" {
			raw, _ := json.MarshalIndent(report, "", "  ")
			if wErr := os.WriteFile(cfg.ReportOut, append(raw, '\n'), 0o600); wErr != nil {
				fmt.Fprintf(os.Stderr, "WARN: failed to write report %s: %v\n", cfg.ReportOut, wErr)
			} else {
				fmt.Printf("Report written to %s\n", cfg.ReportOut)
			}
		}
	}
	if err != nil || report == nil || !report.AllGatesPassed {
		os.Exit(1)
	}
}

func fatalf(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "ERROR: "+format+"\n", args...)
	os.Exit(2)
}

func newHarness(cfg config) (*harness, error) {
	caPEM, err := os.ReadFile(cfg.CAPath)
	if err != nil {
		return nil, fmt.Errorf("read CA %s: %w", cfg.CAPath, err)
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(caPEM) {
		return nil, errors.New("failed to parse CA PEM")
	}
	tlsCfg := &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
	wakeTLS := tlsCfg.Clone()
	wakeTLS.NextProtos = []string{"http/1.1"}

	transport := &http.Transport{
		TLSClientConfig:     tlsCfg,
		ForceAttemptHTTP2:   true,
		MaxIdleConns:        512,
		MaxIdleConnsPerHost: 512,
		MaxConnsPerHost:     512,
		IdleConnTimeout:     90 * time.Second,
	}
	return &harness{
		cfg:           cfg,
		operatorToken: cfg.OperatorToken,
		client: &http.Client{
			Transport: transport,
			Timeout:   20 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		dialer: websocket.Dialer{
			TLSClientConfig:  wakeTLS,
			HandshakeTimeout: 10 * time.Second,
		},
		metrics:  make(map[string]*opMetrics),
		commands: make(map[string]*cmdRecord),
	}, nil
}

func (h *harness) execute(parent context.Context) (*loadReport, error) {
	runStart := time.Now()
	totalBudget := h.cfg.Ramp + h.cfg.WakeWindow + h.cfg.PollWindow + 15*time.Minute
	ctx, cancel := context.WithTimeout(parent, totalBudget)
	defer cancel()

	fmt.Printf("==> [D-053] Starting %d-device Keystore RFC 9421 load test against %s\n", h.cfg.Devices, h.cfg.Origin)
	if err := h.ensureOperatorSession(ctx); err != nil {
		return nil, fmt.Errorf("operator setup: %w", err)
	}

	// Phase 1A: Enroll N synthetic Keystore devices.
	enrollStart := time.Now()
	devices, err := h.enrollDevices(ctx)
	if err != nil {
		return nil, fmt.Errorf("enroll devices: %w", err)
	}
	enrollDur := time.Since(enrollStart)
	fmt.Printf("==> Enrolled %d Keystore RFC 9421 devices in %.1fs (zero static secrets)\n", len(devices), enrollDur.Seconds())

	// Start all device worker goroutines (staggered over Ramp).
	workersCtx, stopWorkers := context.WithCancel(ctx)
	var workers sync.WaitGroup
	for _, dev := range devices {
		d := dev
		workers.Add(1)
		go func() {
			defer workers.Done()
			stagger := time.Duration(rand.Int64N(int64(max(h.cfg.Ramp, time.Second))))
			if sleepCtx(workersCtx, stagger) {
				h.runDevice(workersCtx, d)
			}
		}()
	}

	// Phase 1B: Wait for initial full inventory + WSS Wake readiness on all N devices.
	convStart := time.Now()
	convTimeout := h.cfg.Ramp + 3*time.Minute
	fmt.Printf("==> Waiting for %d devices to complete initial inventory + WSS Wake...\n", len(devices))
	if !waitUntil(ctx, convTimeout, func() bool {
		invOK, wakeOK := 0, 0
		for _, d := range devices {
			if d.initialInvOK.Load() {
				invOK++
			}
			if d.wakeReady.Load() > 0 {
				wakeOK++
			}
		}
		return invOK == len(devices) && wakeOK == len(devices)
	}) {
		invOK, wakeOK := 0, 0
		for _, d := range devices {
			if d.initialInvOK.Load() {
				invOK++
			}
			if d.wakeReady.Load() > 0 {
				wakeOK++
			}
		}
		h.addProblem(fmt.Sprintf("initial convergence incomplete: inv=%d/%d wake=%d/%d", invOK, len(devices), wakeOK, len(devices)))
	}
	convDur := time.Since(convStart)
	fmt.Printf("==> Initial convergence complete in %.1fs\n", convDur.Seconds())

	// Phase 2: Fleet-wide D-061 Configuration Profile push & convergence.
	var profileRep *profilePhaseReport
	if !h.cfg.SkipProfilePhase {
		pr, err := h.runProfilePhase(ctx, devices)
		if err != nil {
			h.addProblem(fmt.Sprintf("profile phase error: %v", err))
		}
		profileRep = pr
	}

	// Phase 3: Steady-state heartbeats + Wake command delivery.
	fmt.Printf("==> Phase 3: Steady-state + Wake command delivery (%s)...\n", h.cfg.WakeWindow)
	h.steadyHBCount.Store(0)
	h.steadyActive.Store(true)
	steadyStart := time.Now()
	if err := h.runCommandWindow(ctx, devices, "wake_available", h.cfg.WakeWindow, 20*time.Second); err != nil {
		h.addProblem(fmt.Sprintf("wake_available window: %v", err))
	}
	steadyElapsed := time.Since(steadyStart)
	h.steadyActive.Store(false)
	steadyHBRate := float64(h.steadyHBCount.Load()) / max(steadyElapsed.Seconds(), 1.0)
	expectedHBRate := float64(len(devices)) / (h.cfg.HeartbeatInterval.Seconds() + h.cfg.HeartbeatJitter.Seconds()/2.0)
	fmt.Printf("==> Steady heartbeat rate: %.2f req/s (expected ~%.2f req/s)\n", steadyHBRate, expectedHBRate)

	// Phase 4: Remote Gateway outage -> HTTPS polling fallback -> Reconnect burst -> Wake restored.
	var reconnectBurstSec float64
	if !h.cfg.SkipOutagePhase && h.cfg.GatewayContainer != "" {
		fmt.Printf("==> Phase 4A: Stopping Remote Gateway container %s for polling fallback (%s)...\n",
			h.cfg.GatewayContainer, h.cfg.PollWindow)
		if err := dockerContainerOp(ctx, "stop", h.cfg.GatewayContainer); err != nil {
			h.addProblem(fmt.Sprintf("stop gateway container: %v", err))
		} else {
			sleepCtx(ctx, 3*time.Second)
			pollTimeout := h.cfg.HeartbeatInterval + h.cfg.HeartbeatJitter + 25*time.Second
			if err := h.runCommandWindow(ctx, devices, "wake_unavailable", h.cfg.PollWindow, pollTimeout); err != nil {
				h.addProblem(fmt.Sprintf("wake_unavailable window: %v", err))
			}

			beforeReady := make([]int64, len(devices))
			for i, d := range devices {
				beforeReady[i] = d.wakeReady.Load()
			}
			fmt.Printf("==> Phase 4B: Restarting Remote Gateway container %s and measuring reconnect burst...\n",
				h.cfg.GatewayContainer)
			reconnStart := time.Now()
			if err := dockerContainerOp(ctx, "start", h.cfg.GatewayContainer); err != nil {
				h.addProblem(fmt.Sprintf("start gateway container: %v", err))
			} else {
				if !waitUntil(ctx, 90*time.Second, func() bool {
					reconnected := 0
					for i, d := range devices {
						if d.wakeReady.Load() > beforeReady[i] {
							reconnected++
						}
					}
					return reconnected == len(devices)
				}) {
					reconnected := 0
					for i, d := range devices {
						if d.wakeReady.Load() > beforeReady[i] {
							reconnected++
						}
					}
					h.addProblem(fmt.Sprintf("reconnect burst incomplete: %d/%d", reconnected, len(devices)))
				}
				reconnectBurstSec = time.Since(reconnStart).Seconds()
				fmt.Printf("==> Reconnect burst converged in %.1fs\n", reconnectBurstSec)
				h.record("wake_reconnect_burst", 200, time.Since(reconnStart), 0, 0)

				// Final post-recovery Wake verification round.
				batchSize := min(len(devices), max(4, h.cfg.CommandsPerRound))
				if err := h.issueAndAwaitRound(ctx, devices[:batchSize], "wake_restored", 15*time.Second); err != nil {
					h.addProblem(fmt.Sprintf("wake_restored round: %v", err))
				}
			}
		}
	}

	stopWorkers()
	workers.Wait()

	var resSummary *resourceSummary
	if h.cfg.StatsFile != "" {
		rs, sErr := parseResourceStats(h.cfg.StatsFile)
		if sErr != nil {
			fmt.Fprintf(os.Stderr, "WARN: could not read resource stats %s: %v\n", h.cfg.StatsFile, sErr)
		} else {
			resSummary = rs
		}
	}

	report := h.buildReport(time.Since(runStart), enrollDur, convDur, reconnectBurstSec, steadyHBRate, expectedHBRate, profileRep, resSummary)
	return report, nil
}

func (h *harness) ensureOperatorSession(ctx context.Context) error {
	if h.operatorToken == "" {
		var pwBytes [18]byte
		_, _ = cryptorand.Read(pwBytes[:])
		password := "LoadTest!" + hex.EncodeToString(pwBytes[:]) + "9a"
		setupPayload := map[string]any{
			"admin": map[string]any{
				"admin":    true,
				"email":    "d053-loadtest@example.invalid",
				"name":     "D-053 Load Test Admin",
				"password": password,
			},
			"org_info": map[string]any{
				"org_name": "Fleet Platform D-053 Load Test",
			},
			"server_url": h.cfg.Origin,
		}
		var setupResp struct {
			Token string `json:"token"`
		}
		if err := h.operatorJSON(ctx, http.MethodPost, "/api/v1/setup", "fleet_setup", setupPayload, &setupResp); err != nil {
			return fmt.Errorf("POST /api/v1/setup (if lab already configured, pass --operator-token): %w", err)
		}
		if setupResp.Token == "" {
			return errors.New("POST /api/v1/setup returned empty token")
		}
		h.operatorToken = setupResp.Token
	}

	var secretResp struct {
		Spec struct {
			Secrets []struct {
				Secret string `json:"secret"`
			} `json:"secrets"`
		} `json:"spec"`
	}
	if err := h.operatorJSON(ctx, http.MethodGet, "/api/latest/fleet/spec/enroll_secret", "get_enroll_secret", nil, &secretResp); err != nil {
		return fmt.Errorf("fetch enroll secret: %w", err)
	}
	if len(secretResp.Spec.Secrets) == 0 || secretResp.Spec.Secrets[0].Secret == "" {
		return errors.New("Fleet returned no global enroll secret")
	}
	h.enrollSecret = secretResp.Spec.Secrets[0].Secret
	return nil
}

func (h *harness) enrollDevices(ctx context.Context) ([]*simDevice, error) {
	runTag := fmt.Sprintf("%x", time.Now().UnixNano()&0xffff)
	devices := make([]*simDevice, h.cfg.Devices)
	sem := make(chan struct{}, max(1, h.cfg.EnrollConcurrency))
	var wg sync.WaitGroup
	var firstErr error
	var errOnce sync.Once

	for i := 0; i < h.cfg.Devices; i++ {
		idx := i
		wg.Add(1)
		go func() {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()

			kp, err := generateDeviceKeypair()
			if err != nil {
				errOnce.Do(func() { firstErr = err })
				return
			}
			assignTo := fmt.Sprintf("load-%s-emp-%04d", runTag, idx+1)
			devID := fmt.Sprintf("load-%s-dev-%04d", runTag, idx+1)

			var bootResp struct {
				Token string `json:"enrollment_token"`
			}
			err = h.operatorJSON(ctx, http.MethodPost, dpcPrefix+"/bootstrap", "dpc_bootstrap", map[string]any{
				"enroll_secret":   h.enrollSecret,
				"assignment_to":   assignTo,
				"management_mode": "device_owner",
			}, &bootResp)
			if err != nil || bootResp.Token == "" {
				errOnce.Do(func() { firstErr = fmt.Errorf("bootstrap dev %d: %v", idx+1, err) })
				return
			}

			enrollBody, _ := json.Marshal(map[string]any{
				"token":             bootResp.Token,
				"device_identifier": devID,
				"assignment_to":     assignTo,
				"management_mode":   "device_owner",
				"public_key":        kp.publicB64,
				"hostname":          devID,
				"dpc_version":       "1.0.0",
			})
			var enrollResp struct {
				HostUUID string `json:"host_uuid"`
				KeyID    string `json:"key_id"`
				Secret   string `json:"secret"`
			}
			var enrollErr error
			for attempt := 0; attempt < 4; attempt++ {
				enrollErr = h.deviceRequest(ctx, kp, http.MethodPost, dpcPrefix+"/enroll", "dpc_enroll", enrollBody, &enrollResp)
				if enrollErr == nil || !strings.Contains(enrollErr.Error(), "HTTP 503") {
					break
				}
				if !sleepCtx(ctx, time.Duration(150*(attempt+1)+int(rand.Int64N(200)))*time.Millisecond) {
					break
				}
			}
			if enrollErr != nil {
				errOnce.Do(func() { firstErr = fmt.Errorf("enroll dev %d: %w", idx+1, enrollErr) })
				return
			}
			if enrollResp.Secret != "" {
				errOnce.Do(func() { firstErr = fmt.Errorf("dev %d received unexpected legacy static secret", idx+1) })
				return
			}
			if enrollResp.HostUUID == "" || enrollResp.KeyID != kp.keyID {
				errOnce.Do(func() { firstErr = fmt.Errorf("dev %d missing host_uuid or mismatched key_id", idx+1) })
				return
			}
			devices[idx] = &simDevice{
				index:         idx,
				deviceID:      devID,
				assignmentTo:  assignTo,
				keypair:       kp,
				hostUUID:      enrollResp.HostUUID,
				wakeCh:        make(chan struct{}, 4),
				ackedCommands: make(map[string]bool),
			}
		}()
	}
	wg.Wait()
	if firstErr != nil {
		return nil, firstErr
	}

	// Resolve Fleet host_id for every enrolled host_uuid via paginated official hosts API.
	uuidToID := make(map[string]uint64, len(devices))
	const perPage = 250
	for page := 0; len(uuidToID) < len(devices) && page < 20; page++ {
		var listResp struct {
			Hosts []struct {
				ID   uint64 `json:"id"`
				UUID string `json:"uuid"`
			} `json:"hosts"`
		}
		path := fmt.Sprintf("/api/latest/fleet/hosts?per_page=%d&page=%d", perPage, page)
		if err := h.operatorJSON(ctx, http.MethodGet, path, "resolve_host_ids", nil, &listResp); err != nil {
			return nil, fmt.Errorf("list hosts page %d: %w", page, err)
		}
		for _, host := range listResp.Hosts {
			uuidToID[host.UUID] = host.ID
		}
		if len(listResp.Hosts) < perPage {
			break
		}
	}
	for _, d := range devices {
		id := uuidToID[d.hostUUID]
		if id == 0 {
			return nil, fmt.Errorf("could not resolve host_id for host_uuid %s", d.hostUUID)
		}
		d.hostID = id
	}
	return devices, nil
}

func (h *harness) runDevice(ctx context.Context, d *simDevice) {
	var wakeWG sync.WaitGroup
	wakeWG.Add(1)
	go func() {
		defer wakeWG.Done()
		h.runDeviceWake(ctx, d)
	}()
	defer wakeWG.Wait()

	appRevision := 1
	lastFull := time.Time{}

	// Initial full inventory sync (matching Android DPC v156).
	if h.postInventory(ctx, d, true, appRevision) {
		d.initialInvOK.Store(true)
		lastFull = time.Now()
	}

	hbTimer := time.NewTimer(h.nextHeartbeatDelay())
	defer hbTimer.Stop()

	for {
		var trigger string
		select {
		case <-ctx.Done():
			return
		case <-hbTimer.C:
			trigger = "poll"
			hbTimer.Reset(h.nextHeartbeatDelay())
		case <-d.wakeCh:
			trigger = "wake"
		}

		if trigger == "wake" {
			h.fetchAndExecutePending(ctx, d, "wake")
			continue
		}

		if !d.initialInvOK.Load() || time.Since(lastFull) >= h.cfg.InventoryInterval {
			appRevision++
			if h.postInventory(ctx, d, !d.initialInvOK.Load(), appRevision) {
				d.initialInvOK.Store(true)
				lastFull = time.Now()
			}
		}

		hasPending, inlineCmds, requestFull := h.postHeartbeat(ctx, d)
		if requestFull {
			if h.postInventory(ctx, d, true, appRevision) {
				lastFull = time.Now()
			}
		}
		if len(inlineCmds) > 0 {
			h.executeCommands(ctx, d, inlineCmds, "poll")
		} else if hasPending {
			h.fetchAndExecutePending(ctx, d, "poll")
		}
	}
}

func (h *harness) nextHeartbeatDelay() time.Duration {
	if h.cfg.HeartbeatJitter <= 0 {
		return h.cfg.HeartbeatInterval
	}
	return h.cfg.HeartbeatInterval + time.Duration(rand.Int64N(int64(h.cfg.HeartbeatJitter)))
}

func (h *harness) buildAppsJSON(revision int) json.RawMessage {
	var b strings.Builder
	b.WriteString(`{"apps":[`)
	for i := 0; i < h.cfg.AppsPerDevice; i++ {
		if i > 0 {
			b.WriteByte(',')
		}
		ver := 1
		if i == 0 {
			ver = revision
		}
		fmt.Fprintf(&b, `{"package_name":"com.synthetic.load.app%02d","app_name":"Synthetic App %02d","version_name":"%d.0.0","version_code":%d,"system_app":false,"hidden":false,"suspended":false,"disabled":false}`,
			i, i, ver, ver)
	}
	b.WriteString(`]}`)
	return json.RawMessage(b.String())
}

func (h *harness) postInventory(ctx context.Context, d *simDevice, full bool, revision int) bool {
	d.mu.Lock()
	base := cloneMap(d.baselines)
	d.mu.Unlock()

	payload := map[string]any{
		"inventory_reporting_version": 1,
		"inventory_baseline":          base,
		"app_inventory":               h.buildAppsJSON(revision),
	}
	label := "inventory_delta"
	if full || len(base) < 3 {
		label = "inventory_full"
		payload["hardware_info"] = map[string]any{
			"manufacturer":  "Synthetic",
			"model":         "D053LoadTablet",
			"serial_number": fmt.Sprintf("SN-D053-%04d", d.index+1),
			"cpu_count":     8,
			"memory_mb":     8192,
		}
		payload["os_info"] = map[string]any{
			"android_version": "16",
			"sdk_int":         36,
			"security_patch":  "2026-12-01",
			"adb_enabled":     false,
		}
	}
	raw, _ := json.Marshal(payload)
	var resp struct {
		Inventory *struct {
			Version     int               `json:"version"`
			Baselines   map[string]string `json:"baselines"`
			RequestFull bool              `json:"request_full"`
		} `json:"inventory_reporting"`
	}
	if err := h.deviceRequest(ctx, d.keypair, http.MethodPost, dpcPrefix+"/inventory", label, raw, &resp); err != nil {
		return false
	}
	if resp.Inventory != nil && len(resp.Inventory.Baselines) > 0 {
		d.mu.Lock()
		d.baselines = cloneMap(resp.Inventory.Baselines)
		d.mu.Unlock()
	}
	return true
}

type wireCommand struct {
	UUID    string          `json:"command_uuid"`
	Host    string          `json:"host_uuid"`
	Type    string          `json:"command_type"`
	Payload json.RawMessage `json:"payload"`
	Status  string          `json:"status"`
}

func (h *harness) postHeartbeat(ctx context.Context, d *simDevice) (bool, []wireCommand, bool) {
	d.mu.Lock()
	base := cloneMap(d.baselines)
	applied := d.appliedChecksum
	readBack := d.readBackCheck
	d.mu.Unlock()

	bodyMap := map[string]any{
		"dpc_version":                 "1.0.0",
		"capabilities":                map[string]any{"device_owner": true},
		"inventory_reporting_version": 1,
		"inventory_baseline":          base,
		"split_protocol":              1,
	}
	if applied != "" {
		bodyMap["applied_profile_checksum"] = applied
	}
	if readBack != "" {
		bodyMap["read_back_profile_checksum"] = readBack
	}
	raw, _ := json.Marshal(bodyMap)

	var resp struct {
		HasPendingCommands bool          `json:"has_pending_commands"`
		Commands           []wireCommand `json:"commands"`
		Inventory          *struct {
			Baselines   map[string]string `json:"baselines"`
			RequestFull bool              `json:"request_full"`
		} `json:"inventory_reporting"`
	}
	if h.steadyActive.Load() {
		h.steadyHBCount.Add(1)
	}
	if err := h.deviceRequest(ctx, d.keypair, http.MethodPost, dpcPrefix+"/heartbeat", "heartbeat", raw, &resp); err != nil {
		return false, nil, false
	}
	requestFull := false
	if resp.Inventory != nil {
		d.mu.Lock()
		if len(resp.Inventory.Baselines) > 0 {
			d.baselines = cloneMap(resp.Inventory.Baselines)
		}
		requestFull = resp.Inventory.RequestFull
		d.mu.Unlock()
	}
	return resp.HasPendingCommands, resp.Commands, requestFull
}

func (h *harness) fetchAndExecutePending(ctx context.Context, d *simDevice, trigger string) {
	var resp struct {
		Commands []wireCommand `json:"commands"`
	}
	if err := h.deviceRequest(ctx, d.keypair, http.MethodGet, dpcPrefix+"/commands/pending", "commands_pending", nil, &resp); err != nil {
		return
	}
	if len(resp.Commands) > 0 {
		h.executeCommands(ctx, d, resp.Commands, trigger)
	}
}

func (h *harness) executeCommands(ctx context.Context, d *simDevice, cmds []wireCommand, trigger string) {
	for _, cmd := range cmds {
		if cmd.Host != "" && cmd.Host != d.hostUUID {
			h.addProblem(fmt.Sprintf("cross-device command delivery: got %s on %s", cmd.Host, d.hostUUID))
			continue
		}
		d.mu.Lock()
		alreadyAcked := d.ackedCommands[cmd.UUID]
		d.mu.Unlock()
		if alreadyAcked {
			continue
		}

		now := time.Now()
		h.mu.Lock()
		if rec := h.commands[cmd.UUID]; rec != nil && rec.firstSeen.IsZero() {
			rec.firstSeen = now
			rec.trigger = trigger
			if !rec.issuedAt.IsZero() {
				h.recordLocked("deliver_"+rec.phase, 200, now.Sub(rec.issuedAt), 0, 0)
			}
		}
		h.mu.Unlock()

		resultEntry := map[string]any{
			"command_uuid": cmd.UUID,
			"status":       "acknowledged",
		}

		var appliedProfileChecksum string
		switch cmd.Type {
		case "inventory":
			h.postInventory(ctx, d, true, 2)
		case "apply_profile":
			var profPayload struct {
				Checksum string `json:"checksum"`
			}
			_ = json.Unmarshal(cmd.Payload, &profPayload)
			if profPayload.Checksum != "" {
				appliedProfileChecksum = profPayload.Checksum
				resultEntry["policy_verification"] = map[string]any{
					"checksum":      profPayload.Checksum,
					"status":        "verified",
					"applied_count": 3,
					"failed_count":  0,
				}
			}
		}

		resRaw, _ := json.Marshal(map[string]any{"results": []any{resultEntry}})
		if err := h.deviceRequest(ctx, d.keypair, http.MethodPost, dpcPrefix+"/results", "results", resRaw, nil); err == nil {
			ackTime := time.Now()
			d.mu.Lock()
			d.ackedCommands[cmd.UUID] = true
			if appliedProfileChecksum != "" {
				d.appliedChecksum = appliedProfileChecksum
				d.readBackCheck = appliedProfileChecksum
			}
			d.mu.Unlock()

			h.mu.Lock()
			if rec := h.commands[cmd.UUID]; rec != nil && rec.ackedAt.IsZero() {
				rec.ackedAt = ackTime
				if !rec.issuedAt.IsZero() {
					h.recordLocked("ack_"+rec.phase, 200, ackTime.Sub(rec.issuedAt), 0, 0)
				}
			}
			h.mu.Unlock()
		}
	}
}

func (h *harness) runDeviceWake(ctx context.Context, d *simDevice) {
	backoff := time.Second
	for ctx.Err() == nil {
		conn, err := h.openWake(ctx, d)
		if err == nil {
			backoff = time.Second
			h.readWakeLoop(ctx, d, conn)
		}
		jitter := time.Duration(rand.Int64N(int64(backoff)))
		if !sleepCtx(ctx, backoff+jitter) {
			return
		}
		backoff = min(backoff*2, 15*time.Second)
	}
}

func (h *harness) openWake(ctx context.Context, d *simDevice) (*websocket.Conn, error) {
	var lease struct {
		Token string `json:"token"`
		Path  string `json:"path"`
	}
	if err := h.deviceRequest(ctx, d.keypair, http.MethodPost, wakeRegisterPath, "wake_register", []byte(`{}`), &lease); err != nil {
		return nil, err
	}
	if lease.Path != wakeWSPath || len(lease.Token) != 64 {
		h.addProblem("invalid wake lease response")
		return nil, errors.New("invalid wake lease")
	}
	start := time.Now()
	wsURL := "wss://" + h.cfg.Authority + lease.Path
	conn, resp, err := h.dialer.DialContext(ctx, wsURL, http.Header{"Authorization": {"Bearer " + lease.Token}})
	status := 0
	if resp != nil {
		status = resp.StatusCode
		if err != nil {
			resp.Body.Close()
		}
	}
	h.record("wake_upgrade", status, time.Since(start), 0, 0)
	if err != nil {
		return nil, err
	}
	return conn, nil
}

func (h *harness) readWakeLoop(ctx context.Context, d *simDevice, conn *websocket.Conn) {
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	defer conn.Close()

	conn.SetReadLimit(256)
	_ = conn.SetReadDeadline(time.Now().Add(65 * time.Second))
	origPing := conn.PingHandler()
	conn.SetPingHandler(func(appData string) error {
		_ = conn.SetReadDeadline(time.Now().Add(65 * time.Second))
		return origPing(appData)
	})
	for {
		var frame struct {
			Version int    `json:"version"`
			Type    string `json:"type"`
		}
		if err := conn.ReadJSON(&frame); err != nil {
			return
		}
		if frame.Version != 1 {
			h.addProblem("unexpected Wake frame version")
			return
		}
		switch frame.Type {
		case "ready":
			d.wakeReady.Add(1)
		case "wake":
			select {
			case d.wakeCh <- struct{}{}:
			default:
			}
		}
	}
}

func (h *harness) runProfilePhase(ctx context.Context, devices []*simDevice) (*profilePhaseReport, error) {
	fmt.Printf("==> Phase 2: Pushing global D-061 Configuration Profile to all %d devices...\n", len(devices))
	start := time.Now()
	var createResp struct {
		Profile struct {
			ID       uint64 `json:"id"`
			Checksum string `json:"checksum"`
		} `json:"profile"`
	}
	body := map[string]any{
		"name":        fmt.Sprintf("D-053 Scale Baseline %d", time.Now().Unix()),
		"description": "Automated D-053 load test global profile",
		"enabled":     true,
		"profile_json": map[string]any{
			"cameraDisabled":            true,
			"factoryResetDisabled":      true,
			"fleetDpcDebuggingDisabled": true,
		},
		"targets": []map[string]any{
			{"scope_type": "global", "scope_id": 0, "mode": "include"},
		},
	}
	if err := h.operatorJSON(ctx, http.MethodPost, dpcPrefix+"/profiles", "profile_create_global", body, &createResp); err != nil {
		return nil, fmt.Errorf("create global profile: %w", err)
	}
	targetChecksum := createResp.Profile.Checksum
	countApplied := func() int {
		n := 0
		for _, d := range devices {
			d.mu.Lock()
			if d.appliedChecksum == targetChecksum {
				n++
			}
			d.mu.Unlock()
		}
		return n
	}

	// Wait for all N devices to apply & acknowledge the profile.
	// Allow enough time for Wake outbox fan-out + fallback polling.
	profileTimeout := max(90*time.Second, time.Duration(len(devices)/4)*time.Second+75*time.Second)
	waitUntil(ctx, profileTimeout, func() bool {
		return countApplied() >= len(devices)
	})
	convSec := time.Since(start).Seconds()

	var sumResp struct {
		Summary struct {
			Verified  int `json:"verified"`
			Verifying int `json:"verifying"`
			Pending   int `json:"pending"`
			Failed    int `json:"failed"`
		} `json:"summary"`
	}
	// Give the server up to 5s to commit the final /results callbacks before reading /profiles/summary.
	waitUntil(ctx, 5*time.Second, func() bool {
		if err := h.operatorJSON(ctx, http.MethodGet, dpcPrefix+"/profiles/summary", "profile_summary", nil, &sumResp); err != nil {
			return false
		}
		return (sumResp.Summary.Verified + sumResp.Summary.Verifying) >= len(devices)
	})

	rep := &profilePhaseReport{
		ProfileID:          createResp.Profile.ID,
		Checksum:           targetChecksum,
		TargetDevices:      len(devices),
		AckedDevices:       countApplied(),
		ConvergenceSeconds: convSec,
		SummaryVerified:    sumResp.Summary.Verified,
		SummaryVerifying:   sumResp.Summary.Verifying,
		SummaryPending:     sumResp.Summary.Pending,
		SummaryFailed:      sumResp.Summary.Failed,
	}
	fmt.Printf("==> Global profile converged: %d/%d acked in %.1fs (summary: verified=%d verifying=%d pending=%d failed=%d)\n",
		rep.AckedDevices, rep.TargetDevices, rep.ConvergenceSeconds,
		rep.SummaryVerified, rep.SummaryVerifying, rep.SummaryPending, rep.SummaryFailed)
	return rep, nil
}

func (h *harness) runCommandWindow(ctx context.Context, devices []*simDevice, phase string, window, awaitTimeout time.Duration) error {
	deadline := time.Now().Add(window)
	round := 0
	for time.Now().Before(deadline) {
		roundStart := time.Now()
		batch := make([]*simDevice, 0, h.cfg.CommandsPerRound)
		for k := 0; k < h.cfg.CommandsPerRound && k < len(devices); k++ {
			idx := (round*h.cfg.CommandsPerRound + k) % len(devices)
			batch = append(batch, devices[idx])
		}
		if err := h.issueAndAwaitRound(ctx, batch, phase, awaitTimeout); err != nil {
			return err
		}
		round++
		remaining := time.Until(deadline)
		if remaining <= 0 {
			break
		}
		waitNext := min(remaining, time.Until(roundStart.Add(h.cfg.RoundInterval)))
		if waitNext > 0 && !sleepCtx(ctx, waitNext) {
			break
		}
	}
	return nil
}

func (h *harness) issueAndAwaitRound(ctx context.Context, batch []*simDevice, phase string, timeout time.Duration) error {
	uuids := make([]string, 0, len(batch))
	for _, d := range batch {
		issuedAt := time.Now()
		var resp struct {
			Command wireCommand `json:"command"`
		}
		err := h.operatorJSON(ctx, http.MethodPost, dpcPrefix+"/commands", "issue_"+phase, map[string]any{
			"host_id":      d.hostID,
			"command_type": "inventory",
		}, &resp)
		if err != nil {
			return fmt.Errorf("issue command to host %d: %w", d.hostID, err)
		}
		if resp.Command.UUID == "" {
			return fmt.Errorf("empty command_uuid for host %d", d.hostID)
		}
		h.mu.Lock()
		h.commands[resp.Command.UUID] = &cmdRecord{
			hostID:   d.hostID,
			hostUUID: d.hostUUID,
			cmdType:  "inventory",
			phase:    phase,
			issuedAt: issuedAt,
		}
		h.mu.Unlock()
		uuids = append(uuids, resp.Command.UUID)
	}

	ok := waitUntil(ctx, timeout, func() bool {
		h.mu.Lock()
		defer h.mu.Unlock()
		for _, id := range uuids {
			if rec := h.commands[id]; rec == nil || rec.ackedAt.IsZero() {
				return false
			}
		}
		return true
	})
	if !ok {
		return fmt.Errorf("round in phase %s timed out waiting for %d commands", phase, len(uuids))
	}
	return nil
}

func (h *harness) operatorJSON(ctx context.Context, method, path, label string, body any, out any) error {
	var raw []byte
	var reader io.Reader
	if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, h.cfg.Origin+path, reader)
	if err != nil {
		return err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if h.operatorToken != "" {
		req.Header.Set("Authorization", "Bearer "+h.operatorToken)
	}
	start := time.Now()
	resp, err := h.client.Do(req)
	if err != nil {
		h.record(label, 0, time.Since(start), len(raw), 0)
		return err
	}
	defer resp.Body.Close()
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
	h.record(label, resp.StatusCode, time.Since(start), len(raw), len(respBody))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("%s %s returned HTTP %d: %s", method, path, resp.StatusCode, truncate(string(respBody), 240))
	}
	if err != nil {
		return err
	}
	if out != nil && len(respBody) > 0 {
		if err := json.Unmarshal(respBody, out); err != nil {
			return fmt.Errorf("decode %s: %w", label, err)
		}
	}
	return nil
}

func (h *harness) deviceRequest(ctx context.Context, kp *deviceKeypair, method, path, label string, body []byte, out any) error {
	start := time.Now()
	req, err := buildSignedRequest(ctx, kp, start, h.cfg.Origin, h.cfg.Authority, method, path, body)
	if err != nil {
		return err
	}
	resp, err := h.client.Do(req)
	if err != nil {
		if ctx.Err() == nil {
			h.record(label, 0, time.Since(start), len(body), 0)
		}
		return err
	}
	defer resp.Body.Close()
	respBody, err := io.ReadAll(io.LimitReader(resp.Body, 2<<20))
	h.record(label, resp.StatusCode, time.Since(start), len(body), len(respBody))
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s %s HTTP %d", method, path, resp.StatusCode)
	}
	if err != nil {
		return err
	}
	if out != nil && len(respBody) > 0 {
		if err := json.Unmarshal(respBody, out); err != nil {
			return fmt.Errorf("decode %s: %w", label, err)
		}
	}
	return nil
}

func (h *harness) record(label string, status int, d time.Duration, outBytes, inBytes int) {
	h.mu.Lock()
	h.recordLocked(label, status, d, outBytes, inBytes)
	h.mu.Unlock()
}

func (h *harness) recordLocked(label string, status int, d time.Duration, outBytes, inBytes int) {
	m := h.metrics[label]
	if m == nil {
		m = &opMetrics{statuses: make(map[int]int)}
		h.metrics[label] = m
	}
	m.latenciesMs = append(m.latenciesMs, float64(d)/float64(time.Millisecond))
	m.statuses[status]++
	m.bytesOut += int64(outBytes)
	m.bytesIn += int64(inBytes)
}

func (h *harness) addProblem(msg string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.problems) < 25 {
		h.problems = append(h.problems, msg)
	}
}

func (h *harness) buildReport(
	totalDur, enrollDur, convDur time.Duration,
	reconnectSec, steadyHBRate, expectedHBRate float64,
	profileRep *profilePhaseReport,
	resSummary *resourceSummary,
) *loadReport {
	h.mu.Lock()
	ops := make(map[string]opSummary, len(h.metrics))
	for label, m := range h.metrics {
		ops[label] = summarizeMetrics(m)
	}
	issued, acked := len(h.commands), 0
	for _, rec := range h.commands {
		if !rec.ackedAt.IsZero() {
			acked++
		}
	}
	problems := slices.Clone(h.problems)
	h.mu.Unlock()

	rep := &loadReport{
		Decision:              "D-053",
		Devices:               h.cfg.Devices,
		AppsPerDevice:         h.cfg.AppsPerDevice,
		DurationSeconds:       round2(totalDur.Seconds()),
		EnrollSeconds:         round2(enrollDur.Seconds()),
		InitialConvergeSec:    round2(convDur.Seconds()),
		ReconnectBurstSec:     round2(reconnectSec),
		SteadyHeartbeatRatePS: round2(steadyHBRate),
		ExpectedHBRatePS:      round2(expectedHBRate),
		IssuedCommands:        issued,
		AckedCommands:         acked,
		LostCommands:          issued - acked,
		ProfilePhase:          profileRep,
		Operations:            ops,
		Resources:             resSummary,
		Problems:              problems,
	}
	rep.Gates, rep.AllGatesPassed = evaluateD053Gates(rep)
	return rep
}

func evaluateD053Gates(rep *loadReport) ([]gateResult, bool) {
	var gates []gateResult
	add := func(name, limit, actual string, pass bool) {
		gates = append(gates, gateResult{Name: name, Limit: limit, Actual: actual, Passed: pass})
	}

	hb, hasHB := rep.Operations["heartbeat"]
	if hasHB && hb.Count > 0 {
		add("Heartbeat latency p99", fmt.Sprintf("<= %.0f ms", limitHeartbeatP99Ms),
			fmt.Sprintf("%.1f ms (n=%d)", hb.P99Ms, hb.Count), hb.P99Ms <= limitHeartbeatP99Ms)
	} else {
		add("Heartbeat latency p99", fmt.Sprintf("<= %.0f ms", limitHeartbeatP99Ms), "no samples", false)
	}

	if wakeDel, ok := rep.Operations["deliver_wake_available"]; ok && wakeDel.Count > 0 {
		add("Wake command delivery p95", fmt.Sprintf("<= %.0f ms", limitWakeDeliveryP95Ms),
			fmt.Sprintf("%.1f ms (n=%d)", wakeDel.P95Ms, wakeDel.Count), wakeDel.P95Ms <= limitWakeDeliveryP95Ms)
	} else {
		add("Wake command delivery p95", fmt.Sprintf("<= %.0f ms", limitWakeDeliveryP95Ms), "no samples", false)
	}

	if pollDel, ok := rep.Operations["deliver_wake_unavailable"]; ok && pollDel.Count > 0 {
		add("Polling command delivery p95", fmt.Sprintf("<= %.0f ms", limitPollDeliveryP95Ms),
			fmt.Sprintf("%.1f ms (n=%d)", pollDel.P95Ms, pollDel.Count), pollDel.P95Ms <= limitPollDeliveryP95Ms)
	}

	add("Zero lost commands", "0 lost",
		fmt.Sprintf("%d lost (%d/%d acked)", rep.LostCommands, rep.AckedCommands, rep.IssuedCommands),
		rep.LostCommands == 0 && rep.IssuedCommands > 0)

	if rep.ProfilePhase != nil {
		p := rep.ProfilePhase
		converged := p.AckedDevices == p.TargetDevices && p.SummaryFailed == 0 &&
			(p.SummaryVerified+p.SummaryVerifying) == p.TargetDevices
		add("Global profile convergence", fmt.Sprintf("%d/%d verified, 0 failed", p.TargetDevices, p.TargetDevices),
			fmt.Sprintf("%d/%d acked, summary verified=%d verifying=%d failed=%d (%.1fs)",
				p.AckedDevices, p.TargetDevices, p.SummaryVerified, p.SummaryVerifying, p.SummaryFailed, p.ConvergenceSeconds),
			converged)
	}

	maxAllowedHB := rep.ExpectedHBRatePS*1.6 + 1.0
	add("Anti-storm heartbeat rate", fmt.Sprintf("<= %.2f req/s", maxAllowedHB),
		fmt.Sprintf("%.2f req/s (expected ~%.2f req/s)", rep.SteadyHeartbeatRatePS, rep.ExpectedHBRatePS),
		rep.SteadyHeartbeatRatePS <= maxAllowedHB)

	if rep.Resources != nil && rep.Resources.Samples > 0 {
		add("Host CPU p95", fmt.Sprintf("<= %.0f%%", limitHostCPUPct),
			fmt.Sprintf("%.1f%% (peak %.1f%%)", rep.Resources.HostCPUP95Pct, rep.Resources.HostCPUPeakPct),
			rep.Resources.HostCPUP95Pct <= limitHostCPUPct)
		add("Host RAM peak", fmt.Sprintf("<= %.0f%%", limitHostRAMPct),
			fmt.Sprintf("%.1f%%", rep.Resources.HostRAMPeakPct),
			rep.Resources.HostRAMPeakPct <= limitHostRAMPct)
	}

	add("Zero protocol/convergence errors", "0 problems",
		fmt.Sprintf("%d problems", len(rep.Problems)), len(rep.Problems) == 0)

	allOK := true
	for _, g := range gates {
		if !g.Passed {
			allOK = false
		}
	}
	return gates, allOK
}

func summarizeMetrics(m *opMetrics) opSummary {
	times := slices.Clone(m.latenciesMs)
	slices.Sort(times)
	statuses := make(map[int]int, len(m.statuses))
	for k, v := range m.statuses {
		statuses[k] = v
	}
	return opSummary{
		Count:        len(times),
		StatusCounts: statuses,
		P50Ms:        round2(percentile(times, 0.50)),
		P95Ms:        round2(percentile(times, 0.95)),
		P99Ms:        round2(percentile(times, 0.99)),
		MaxMs:        round2(percentile(times, 1.00)),
		BytesOut:     m.bytesOut,
		BytesIn:      m.bytesIn,
	}
}

func percentile(sorted []float64, q float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	idx := int(math.Ceil(q*float64(len(sorted)))) - 1
	if idx < 0 {
		idx = 0
	}
	if idx >= len(sorted) {
		idx = len(sorted) - 1
	}
	return sorted[idx]
}

func parseResourceStats(path string) (*resourceSummary, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()

	var hostCPUs []float64
	out := &resourceSummary{
		ContainerPeakCPUPct: make(map[string]float64),
		ContainerPeakMemMiB: make(map[string]float64),
	}
	scanner := bufio.NewScanner(f)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var s resourceSample
		if json.Unmarshal([]byte(line), &s) != nil {
			continue
		}
		out.Samples++
		hostCPUs = append(hostCPUs, s.HostCPUPct)
		if s.HostCPUPct > out.HostCPUPeakPct {
			out.HostCPUPeakPct = round2(s.HostCPUPct)
		}
		if s.HostRAMPct > out.HostRAMPeakPct {
			out.HostRAMPeakPct = round2(s.HostRAMPct)
		}
		if s.MySQLThreads > out.MySQLPeakThreads {
			out.MySQLPeakThreads = s.MySQLThreads
		}
		for c, cpu := range s.ContainersCPUPct {
			if cpu > out.ContainerPeakCPUPct[c] {
				out.ContainerPeakCPUPct[c] = round2(cpu)
			}
		}
		for c, mem := range s.ContainersMemMiB {
			if mem > out.ContainerPeakMemMiB[c] {
				out.ContainerPeakMemMiB[c] = round2(mem)
			}
		}
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	slices.Sort(hostCPUs)
	out.HostCPUP95Pct = round2(percentile(hostCPUs, 0.95))
	return out, nil
}

func printSummaryTable(rep *loadReport) {
	fmt.Println("\n======================================================================")
	fmt.Printf("D-053 LOAD TEST SUMMARY (%d devices, %.1fs total)\n", rep.Devices, rep.DurationSeconds)
	fmt.Println("======================================================================")
	for _, g := range rep.Gates {
		status := "PASS"
		if !g.Passed {
			status = "FAIL"
		}
		fmt.Printf("  [%s] %-32s | limit: %-18s | actual: %s\n", status, g.Name, g.Limit, g.Actual)
	}
	fmt.Println("----------------------------------------------------------------------")
	keys := make([]string, 0, len(rep.Operations))
	for k := range rep.Operations {
		keys = append(keys, k)
	}
	slices.Sort(keys)
	fmt.Printf("  %-26s %7s %9s %9s %9s  %s\n", "OPERATION", "COUNT", "P50(ms)", "P95(ms)", "P99(ms)", "STATUSES")
	for _, k := range keys {
		o := rep.Operations[k]
		fmt.Printf("  %-26s %7d %9.1f %9.1f %9.1f  %v\n", k, o.Count, o.P50Ms, o.P95Ms, o.P99Ms, o.StatusCounts)
	}
	if rep.Resources != nil && rep.Resources.Samples > 0 {
		fmt.Println("----------------------------------------------------------------------")
		fmt.Printf("  Host CPU p95=%.1f%% peak=%.1f%% | Host RAM peak=%.1f%% | MySQL peak threads=%d\n",
			rep.Resources.HostCPUP95Pct, rep.Resources.HostCPUPeakPct, rep.Resources.HostRAMPeakPct, rep.Resources.MySQLPeakThreads)
		fmt.Printf("  Container peak CPU%%: %v\n", rep.Resources.ContainerPeakCPUPct)
		fmt.Printf("  Container peak MiB : %v\n", rep.Resources.ContainerPeakMemMiB)
	}
	if len(rep.Problems) > 0 {
		fmt.Println("----------------------------------------------------------------------")
		fmt.Println("  Problems:")
		for _, p := range rep.Problems {
			fmt.Printf("    - %s\n", p)
		}
	}
	fmt.Println("======================================================================")
	if rep.AllGatesPassed {
		fmt.Println("OVERALL D-053 VERDICT: PASS")
	} else {
		fmt.Println("OVERALL D-053 VERDICT: FAIL")
	}
}

func dockerContainerOp(ctx context.Context, op, container string) error {
	cmd := exec.CommandContext(ctx, "docker", "--context", "default", op, container)
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("docker %s %s: %w (%s)", op, container, err, strings.TrimSpace(string(out)))
	}
	return nil
}

func waitUntil(ctx context.Context, timeout time.Duration, pred func() bool) bool {
	c, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	for !pred() {
		if !sleepCtx(c, 250*time.Millisecond) {
			return false
		}
	}
	return true
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return ctx.Err() == nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func cloneMap(m map[string]string) map[string]string {
	if len(m) == 0 {
		return nil
	}
	cp := make(map[string]string, len(m))
	for k, v := range m {
		cp[k] = v
	}
	return cp
}

func truncate(s string, maxLen int) string {
	if len(s) <= maxLen {
		return s
	}
	return s[:maxLen] + "..."
}

func round2(v float64) float64 {
	return math.Round(v*100) / 100
}
