#!/usr/bin/env bash
# Fleet Platform Controlled Restore Validation Test
# Proves a backup recovery set can actually be restored end-to-end against a
# temporary isolated MySQL 8.4 container and temp volume directory — NEVER
# touching production, lab containers, or named Docker volumes.
# Emits a machine-readable restore-validation.json receipt outside Git.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BACKUP_DIR=""
OUT_FILE=""
MYSQL_IMAGE="mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00"

usage() {
  cat <<'EOF'
Usage: backup/test-restore.sh --backup-dir <dir> [--receipt <path>] [--mysql-image <pinned>]

Required:
  --backup-dir <dir>         Backup directory to verify and restore-test

Optional:
  --receipt <path>           Output path outside Git for restore-validation.json receipt
  --mysql-image <pinned>     Pinned MySQL 8.4 image ref (default: official 8.4.13.1 digest)
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --backup-dir) BACKUP_DIR="$2"; shift 2 ;;
    --receipt) OUT_FILE="$2"; shift 2 ;;
    --mysql-image) MYSQL_IMAGE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$BACKUP_DIR" || ! -d "$BACKUP_DIR" ]]; then
  echo "ERROR: --backup-dir must point to an existing backup directory" >&2
  exit 1
fi
BACKUP_ABS="$(cd "$BACKUP_DIR" && pwd)"

if [[ -n "$OUT_FILE" ]]; then
  OUT_DIR="$(dirname "$OUT_FILE")"
  mkdir -p -m 700 "$OUT_DIR"
  OUT_ABS="$(cd "$OUT_DIR" && pwd)/$(basename "$OUT_FILE")"
  case "$OUT_ABS" in
    "$REPO_ROOT"/*|"$REPO_ROOT")
      echo "ERROR: --receipt must be outside the Git repository ($REPO_ROOT)" >&2
      exit 1
      ;;
  esac
else
  OUT_ABS=""
fi

echo "==> Step 1/4: Running backup/verify.sh..."
"$REPO_ROOT/backup/verify.sh" --backup-dir "$BACKUP_ABS"

TEST_NAME="fleet-restore-test-$(date -u +%Y%m%d%H%M%S)-$$"
TMP_ROOT_PWD="$(openssl rand -hex 24)"
TMP_APPS_DIR="$(mktemp -d)"

cleanup() {
  docker rm -f "$TEST_NAME" >/dev/null 2>&1 || true
  rm -rf "$TMP_APPS_DIR"
}
trap cleanup EXIT

echo "==> Step 2/4: Starting temporary isolated MySQL container '${TEST_NAME}' (ephemeral, zero volumes touched)..."
docker run -d --name "$TEST_NAME" \
  --network none \
  -e "MYSQL_ROOT_PASSWORD=${TMP_ROOT_PWD}" \
  "$MYSQL_IMAGE" \
  --skip-log-bin --innodb-flush-log-at-trx-commit=2 >/dev/null

echo "==> Waiting for temporary MySQL readiness..."
READY="false"
for _ in $(seq 1 60); do
  if MYSQL_PWD="$TMP_ROOT_PWD" docker exec -e MYSQL_PWD "$TEST_NAME" \
       mysql --protocol=TCP -h 127.0.0.1 -uroot -Nse "SELECT 1" >/dev/null 2>&1; then
    READY="true"
    break
  fi
  sleep 2
done
if [[ "$READY" != "true" ]]; then
  echo "ERROR: temporary MySQL container failed to become ready" >&2
  docker logs --tail=40 "$TEST_NAME" >&2 || true
  exit 1
fi

echo "==> Step 3/4: Restoring fleet_core.sql.gz, fleet_custom.sql.gz, and dpc_apps.tar.gz into temporary target..."
gzip -dc "$BACKUP_ABS/fleet_core.sql.gz" \
  | MYSQL_PWD="$TMP_ROOT_PWD" docker exec -i -e MYSQL_PWD "$TEST_NAME" mysql -uroot
gzip -dc "$BACKUP_ABS/fleet_custom.sql.gz" \
  | MYSQL_PWD="$TMP_ROOT_PWD" docker exec -i -e MYSQL_PWD "$TEST_NAME" mysql -uroot

tar -xzf "$BACKUP_ABS/dpc_apps.tar.gz" -C "$TMP_APPS_DIR"

echo "==> Step 4/4: Validating restored schemas, journals, sample queries, and volume files..."
python3 - "$TEST_NAME" "$TMP_ROOT_PWD" "$BACKUP_ABS" "$TMP_APPS_DIR" "$OUT_ABS" <<'PY'
import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

container, root_pwd, backup_abs, tmp_apps_dir, out_abs = sys.argv[1:]
manifest = json.loads((Path(backup_abs) / "backup-manifest.json").read_text())

def mysql_exec(query, database=None):
    cmd = ["docker", "exec", "-i", "-e", "MYSQL_PWD", container, "mysql", "-uroot", "-BN"]
    if database:
        cmd.append(database)
    env = dict(os.environ, MYSQL_PWD=root_pwd)
    return subprocess.check_output(cmd, input=query, text=True, env=env).strip()

core_tables = int(mysql_exec(
    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE';"
))
core_mig_tables = int(mysql_exec("SELECT COALESCE(MAX(version_id), 0) FROM migration_status_tables;", "fleet_core"))
has_mig_data = mysql_exec(
    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_core' AND TABLE_NAME='migration_status_data';"
) == "1"
core_mig_data = int(mysql_exec("SELECT COALESCE(MAX(version_id), 0) FROM migration_status_data;", "fleet_core")) if has_mig_data else 0
hosts_count = int(mysql_exec("SELECT COUNT(*) FROM hosts;", "fleet_core"))

custom_tables = int(mysql_exec(
    "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_custom' AND TABLE_TYPE='BASE TABLE';"
))
custom_ver = int(mysql_exec("SELECT COALESCE(MAX(`VERSION`), 0) FROM platform;", "fleet_custom"))
journal_rows = mysql_exec("SELECT CONCAT(`VERSION`, ':', digest) FROM platform ORDER BY `VERSION`;", "fleet_custom")
journal_sha = hashlib.sha256((journal_rows + "\n").encode()).hexdigest()

# Spot-check critical custom tables exist and are readable
for tbl in (
    "enrollment", "device_reports", "device_commands", "device_signing_keys",
    "dpc_apps", "dpc_profiles", "dpc_remote_sessions", "dpc_file_sessions",
):
    _ = mysql_exec(f"SELECT COUNT(*) FROM `{tbl}`;", "fleet_custom")

restored_files = sum(1 for p in Path(tmp_apps_dir).rglob("*") if p.is_file())

exp_core = manifest["databases"]["fleet_core"]
exp_custom = manifest["databases"]["fleet_custom"]
exp_files = manifest["volumes"]["dpc_apps"]["file_count"]

errors = []
if core_tables != exp_core["table_count"]:
    errors.append(f"fleet_core table count mismatch: expected {exp_core['table_count']}, got {core_tables}")
if core_mig_tables != exp_core["migration_status_tables_max"]:
    errors.append(f"fleet_core migration_status_tables mismatch: expected {exp_core['migration_status_tables_max']}, got {core_mig_tables}")
if core_mig_data != exp_core["migration_status_data_max"]:
    errors.append(f"fleet_core migration_status_data mismatch: expected {exp_core['migration_status_data_max']}, got {core_mig_data}")
if custom_tables != exp_custom["table_count"]:
    errors.append(f"fleet_custom table count mismatch: expected {exp_custom['table_count']}, got {custom_tables}")
if custom_ver != exp_custom["schema_version"]:
    errors.append(f"fleet_custom version mismatch: expected {exp_custom['schema_version']}, got {custom_ver}")
if journal_sha != exp_custom["journal_sha256"]:
    errors.append(f"fleet_custom journal digest mismatch: expected {exp_custom['journal_sha256']}, got {journal_sha}")
if restored_files != exp_files:
    errors.append(f"dpc_apps file count mismatch: expected {exp_files}, got {restored_files}")

if errors:
    for e in errors:
        print(f"  [FAIL] {e}", file=sys.stderr)
    raise SystemExit("RESTORE VALIDATION FAILED")

receipt = {
    "status": "PASS",
    "validated_at_utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    "backup_id": manifest["backup_id"],
    "backup_dir": backup_abs,
    "verified": {
        "fleet_core_tables": core_tables,
        "fleet_core_hosts": hosts_count,
        "fleet_core_migration_tables_max": core_mig_tables,
        "fleet_core_migration_data_max": core_mig_data,
        "fleet_custom_tables": custom_tables,
        "fleet_custom_schema_version": custom_ver,
        "fleet_custom_journal_sha256": journal_sha,
        "dpc_apps_files": restored_files,
    },
}

if out_abs:
    Path(out_abs).write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
    os.chmod(out_abs, 0o600)

print("")
print("====================================================================")
print("CONTROLLED RESTORE VALIDATION PASSED (isolated disposable MySQL):")
print(f"  Backup ID:       {manifest['backup_id']}")
print(f"  fleet_core:      {core_tables} tables ({hosts_count} hosts)")
print(f"  fleet_custom:    {custom_tables} tables (version {custom_ver}, journal verified)")
print(f"  dpc_apps files:  {restored_files}")
if out_abs:
    print(f"  Receipt:         {out_abs}")
print("====================================================================")
PY
