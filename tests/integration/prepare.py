"""Prepare only the Compose integration project's two lab databases."""
import argparse
from pathlib import Path
import os
import re
import subprocess

PROJECT = "fleet-platform-integration"
HERE = Path(__file__).resolve().parent


def prepare(directory):
    dotenv = directory / ".env"
    config = dict(line.split("=", 1) for line in dotenv.read_text().splitlines())
    # Do not inherit project overrides, production Fleet settings, or a remote Docker host.
    env = {key: os.environ[key] for key in ("PATH", "HOME")}
    env.update(config)
    compose = ["docker", "--context", "default", "compose", "-p", PROJECT,
               "--env-file", str(dotenv), "-f", str(HERE / "compose.yaml")]
    subprocess.run(compose + ["config", "--quiet"], env=env, check=True)
    subprocess.run(compose + ["up", "-d", "--wait", "mysql", "redis"], env=env, check=True)
    migration_env = dict(env, FLEET_MYSQL_PASSWORD=config["LAB_CORE_DDL_PASSWORD"])
    subprocess.run(compose + ["run", "--rm", "--no-deps", "-T", "--interactive=false",
                               "-e", "FLEET_MYSQL_USERNAME=core_ddl",
                               "-e", "FLEET_MYSQL_PASSWORD", "fleet", "prepare", "db", "--no-prompt"],
                   stdin=subprocess.DEVNULL, env=migration_env, check=True)

    def sql(query):
        return subprocess.check_output(
            compose + ["exec", "-T", "mysql", "sh", "-ec",
                       'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -BN'],
            input=query, text=True, env=env,
        )

    tables = sql("SELECT TABLE_NAME FROM information_schema.TABLES "
                 "WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE'").split()
    if not {"migration_status_data", "migration_status_tables"} <= set(tables):
        raise ValueError("missing Fleet journals")
    if not all(re.fullmatch("[a-zA-Z0-9_]+", table) for table in tables):
        raise ValueError("unexpected table identifier")
    sql("\n".join(f"GRANT INSERT, UPDATE, DELETE ON fleet_core.`{table}` TO 'core_app'@'%';"
                  for table in tables if table not in ("migration_status_data", "migration_status_tables")))
    print("Fleet journals present; runtime DML available only on non-journal tables")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    prepare(parser.parse_args().directory.resolve())
