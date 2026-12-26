#!/usr/bin/env bash
# One-command isolated Docker test lab launcher for Fleet Platform.
#
# Safety invariants:
# - Never edits upstream/fleet.
# - Never runs `docker compose down -v` or deletes volumes.
# - Keeps all generated secrets, TLS keys, and DB init files outside Git (0700).
# - Runs Fleet with TLS enabled by default so RFC 9421 signing, Trusted Enrollment,
#   and Wake WebSocket work identically behind any HTTPS reverse proxy or tunnel.

set -euo pipefail
umask 077

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="${REPO_ROOT}/tests/integration/compose.yaml"
PROJECT="${LAB_PROJECT:-fleet-platform-integration}"

MYSQL_IMAGE="mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00"
REDIS_IMAGE="redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe"
BASE_IMAGE="node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623"
GATEWAY_IMAGE="fleet-platform-gateway:lab"

LAB_DIR="${LAB_DIR:-$HOME/.local/state/fleet-integration}"
FLEET_IMAGE="${LAB_FLEET_IMAGE:-}"
DPC_APK="${LAB_DPC_APK:-}"
PORT="${LAB_FLEET_PORT:-19184}"
SERVER_URL="${LAB_DPC_SERVER_URL:-}"
CUSTOM_MAX_CONNS="${LAB_CUSTOM_MAX_OPEN_CONNS:-16}"
ENABLE_TLS="true"
DISABLE_LEGACY="false"
REQUIRE_KEYSTORE="true"
DEV_LICENSE="false"
LICENSE_KEY_FILE=""
DISABLE_VULNS="false"
PULL_PINNED="true"
COMMAND="up"

usage() {
  cat <<'EOF'
Usage: ./scripts/docker-test-lab.sh [up|status|stop|logs|checks|inspect-devices|sync-software] [options]

Commands:
  up               Prepare secrets/TLS, build Remote Gateway, migrate DBs, start all 4
                   services (mysql, redis, remote-gateway, fleet), and verify health.
  status           Show container status and check Fleet healthz.
  inspect-devices  Read-only MySQL summary of active hosts' auth mode (KEYSTORE vs LEGACY),
                   active key versions, and recent RFC 9421 nonces (prints zero secrets).
  sync-software    Run Fleet's built-in software inventory aggregation & Android OSV/CVE
                   vulnerability processor immediately and print updated counts.
  stop             Stop containers safely without touching volumes (never runs down -v).
  logs             Tail Compose logs (optional service name as trailing argument).
  checks           Run offline Go unit tests, vet, and module boundary checks.

Options:
  --project <name>             Docker Compose project name
                               (default: fleet-platform-integration)
  --lab-dir <path>             Private state directory outside Git
                               (default: $HOME/.local/state/fleet-integration)
  --fleet-image <ref>          Verified local Fleet Docker image tag/ID
                               (auto-detected if already in .env or local Docker)
  --dpc-apk <path>             Verified local DPC APK path
                               (auto-detected under artifacts/android/ if present)
  --port <port>                Loopback port on 127.0.0.1 (default: 19184)
  --server-url <url>           External HTTPS URL for DPC settings (optional)
  --custom-max-conns <n>       FLEET_CUSTOM_MAX_OPEN_CONNS (2..64, default: 16)
  --require-keystore           Require RFC 9421 Keystore proof on /enroll (default when TLS on)
  --allow-legacy-enrollment    Allow older v151-v154 static-secret /enroll requests
  --disable-legacy             Disable /bootstrap and /enroll completely (Trusted Enrollment only)
  --disable-vulns              Disable Fleet software-inventory aggregation & vulnerability cron
  --dev-license                Run official Fleet `serve --dev_license` (lab-only,
                               matches tests/integration/run_p403.py; never production)
  --license-key-file <p>       Load a valid Fleet license key from a private file
  --http-only                  Run Fleet without TLS (disables RFC 9421 and Wake)
  --no-pull                    Do not pull missing pinned digest base images
  -h, --help                   Show this help text
EOF
}

LOG_SERVICE=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    up|status|stop|logs|checks|inspect-devices|sync-software) COMMAND="$1"; shift ;;
    --project) PROJECT="$2"; shift 2 ;;
    --lab-dir) LAB_DIR="$2"; shift 2 ;;
    --fleet-image) FLEET_IMAGE="$2"; shift 2 ;;
    --dpc-apk) DPC_APK="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --server-url) SERVER_URL="$2"; shift 2 ;;
    --custom-max-conns) CUSTOM_MAX_CONNS="$2"; shift 2 ;;
    --require-keystore) REQUIRE_KEYSTORE="true"; shift ;;
    --allow-legacy-enrollment) REQUIRE_KEYSTORE="false"; shift ;;
    --disable-legacy) DISABLE_LEGACY="true"; shift ;;
    --disable-vulns) DISABLE_VULNS="true"; shift ;;
    --dev-license) DEV_LICENSE="true"; shift ;;
    --license-key-file) LICENSE_KEY_FILE="$2"; shift 2 ;;
    --http-only) ENABLE_TLS="false"; REQUIRE_KEYSTORE="false"; shift ;;
    --no-pull) PULL_PINNED="false"; shift ;;
    -h|--help) usage; exit 0 ;;
    *)
      if [[ "$COMMAND" == "logs" && -z "$LOG_SERVICE" ]]; then
        LOG_SERVICE="$1"; shift
      else
        echo "Unknown argument: $1" >&2
        usage >&2
        exit 2
      fi
      ;;
  esac
done

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || {
    echo "ERROR: required command '$1' is not installed or not on PATH." >&2
    exit 1
  }
}

set_env_var() {
  local file="$1" key="$2" val="$3"
  python3 - "$file" "$key" "$val" <<'PY'
import sys
from pathlib import Path

path, key, val = Path(sys.argv[1]), sys.argv[2], sys.argv[3]
lines = path.read_text().splitlines() if path.exists() else []
out = []
replaced = False
for line in lines:
    if line.startswith(key + "="):
        out.append(f"{key}={val}")
        replaced = True
    else:
        out.append(line)
if not replaced:
    out.append(f"{key}={val}")
path.write_text("\n".join(out) + "\n")
PY
  chmod 600 "$file"
}

get_env_var() {
  local file="$1" key="$2"
  [[ -f "$file" ]] || return 0
  awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$file"
}

compose_cmd() {
  local extra=()
  if [[ -f "${LAB_DIR}/dev-license.yaml" ]]; then
    extra+=(-f "${LAB_DIR}/dev-license.yaml")
  fi
  docker --context default compose -p "$PROJECT" \
    --env-file "${LAB_DIR}/.env" \
    -f "$COMPOSE_FILE" "${extra[@]}" "$@"
}

run_checks() {
  echo "==> Running offline backend checks (go vet, go test, boundary check)"
  (cd "${REPO_ROOT}/custom/backend" && go vet ./... && go test -count=1 ./...)
  python3 "${REPO_ROOT}/scripts/check-boundaries.py"
  echo "==> Offline checks passed."
}

ensure_pinned_image() {
  local img="$1"
  if docker --context default image inspect "$img" >/dev/null 2>&1; then
    return 0
  fi
  if [[ "$PULL_PINNED" != "true" ]]; then
    echo "ERROR: required pinned image not present locally (--no-pull set): $img" >&2
    exit 1
  fi
  echo "==> Pulling pinned image: $img"
  docker --context default pull "$img"
}

build_gateway_image() {
  echo "==> Building standalone Remote Gateway image (${GATEWAY_IMAGE})"
  local stage
  stage="$(mktemp -d)"
  trap 'rm -rf "$stage"' RETURN
  (
    cd "${REPO_ROOT}/custom/services/remote-gateway"
    CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o "${stage}/remote-gateway" .
  )
  local sha
  sha="$(sha256sum "${stage}/remote-gateway" | awk '{print $1}')"
  docker --context default build \
    -f "${REPO_ROOT}/tests/integration/Dockerfile.gateway" \
    --build-arg "GATEWAY_BINARY_SHA256=${sha}" \
    -t "$GATEWAY_IMAGE" \
    "$stage"
  echo "==> Built ${GATEWAY_IMAGE} (binary sha256: ${sha:0:16}...)"
}

generate_lab_tls() {
  local tls_dir="${LAB_DIR}/tls"
  mkdir -p -m 700 "$tls_dir"

  if [[ ! -f "${tls_dir}/ca.crt" || ! -f "${tls_dir}/ca.key" ]]; then
    echo "==> Generating private lab CA in ${tls_dir}"
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
      -nodes -days 365 \
      -subj "/CN=Fleet Platform Integration Lab CA" \
      -keyout "${tls_dir}/ca.key" -out "${tls_dir}/ca.crt" 2>/dev/null
    chmod 600 "${tls_dir}/ca.key"
    chmod 644 "${tls_dir}/ca.crt"
  fi

  if [[ ! -f "${tls_dir}/fleet.crt" || ! -f "${tls_dir}/fleet.key" ]]; then
    echo "==> Generating Fleet lab TLS certificate (localhost / 127.0.0.1)"
    local ext="${tls_dir}/fleet.ext"
    cat >"$ext" <<'EOF'
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:localhost,IP:127.0.0.1
EOF
    openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
      -subj "/CN=localhost" \
      -keyout "${tls_dir}/fleet.key" -out "${tls_dir}/fleet.csr" 2>/dev/null
    openssl x509 -req -in "${tls_dir}/fleet.csr" \
      -CA "${tls_dir}/ca.crt" -CAkey "${tls_dir}/ca.key" -CAcreateserial \
      -out "${tls_dir}/fleet.crt" -days 90 -sha256 -extfile "$ext" 2>/dev/null
    rm -f "${tls_dir}/fleet.csr" "$ext"
    # Non-root container user (UID 1000) reads mounted cert/key inside private 0700 dir.
    chmod 644 "${tls_dir}/fleet.crt" "${tls_dir}/fleet.key"
  fi

  if [[ ! -f "${tls_dir}/wake.crt" || ! -f "${tls_dir}/wake.key" ]]; then
    echo "==> Generating private Remote Gateway TLS certificate (DNS:remote-gateway)"
    local ext="${tls_dir}/wake.ext"
    cat >"$ext" <<'EOF'
basicConstraints=CA:FALSE
keyUsage=digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:remote-gateway,DNS:localhost,IP:127.0.0.1
EOF
    openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
      -subj "/CN=remote-gateway" \
      -keyout "${tls_dir}/wake.key" -out "${tls_dir}/wake.csr" 2>/dev/null
    openssl x509 -req -in "${tls_dir}/wake.csr" \
      -CA "${tls_dir}/ca.crt" -CAkey "${tls_dir}/ca.key" -CAcreateserial \
      -out "${tls_dir}/wake.crt" -days 90 -sha256 -extfile "$ext" 2>/dev/null
    rm -f "${tls_dir}/wake.csr" "$ext"
    chmod 644 "${tls_dir}/wake.crt" "${tls_dir}/wake.key"
  fi
}

autodetect_apk() {
  if [[ -n "$DPC_APK" ]]; then return 0; fi
  local existing
  existing="$(get_env_var "${LAB_DIR}/.env" LAB_DPC_APK)"
  if [[ -n "$existing" && -f "$existing" ]]; then
    DPC_APK="$existing"
    return 0
  fi
  for candidate in \
    "${REPO_ROOT}"/artifacts/android/156/*.apk \
    "${REPO_ROOT}"/artifacts/android/155/*.apk \
    "${REPO_ROOT}"/artifacts/android/154/*.apk \
    "${REPO_ROOT}/artifacts/android/153/fleet-dpc-153-local.apk" \
    "${REPO_ROOT}"/artifacts/android/153/*.apk \
    "${REPO_ROOT}"/artifacts/android/152/*.apk; do
    if [[ -f "$candidate" ]]; then
      DPC_APK="$candidate"
      return 0
    fi
  done
  echo "ERROR: DPC APK not found. Pass --dpc-apk /path/to/fleet-dpc.apk" >&2
  exit 1
}

autodetect_fleet_image() {
  if [[ -n "$FLEET_IMAGE" ]]; then return 0; fi
  local existing
  existing="$(get_env_var "${LAB_DIR}/.env" LAB_FLEET_IMAGE)"
  if [[ -n "$existing" ]] && docker --context default image inspect "$existing" >/dev/null 2>&1; then
    FLEET_IMAGE="$existing"
    return 0
  fi
  local found
  found="$(docker --context default images --format '{{.Repository}}:{{.Tag}}' | grep -E '^fleet-platform' | grep -v 'gateway' | head -n 1 || true)"
  if [[ -n "$found" ]]; then
    FLEET_IMAGE="$found"
    return 0
  fi
  echo "ERROR: No local Fleet candidate Docker image found." >&2
  echo "Build one first with tests/integration/candidate.py or pass --fleet-image <image>." >&2
  exit 1
}

wait_for_fleet() {
  local scheme="https"
  local curl_flags=(--silent --show-error --fail --cacert "${LAB_DIR}/tls/ca.crt")
  if [[ "$ENABLE_TLS" != "true" ]]; then
    scheme="http"
    curl_flags=(--silent --show-error --fail)
  fi
  local url="${scheme}://127.0.0.1:${PORT}/healthz"
  echo "==> Waiting for Fleet healthz at ${url}"
  for _ in $(seq 1 45); do
    if curl "${curl_flags[@]}" "$url" >/dev/null 2>&1; then
      echo "==> Fleet is healthy at ${url}"
      return 0
    fi
    sleep 2
  done
  echo "ERROR: Fleet did not become healthy within 90s. Check logs with: $0 logs fleet" >&2
  return 1
}

case "$COMMAND" in
  checks)
    require_cmd go
    require_cmd python3
    run_checks
    exit 0
    ;;
  inspect-devices)
    require_cmd docker
    [[ -f "${LAB_DIR}/.env" ]] || { echo "Lab not initialized at ${LAB_DIR}" >&2; exit 1; }
    compose_cmd exec -T mysql sh -ec \
      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -t fleet_custom -e "
        SELECT
          r.host_id,
          r.state,
          e.management_mode,
          CASE
            WHEN r.state <> \"active\" THEN UPPER(r.state)
            WHEN e.secret_digest IS NULL AND EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.operation_id = r.operation_id AND k.revoked_at IS NULL) THEN \"KEYSTORE (RFC 9421 - NO secret SENT)\"
            WHEN e.secret_digest IS NOT NULL AND EXISTS (SELECT 1 FROM device_signing_keys k WHERE k.operation_id = r.operation_id AND k.revoked_at IS NULL) THEN \"HYBRID (KEYSTORE + LEGACY)\"
            WHEN e.secret_digest IS NOT NULL THEN \"LEGACY (secret in body)\"
            ELSE \"NO ACTIVE CREDENTIAL\"
          END AS auth_mode,
          (SELECT MAX(k.key_version) FROM device_signing_keys k WHERE k.operation_id = r.operation_id AND k.revoked_at IS NULL) AS active_key_version,
          (SELECT COUNT(*) FROM device_request_replays rp JOIN device_signing_keys k USING (key_id) WHERE k.operation_id = r.operation_id) AS recent_signed_nonces,
          dr.last_seen_at
        FROM reservations r
        JOIN enrollment e USING (operation_id)
        LEFT JOIN device_reports dr USING (operation_id)
        ORDER BY r.host_id;
      "'
    exit 0
    ;;
  sync-software)
    require_cmd docker
    [[ -f "${LAB_DIR}/.env" ]] || { echo "Lab not initialized at ${LAB_DIR}" >&2; exit 1; }
    echo "==> Running Fleet software inventory aggregation & Android OSV/CVE vulnerability processor..."
    vuln_args=(vuln_processing)
    [[ -f "${LAB_DIR}/dev-license.yaml" ]] && vuln_args+=(--dev_license)
    compose_cmd exec -T fleet /usr/local/bin/fleet "${vuln_args[@]}" </dev/null
    echo "==> Updated fleet_core software & vulnerability counts:"
    compose_cmd exec -T mysql sh -ec \
      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -t fleet_core -e "
        SELECT
          (SELECT COUNT(*) FROM host_software) AS host_software_rows,
          (SELECT COUNT(*) FROM software_titles) AS software_titles,
          (SELECT COUNT(*) FROM software_titles_host_counts) AS inventory_counts,
          (SELECT COUNT(*) FROM operating_system_vulnerabilities) AS os_vulns,
          (SELECT COUNT(*) FROM software_cve) AS software_cves;
      "'
    exit 0
    ;;
  stop)
    require_cmd docker
    [[ -f "${LAB_DIR}/.env" ]] || { echo "Lab not initialized at ${LAB_DIR}" >&2; exit 1; }
    echo "==> Stopping integration lab containers (volumes preserved)"
    compose_cmd --profile gateway stop
    exit 0
    ;;
  logs)
    require_cmd docker
    [[ -f "${LAB_DIR}/.env" ]] || { echo "Lab not initialized at ${LAB_DIR}" >&2; exit 1; }
    if [[ -n "$LOG_SERVICE" ]]; then
      compose_cmd --profile gateway logs -f --tail=100 "$LOG_SERVICE"
    else
      compose_cmd --profile gateway logs -f --tail=50
    fi
    exit 0
    ;;
  status)
    require_cmd docker
    require_cmd curl
    [[ -f "${LAB_DIR}/.env" ]] || { echo "Lab not initialized at ${LAB_DIR}" >&2; exit 1; }
    compose_cmd --profile gateway ps
    tls_val="$(get_env_var "${LAB_DIR}/.env" LAB_FLEET_TLS)"
    port_val="$(get_env_var "${LAB_DIR}/.env" LAB_FLEET_PORT)"
    port_val="${port_val:-19184}"
    if [[ "$tls_val" == "true" ]]; then
      curl -sf --cacert "${LAB_DIR}/tls/ca.crt" "https://127.0.0.1:${port_val}/healthz" >/dev/null &&
        echo "Fleet HTTPS healthz: OK (https://127.0.0.1:${port_val})" ||
        echo "Fleet HTTPS healthz: UNREACHABLE"
    else
      curl -sf "http://127.0.0.1:${port_val}/healthz" >/dev/null &&
        echo "Fleet HTTP healthz: OK (http://127.0.0.1:${port_val})" ||
        echo "Fleet HTTP healthz: UNREACHABLE"
    fi
    exit 0
    ;;
  up)
    require_cmd docker
    require_cmd python3
    require_cmd go
    require_cmd openssl
    require_cmd curl

    autodetect_apk
    autodetect_fleet_image
    ensure_pinned_image "$BASE_IMAGE"
    ensure_pinned_image "$MYSQL_IMAGE"
    ensure_pinned_image "$REDIS_IMAGE"
    build_gateway_image

    if [[ ! -f "${LAB_DIR}/.env" ]]; then
      echo "==> Initializing private lab directory at ${LAB_DIR}"
      init_args=("$LAB_DIR" --fleet-image "$FLEET_IMAGE" --dpc-apk "$DPC_APK" --port "$PORT")
      if [[ -n "$SERVER_URL" ]]; then
        init_args+=(--server-url "$SERVER_URL")
      fi
      python3 "${REPO_ROOT}/tests/integration/init.py" "${init_args[@]}"
    else
      echo "==> Reusing existing private lab directory at ${LAB_DIR} (preserving secrets and volumes)"
      set_env_var "${LAB_DIR}/.env" LAB_FLEET_IMAGE "$FLEET_IMAGE"
      set_env_var "${LAB_DIR}/.env" LAB_DPC_APK "$(realpath "$DPC_APK")"
      set_env_var "${LAB_DIR}/.env" LAB_FLEET_PORT "$PORT"
      if [[ -n "$SERVER_URL" ]]; then
        set_env_var "${LAB_DIR}/.env" LAB_DPC_SERVER_URL "$SERVER_URL"
      fi
    fi

    generate_lab_tls

    wake_token="$(get_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_TOKEN)"
    if [[ -z "$wake_token" ]]; then
      wake_token="$(openssl rand -hex 32)"
    fi

    set_env_var "${LAB_DIR}/.env" LAB_FLEET_TLS "$ENABLE_TLS"
    set_env_var "${LAB_DIR}/.env" LAB_SERVER_CERT "${LAB_DIR}/tls/fleet.crt"
    set_env_var "${LAB_DIR}/.env" LAB_SERVER_KEY "${LAB_DIR}/tls/fleet.key"
    set_env_var "${LAB_DIR}/.env" LAB_GATEWAY_IMAGE "$GATEWAY_IMAGE"
    set_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_URL "https://remote-gateway:8443"
    set_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_TOKEN "$wake_token"
    set_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_CA "${LAB_DIR}/tls/ca.crt"
    set_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_CERT "${LAB_DIR}/tls/wake.crt"
    set_env_var "${LAB_DIR}/.env" LAB_WAKE_GATEWAY_KEY "${LAB_DIR}/tls/wake.key"
    mkdir -p "${LAB_DIR}/apps" "${LAB_DIR}/vuln-db"
    chmod 777 "${LAB_DIR}/apps" "${LAB_DIR}/vuln-db"

    set_env_var "${LAB_DIR}/.env" LAB_DPC_APPS_DIR "${LAB_DIR}/apps"
    set_env_var "${LAB_DIR}/.env" LAB_VULN_DB_DIR "${LAB_DIR}/vuln-db"
    set_env_var "${LAB_DIR}/.env" LAB_VULNERABILITIES_DISABLE_SCHEDULE "$DISABLE_VULNS"
    set_env_var "${LAB_DIR}/.env" LAB_VULNERABILITIES_PERIODICITY "15m"
    set_env_var "${LAB_DIR}/.env" LAB_DPC_ENABLE_KEY_ROTATION "true"
    set_env_var "${LAB_DIR}/.env" LAB_DPC_DISABLE_LEGACY_ENROLLMENT "$DISABLE_LEGACY"
    set_env_var "${LAB_DIR}/.env" LAB_DPC_REQUIRE_KEYSTORE_ENROLLMENT "$REQUIRE_KEYSTORE"
    set_env_var "${LAB_DIR}/.env" LAB_CUSTOM_MAX_OPEN_CONNS "$CUSTOM_MAX_CONNS"

    if [[ -n "$LICENSE_KEY_FILE" ]]; then
      [[ -f "$LICENSE_KEY_FILE" ]] || { echo "ERROR: license key file not found: $LICENSE_KEY_FILE" >&2; exit 1; }
      license_val="$(tr -d '\r\n' < "$LICENSE_KEY_FILE")"
      set_env_var "${LAB_DIR}/.env" LAB_LICENSE_KEY "$license_val"
      rm -f "${LAB_DIR}/dev-license.yaml"
    elif [[ "$DEV_LICENSE" == "true" ]]; then
      echo "==> Enabling official Fleet lab-only --dev_license flag (never for production)"
      cat >"${LAB_DIR}/dev-license.yaml" <<'YAML'
services:
  fleet:
    command: [serve, --dev_license]
YAML
      chmod 600 "${LAB_DIR}/dev-license.yaml"
    else
      rm -f "${LAB_DIR}/dev-license.yaml"
    fi

    echo "==> Preparing Fleet Core and Custom databases (migrations + least-privilege grants)"
    python3 "${REPO_ROOT}/tests/integration/prepare.py" "$LAB_DIR" --project "$PROJECT"

    echo "==> Starting all 4 services (mysql, redis, remote-gateway, fleet)"
    compose_cmd --profile gateway up -d --wait mysql redis remote-gateway fleet

    wait_for_fleet

    scheme="$([[ "$ENABLE_TLS" == "true" ]] && echo https || echo http)"
    license_mode="free (stock Fleet default)"
    if [[ -n "$LICENSE_KEY_FILE" ]]; then
      license_mode="licensed (from private key file)"
    elif [[ "$DEV_LICENSE" == "true" ]]; then
      license_mode="development-premium (official Fleet --dev_license, lab-only)"
    fi
    vuln_mode="$([[ "$DISABLE_VULNS" == "true" ]] && echo disabled || echo 'enabled (every 15m -> Software Inventory & Vulnerabilities)')"
    cat <<EOF

====================================================================
Fleet Platform Docker Test Lab is READY
====================================================================
  Fleet URL (loopback):  ${scheme}://127.0.0.1:${PORT}
  Lab state directory:   ${LAB_DIR}
  Lab CA certificate:    ${LAB_DIR}/tls/ca.crt
  Fleet image:           ${FLEET_IMAGE}
  Gateway image:         ${GATEWAY_IMAGE}
  DPC APK:               ${DPC_APK}
  TLS enabled:           ${ENABLE_TLS}
  License mode:          ${license_mode}
  Keystore enroll req:   ${REQUIRE_KEYSTORE}
  Legacy enrollment off: ${DISABLE_LEGACY}
  Software/Vuln cron:    ${vuln_mode}

Notes:
  - MySQL and Redis remain internal-only (never exposed on host ports).
  - If using an HTTPS test tunnel/proxy, forward to ${scheme}://127.0.0.1:${PORT}
    so Fleet receives TLS (r.TLS != nil) for RFC 9421 signing & Wake.
  - Inspect device auth mode:           ./scripts/docker-test-lab.sh inspect-devices
  - Stop cleanly without deleting data: ./scripts/docker-test-lab.sh stop
  - Check status:                       ./scripts/docker-test-lab.sh status
====================================================================
EOF
    ;;
esac
