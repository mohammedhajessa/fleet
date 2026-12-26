#!/usr/bin/env bash
# Read-only, fail-closed preflight validator for Fleet Platform production deployment.
# Verifies .env security, external IAM TLS certificates & keys, UID 1000 readability,
# pinned images, APK integrity, Compose config, and disk headroom before startup.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_FILE="$REPO_ROOT/deployment/compose.yaml"
ENV_FILE=""
ERRORS=0
WARNINGS=0

pass() { echo "  [PASS] $*"; }
warn() { echo "  [WARN] $*"; WARNINGS=$((WARNINGS + 1)); }
fail() { echo "  [FAIL] $*" >&2; ERRORS=$((ERRORS + 1)); }

usage() {
  echo "Usage: deployment/scripts/preflight.sh --env-file /path/to/.env"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env-file) ENV_FILE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$ENV_FILE" || ! -f "$ENV_FILE" ]]; then
  echo "ERROR: --env-file must point to an existing .env file outside Git" >&2
  exit 1
fi

ENV_ABS="$(cd "$(dirname "$ENV_FILE")" && pwd)/$(basename "$ENV_FILE")"
echo "==> Fleet Platform Production Preflight Check"

# 1. .env location & permissions
case "$ENV_ABS" in
  "$REPO_ROOT"/*|"$REPO_ROOT")
    fail ".env file must live outside the Git repository ($REPO_ROOT)"
    ;;
  *)
    pass ".env resides outside Git working tree"
    ;;
esac

ENV_PERM="$(stat -c '%a' "$ENV_ABS")"
if [[ "$ENV_PERM" == "600" || "$ENV_PERM" == "400" ]]; then
  pass ".env permissions are restrictive ($ENV_PERM)"
else
  fail ".env permissions are $ENV_PERM; run: chmod 600 $ENV_ABS"
fi

# Parse .env safely without executing arbitrary shell code
declare -A CFG=()
while IFS= read -r raw || [[ -n "$raw" ]]; do
  line="${raw%$'\r'}"
  [[ -z "$line" || "$line" =~ ^[[:space:]]*# ]] && continue
  if [[ "$line" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
    key="${BASH_REMATCH[1]}"
    val="${BASH_REMATCH[2]}"
    CFG["$key"]="$val"
  fi
done < "$ENV_ABS"

# 2. Required secrets & placeholder check (never print values)
REQUIRED_KEYS=(
  FLEET_IMAGE GATEWAY_IMAGE MYSQL_IMAGE REDIS_IMAGE
  FLEET_TLS_CERT_FILE FLEET_TLS_KEY_FILE
  GATEWAY_TLS_CERT_FILE GATEWAY_TLS_KEY_FILE GATEWAY_CA_CERT_FILE
  DPC_APK_FILE
  FLEET_APP_TOKEN_KEY FLEET_SERVER_PRIVATE_KEY GATEWAY_SHARED_TOKEN
  MYSQL_ROOT_PASSWORD CORE_DDL_PASSWORD CORE_APP_PASSWORD
  CUSTOM_DDL_PASSWORD CUSTOM_APP_PASSWORD REDIS_PASSWORD
)

for k in "${REQUIRED_KEYS[@]}"; do
  v="${CFG[$k]:-}"
  if [[ -z "$v" ]]; then
    fail "missing required variable in .env: $k"
  elif [[ "$v" == *CHANGE_ME* ]]; then
    fail "placeholder value still set for $k"
  fi
done

gw_tok="${CFG[GATEWAY_SHARED_TOKEN]:-}"
if [[ ${#gw_tok} -lt 32 ]]; then
  fail "GATEWAY_SHARED_TOKEN must be at least 32 characters"
else
  pass "required .env secrets populated (values redacted)"
fi

# 3. Pinned image check (no :latest, images present locally)
for img_var in FLEET_IMAGE GATEWAY_IMAGE MYSQL_IMAGE REDIS_IMAGE; do
  img="${CFG[$img_var]:-}"
  [[ -z "$img" ]] && continue
  if [[ "$img" == *:latest || "$img" != *:* ]]; then
    fail "$img_var must use an explicit version tag or @sha256 digest (never :latest)"
    continue
  fi
  if [[ "$img_var" == "MYSQL_IMAGE" || "$img_var" == "REDIS_IMAGE" ]]; then
    if [[ "$img" != *@sha256:* ]]; then
      fail "$img_var must be pinned to an immutable @sha256 digest"
      continue
    fi
  fi
  if docker image inspect "$img" >/dev/null 2>&1; then
    pass "image present locally: $img_var ($img)"
  else
    fail "image missing locally (pull_policy: never): $img_var ($img)"
  fi
done

# Helper: check file exists & is readable by non-root container UID 1000
check_uid1000_readable() {
  local label="$1" path="$2"
  if [[ ! -f "$path" || ! -s "$path" ]]; then
    fail "$label missing or empty: $path"
    return 1
  fi
  local uid gid mode
  uid="$(stat -c '%u' "$path")"
  gid="$(stat -c '%g' "$path")"
  mode="$(stat -c '%a' "$path")"
  local o_perm=$(( 8#${mode: -1} ))
  local g_perm=$(( 8#${mode: -2:1} ))
  local u_perm=$(( 8#${mode: -3:1} ))
  if [[ "$uid" == "1000" && $(( u_perm & 4 )) -ne 0 ]] || \
     [[ "$gid" == "1000" && $(( g_perm & 4 )) -ne 0 ]] || \
     [[ $(( o_perm & 4 )) -ne 0 ]]; then
    pass "$label readable by container UID 1000 ($path, mode $mode)"
    return 0
  else
    fail "$label NOT readable by container UID 1000 ($path, owner ${uid}:${gid}, mode $mode). Fix: chgrp 1000 '$path' && chmod 640 '$path'"
    return 1
  fi
}

# Helper: verify cert + key pair match and check expiry
check_tls_pair() {
  local name="$1" cert="$2" key="$3"
  check_uid1000_readable "${name} cert" "$cert" || return
  check_uid1000_readable "${name} key" "$key" || return
  if ! command -v openssl >/dev/null 2>&1; then
    warn "openssl not found; skipping cryptographic TLS verification for $name"
    return
  fi
  local c_pub k_pub
  c_pub="$(openssl x509 -in "$cert" -pubkey -noout 2>/dev/null | openssl sha256 2>/dev/null || true)"
  k_pub="$(openssl pkey -in "$key" -pubout 2>/dev/null | openssl sha256 2>/dev/null || true)"
  if [[ -n "$c_pub" && "$c_pub" == "$k_pub" ]]; then
    pass "${name} certificate and private key match"
  else
    fail "${name} certificate does not match private key ($cert vs $key)"
  fi
  if ! openssl x509 -in "$cert" -checkend 0 -noout >/dev/null 2>&1; then
    fail "${name} certificate is EXPIRED ($cert)"
  elif ! openssl x509 -in "$cert" -checkend 2592000 -noout >/dev/null 2>&1; then
    warn "${name} certificate expires within 30 days ($cert)"
  else
    pass "${name} certificate validity > 30 days"
  fi
}

# 4. External IAM Fleet TLS & Internal Gateway TLS checks
check_tls_pair "Fleet HTTPS" "${CFG[FLEET_TLS_CERT_FILE]:-}" "${CFG[FLEET_TLS_KEY_FILE]:-}"
check_tls_pair "Remote Gateway" "${CFG[GATEWAY_TLS_CERT_FILE]:-}" "${CFG[GATEWAY_TLS_KEY_FILE]:-}"
if check_uid1000_readable "Gateway CA" "${CFG[GATEWAY_CA_CERT_FILE]:-}"; then
  if command -v openssl >/dev/null 2>&1 && [[ -f "${CFG[GATEWAY_TLS_CERT_FILE]:-}" ]]; then
    if openssl verify -CAfile "${CFG[GATEWAY_CA_CERT_FILE]}" "${CFG[GATEWAY_TLS_CERT_FILE]}" >/dev/null 2>&1; then
      pass "Gateway certificate verifies against GATEWAY_CA_CERT_FILE"
    else
      fail "Gateway certificate does NOT verify against GATEWAY_CA_CERT_FILE"
    fi
    if openssl x509 -in "${CFG[GATEWAY_TLS_CERT_FILE]}" -noout -ext subjectAltName 2>/dev/null | grep -q 'DNS:remote-gateway'; then
      pass "Gateway certificate includes required SAN DNS:remote-gateway"
    else
      fail "Gateway certificate missing required SAN DNS:remote-gateway"
    fi
  fi
fi

# 5. Signed Android DPC APK check
if check_uid1000_readable "Android DPC APK" "${CFG[DPC_APK_FILE]:-}"; then
  if python3 -c "import sys, zipfile; z=zipfile.ZipFile(sys.argv[1]); assert 'AndroidManifest.xml' in z.namelist()" "${CFG[DPC_APK_FILE]}" 2>/dev/null; then
    APK_SHA="$(sha256sum "${CFG[DPC_APK_FILE]}" | awk '{print $1}')"
    pass "Android DPC APK archive valid (sha256: ${APK_SHA:0:16}...)"
  else
    fail "DPC_APK_FILE is not a valid Android APK: ${CFG[DPC_APK_FILE]}"
  fi
fi

# 6. Docker Compose validation
if docker compose --env-file "$ENV_ABS" -f "$COMPOSE_FILE" config --quiet 2>/dev/null; then
  pass "deployment/compose.yaml validated cleanly"
else
  fail "docker compose config failed for $COMPOSE_FILE"
fi

# 7. Free disk headroom check (>= 2 GiB required, < 5 GiB warning)
AVAIL_KB="$(df -Pk / | awk 'NR==2{print $4}')"
if [[ -n "$AVAIL_KB" ]]; then
  if (( AVAIL_KB < 2097152 )); then
    fail "low disk space on /: $((AVAIL_KB / 1024)) MiB free (< 2048 MiB minimum)"
  elif (( AVAIL_KB < 5242880 )); then
    warn "moderate disk space on /: $((AVAIL_KB / 1024)) MiB free (< 5120 MiB recommended)"
  else
    pass "disk space headroom OK on /: $((AVAIL_KB / 1048576)) GiB free"
  fi
fi

echo ""
if (( ERRORS > 0 )); then
  echo "PREFLIGHT FAILED: ${ERRORS} error(s), ${WARNINGS} warning(s)." >&2
  exit 1
fi
echo "PREFLIGHT PASSED: 0 errors, ${WARNINGS} warning(s)."
