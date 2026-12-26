#!/usr/bin/env bash
# Idempotent production database bootstrap & migration script for Fleet Platform.
# - Separates fleet_core (owned by Fleet / core_ddl) and fleet_custom (owned by custom / custom_ddl).
# - Runs official `fleet prepare db --no-prompt` via core_ddl.
# - Applies custom/database/001..N via custom_ddl with strict SHA-256 journal verification.
# - Enforces least-privilege runtime DML grants for core_app and custom_app.
# - NEVER drops databases or deletes volumes.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
COMPOSE_FILE="$REPO_ROOT/deployment/compose.yaml"
ENV_FILE=""

usage() {
  echo "Usage: deployment/scripts/prepare-db.sh --env-file /path/to/.env"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --env-file) ENV_FILE="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "$ENV_FILE" || ! -f "$ENV_FILE" ]]; then
  echo "ERROR: --env-file must point to an existing .env file" >&2
  exit 1
fi
ENV_ABS="$(cd "$(dirname "$ENV_FILE")" && pwd)/$(basename "$ENV_FILE")"

python3 - "$REPO_ROOT" "$COMPOSE_FILE" "$ENV_ABS" <<'PY'
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys

repo_root = Path(sys.argv[1]).resolve()
compose_file = Path(sys.argv[2]).resolve()
env_file = Path(sys.argv[3]).resolve()

config = {}
for raw in env_file.read_text().splitlines():
    line = raw.strip()
    if not line or line.startswith("#") or "=" not in line:
        continue
    k, v = line.split("=", 1)
    config[k.strip()] = v.strip()

required = (
    "MYSQL_ROOT_PASSWORD", "CORE_DDL_PASSWORD", "CORE_APP_PASSWORD",
    "CUSTOM_DDL_PASSWORD", "CUSTOM_APP_PASSWORD",
)
for key in required:
    if not config.get(key) or "CHANGE_ME" in config[key]:
        raise SystemExit(f"ERROR: missing or placeholder value for {key} in {env_file}")

compose = ["docker", "compose", "--env-file", str(env_file), "-f", str(compose_file)]

print("==> Validating Compose configuration and starting MySQL & Redis...")
subprocess.run(compose + ["config", "--quiet"], check=True)
subprocess.run(compose + ["up", "-d", "--wait", "mysql", "redis"], check=True)

def mysql_exec(query, user="root", database=None):
    pwd_map = {
        "root": config["MYSQL_ROOT_PASSWORD"],
        "custom_ddl": config["CUSTOM_DDL_PASSWORD"],
    }
    cmd = compose + ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql", "-u", user, "-BN"]
    if database:
        cmd.append(database)
    env = dict(os.environ, MYSQL_PWD=pwd_map[user])
    return subprocess.check_output(cmd, input=query, text=True, env=env)

def sql_literal(val):
    return "'" + val.replace("\\", "\\\\").replace("'", "''") + "'"

print("==> Ensuring isolated fleet_core and fleet_custom schemas and least-privilege accounts...")
bootstrap_sql = [
    "CREATE DATABASE IF NOT EXISTS fleet_core CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;",
    "CREATE DATABASE IF NOT EXISTS fleet_custom CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;",
]
accounts = [
    ("core_ddl", config["CORE_DDL_PASSWORD"], "fleet_core", "ALL PRIVILEGES"),
    ("core_app", config["CORE_APP_PASSWORD"], "fleet_core", "SELECT"),
    ("custom_ddl", config["CUSTOM_DDL_PASSWORD"], "fleet_custom", "CREATE, ALTER, REFERENCES, SELECT, INSERT, INDEX"),
    ("custom_app", config["CUSTOM_APP_PASSWORD"], "fleet_custom", None),
]
for user, pwd, schema, grant in accounts:
    bootstrap_sql.append(f"CREATE USER IF NOT EXISTS '{user}'@'%' IDENTIFIED BY {sql_literal(pwd)};")
    bootstrap_sql.append(f"ALTER USER '{user}'@'%' IDENTIFIED BY {sql_literal(pwd)};")
    if grant:
        bootstrap_sql.append(f"GRANT {grant} ON {schema}.* TO '{user}'@'%';")
bootstrap_sql.append("FLUSH PRIVILEGES;")
mysql_exec("\n".join(bootstrap_sql) + "\n", user="root")

print("==> Running official Fleet migrations against fleet_core via core_ddl...")
mig_env = dict(os.environ, FLEET_MYSQL_PASSWORD=config["CORE_DDL_PASSWORD"])
subprocess.run(
    compose + [
        "run", "--rm", "--no-deps", "-T", "--interactive=false",
        "-e", "FLEET_MYSQL_USERNAME=core_ddl",
        "-e", "FLEET_MYSQL_PASSWORD",
        "fleet", "prepare", "db", "--no-prompt",
    ],
    stdin=subprocess.DEVNULL,
    env=mig_env,
    check=True,
)

core_tables = mysql_exec(
    "SELECT TABLE_NAME FROM information_schema.TABLES "
    "WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE';"
).split()
if not {"migration_status_data", "migration_status_tables"} <= set(core_tables):
    raise SystemExit("ERROR: missing Fleet migration journals in fleet_core")
if not all(re.fullmatch(r"[a-zA-Z0-9_]+", t) for t in core_tables):
    raise SystemExit("ERROR: unexpected table identifier in fleet_core")
core_grants = [
    f"GRANT INSERT, UPDATE, DELETE ON fleet_core.`{t}` TO 'core_app'@'%';"
    for t in core_tables
    if t not in ("migration_status_data", "migration_status_tables")
]
mysql_exec("\n".join(core_grants) + "\n", user="root")

print("==> Applying and verifying custom/database migrations against fleet_custom via custom_ddl...")
custom_dir = repo_root / "custom/database"
steps = sorted(custom_dir.glob("[0-9]*.sql"))
if not steps:
    raise SystemExit("ERROR: no custom/database migration files found")

tables = set(mysql_exec("SHOW TABLES;", user="custom_ddl", database="fleet_custom").splitlines())
if not tables:
    mysql_exec(
        "CREATE TABLE platform (`VERSION` INT PRIMARY KEY, digest CHAR(64) NOT NULL);",
        user="custom_ddl",
        database="fleet_custom",
    )
    tables = {"platform"}
if "platform" not in tables:
    raise SystemExit("ERROR: missing fleet_custom.platform schema journal")

applied = [
    line.split("\t")
    for line in mysql_exec(
        "SELECT `VERSION`, digest FROM platform ORDER BY `VERSION`;",
        user="custom_ddl",
        database="fleet_custom",
    ).splitlines()
]
if len(applied) > len(steps):
    raise SystemExit("ERROR: fleet_custom schema journal is ahead of candidate migrations")

expected_tables = {"platform"}
for (rec_ver, rec_digest), step in zip(applied, steps):
    ver, table = step.stem.split("_", 1)
    lf = step.read_bytes().replace(b"\r\n", b"\n")
    digests = {hashlib.sha256(b).hexdigest() for b in (lf, lf.replace(b"\n", b"\r\n"))}
    if rec_ver != str(int(ver)) or rec_digest not in digests:
        raise SystemExit(f"ERROR: fleet_custom schema journal drift at {step.name}")
    expected_tables.add(table)

if tables != expected_tables:
    raise SystemExit("ERROR: fleet_custom tables do not match journal (possible partial DDL)")

applied_now = 0
for step in steps[len(applied):]:
    ver, table = step.stem.split("_", 1)
    digest = hashlib.sha256(step.read_bytes()).hexdigest()
    mysql_exec(step.read_text(), user="custom_ddl", database="fleet_custom")
    mysql_exec(
        f"INSERT INTO platform(`VERSION`, digest) VALUES({int(ver)}, '{digest}');",
        user="custom_ddl",
        database="fleet_custom",
    )
    expected_tables.add(table)
    applied_now += 1

runtime_grants = {
    table: (
        "SELECT, INSERT, UPDATE, DELETE" if table == "device_command_wakes"
        else "SELECT, INSERT, DELETE" if table == "device_request_replays"
        else "SELECT, INSERT, UPDATE"
    )
    for table in expected_tables - {"platform"}
}
for table, grant in sorted(runtime_grants.items()):
    mysql_exec(f"GRANT {grant} ON fleet_custom.`{table}` TO 'custom_app'@'%';", user="root")

current_grants = set(mysql_exec("SHOW GRANTS FOR 'custom_app'@'%';", user="root").splitlines())
broad = "GRANT SELECT, INSERT, UPDATE, DELETE ON `fleet_custom`.* TO `custom_app`@`%`"
if broad in current_grants:
    mysql_exec("REVOKE SELECT, INSERT, UPDATE, DELETE ON fleet_custom.* FROM 'custom_app'@'%';", user="root")

expected_grants = {"GRANT USAGE ON *.* TO `custom_app`@`%`"}
expected_grants.update(
    f"GRANT {grant} ON `fleet_custom`.`{table}` TO `custom_app`@`%`"
    for table, grant in runtime_grants.items()
)
actual_grants = set(mysql_exec("SHOW GRANTS FOR 'custom_app'@'%';", user="root").splitlines())
if actual_grants != expected_grants:
    raise SystemExit("ERROR: custom_app runtime grant drift detected")

print(
    f"==> Database preparation complete: fleet_core ready ({len(core_tables)} tables); "
    f"fleet_custom at version {len(steps)} (+{applied_now} applied); least-privilege grants verified."
)
PY
