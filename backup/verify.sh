#!/usr/bin/env bash
# Fleet Platform Backup Integrity Verifier
# Validates checksums, gzip/tar archive structure, SQL dump completeness,
# database journal presence, manifest consistency, and secret redaction.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BACKUP_DIR=""

usage() {
  echo "Usage: backup/verify.sh --backup-dir <dir>"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --backup-dir) BACKUP_DIR="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$BACKUP_DIR" || ! -d "$BACKUP_DIR" ]]; then
  echo "ERROR: --backup-dir must point to an existing backup directory" >&2
  exit 1
fi

BACKUP_ABS="$(cd "$BACKUP_DIR" && pwd)"

case "$BACKUP_ABS" in
  "$REPO_ROOT"/*|"$REPO_ROOT")
    echo "ERROR: backup directory must never reside inside the Git repository ($REPO_ROOT)" >&2
    exit 1
    ;;
esac

python3 - "$BACKUP_ABS" <<'PY'
import gzip
import hashlib
import json
from pathlib import Path
import re
import stat
import sys
import tarfile

bdir = Path(sys.argv[1]).resolve()
errors = []
warnings = []

def fail(msg):
    errors.append(msg)
    print(f"  [FAIL] {msg}")

def ok(msg):
    print(f"  [PASS] {msg}")

def warn(msg):
    warnings.append(msg)
    print(f"  [WARN] {msg}")

print(f"==> Verifying Fleet Platform backup: {bdir}")

mode = stat.S_IMODE(bdir.stat().st_mode)
if mode & 0o077:
    warn(f"backup directory mode is {oct(mode)}; recommended 0700")
else:
    ok(f"backup directory permissions restrictive ({oct(mode)})")

required_files = [
    "SHA256SUMS",
    "backup-manifest.json",
    "config-metadata.json",
    "fleet_core.sql.gz",
    "fleet_custom.sql.gz",
    "dpc_apps.tar.gz",
]
for name in required_files:
    if not (bdir / name).is_file():
        fail(f"missing required recovery artifact: {name}")

if errors:
    raise SystemExit(f"\nVERIFY FAILED: {len(errors)} error(s)")

# 1. Verify SHA256SUMS
sums_lines = [l.strip() for l in (bdir / "SHA256SUMS").read_text().splitlines() if l.strip()]
if not sums_lines:
    fail("SHA256SUMS is empty")
seen_files = set()
for line in sums_lines:
    parts = line.split(None, 1)
    if len(parts) != 2:
        fail(f"malformed SHA256SUMS line: {line}")
        continue
    expected_sha, rel = parts[0], parts[1].lstrip("*")
    if "/" in rel or rel in ("..", "."):
        fail(f"unsafe path in SHA256SUMS: {rel}")
        continue
    target = bdir / rel
    if not target.is_file():
        fail(f"file listed in SHA256SUMS missing: {rel}")
        continue
    h = hashlib.sha256()
    with target.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    actual_sha = h.hexdigest()
    if actual_sha != expected_sha:
        fail(f"SHA-256 mismatch for {rel} (expected {expected_sha[:16]}..., got {actual_sha[:16]}...)")
    seen_files.add(rel)

for name in required_files[1:]:
    if name not in seen_files:
        fail(f"required file not covered by SHA256SUMS: {name}")

if not errors:
    ok(f"SHA256SUMS verified ({len(seen_files)} artifacts)")

# 2. Verify manifest JSON & artifact cross-check
try:
    manifest = json.loads((bdir / "backup-manifest.json").read_text())
except Exception as exc:
    fail(f"invalid backup-manifest.json: {exc}")
    manifest = {}

if manifest:
    for key in ("schema_version", "backup_id", "created_at_utc", "compose_project_name", "databases", "artifacts"):
        if key not in manifest:
            fail(f"backup-manifest.json missing key: {key}")
    for art_name, meta in manifest.get("artifacts", {}).items():
        p = bdir / art_name
        if not p.is_file():
            fail(f"manifest artifact missing: {art_name}")
        elif p.stat().st_size != meta.get("size_bytes"):
            fail(f"manifest size mismatch for {art_name}")
    ok(
        f"backup-manifest.json valid (project={manifest.get('compose_project_name')}, "
        f"fleet_custom v{manifest.get('databases', {}).get('fleet_custom', {}).get('schema_version')})"
    )

# 3. Verify SQL gzip archives + dump completion markers + journal tables
def verify_sql_dump(filename, required_markers):
    p = bdir / filename
    has_header = False
    has_footer = False
    found_markers = {m: False for m in required_markers}
    try:
        with gzip.open(p, "rt", encoding="utf-8", errors="replace") as f:
            for idx, line in enumerate(f):
                if idx < 25 and ("MySQL dump" in line or "CREATE DATABASE" in line):
                    has_header = True
                if "-- Dump completed" in line:
                    has_footer = True
                for m in required_markers:
                    if not found_markers[m] and m in line:
                        found_markers[m] = True
    except Exception as exc:
        fail(f"{filename} failed gzip integrity check: {exc}")
        return
    if not has_header:
        fail(f"{filename} missing mysqldump header")
    if not has_footer:
        fail(f"{filename} missing '-- Dump completed' trailer (possibly truncated)")
    for m, found in found_markers.items():
        if not found:
            fail(f"{filename} missing expected schema marker: {m}")
    if has_header and has_footer and all(found_markers.values()):
        ok(f"{filename} gzip & SQL completeness verified")

verify_sql_dump("fleet_core.sql.gz", ["CREATE TABLE `migration_status_tables`", "CREATE TABLE `migration_status_data`"])
verify_sql_dump("fleet_custom.sql.gz", ["CREATE TABLE `platform`"])

# 4. Verify dpc_apps.tar.gz integrity + no path traversal
try:
    with tarfile.open(bdir / "dpc_apps.tar.gz", "r:gz") as tf:
        members = tf.getmembers()
        for m in members:
            if m.name.startswith("/") or ".." in Path(m.name).parts:
                fail(f"unsafe path in dpc_apps.tar.gz: {m.name}")
                break
        else:
            ok(f"dpc_apps.tar.gz archive valid ({len(members)} entries)")
except Exception as exc:
    fail(f"dpc_apps.tar.gz corrupt: {exc}")

# 5. Verify secret redaction in config-metadata.json
try:
    cfg_meta = json.loads((bdir / "config-metadata.json").read_text())
    non_secret = cfg_meta.get("non_secret_config", {})
    secret_re = re.compile(r"(PASSWORD|SECRET|TOKEN|PRIVATE_KEY|LICENSE_KEY)", re.IGNORECASE)
    leaked = [k for k, v in non_secret.items() if secret_re.search(k) and v != "<REDACTED>"]
    if leaked:
        fail(f"unredacted secret keys detected in config-metadata.json: {', '.join(leaked)}")
    else:
        ok("config-metadata.json secret redaction verified")
except Exception as exc:
    fail(f"invalid config-metadata.json: {exc}")

# 6. Optional dpc.apk zip check if included
if (bdir / "dpc.apk").is_file():
    import zipfile
    try:
        with zipfile.ZipFile(bdir / "dpc.apk", "r") as zf:
            if "AndroidManifest.xml" not in zf.namelist():
                fail("dpc.apk missing AndroidManifest.xml")
            else:
                ok("dpc.apk archive valid")
    except Exception as exc:
        fail(f"dpc.apk corrupt: {exc}")

print("")
if errors:
    print(f"BACKUP VERIFY FAILED: {len(errors)} error(s), {len(warnings)} warning(s).")
    sys.exit(1)
print(f"BACKUP VERIFY PASSED: 0 errors, {len(warnings)} warning(s).")
PY
