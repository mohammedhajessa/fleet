"""Prepare only the Compose integration project's two lab databases."""
import argparse
import hashlib
from pathlib import Path
import os
import re
import subprocess

PROJECT = "fleet-platform-integration"
HERE = Path(__file__).resolve().parent


def prepare(directory, project=PROJECT):
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", project):
        raise ValueError("invalid Compose project name")
    dotenv = directory / ".env"
    config = dict(line.split("=", 1) for line in dotenv.read_text().splitlines())
    # Do not inherit project overrides, production Fleet settings, or a remote Docker host.
    env = {key: os.environ[key] for key in ("PATH", "HOME")}
    env.update(config)
    compose = ["docker", "--context", "default", "compose", "-p", project,
               "--env-file", str(dotenv), "-f", str(HERE / "compose.yaml")]
    subprocess.run(compose + ["config", "--quiet"], env=env, check=True)
    subprocess.run(compose + ["up", "-d", "--wait", "mysql", "redis"], env=env, check=True)
    migration_env = dict(env, FLEET_MYSQL_PASSWORD=config["LAB_CORE_DDL_PASSWORD"])
    subprocess.run(compose + ["run", "--rm", "--no-deps", "-T", "--interactive=false",
                               "-e", "FLEET_MYSQL_USERNAME=core_ddl",
                               "-e", "FLEET_MYSQL_PASSWORD", "fleet", "prepare", "db", "--no-prompt"],
                   stdin=subprocess.DEVNULL, env=migration_env, check=True)

    def sql(query, user="root"):
        command = compose + ["exec", "-T"]
        client_env = env
        if user == "root":
            command += ["mysql", "sh", "-ec", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -BN']
        else:
            command += ["-e", "MYSQL_PWD", "mysql", "mysql", "-u", user, "-BN", "fleet_custom"]
            client_env = dict(env, MYSQL_PWD=config["LAB_CUSTOM_DDL_PASSWORD"])
        return subprocess.check_output(
            command, input=query, text=True, env=client_env,
        )

    tables = sql("SELECT TABLE_NAME FROM information_schema.TABLES "
                 "WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE'").split()
    if not {"migration_status_data", "migration_status_tables"} <= set(tables):
        raise ValueError("missing Fleet journals")
    if not all(re.fullmatch("[a-zA-Z0-9_]+", table) for table in tables):
        raise ValueError("unexpected table identifier")
    sql("\n".join(f"GRANT INSERT, UPDATE, DELETE ON fleet_core.`{table}` TO 'core_app'@'%';"
                  for table in tables if table not in ("migration_status_data", "migration_status_tables")))

    custom = Path(__file__).resolve().parents[2] / "custom/database"
    def custom_sql(query):
        return sql(query, "custom_ddl")

    tables = set(custom_sql("SHOW TABLES;").splitlines())
    if not tables:
        custom_sql("CREATE TABLE platform (`VERSION` INT PRIMARY KEY, digest CHAR(64) NOT NULL);")
        tables = {"platform"}
    if "platform" not in tables:
        raise ValueError("missing custom schema journal")
    applied = [line.split("\t") for line in
               custom_sql("SELECT `VERSION`,digest FROM platform ORDER BY `VERSION`;").splitlines()]
    steps = sorted(custom.glob("[0-9]*.sql"))
    if len(applied) > len(steps):
        raise ValueError("custom schema journal ahead of candidate")
    expected_tables = {"platform"}
    for (recorded_version, recorded_digest), step in zip(applied, steps):
        version, table = step.stem.split("_", 1)
        # Existing lab volumes may have been prepared from a Windows checkout.
        lf = step.read_bytes().replace(b"\r\n", b"\n")
        digests = {hashlib.sha256(data).hexdigest() for data in (lf, lf.replace(b"\n", b"\r\n"))}
        if recorded_version != str(int(version)) or recorded_digest not in digests:
            raise ValueError(f"custom schema journal drift at {step.name}")
        expected_tables.add(table)
    if tables != expected_tables:
        raise ValueError("custom schema does not match the journal; check for partial DDL")
    for step in steps[len(applied):]:
        version, table = step.stem.split("_", 1)
        custom_sql(step.read_text())
        custom_sql(f"INSERT INTO platform(`VERSION`,digest) "
                   f"VALUES({int(version)},'{hashlib.sha256(step.read_bytes()).hexdigest()}');")
        expected_tables.add(table)

    # Narrow the bootstrap-only schema grant after provisioning the journal.
    runtime_grants = {table: ("SELECT, INSERT, UPDATE, DELETE" if table == "device_command_wakes"
                              else "SELECT, INSERT, DELETE" if table == "device_request_replays"
                              else "SELECT, INSERT, UPDATE")
                      for table in expected_tables - {"platform"}}
    for table, grant in sorted(runtime_grants.items()):
        sql(f"GRANT {grant} ON fleet_custom.`{table}` TO 'custom_app'@'%';")
    grants = sql("SHOW GRANTS FOR 'custom_app'@'%';").splitlines()
    schema_grant = "GRANT SELECT, INSERT, UPDATE, DELETE ON `fleet_custom`.* TO `custom_app`@`%`"
    if schema_grant in grants:
        sql("REVOKE SELECT, INSERT, UPDATE, DELETE ON fleet_custom.* FROM 'custom_app'@'%';")
    expected = {"GRANT USAGE ON *.* TO `custom_app`@`%`"}
    expected.update(f"GRANT {grant} ON `fleet_custom`.`{table}` TO `custom_app`@`%`"
                    for table, grant in runtime_grants.items())
    if set(sql("SHOW GRANTS FOR 'custom_app'@'%';").splitlines()) != expected:
        raise ValueError("custom app account grant drift")
    print("Fleet journals present; custom schema versioned; runtime DML limited to non-journal tables")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--project", default=PROJECT, help="isolated Compose project name")
    args = parser.parse_args()
    prepare(args.directory.resolve(), project=args.project)
