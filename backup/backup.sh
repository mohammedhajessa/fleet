#!/usr/bin/env bash
# Fleet Platform Consistent Recovery-Set Backup
# Captures outside Git:
#   - fleet_core.sql.gz       (consistent --single-transaction dump of Fleet DB)
#   - fleet_custom.sql.gz     (consistent --single-transaction dump of Custom DB)
#   - dpc_apps.tar.gz         (persistent uploaded APK catalog volume archive)
#   - dpc.apk                 (copy of active signed Android DPC APK if present)
#   - config-metadata.json    (redacted runtime config; NEVER writes secrets)
#   - release-manifest.yaml   (optional active release manifest copy)
#   - backup-manifest.json    (complete inventory + schema versions + digests)
#   - SHA256SUMS              (checksums of all recovery artifacts)
# Automatically runs backup/verify.sh before succeeding. Never touches Git.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$REPO_ROOT/deployment/compose.yaml"
ENV_FILE=""
OUT_ROOT=""
RELEASE_MANIFEST=""
LABEL=""
KEEP_COUNT=""

usage() {
  cat <<'EOF'
Usage: backup/backup.sh --env-file <path> --out <dir> [options]

Required:
  --env-file <path>           Private production .env file outside Git
  --out <dir>                 Backup destination root outside Git

Optional:
  --release-manifest <path>   Active release-manifest.yaml to bundle in recovery set
  --label <tag>               Optional alphanumeric label appended to backup directory name
  --keep <N>                  Retention count (>= 1); prunes older verified backups after new backup passes
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env-file) ENV_FILE="$2"; shift 2 ;;
    --out) OUT_ROOT="$2"; shift 2 ;;
    --release-manifest) RELEASE_MANIFEST="$2"; shift 2 ;;
    --label) LABEL="$2"; shift 2 ;;
    --keep) KEEP_COUNT="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$ENV_FILE" || ! -f "$ENV_FILE" ]]; then
  echo "ERROR: --env-file must point to an existing .env file" >&2
  exit 1
fi
if [[ -z "$OUT_ROOT" ]]; then
  echo "ERROR: --out <dir> is required" >&2
  exit 1
fi
if [[ -n "$LABEL" && ! "$LABEL" =~ ^[a-zA-Z0-9._-]{1,48}$ ]]; then
  echo "ERROR: invalid --label format: $LABEL" >&2
  exit 1
fi
if [[ -n "$KEEP_COUNT" ]]; then
  if [[ ! "$KEEP_COUNT" =~ ^[0-9]+$ ]] || [[ "$KEEP_COUNT" -lt 1 ]]; then
    echo "ERROR: --keep must be an integer >= 1 (never delete the only known-good backup)" >&2
    exit 1
  fi
fi
if [[ -n "$RELEASE_MANIFEST" && ! -f "$RELEASE_MANIFEST" ]]; then
  echo "ERROR: --release-manifest not found: $RELEASE_MANIFEST" >&2
  exit 1
fi

ENV_ABS="$(cd "$(dirname "$ENV_FILE")" && pwd)/$(basename "$ENV_FILE")"
mkdir -p -m 700 "$OUT_ROOT"
OUT_ABS="$(cd "$OUT_ROOT" && pwd)"

case "$OUT_ABS" in
  "$REPO_ROOT"/*|"$REPO_ROOT")
    echo "ERROR: backup destination must be outside the Git repository ($REPO_ROOT)" >&2
    exit 1
    ;;
esac

# Check disk space before starting (require at least 512 MiB free on target filesystem)
AVAIL_KB="$(df -Pk "$OUT_ABS" | awk 'NR==2 {print $4}')"
if [[ "$AVAIL_KB" -lt 524288 ]]; then
  echo "ERROR: insufficient disk space on backup target ($((AVAIL_KB / 1024)) MiB free < 512 MiB minimum)" >&2
  exit 1
fi

declare -A CFG=()
while IFS= read -r raw || [[ -n "$raw" ]]; do
  line="${raw%$'\r'}"
  [[ -z "$line" || "$line" =~ ^[[:space:]]*# || "$line" != *=* ]] && continue
  key="${line%%=*}"
  val="${line#*=}"
  key="${key#"${key%%[![:space:]]*}"}"
  key="${key%"${key##*[![:space:]]}"}"
  CFG["$key"]="$val"
done < "$ENV_ABS"

PROJECT="${CFG[COMPOSE_PROJECT_NAME]:-fleet-platform}"
MYSQL_ROOT_PWD="${CFG[MYSQL_ROOT_PASSWORD]:-}"
REDIS_IMG="${CFG[REDIS_IMAGE]:-redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe}"
if [[ -z "$MYSQL_ROOT_PWD" || "$MYSQL_ROOT_PWD" == *CHANGE_ME* ]]; then
  echo "ERROR: MYSQL_ROOT_PASSWORD missing or placeholder in $ENV_ABS" >&2
  exit 1
fi

STAMP="$(date -u +%Y%m%d-%H%M%SZ)"
BACKUP_NAME="backup-${STAMP}"
[[ -n "$LABEL" ]] && BACKUP_NAME="${BACKUP_NAME}-${LABEL}"
STAGE_DIR="${OUT_ABS}/.${BACKUP_NAME}.staging.$$"
FINAL_DIR="${OUT_ABS}/${BACKUP_NAME}"

cleanup_stage() {
  rm -rf "$STAGE_DIR"
}
trap cleanup_stage EXIT

umask 077
mkdir -p -m 700 "$STAGE_DIR"

COMPOSE=(docker compose --env-file "$ENV_ABS" -f "$COMPOSE_FILE")

echo "==> Verifying MySQL container is running for project '${PROJECT}'..."
if ! "${COMPOSE[@]}" ps --status running --services | grep -qx "mysql"; then
  echo "ERROR: MySQL service is not running for Compose project '${PROJECT}'. Start mysql before taking a backup." >&2
  exit 1
fi

mysql_query() {
  local db="$1"
  local sql="$2"
  MYSQL_PWD="$MYSQL_ROOT_PWD" "${COMPOSE[@]}" exec -T -e MYSQL_PWD mysql \
    mysql -uroot -BN ${db:+"$db"} <<<"$sql"
}

echo "==> Checking fleet_core and fleet_custom exist..."
DBS="$(mysql_query "" "SHOW DATABASES;")"
for req_db in fleet_core fleet_custom; do
  if ! grep -qx "$req_db" <<<"$DBS"; then
    echo "ERROR: database '${req_db}' does not exist in MySQL" >&2
    exit 1
  fi
done

echo "==> Dumping fleet_core (consistent --single-transaction)..."
MYSQL_PWD="$MYSQL_ROOT_PWD" "${COMPOSE[@]}" exec -T -e MYSQL_PWD mysql \
  mysqldump -uroot --single-transaction --routines --triggers --events \
    --set-gtid-purged=OFF --hex-blob --quick --databases fleet_core \
  | gzip -9 > "$STAGE_DIR/fleet_core.sql.gz"

echo "==> Dumping fleet_custom (consistent --single-transaction)..."
MYSQL_PWD="$MYSQL_ROOT_PWD" "${COMPOSE[@]}" exec -T -e MYSQL_PWD mysql \
  mysqldump -uroot --single-transaction --routines --triggers --events \
    --set-gtid-purged=OFF --hex-blob --quick --databases fleet_custom \
  | gzip -9 > "$STAGE_DIR/fleet_custom.sql.gz"

echo "==> Querying database schema metadata..."
CORE_TABLES="$(mysql_query "" "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE';" | tr -d '[:space:]')"
CORE_MIG_TABLES="$(mysql_query "fleet_core" "SELECT COALESCE(MAX(version_id), 0) FROM migration_status_tables;" 2>/dev/null | tr -d '[:space:]' || echo "0")"
CORE_MIG_DATA="$(mysql_query "fleet_core" "SELECT COALESCE(MAX(version_id), 0) FROM migration_status_data;" 2>/dev/null | tr -d '[:space:]' || echo "0")"
CUSTOM_TABLES="$(mysql_query "" "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_custom' AND TABLE_TYPE='BASE TABLE';" | tr -d '[:space:]')"
CUSTOM_VERSION="$(mysql_query "fleet_custom" "SELECT COALESCE(MAX(\`VERSION\`), 0) FROM platform;" | tr -d '[:space:]')"
CUSTOM_JOURNAL_SHA="$(mysql_query "fleet_custom" "SELECT CONCAT(\`VERSION\`, ':', digest) FROM platform ORDER BY \`VERSION\`;" | sha256sum | awk '{print $1}')"

DPC_APPS_VOL="${PROJECT}_dpc_apps"
echo "==> Archiving persistent volume '${DPC_APPS_VOL}'..."
if docker volume inspect "$DPC_APPS_VOL" >/dev/null 2>&1; then
  docker run --rm --user 0:0 \
    -v "${DPC_APPS_VOL}:/source:ro" \
    "$REDIS_IMG" \
    sh -ec 'cd /source && tar -czf - .' > "$STAGE_DIR/dpc_apps.tar.gz"
else
  echo "  [WARN] Volume '${DPC_APPS_VOL}' not yet created; writing empty dpc_apps.tar.gz archive"
  EMPTY_DIR="$(mktemp -d)"
  tar -C "$EMPTY_DIR" -czf "$STAGE_DIR/dpc_apps.tar.gz" .
  rmdir "$EMPTY_DIR"
fi
DPC_APPS_FILES="$(tar -tzf "$STAGE_DIR/dpc_apps.tar.gz" | awk '!/\/$/ && $0 != "."' | wc -l | tr -d '[:space:]')"

DPC_APK_INCLUDED="false"
DPC_APK_SHA=""
if [[ -n "${CFG[DPC_APK_FILE]:-}" && -f "${CFG[DPC_APK_FILE]}" ]]; then
  echo "==> Capturing signed Android DPC APK into recovery set..."
  cp -f "${CFG[DPC_APK_FILE]}" "$STAGE_DIR/dpc.apk"
  chmod 600 "$STAGE_DIR/dpc.apk"
  DPC_APK_SHA="$(sha256sum "$STAGE_DIR/dpc.apk" | awk '{print $1}')"
  DPC_APK_INCLUDED="true"
fi

RELEASE_MANIFEST_INCLUDED="false"
if [[ -n "$RELEASE_MANIFEST" ]]; then
  cp -f "$RELEASE_MANIFEST" "$STAGE_DIR/release-manifest.yaml"
  chmod 600 "$STAGE_DIR/release-manifest.yaml"
  RELEASE_MANIFEST_INCLUDED="true"
fi

FLEET_IMG_TAG="${CFG[FLEET_IMAGE]:-}"
GW_IMG_TAG="${CFG[GATEWAY_IMAGE]:-}"
FLEET_IMG_ID="$(docker image inspect --format '{{.Id}}' "$FLEET_IMG_TAG" 2>/dev/null || echo "unknown")"
GW_IMG_ID="$(docker image inspect --format '{{.Id}}' "$GW_IMG_TAG" 2>/dev/null || echo "unknown")"
GIT_HEAD="$(git -C "$REPO_ROOT" rev-parse HEAD 2>/dev/null || echo "unknown")"

echo "==> Writing redacted config-metadata.json and backup-manifest.json..."
python3 - "$STAGE_DIR" "$ENV_ABS" "$PROJECT" "$STAMP" "$LABEL" "$GIT_HEAD" \
  "$FLEET_IMG_TAG" "$FLEET_IMG_ID" "$GW_IMG_TAG" "$GW_IMG_ID" \
  "${CFG[MYSQL_IMAGE]:-}" "${CFG[REDIS_IMAGE]:-}" \
  "$CORE_TABLES" "$CORE_MIG_TABLES" "$CORE_MIG_DATA" \
  "$CUSTOM_TABLES" "$CUSTOM_VERSION" "$CUSTOM_JOURNAL_SHA" \
  "$DPC_APPS_VOL" "$DPC_APPS_FILES" "$DPC_APK_INCLUDED" "$DPC_APK_SHA" \
  "$RELEASE_MANIFEST_INCLUDED" <<'PY'
import hashlib
import json
from pathlib import Path
import sys

(
    stage_dir, env_abs, project, stamp, label, git_head,
    fleet_tag, fleet_id, gw_tag, gw_id, mysql_img, redis_img,
    core_tables, core_mig_tables, core_mig_data,
    custom_tables, custom_version, custom_journal_sha,
    dpc_apps_vol, dpc_apps_files, dpc_apk_included, dpc_apk_sha,
    release_manifest_included,
) = sys.argv[1:]

stage = Path(stage_dir)
secret_keywords = ("PASSWORD", "SECRET", "TOKEN", "PRIVATE_KEY", "LICENSE_KEY")

redacted_cfg = {}
for raw in Path(env_abs).read_text().splitlines():
    line = raw.strip()
    if not line or line.startswith("#") or "=" not in line:
        continue
    k, v = line.split("=", 1)
    k = k.strip()
    v = v.strip()
    if any(tok in k.upper() for tok in secret_keywords):
        redacted_cfg[k] = "<REDACTED>"
    else:
        redacted_cfg[k] = v

config_meta = {
    "captured_at_utc": stamp,
    "compose_project_name": project,
    "env_file_path": env_abs,
    "secrets_redacted": True,
    "non_secret_config": redacted_cfg,
}
(stage / "config-metadata.json").write_text(json.dumps(config_meta, indent=2, sort_keys=True) + "\n")

def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

artifact_names = [
    "fleet_core.sql.gz",
    "fleet_custom.sql.gz",
    "dpc_apps.tar.gz",
    "config-metadata.json",
]
if dpc_apk_included == "true":
    artifact_names.append("dpc.apk")
if release_manifest_included == "true":
    artifact_names.append("release-manifest.yaml")

artifacts = {}
for name in artifact_names:
    p = stage / name
    artifacts[name] = {
        "size_bytes": p.stat().st_size,
        "sha256": sha256_file(p),
    }

manifest = {
    "schema_version": 1,
    "backup_id": stage.name.lstrip(".").split(".staging.")[0],
    "created_at_utc": stamp,
    "label": label,
    "compose_project_name": project,
    "platform_git_commit": git_head,
    "images": {
        "fleet": {"tag": fleet_tag, "image_id": fleet_id},
        "remote_gateway": {"tag": gw_tag, "image_id": gw_id},
        "mysql": mysql_img,
        "redis": redis_img,
    },
    "databases": {
        "fleet_core": {
            "table_count": int(core_tables),
            "migration_status_tables_max": int(core_mig_tables),
            "migration_status_data_max": int(core_mig_data),
        },
        "fleet_custom": {
            "table_count": int(custom_tables),
            "schema_version": int(custom_version),
            "journal_sha256": custom_journal_sha,
        },
    },
    "volumes": {
        "dpc_apps": {
            "volume_name": dpc_apps_vol,
            "file_count": int(dpc_apps_files),
        }
    },
    "dpc_apk": {
        "included": dpc_apk_included == "true",
        "sha256": dpc_apk_sha,
    },
    "release_manifest_included": release_manifest_included == "true",
    "artifacts": artifacts,
}
(stage / "backup-manifest.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")

checksum_files = sorted(artifact_names + ["backup-manifest.json"])
lines = [f"{sha256_file(stage / n)}  {n}" for n in checksum_files]
(stage / "SHA256SUMS").write_text("\n".join(lines) + "\n")
PY

chmod 600 "$STAGE_DIR"/*
mv "$STAGE_DIR" "$FINAL_DIR"
trap - EXIT

echo "==> Verifying newly created backup..."
"$REPO_ROOT/backup/verify.sh" --backup-dir "$FINAL_DIR"

if [[ -n "$KEEP_COUNT" ]]; then
  echo "==> Enforcing retention policy (keep newest ${KEEP_COUNT} verified backups)..."
  mapfile -t ALL_BACKUPS < <(find "$OUT_ABS" -maxdepth 1 -mindepth 1 -type d -name 'backup-*' | sort -r)
  TOTAL="${#ALL_BACKUPS[@]}"
  if [[ "$TOTAL" -gt "$KEEP_COUNT" ]]; then
    for ((i = KEEP_COUNT; i < TOTAL; i++)); do
      OLD="${ALL_BACKUPS[$i]}"
      [[ "$OLD" == "$FINAL_DIR" ]] && continue
      echo "  Pruning old backup: $OLD"
      rm -rf "$OLD"
    done
  fi
fi

echo ""
echo "===================================================================="
echo "Backup created and verified successfully:"
echo "  Path:            $FINAL_DIR"
echo "  fleet_core:      ${CORE_TABLES} tables (tables_mig=${CORE_MIG_TABLES}, data_mig=${CORE_MIG_DATA})"
echo "  fleet_custom:    ${CUSTOM_TABLES} tables (version=${CUSTOM_VERSION})"
echo "  dpc_apps files:  ${DPC_APPS_FILES}"
echo "===================================================================="
