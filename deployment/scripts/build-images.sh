#!/usr/bin/env bash
# Reproducible production image builder for Fleet Platform.
# Builds fleet-platform:<release> and fleet-platform-gateway:<release> from
# pinned official Fleet v4.96.0 + isolated custom modules. Never deploys.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEFAULT_FLEET_REV="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["commit"])' "$REPO_ROOT/tooling/composition.json")"
DEFAULT_FLEET_VER="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tag"].removeprefix("fleet-"))' "$REPO_ROOT/tooling/composition.json")"
DEFAULT_BASE_IMAGE="node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623"

RELEASE_ID=""
DPC_APK=""
DASHBOARD_SRC=""
GO_BIN="$(command -v go || true)"
GO_CACHE=""
FLEET_BINARY=""
FLEET_SOURCE="$REPO_ROOT/upstream/fleet"
FLEET_VERSION="$DEFAULT_FLEET_VER"
PINNED_FLEET_REV="$DEFAULT_FLEET_REV"
BASE_IMAGE="$DEFAULT_BASE_IMAGE"
OUT_DIR=""

usage() {
  cat <<'EOF'
Usage: deployment/scripts/build-images.sh --release <id> --out <dir> [options]

Required:
  --release <id>          Release tag (e.g. v4.96.0-rc1; never 'latest')
  --out <dir>             Private output directory outside Git for manifest/build artifacts

Build Fleet binary from source (default):
  --apk <path>            Verified signed Android DPC APK path
  --dashboard <dir>       Pre-populated Fleet frontend node_modules directory
  --go <path>             Go binary path (default: go on PATH)
  --go-cache <dir>        Go build/module cache directory
  --fleet-source <dir>    Official Fleet Git directory (default: upstream/fleet)
  --fleet-version <ver>   Official Fleet version (default: tooling/composition.json)
  --fleet-commit <sha>    Exact official Fleet commit SHA (default: tooling/composition.json)

Or package an already-built verified Fleet binary:
  --fleet-binary <path>   Pre-built Linux/amd64 Fleet binary from candidate.py

Optional:
  --base-image <ref>      Pinned Debian glibc base image with @sha256 digest
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --release) RELEASE_ID="$2"; shift 2 ;;
    --out) OUT_DIR="$2"; shift 2 ;;
    --apk) DPC_APK="$2"; shift 2 ;;
    --dashboard) DASHBOARD_SRC="$2"; shift 2 ;;
    --go) GO_BIN="$2"; shift 2 ;;
    --go-cache) GO_CACHE="$2"; shift 2 ;;
    --fleet-source) FLEET_SOURCE="$2"; shift 2 ;;
    --fleet-version) FLEET_VERSION="$2"; shift 2 ;;
    --fleet-commit) PINNED_FLEET_REV="$2"; shift 2 ;;
    --fleet-binary) FLEET_BINARY="$2"; shift 2 ;;
    --base-image) BASE_IMAGE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$RELEASE_ID" || "$RELEASE_ID" == "latest" ]]; then
  echo "ERROR: --release is required and must never be 'latest'" >&2
  exit 1
fi
if [[ ! "$RELEASE_ID" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$ ]]; then
  echo "ERROR: invalid --release format: $RELEASE_ID" >&2
  exit 1
fi
if [[ -z "$OUT_DIR" ]]; then
  echo "ERROR: --out <dir> is required" >&2
  exit 1
fi
if [[ "$BASE_IMAGE" != *@sha256:* ]]; then
  echo "ERROR: --base-image must be pinned with an immutable @sha256 digest" >&2
  exit 1
fi
if [[ -z "$GO_BIN" || ! -x "$GO_BIN" ]]; then
  echo "ERROR: Go binary not found; pass --go /path/to/go" >&2
  exit 1
fi

mkdir -p -m 700 "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"
case "$OUT_DIR" in
  "$REPO_ROOT"/*|"$REPO_ROOT")
    echo "ERROR: --out directory must be outside the Git repository ($REPO_ROOT)" >&2
    exit 1
    ;;
esac

# Verify boundary rules before building anything
python3 "$REPO_ROOT/scripts/check-boundaries.py"

STAGE="$(mktemp -d "${OUT_DIR}/stage.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/fleet" "$STAGE/gateway"

if [[ -n "$FLEET_BINARY" ]]; then
  if [[ ! -f "$FLEET_BINARY" ]]; then
    echo "ERROR: --fleet-binary not found: $FLEET_BINARY" >&2
    exit 1
  fi
  cp -f "$FLEET_BINARY" "$STAGE/fleet/fleet"
else
  if [[ -z "$DPC_APK" || ! -f "$DPC_APK" ]]; then
    echo "ERROR: --apk <path> is required when building Fleet from source" >&2
    exit 1
  fi
  if [[ -z "$DASHBOARD_SRC" || ! -d "$DASHBOARD_SRC/node_modules" ]]; then
    echo "ERROR: --dashboard <dir> containing node_modules is required when building Fleet from source" >&2
    exit 1
  fi
  if [[ -z "$GO_CACHE" || ! -d "$GO_CACHE" ]]; then
    echo "ERROR: --go-cache <dir> is required when building Fleet from source" >&2
    exit 1
  fi
  echo "==> Building Fleet Platform ${FLEET_VERSION} (${PINNED_FLEET_REV:0:12}) candidate binary..."
  python3 "$REPO_ROOT/tests/integration/candidate.py" "$STAGE/candidate" \
    --apk "$DPC_APK" \
    --fleet-source "$FLEET_SOURCE" \
    --fleet-version "$FLEET_VERSION" \
    --fleet-commit "$PINNED_FLEET_REV" \
    --dashboard "$DASHBOARD_SRC" \
    --go "$GO_BIN" \
    --cache "$GO_CACHE"
  cp -f "$STAGE/candidate/fleet" "$STAGE/fleet/fleet"
fi

echo "==> Building static fleet-healthcheck binary (CGO_ENABLED=0)..."
CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -trimpath -ldflags="-s -w" \
  -o "$STAGE/fleet/fleet-healthcheck" "$REPO_ROOT/deployment/docker/healthcheck.go"

echo "==> Building static remote-gateway binary (CGO_ENABLED=0)..."
(
  cd "$REPO_ROOT/custom/services/remote-gateway"
  CGO_ENABLED=0 GOOS=linux GOARCH=amd64 "$GO_BIN" build -trimpath -ldflags="-s -w" \
    -o "$STAGE/gateway/remote-gateway" .
)

FLEET_BIN_SHA="$(sha256sum "$STAGE/fleet/fleet" | awk '{print $1}')"
HC_BIN_SHA="$(sha256sum "$STAGE/fleet/fleet-healthcheck" | awk '{print $1}')"
GW_BIN_SHA="$(sha256sum "$STAGE/gateway/remote-gateway" | awk '{print $1}')"

FLEET_TAG="fleet-platform:${RELEASE_ID}"
GATEWAY_TAG="fleet-platform-gateway:${RELEASE_ID}"

echo "==> Building production Docker image ${FLEET_TAG}..."
docker build -f "$REPO_ROOT/deployment/docker/fleet.Dockerfile" \
  --build-arg "FLEET_BASE_IMAGE=${BASE_IMAGE}" \
  --build-arg "FLEET_REVISION=${PINNED_FLEET_REV}" \
  --build-arg "FLEET_RELEASE_ID=${RELEASE_ID}" \
  --build-arg "FLEET_BINARY_SHA256=${FLEET_BIN_SHA}" \
  --build-arg "FLEET_HEALTHCHECK_SHA256=${HC_BIN_SHA}" \
  -t "$FLEET_TAG" "$STAGE/fleet"

echo "==> Building production Docker image ${GATEWAY_TAG} (FROM scratch)..."
docker build -f "$REPO_ROOT/deployment/docker/remote-gateway.Dockerfile" \
  --build-arg "GATEWAY_RELEASE_ID=${RELEASE_ID}" \
  --build-arg "GATEWAY_BINARY_SHA256=${GW_BIN_SHA}" \
  -t "$GATEWAY_TAG" "$STAGE/gateway"

FLEET_IMG_ID="$(docker image inspect --format '{{.Id}}' "$FLEET_TAG")"
GATEWAY_IMG_ID="$(docker image inspect --format '{{.Id}}' "$GATEWAY_TAG")"
GIT_HEAD="$(git -C "$REPO_ROOT" rev-parse HEAD)"

cat > "$OUT_DIR/release-images.json" <<EOF
{
  "release_id": "${RELEASE_ID}",
  "built_at_utc": "$(date -u +%Y-%m-%dT%H:%M:%SZ)",
  "platform_commit": "${GIT_HEAD}",
  "official_fleet_revision": "${PINNED_FLEET_REV}",
  "fleet_image": {
    "tag": "${FLEET_TAG}",
    "image_id": "${FLEET_IMG_ID}",
    "base_image": "${BASE_IMAGE}",
    "binary_sha256": "${FLEET_BIN_SHA}",
    "healthcheck_sha256": "${HC_BIN_SHA}"
  },
  "gateway_image": {
    "tag": "${GATEWAY_TAG}",
    "image_id": "${GATEWAY_IMG_ID}",
    "base_image": "scratch",
    "binary_sha256": "${GW_BIN_SHA}"
  }
}
EOF
chmod 600 "$OUT_DIR/release-images.json"

echo ""
echo "===================================================================="
echo "Production images built successfully (NOT deployed):"
echo "  Fleet image:   ${FLEET_TAG} (${FLEET_IMG_ID})"
echo "  Gateway image: ${GATEWAY_TAG} (${GATEWAY_IMG_ID})"
echo "  Manifest:      ${OUT_DIR}/release-images.json"
echo "===================================================================="
