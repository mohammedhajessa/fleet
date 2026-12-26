#!/usr/bin/env bash
# Progressive D-053 50 / 200 / 600-device load & scale test runner.
#
# Safety guarantees:
# - Always uses an isolated Compose project (fleet-loadtest-*) and separate port
#   (default 19194) so the operator's Host #5 lab (fleet-platform-integration on
#   19184) is NEVER touched or polluted with synthetic devices.
# - Never edits upstream/fleet and never runs `docker compose down -v`.
# - Stores all state, resource telemetry, and sanitized JSON reports outside Git.

set -euo pipefail
umask 077

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SCALE="progressive"
MODE="quick"
FLEET_IMAGE="fleet-platform:lab"
DPC_APK=""
PORT="19194"
CUSTOM_MAX_CONNS="16"
APPS_PER_DEVICE="25"
DEV_LICENSE="false"
GO_BIN=""
GO_CACHE=""
RESULTS_ROOT="${HOME}/.local/state/fleet-d053"

usage() {
  cat <<'EOF'
Usage: ./scripts/run-d053-loadtest.sh [options]

Options:
  --scale <50|200|600|progressive>   Device count tier (default: progressive = 50 -> 200 -> 600)
  --mode <quick|full>                quick: 2m Wake + 2m Poll (~6 min/tier)
                                     full:  15m Wake + 15m Poll (30 min/tier D-053 capacity)
  --fleet-image <ref>                Local Fleet Docker image (default: fleet-platform:lab)
  --dpc-apk <path>                   Verified local DPC APK (auto-detected if omitted)
  --port <port>                      Isolated loopback HTTPS port (default: 19194)
  --custom-max-conns <n>             FLEET_CUSTOM_MAX_OPEN_CONNS (default: 16)
  --apps <n>                         Synthetic apps per device (default: 25)
  --dev-license                      Pass --dev-license to isolated lab (optional)
  --go <path>                        Go binary path (auto-detected)
  --go-cache <path>                  Go build/mod cache root (auto-detected)
  --results-root <dir>               Private directory outside Git for reports
                                     (default: $HOME/.local/state/fleet-d053)
  -h, --help                         Show this help text
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --scale) SCALE="$2"; shift 2 ;;
    --mode) MODE="$2"; shift 2 ;;
    --fleet-image) FLEET_IMAGE="$2"; shift 2 ;;
    --dpc-apk) DPC_APK="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --custom-max-conns) CUSTOM_MAX_CONNS="$2"; shift 2 ;;
    --apps) APPS_PER_DEVICE="$2"; shift 2 ;;
    --dev-license) DEV_LICENSE="true"; shift ;;
    --go) GO_BIN="$2"; shift 2 ;;
    --go-cache) GO_CACHE="$2"; shift 2 ;;
    --results-root) RESULTS_ROOT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

case "$MODE" in
  quick)
    WAKE_WINDOW="2m"
    POLL_WINDOW="2m"
    ROUND_INTERVAL="15s"
    INVENTORY_INTERVAL="5m"
    ;;
  full)
    WAKE_WINDOW="15m"
    POLL_WINDOW="15m"
    ROUND_INTERVAL="30s"
    INVENTORY_INTERVAL="15m"
    ;;
  *)
    echo "ERROR: --mode must be quick or full (got: $MODE)" >&2
    exit 2
    ;;
esac

case "$SCALE" in
  progressive) TIERS=(50 200 600) ;;
  50|200|600)  TIERS=("$SCALE") ;;
  *)
    if [[ "$SCALE" =~ ^[0-9]+$ ]] && (( SCALE >= 1 && SCALE <= 2000 )); then
      TIERS=("$SCALE")
    else
      echo "ERROR: --scale must be 50, 200, 600, progressive, or an integer 1..2000" >&2
      exit 2
    fi
    ;;
esac

if [[ -z "$GO_BIN" ]]; then
  for candidate in \
    /home/fleet/foundation-lab/go/bin/go \
    /root/foundation-lab/go/bin/go \
    "$(command -v go 2>/dev/null || true)"; do
    if [[ -n "$candidate" && -x "$candidate" ]]; then
      GO_BIN="$candidate"
      break
    fi
  done
fi
[[ -n "$GO_BIN" && -x "$GO_BIN" ]] || { echo "ERROR: Go binary not found (pass --go)" >&2; exit 1; }
export PATH="$(dirname "$GO_BIN"):$PATH"

if [[ -z "$GO_CACHE" ]]; then
  if [[ -d /home/fleet/foundation-lab/cache ]]; then
    GO_CACHE="/home/fleet/foundation-lab/cache"
  elif [[ -d /root/foundation-lab/cache ]]; then
    GO_CACHE="/root/foundation-lab/cache"
  fi
fi

mkdir -p -m 700 "$RESULTS_ROOT"
LOADTEST_BIN="${RESULTS_ROOT}/d053-loadtest"

echo "==> Building D-053 load test binary (${LOADTEST_BIN})"
(
  cd "${REPO_ROOT}/tests/loadtest"
  if [[ -n "$GO_CACHE" ]]; then
    export GOCACHE="${GO_CACHE}/go-build"
    export GOMODCACHE="${GO_CACHE}/go-mod"
  fi
  "$GO_BIN" build -trimpath -o "$LOADTEST_BIN" .
)

CURRENT_SAMPLER_PID=""
CURRENT_PROJECT=""
CURRENT_LAB_DIR=""

stop_current_tier() {
  if [[ -n "$CURRENT_SAMPLER_PID" ]]; then
    kill "$CURRENT_SAMPLER_PID" 2>/dev/null || true
    wait "$CURRENT_SAMPLER_PID" 2>/dev/null || true
    CURRENT_SAMPLER_PID=""
  fi
  if [[ -n "$CURRENT_PROJECT" && -n "$CURRENT_LAB_DIR" ]]; then
    echo "==> Stopping isolated load-test stack ${CURRENT_PROJECT} (Host #5 lab untouched; no volumes deleted)"
    "${REPO_ROOT}/scripts/docker-test-lab.sh" stop --project "$CURRENT_PROJECT" --lab-dir "$CURRENT_LAB_DIR" >/dev/null 2>&1 || true
    CURRENT_PROJECT=""
    CURRENT_LAB_DIR=""
  fi
}
trap stop_current_tier EXIT INT TERM

start_sampler() {
  local project="$1" stats_file="$2"
  python3 - "$project" "$stats_file" <<'PY' >/dev/null 2>&1 &
import json
import subprocess
import sys
import time
from datetime import datetime, timezone

project, out_path = sys.argv[1], sys.argv[2]

def read_cpu():
    with open("/proc/stat", "r") as f:
        parts = [int(x) for x in f.readline().split()[1:]]
    idle = parts[3] + (parts[4] if len(parts) > 4 else 0)
    return idle, sum(parts)

def read_ram_pct():
    mem = {}
    with open("/proc/meminfo", "r") as f:
        for line in f:
            k, v = line.split(":", 1)
            mem[k] = int(v.strip().split()[0])
    total = mem.get("MemTotal", 1)
    avail = mem.get("MemAvailable", 0)
    return round(100.0 * (total - avail) / max(total, 1), 2)

def parse_mem_mib(raw):
    used = raw.split("/")[0].strip()
    for suffix, mult in (("GiB", 1024.0), ("MiB", 1.0), ("KiB", 1.0/1024.0), ("GB", 953.674), ("MB", 0.953674), ("B", 1.0/(1024.0*1024.0))):
        if used.endswith(suffix):
            try:
                return round(float(used[:-len(suffix)].strip()) * mult, 2)
            except ValueError:
                return 0.0
    return 0.0

prev_idle, prev_total = read_cpu()
prefix = project + "-"
mysql_ctr = f"{project}-mysql-1"

while True:
    time.sleep(5)
    idle, total = read_cpu()
    d_idle, d_total = idle - prev_idle, total - prev_total
    prev_idle, prev_total = idle, total
    host_cpu = round(100.0 * (1.0 - (d_idle / max(d_total, 1))), 2)
    host_ram = read_ram_pct()

    c_cpu, c_mem = {}, {}
    try:
        out = subprocess.check_output(
            ["docker", "--context", "default", "stats", "--no-stream", "--format", "{{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}"],
            text=True, timeout=8, stderr=subprocess.DEVNULL,
        )
        for line in out.splitlines():
            if not line.startswith(prefix):
                continue
            name, cpu_s, mem_s = line.split("\t", 2)
            short = name[len(prefix):]
            try:
                c_cpu[short] = round(float(cpu_s.rstrip("%")), 2)
            except ValueError:
                pass
            c_mem[short] = parse_mem_mib(mem_s)
    except Exception:
        pass

    mysql_threads = 0
    try:
        out = subprocess.check_output(
            ["docker", "--context", "default", "exec", mysql_ctr, "sh", "-ec",
             'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -u root -BN -e "SHOW GLOBAL STATUS LIKE \'Threads_connected\'"'],
            text=True, timeout=5, stderr=subprocess.DEVNULL,
        )
        parts = out.strip().split()
        if len(parts) >= 2:
            mysql_threads = int(parts[1])
    except Exception:
        pass

    sample = {
        "timestamp": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "host_cpu_pct": host_cpu,
        "host_ram_pct": host_ram,
        "mysql_threads_connected": mysql_threads,
        "containers_cpu_pct": c_cpu,
        "containers_mem_mib": c_mem,
    }
    with open(out_path, "a") as f:
        f.write(json.dumps(sample) + "\n")
PY
  CURRENT_SAMPLER_PID=$!
}

run_tier() {
  local tier="$1"
  local ts
  ts="$(date +%Y%m%d-%H%M%S)"
  local project="fleet-loadtest-${tier}-${ts}"
  local lab_dir="${RESULTS_ROOT}/lab-${tier}-${ts}"
  local stats_file="${RESULTS_ROOT}/stats-${tier}-${ts}.jsonl"
  local report_file="${RESULTS_ROOT}/report-${tier}-${ts}.json"

  echo ""
  echo "======================================================================"
  echo "D-053 TIER: ${tier} DEVICES (mode=${MODE}, project=${project}, port=${PORT})"
  echo "======================================================================"

  CURRENT_PROJECT="$project"
  CURRENT_LAB_DIR="$lab_dir"

  local up_args=(
    up
    --project "$project"
    --lab-dir "$lab_dir"
    --fleet-image "$FLEET_IMAGE"
    --port "$PORT"
    --custom-max-conns "$CUSTOM_MAX_CONNS"
    --disable-vulns
    --no-pull
  )
  [[ -n "$DPC_APK" ]] && up_args+=(--dpc-apk "$DPC_APK")
  [[ "$DEV_LICENSE" == "true" ]] && up_args+=(--dev-license)

  "${REPO_ROOT}/scripts/docker-test-lab.sh" "${up_args[@]}"

  start_sampler "$project" "$stats_file"

  local rc=0
  "$LOADTEST_BIN" \
    --origin "https://localhost:${PORT}" \
    --ca "${lab_dir}/tls/ca.crt" \
    --devices "$tier" \
    --apps "$APPS_PER_DEVICE" \
    --wake-window "$WAKE_WINDOW" \
    --poll-window "$POLL_WINDOW" \
    --round-interval "$ROUND_INTERVAL" \
    --inventory-interval "$INVENTORY_INTERVAL" \
    --gateway-container "${project}-remote-gateway-1" \
    --stats-file "$stats_file" \
    --report-out "$report_file" || rc=$?

  stop_current_tier

  echo "==> Tier ${tier} artifacts (private, outside Git):"
  echo "    Report: ${report_file}"
  echo "    Stats:  ${stats_file}"
  return "$rc"
}

for tier in "${TIERS[@]}"; do
  run_tier "$tier"
done

echo ""
echo "==> All requested D-053 tiers PASSED (${TIERS[*]})."
