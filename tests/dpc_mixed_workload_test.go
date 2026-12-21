// Installed with device_signatures_test.go in a disposable Fleet export.
package android

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	cryptorand "crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"math/rand/v2"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

const mixedOrigin = "https://localhost:19198"
const mixedAuthority = "localhost:19198"

type mixedIdentity struct {
	ID      uint64 `json:"host_id"`
	UUID    string `json:"host_uuid"`
	Private []byte `json:"private_key_pkcs8"`
}

type mixedConfig struct {
	Profile         string          `json:"profile"`
	Decision        string          `json:"capacity_approval"`
	Hold            int             `json:"steady_seconds"`
	Apps            int             `json:"apps_per_device"`
	CA              string          `json:"tls_ca"`
	Operator        string          `json:"operator_token"`
	RestartServices bool            `json:"restart_services"`
	Devices         []mixedIdentity `json:"devices"`
}

type mixedSamples struct {
	times    []float64
	outcomes map[int]int
	sent     int
	received int
}

type mixedObservation struct {
	first, ack time.Time
	trigger    string
}

type mixedRun struct {
	t      *testing.T
	client *http.Client
	dialer websocket.Dialer
	config mixedConfig
	period time.Duration
	jitter time.Duration
	spread time.Duration
	full   time.Duration

	mu       sync.Mutex
	samples  map[string]*mixedSamples
	commands map[string]mixedObservation
	problems []string
}

type mixedDevice struct {
	mixedIdentity
	key       *ecdsa.PrivateKey
	der       []byte
	wake      chan struct{}
	ready     atomic.Int64
	inventory atomic.Bool
}

type mixedWakeFrame struct {
	Version int    `json:"version"`
	Type    string `json:"type"`
}

func TestMixedDPCWorkload(t *testing.T) {
	input := os.Getenv("FIXTURE_DPC_MIXED_INPUT")
	if input == "" {
		t.Skip("disposable mixed workload not configured")
	}
	info, err := os.Stat(input)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0o077 != 0 || info.Size() > 4<<20 {
		t.Fatal("expected a private, bounded synthetic workload manifest")
	}
	raw, err := os.ReadFile(input)
	var cfg mixedConfig
	if err != nil || json.Unmarshal(raw, &cfg) != nil || cfg.Operator == "" || cfg.CA == "" {
		t.Fatal("invalid mixed workload manifest")
	}
	run := &mixedRun{
		t: t, config: cfg, samples: map[string]*mixedSamples{}, commands: map[string]mixedObservation{},
		period: 60 * time.Second, jitter: 12 * time.Second, spread: 60 * time.Second, full: 15 * time.Minute,
	}
	switch cfg.Profile {
	case "smoke":
		if len(cfg.Devices) < 3 || len(cfg.Devices) > 8 || cfg.Hold < 0 || cfg.Hold > 20 {
			t.Fatal("smoke requires 3–8 identities and at most 20 seconds of steady work")
		}
		run.period, run.jitter, run.spread, run.full = 4*time.Second, time.Second, 500*time.Millisecond, 7*time.Second
		if run.config.Apps == 0 {
			run.config.Apps = 8
		}
	case "capacity":
		if cfg.RestartServices || cfg.Decision == "" || cfg.Hold < 1800 || cfg.Hold > 7200 ||
			(len(cfg.Devices) != 50 && len(cfg.Devices) != 200 && len(cfg.Devices) != 600) {
			t.Fatal("capacity requires an approved decision reference, 50/200/600 devices and 30–120 minutes of steady work")
		}
	default:
		t.Fatal("unknown workload profile")
	}
	if run.config.Apps < 1 || run.config.Apps > 256 {
		t.Fatal("inventory profile requires 1–256 apps per device")
	}
	ca, err := os.ReadFile(cfg.CA)
	roots := x509.NewCertPool()
	if err != nil || !roots.AppendCertsFromPEM(ca) {
		t.Fatal("could not load the disposable Fleet CA")
	}
	tlsConfig := &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
	wakeTLS := tlsConfig.Clone()
	wakeTLS.NextProtos = []string{"http/1.1"}
	transport := &http.Transport{
		TLSClientConfig: tlsConfig, ForceAttemptHTTP2: true, MaxIdleConns: 128,
		MaxIdleConnsPerHost: 128, MaxConnsPerHost: 128, IdleConnTimeout: 90 * time.Second,
	}
	defer transport.CloseIdleConnections()
	run.client = &http.Client{Transport: transport, Timeout: 10 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	run.dialer = websocket.Dialer{TLSClientConfig: wakeTLS, HandshakeTimeout: 5 * time.Second}
	devices := make([]*mixedDevice, 0, len(cfg.Devices))
	ids, keys := make(map[uint64]bool), make(map[[32]byte]bool)
	for _, id := range cfg.Devices {
		value, err := x509.ParsePKCS8PrivateKey(id.Private)
		key, ok := value.(*ecdsa.PrivateKey)
		if err != nil || !ok || key.Params().BitSize != 256 || !validCommandUUID(id.UUID) || id.ID == 0 || ids[id.ID] {
			t.Fatal("invalid disposable device identity")
		}
		der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
		var fingerprint [32]byte
		copy(fingerprint[:], digest(string(der)))
		if err != nil || keys[fingerprint] {
			t.Fatal("invalid or reused fixture public key")
		}
		keys[fingerprint], ids[id.ID] = true, true
		devices = append(devices, &mixedDevice{mixedIdentity: id, key: key, der: der, wake: make(chan struct{}, 1)})
	}
	setupBudget := 5 * time.Minute
	if cfg.Profile == "smoke" {
		setupBudget = time.Minute
	}
	active := devices
	if cfg.RestartServices {
		setupBudget = 2 * time.Minute
		active = devices[:len(devices)-1]
	}
	ctx, cancel := context.WithTimeout(t.Context(), time.Duration(cfg.Hold)*time.Second+setupBudget)
	var workers sync.WaitGroup
	for i, device := range active {
		workers.Go(func() {
			if mixedSleep(ctx, time.Duration(rand.Int64N(int64(run.spread)))) {
				run.device(ctx, device, i)
			}
		})
	}
	events := make(chan string, 1)
	go func() {
		defer close(events)
		scanner := bufio.NewScanner(os.Stdin)
		for scanner.Scan() {
			select {
			case events <- scanner.Text():
			case <-ctx.Done():
				return
			}
		}
	}()
	start := time.Now()
	defer func() {
		cancel()
		workers.Wait()
		fmt.Printf("DPC_MIXED_REPORT %s\n", run.report(time.Since(start)))
	}()

	if !mixedWait(ctx, func() bool {
		return mixedAll(active, func(d *mixedDevice) bool { return d.inventory.Load() && d.ready.Load() > 0 })
	}) {
		t.Fatal("initial inventory/WSS readiness did not converge")
	}
	if cfg.RestartServices {
		if err := run.restartDependencies(ctx, devices, events); err != nil {
			t.Fatal(err)
		}
		return
	}
	window := time.Duration(cfg.Hold/2) * time.Second
	if err := run.runWakeWindow(ctx, devices, "wake_available", "wake", window); err != nil {
		t.Fatal(err)
	}
	fmt.Println("DPC_MIXED_PHASE stop_gateway")
	if !mixedEvent(ctx, events, "gateway_down") {
		t.Fatal("disposable Gateway stop was not confirmed")
	}
	if err := run.runWakeWindow(ctx, devices, "wake_unavailable", "poll", window); err != nil {
		t.Fatal(err)
	}
	ready := make([]int64, len(devices))
	for i, d := range devices {
		ready[i] = d.ready.Load()
	}
	recovery := time.Now()
	fmt.Println("DPC_MIXED_PHASE start_gateway")
	if !mixedEvent(ctx, events, "gateway_up") || !mixedWait(ctx, func() bool {
		for i, d := range devices {
			if d.ready.Load() <= ready[i] {
				return false
			}
		}
		return true
	}) {
		t.Fatal("clients did not regain WSS after Gateway restart")
	}
	run.record("wake_recovery", 200, recovery, 0, 0)
	if err := run.issueRound(ctx, devices[:2], "wake_restored", "wake"); err != nil {
		t.Fatal(err)
	}
	if cfg.Profile == "smoke" && !mixedSleep(ctx, time.Duration(cfg.Hold)*time.Second) {
		t.Fatal("steady workload expired before completion")
	}
	run.mu.Lock()
	problems := slices.Clone(run.problems)
	deltas := run.samples["heartbeat_inventory_delta"]
	deltaOK := deltas != nil && deltas.outcomes[200] > 0
	run.mu.Unlock()
	if len(problems) != 0 || !deltaOK {
		t.Fatalf("mixed workload did not converge: %v", problems)
	}
}

func (r *mixedRun) runWakeWindow(ctx context.Context, devices []*mixedDevice, phase, expected string, window time.Duration) error {
	if r.config.Profile == "smoke" {
		return r.issueRound(ctx, devices[:2], phase, expected)
	}
	fmt.Printf("DPC_MIXED_WINDOW %s\n", phase)
	deadline := time.Now().Add(window)
	for round := 0; time.Now().Before(deadline); round++ {
		start := time.Now()
		interval := min(deadline.Sub(start), 2*time.Minute)
		at := (round * 2) % (len(devices) - 1)
		if err := r.issueRound(ctx, devices[at:at+2], phase, ""); err != nil {
			return err
		}
		if !mixedSleep(ctx, time.Until(start.Add(interval))) {
			return errors.New("capacity window expired before completion")
		}
	}
	return nil
}

// Keep one fixture deliberately offline between issue and readback. The
// remaining clients continue normal signed traffic through each restart.
func (r *mixedRun) restartDependencies(ctx context.Context, devices []*mixedDevice, events <-chan string) error {
	held := devices[len(devices)-1]
	report, err := r.heartbeat(ctx, held, len(devices)-1, true, r.appInventory(1), nil)
	if err != nil || len(report.Commands) != 0 || len(report.Inventory.Baselines) != 3 {
		return errors.New("held device did not establish its initial binding and inventory baseline")
	}
	baseline := report.Inventory.Baselines
	readyBeforeFleet := make([]int64, len(devices)-1)
	for i, device := range devices[:len(devices)-1] {
		readyBeforeFleet[i] = device.ready.Load()
	}
	for _, service := range []string{"fleet", "mysql", "redis"} {
		command, err := r.issueInventory(ctx, held, "restart_"+service)
		if err != nil {
			return fmt.Errorf("%s restart command: %w", service, err)
		}
		start := time.Now()
		fmt.Printf("DPC_MIXED_RESTART %s %s\n", service, command.UUID)
		if !mixedEvent(ctx, events, service+"_restarted") {
			return fmt.Errorf("%s restart and durable pending-row check not confirmed", service)
		}
		r.client.CloseIdleConnections()
		for _, device := range devices {
			var binding trustedEnrollmentReceipt
			body := fmt.Sprintf(`{"enrollment_id":%q}`, device.UUID)
			if err := r.post(ctx, device, VerifyBindingPath, "binding_after_"+service, body, &binding); err != nil ||
				binding.HostUUID != device.UUID || binding.KeyID != fmt.Sprintf("%x", digest(string(device.der))) {
				return fmt.Errorf("%s restart failed fresh signed binding confirmation", service)
			}
		}
		if service == "fleet" && !mixedWait(ctx, func() bool {
			for i, device := range devices[:len(devices)-1] {
				if device.ready.Load() <= readyBeforeFleet[i] {
					return false
				}
			}
			return true
		}) {
			return errors.New("active clients did not re-register WSS after Fleet restart")
		}
		if err := r.confirmWake(ctx, held); err != nil {
			return fmt.Errorf("%s restart failed new signed Wake registration: %w", service, err)
		}
		report, err := r.heartbeat(ctx, held, len(devices)-1, false, nil, baseline)
		if err != nil || report.Inventory.RequestFull || len(report.Commands) != 1 || report.Commands[0].UUID != command.UUID ||
			report.Commands[0].Host != held.UUID || report.Commands[0].Status != "pending" {
			return fmt.Errorf("%s restart did not redeliver the exact pending command to its bound device", service)
		}
		if len(report.Inventory.Baselines) != len(baseline) {
			return fmt.Errorf("%s restart changed the held inventory baseline", service)
		}
		for section, hash := range baseline {
			if report.Inventory.Baselines[section] != hash {
				return fmt.Errorf("%s restart changed the %s baseline", service, section)
			}
		}
		observed := time.Now()
		body := fmt.Sprintf(`{"results":[{"command_uuid":%q,"status":"acknowledged"}]}`, command.UUID)
		if err := r.post(ctx, held, Path+"/results", "results_after_"+service, body, nil); err != nil {
			return fmt.Errorf("%s restart command acknowledgment: %w", service, err)
		}
		ack := time.Now()
		r.mu.Lock()
		r.commands[command.UUID] = mixedObservation{first: observed, ack: ack, trigger: "restart"}
		problems := len(r.problems)
		r.mu.Unlock()
		if problems != 0 {
			return fmt.Errorf("%s restart produced a mixed-workload protocol error", service)
		}
		r.recordDuration("restart_"+service+"_signed_ack", 200, ack.Sub(start), 0, 0)
	}
	return nil
}

func (r *mixedRun) device(ctx context.Context, d *mixedDevice, index int) {
	var wake sync.WaitGroup
	wake.Go(func() { r.connectWake(ctx, d) })
	defer wake.Wait()
	// Each synthetic device retains only acknowledged inventory baselines.
	var baselines map[string]string
	var lastFull time.Time
	catalog := r.appInventory(1)
	revision, lastChange, dirty := 1, time.Now(), false
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		var trigger string
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
			trigger = "poll"
			timer.Reset(r.period + time.Duration(rand.Int64N(int64(r.jitter))))
		case <-d.wake:
			trigger = "wake"
		}
		if time.Since(lastChange) >= r.full/3 {
			revision++
			catalog, lastChange, dirty = r.appInventory(revision), time.Now(), true
		}
		full := len(baselines) == 0 || time.Since(lastFull) >= r.full
		var apps json.RawMessage
		if full || dirty {
			apps = catalog
		}
		response, err := r.heartbeat(ctx, d, index, full, apps, baselines)
		if err != nil {
			continue
		}
		baselines = response.Inventory.Baselines
		if response.Inventory.RequestFull {
			baselines = nil
		} else {
			dirty = false
			if full && len(baselines) == 3 {
				lastFull = time.Now()
				d.inventory.Store(true)
			}
		}
		for _, command := range response.Commands {
			if command.Host != d.UUID || command.Type != "inventory" || !validCommandUUID(command.UUID) {
				r.problem("unexpected command or cross-device delivery")
				continue
			}
			r.mu.Lock()
			observed := r.commands[command.UUID]
			if observed.first.IsZero() {
				observed.first, observed.trigger = time.Now(), trigger
				r.commands[command.UUID] = observed
			}
			r.mu.Unlock()
			if observed.ack.IsZero() {
				fullReport, err := r.heartbeat(ctx, d, index, true, catalog, baselines)
				if err != nil || fullReport.Inventory.RequestFull || len(fullReport.Inventory.Baselines) != 3 {
					continue
				}
				baselines, lastFull = fullReport.Inventory.Baselines, time.Now()
			}
			body := fmt.Sprintf(`{"results":[{"command_uuid":%q,"status":"acknowledged"}]}`, command.UUID)
			if err := r.post(ctx, d, Path+"/results", "results", body, nil); err == nil && observed.ack.IsZero() {
				r.mu.Lock()
				observed.ack = time.Now()
				r.commands[command.UUID] = observed
				r.mu.Unlock()
			}
		}
	}
}

func (r *mixedRun) appInventory(revision int) json.RawMessage {
	var apps strings.Builder
	apps.WriteString(`{"apps":[`)
	for index := 0; index < r.config.Apps; index++ {
		if index > 0 {
			apps.WriteByte(',')
		}
		version := 1
		if index == 0 {
			version = revision
		}
		fmt.Fprintf(&apps, `{"package_name":"invalid.fixture.app%d","version_name":"%d.0","version_code":%d}`, index, version, version)
	}
	apps.WriteString(`]}`)
	return json.RawMessage(apps.String())
}

func (r *mixedRun) heartbeat(ctx context.Context, d *mixedDevice, index int, full bool, apps json.RawMessage, baseline map[string]string) (heartbeatResponse, error) {
	input := heartbeatRequest{ReportingVersion: 1, DPCVersion: "mixed-fixture", InventoryBaseline: baseline, Apps: apps}
	label := "heartbeat_delta"
	if len(apps) != 0 {
		label = "heartbeat_inventory_delta"
	}
	if full {
		label = "heartbeat_full"
		input.Hardware = json.RawMessage(fmt.Sprintf(`{"manufacturer":"Synthetic","model":"fixture","cpu_count":8,"serial_number":"mixed-%d"}`, index))
		input.OS = json.RawMessage(`{"android_version":"16","adb_enabled":false}`)
	}
	data, err := json.Marshal(input)
	var response heartbeatResponse
	if err != nil {
		return response, err
	}
	err = r.post(ctx, d, Path+"/heartbeat", label, string(data), &response)
	if err == nil && (response.Inventory == nil || response.Inventory.Version != 1) {
		r.problem("valid heartbeat lacks the inventory acknowledgment")
		err = errors.New("invalid heartbeat reply")
	}
	return response, err
}

func (r *mixedRun) connectWake(ctx context.Context, d *mixedDevice) {
	backoff := time.Second
	for ctx.Err() == nil {
		conn, err := r.openWake(ctx, d)
		if err == nil {
			backoff = time.Second
			r.readWake(ctx, d, conn)
		}
		if !mixedSleep(ctx, backoff+time.Duration(rand.Int64N(int64(backoff)))) {
			return
		}
		backoff = min(backoff*2, 30*time.Second)
	}
}

func (r *mixedRun) openWake(ctx context.Context, d *mixedDevice) (*websocket.Conn, error) {
	var lease struct {
		Token string `json:"token"`
		Path  string `json:"path"`
	}
	if err := r.post(ctx, d, WakeRegisterPath, "wake_register", `{}`, &lease); err != nil {
		return nil, err
	}
	if lease.Path != WakePath || len(lease.Token) != 64 {
		r.problem("invalid Wake lease")
		return nil, errors.New("invalid Wake lease")
	}
	start := time.Now()
	conn, response, err := r.dialer.DialContext(ctx, "wss://"+mixedAuthority+lease.Path,
		http.Header{"Authorization": {"Bearer " + lease.Token}})
	status := 0
	if response != nil {
		status = response.StatusCode
		if err != nil {
			response.Body.Close()
		}
	}
	r.record("wake_upgrade", status, start, 0, 0)
	if err != nil {
		return nil, fmt.Errorf("WSS upgrade status %d", status)
	}
	return conn, nil
}

func (r *mixedRun) confirmWake(ctx context.Context, d *mixedDevice) error {
	conn, err := r.openWake(ctx, d)
	if err != nil {
		return err
	}
	defer conn.Close()
	conn.SetReadLimit(128)
	if err := conn.SetReadDeadline(time.Now().Add(5 * time.Second)); err != nil {
		return err
	}
	var frame mixedWakeFrame
	if err := conn.ReadJSON(&frame); err != nil || frame.Version != 1 || frame.Type != "ready" {
		return errors.New("missing WSS ready receipt")
	}
	return nil
}

func (r *mixedRun) readWake(ctx context.Context, d *mixedDevice, conn *websocket.Conn) {
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()
	defer conn.Close()
	conn.SetReadLimit(128)
	conn.SetReadDeadline(time.Now().Add(50 * time.Second))
	pong := conn.PingHandler()
	conn.SetPingHandler(func(data string) error {
		if err := conn.SetReadDeadline(time.Now().Add(50 * time.Second)); err != nil {
			return err
		}
		return pong(data)
	})
	for {
		var frame mixedWakeFrame
		if conn.ReadJSON(&frame) != nil {
			return
		}
		if frame.Version != 1 {
			r.problem("invalid Wake frame version")
			return
		}
		switch frame.Type {
		case "ready":
			d.ready.Add(1)
		case "wake":
			select {
			case d.wake <- struct{}{}:
			default:
			}
		default:
			r.problem("invalid Wake frame type")
			return
		}
	}
}

func (r *mixedRun) issueRound(ctx context.Context, devices []*mixedDevice, phase, expected string) error {
	var matching int
	for _, device := range devices {
		start := time.Now()
		command, err := r.issueInventory(ctx, device, phase)
		if err != nil {
			return fmt.Errorf("%s issue: %w", phase, err)
		}
		var observation mixedObservation
		if !mixedWait(ctx, func() bool {
			r.mu.Lock()
			defer r.mu.Unlock()
			observation = r.commands[command.UUID]
			return !observation.ack.IsZero()
		}) {
			return fmt.Errorf("%s command not acknowledged", phase)
		}
		if observation.trigger == expected || expected == "" {
			matching++
		}
		if observation.first.Before(start) {
			return errors.New("command was coalesced with work from an earlier round")
		}
		r.recordDuration("deliver_"+phase+"_"+observation.trigger, 200, observation.first.Sub(start), 0, 0)
		r.recordDuration("ack_"+phase, 200, observation.ack.Sub(start), 0, 0)
	}
	if matching == 0 {
		return fmt.Errorf("%s delivered no commands via the expected %s path", phase, expected)
	}
	return nil
}

func (r *mixedRun) issueInventory(ctx context.Context, device *mixedDevice, phase string) (deviceCommand, error) {
	var response struct {
		Command deviceCommand `json:"command"`
	}
	body := fmt.Sprintf(`{"host_id":%d,"command_type":"inventory"}`, device.ID)
	if err := r.post(ctx, nil, Path+"/commands", "issue_"+phase, body, &response); err != nil {
		return deviceCommand{}, err
	}
	if response.Command.Host != device.UUID || !validCommandUUID(response.Command.UUID) || response.Command.Status != "pending" {
		return deviceCommand{}, errors.New("issued command is not pending on its expected host")
	}
	return response.Command, nil
}

func (r *mixedRun) post(ctx context.Context, device *mixedDevice, path, label, body string, output any) error {
	start := time.Now()
	var request *http.Request
	if device != nil {
		var nonce [16]byte
		cryptorand.Read(nonce[:])
		request = signedTestRequest(r.t, device.key, device.der, start, mixedAuthority, path, body, nonce)
		request.RequestURI = ""
	} else {
		var err error
		request, err = http.NewRequestWithContext(ctx, http.MethodPost, mixedOrigin+path, strings.NewReader(body))
		if err != nil {
			return errors.New("invalid request construction")
		}
		request.Header.Set("Content-Type", "application/json")
		request.Header.Set("Authorization", "Bearer "+r.config.Operator)
	}
	response, err := r.client.Do(request.WithContext(ctx))
	if err != nil {
		if ctx.Err() == nil {
			r.record(label, 0, start, len(body), 0)
		}
		return errors.New("request failed")
	}
	defer response.Body.Close()
	payload, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	elapsed := time.Since(start)
	r.recordDuration(label, response.StatusCode, elapsed, len(body), len(payload))
	if path == Path+"/heartbeat" && response.StatusCode == http.StatusOK && err == nil {
		r.recordDuration("heartbeat_success", response.StatusCode, elapsed, len(body), len(payload))
	}
	if response.StatusCode != 200 {
		return fmt.Errorf("HTTP %d", response.StatusCode)
	}
	if err != nil || (output != nil && json.Unmarshal(payload, output) != nil) {
		r.problem("invalid Fleet response")
		return errors.New("invalid response")
	}
	return nil
}

func (r *mixedRun) record(label string, status int, start time.Time, sent, received int) {
	r.recordDuration(label, status, time.Since(start), sent, received)
}

func (r *mixedRun) recordDuration(label string, status int, elapsed time.Duration, sent, received int) {
	r.mu.Lock()
	defer r.mu.Unlock()
	sample := r.samples[label]
	if sample == nil {
		sample = &mixedSamples{outcomes: make(map[int]int)}
		r.samples[label] = sample
	}
	sample.times = append(sample.times, float64(elapsed)/float64(time.Millisecond))
	sample.outcomes[status]++
	sample.sent += sent
	sample.received += received
}

func (r *mixedRun) problem(message string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.problems) < 10 {
		r.problems = append(r.problems, message)
	}
}

func (r *mixedRun) report(elapsed time.Duration) []byte {
	out := make(map[string]any)
	for label, s := range r.samples {
		slices.Sort(s.times)
		at := func(q float64) float64 { return s.times[int(math.Ceil(q*float64(len(s.times))))-1] }
		out[label] = map[string]any{"count": len(s.times), "status_counts": s.outcomes,
			"p50_ms": at(.50), "p95_ms": at(.95), "p99_ms": at(.99), "body_bytes_out": s.sent, "body_bytes_in": s.received}
	}
	data, err := json.Marshal(map[string]any{"profile": r.config.Profile, "clients": len(r.config.Devices), "apps_per_device": r.config.Apps,
		"seconds": elapsed.Seconds(), "operations": out, "commands": len(r.commands), "problems": r.problems})
	if err != nil {
		r.t.Fatal("could not encode mixed workload metrics")
	}
	return data
}

func mixedWait(ctx context.Context, ready func() bool) bool {
	ctx, cancel := context.WithTimeout(ctx, 100*time.Second)
	defer cancel()
	for !ready() {
		if !mixedSleep(ctx, 50*time.Millisecond) {
			return false
		}
	}
	return true
}

func mixedSleep(ctx context.Context, duration time.Duration) bool {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func mixedEvent(ctx context.Context, events <-chan string, expected string) bool {
	select {
	case <-ctx.Done():
		return false
	case actual := <-events:
		return actual == expected
	}
}

func mixedAll(devices []*mixedDevice, check func(*mixedDevice) bool) bool {
	for _, d := range devices {
		if !check(d) {
			return false
		}
	}
	return true
}
