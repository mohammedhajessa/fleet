#!/usr/bin/env bash
# Fleet Platform Controlled Restore Script
# Restores a verified recovery set (fleet_core, fleet_custom, dpc_apps) into
# the target Compose project without ever deleting Docker volumes.
#
# Safety gates:
# - Requires explicit --approve-restore RESTORE-<COMPOSE_PROJECT_NAME>.
# - Runs backup/verify.sh first (fails closed on any corruption).
# - Stops fleet & remote-gateway before mutating databases or volumes.
# - Restores least-privilege grants matching restored tables WITHOUT applying
#   forward migrations (essential for safe schema rollback).
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$REPO_ROOT/deployment/compose.yaml"
BACKUP_DIR=""
ENV_FILE=""
APPROVE_TOKEN=""
START_AFTER="false"

usage() {
  cat <<'EOF'
Usage: backup/restore.sh --backup-dir <dir> --env-file <path> --approve-restore RESTORE-<project> [--start]

Required:
  --backup-dir <dir>                 Verified backup directory outside Git
  --env-file <path>                  Target Compose project .env file outside Git
  --approve-restore RESTORE-<proj>   Explicit confirmation token matching COMPOSE_PROJECT_NAME

Optional:
  --start                            Start fleet and remote-gateway after restore completes
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --backup-dir) BACKUP_DIR="$2"; shift 2 ;;
    --env-file) ENV_FILE="$2"; shift 2 ;;
    --approve-restore) APPROVE_TOKEN="$2"; shift 2 ;;
    --start) START_AFTER="true"; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$BACKUP_DIR" || ! -d "$BACKUP_DIR" ]]; then
  echo "ERROR: --backup-dir must point to an existing backup directory" >&2
  exit 1
fi
if [[ -z "$ENV_FILE" || ! -f "$ENV_FILE" ]]; then
  echo "ERROR: --env-file must point to an existing .env file" >&2
  exit 1
fi

BACKUP_ABS="$(cd "$BACKUP_DIR" && pwd)"
ENV_ABS="$(cd "$(dirname "$ENV_FILE")" && pwd)/$(basename "$ENV_FILE")"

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
EXPECTED_TOKEN="RESTORE-${PROJECT}"
if [[ "$APPROVE_TOKEN" != "$EXPECTED_TOKEN" ]]; then
  echo "ERROR: restore refused. Explicit confirmation required: --approve-restore ${EXPECTED_TOKEN}" >&2
  exit 1
fi

for key in MYSQL_ROOT_PASSWORD CORE_DDL_PASSWORD CORE_APP_PASSWORD CUSTOM_DDL_PASSWORD CUSTOM_APP_PASSWORD; do
  if [[ -z "${CFG[$key]:-}" || "${CFG[$key]}" == *CHANGE_ME* ]]; then
    echo "ERROR: missing or placeholder value for ${key} in $ENV_ABS" >&2
    exit 1
  fi
done

echo "==> Step 1/6: Verifying backup integrity before touching target..."
"$REPO_ROOT/backup/verify.sh" --backup-dir "$BACKUP_ABS"

COMPOSE=(docker compose --env-file "$ENV_ABS" -f "$COMPOSE_FILE")
REDIS_IMG="${CFG[REDIS_IMAGE]:-redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe}"

echo "==> Step 2/6: Stopping fleet and remote-gateway cleanly (preserving all volumes)..."
"${COMPOSE[@]}" stop fleet remote-gateway || true

echo "==> Step 3/6: Ensuring MySQL is running and healthy..."
"${COMPOSE[@]}" up -d --wait mysql

mysql_root() {
  MYSQL_PWD="${CFG[MYSQL_ROOT_PASSWORD]}" "${COMPOSE[@]}" exec -T -e MYSQL_PWD mysql \
    mysql -uroot "$@"
}

echo "==> Step 4/6: Restoring fleet_core and fleet_custom databases..."
mysql_root <<'SQL'
DROP DATABASE IF EXISTS fleet_core;
DROP DATABASE IF EXISTS fleet_custom;
CREATE DATABASE fleet_core CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE fleet_custom CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
SQL

gzip -dc "$BACKUP_ABS/fleet_core.sql.gz" | mysql_root
gzip -dc "$BACKUP_ABS/fleet_custom.sql.gz" | mysql_root

echo "==> Step 5/6: Reconciling least-privilege accounts & grants for restored tables..."
python3 - "$ENV_ABS" "$COMPOSE_FILE" "$BACKUP_ABS/backup-manifest.json" <<'PY'
import json
import os
from pathlib import Path
import re
import subprocess
import sys

env_file = Path(sys.argv[1]).resolve()
compose_file = Path(sys.argv[2]).resolve()
manifest = json.loads(Path(sys.argv[3]).read_text())

cfg = {}
for raw in env_file.read_text().splitlines():
    line = raw.strip()
    if not line or line.startswith("#") or "=" not in line:
        continue
    k, v = line.split("=", 1)
    cfg[k.strip()] = v.strip()

compose = ["docker", "compose", "--env-file", str(env_file), "-f", str(compose_file)]

def mysql_exec(query, database=None):
    cmd = compose + ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql", "-uroot", "-BN"]
    if database:
        cmd.append(database)
    env = dict(os.environ, MYSQL_PWD=cfg["MYSQL_ROOT_PASSWORD"])
    return subprocess.check_output(cmd, input=query, text=True, env=env)

def sql_lit(val):
    return "'" + val.replace("\\", "\\\\").replace("'", "''") + "'"

sql = []
for user, pwd, schema, grant in [
    ("core_ddl", cfg["CORE_DDL_PASSWORD"], "fleet_core", "ALL PRIVILEGES"),
    ("core_app", cfg["CORE_APP_PASSWORD"], "fleet_core", "SELECT"),
    ("custom_ddl", cfg["CUSTOM_DDL_PASSWORD"], "fleet_custom", "CREATE, ALTER, REFERENCES, SELECT, INSERT, INDEX"),
    ("custom_app", cfg["CUSTOM_APP_PASSWORD"], "fleet_custom", None),
]:
    sql.append(f"CREATE USER IF NOT EXISTS '{user}'@'%' IDENTIFIED BY {sql_lit(pwd)};")
    sql.append(f"ALTER USER '{user}'@'%' IDENTIFIED BY {sql_lit(pwd)};")
    if grant:
        sql.append(f"GRANT {grant} ON {schema}.* TO '{user}'@'%';")
sql.append("REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'custom_app'@'%';")
sql.append("FLUSH PRIVILEGES;")
mysql_exec("\n".join(sql) + "\n")

core_tables = mysql_exec(
    "SELECT TABLE_NAME FROM information_schema.TABLES "
    "WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE';"
).split()
core_grants = [
    f"GRANT INSERT, UPDATE, DELETE ON fleet_core.`{t}` TO 'core_app'@'%';"
    for t in core_tables
    if t not in ("migration_status_data", "migration_status_tables")
    and re.fullmatch(r"[a-zA-Z0-9_]+", t)
]
if core_grants:
    mysql_exec("\n".join(core_grants) + "\n")

custom_tables = set(mysql_exec("SHOW TABLES;", database="fleet_custom").splitlines())
custom_grants = []
for t in sorted(custom_tables - {"platform"}):
    if not re.fullmatch(r"[a-zA-Z0-9_]+", t):
        raise SystemExit(f"ERROR: unexpected custom table identifier: {t}")
    g = (
        "SELECT, INSERT, UPDATE, DELETE" if t == "device_command_wakes"
        else "SELECT, INSERT, DELETE" if t == "device_request_replays"
        else "SELECT, INSERT, UPDATE"
    )
    custom_grants.append(f"GRANT {g} ON fleet_custom.`{t}` TO 'custom_app'@'%';")
if custom_grants:
    mysql_exec("\n".join(custom_grants) + "\n")

restored_ver = int(mysql_exec("SELECT COALESCE(MAX(`VERSION`), 0) FROM platform;", database="fleet_custom").strip())
expected_core = manifest["databases"]["fleet_core"]["table_count"]
expected_custom = manifest["databases"]["fleet_custom"]["table_count"]
expected_ver = manifest["databases"]["fleet_custom"]["schema_version"]

if len(core_tables) != expected_core:
    raise SystemExit(f"ERROR: fleet_core table count mismatch after restore (expected {expected_core}, got {len(core_tables)})")
if len(custom_tables) != expected_custom or restored_ver != expected_ver:
    raise SystemExit(
        f"ERROR: fleet_custom mismatch after restore "
        f"(expected {expected_custom} tables / v{expected_ver}, got {len(custom_tables)} / v{restored_ver})"
    )
print(f"  Restored databases verified: fleet_core ({len(core_tables)} tables), fleet_custom ({len(custom_tables)} tables, v{restored_ver})")
PY

DPC_APPS_VOL="${PROJECT}_dpc_apps"
echo "==> Step 6/6: Restoring persistent volume '${DPC_APPS_VOL}' (UID 1000:1000)..."
docker volume create "$DPC_APPS_VOL" >/dev/null
docker run --rm -i --user 0:0 \
  -v "${DPC_APPS_VOL}:/target:rw" \
  "$REDIS_IMG" \
  sh -ec 'find /target -mindepth 1 -maxdepth 1 -exec rm -rf {} + && tar -xzf - -C /target && chown -R 1000:1000 /target' \
  < "$BACKUP_ABS/dpc_apps.tar.gz"

if [[ "$START_AFTER" == "true" ]]; then
  echo "==> Starting all services and waiting for healthchecks..."
  "${COMPOSE[@]}" up -d --wait
fi

echo ""
echo "===================================================================="
echo "Controlled restore completed and verified for project '${PROJECT}'."
if [[ "$START_AFTER" != "true" ]]; then
  echo "Services fleet and remote-gateway remain stopped until you start the"
  echo "matching release images (or run ./deploy.sh --rollback)."
fi
echo "===================================================================="
