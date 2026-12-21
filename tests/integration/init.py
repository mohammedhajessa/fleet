"""Generate credentials and the first-start MySQL seed outside the checkout."""
import argparse
import os
from pathlib import Path
import secrets


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="new private Linux directory")
    parser.add_argument("--fleet-image", required=True)
    parser.add_argument("--dpc-apk", required=True, type=Path)
    parser.add_argument("--port", type=int, default=19184)
    parser.add_argument("--server-url", default=None)
    args = parser.parse_args()
    if not args.dpc_apk.is_file():
        parser.error("DPC APK must be a verified local file")
    if not 1024 <= args.port <= 65535:
        parser.error("use a non-privileged port")
    if not args.directory.is_absolute() or any(
        (parent / ".git").exists() for parent in args.directory.resolve().parents
    ):
        parser.error("use an absolute directory outside the checkout")
    args.directory.mkdir(mode=0o700)
    seed = args.directory / "init.sql"
    accounts = {
        user: secrets.token_hex(24)
        for user in ("core_app", "core_ddl", "custom_app", "custom_ddl")
    }
    sql = []
    for owner in ("core", "custom"):
        schema = f"fleet_{owner}"
        sql.append(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        for role, grant in (("app", "SELECT, INSERT, UPDATE, DELETE"), ("ddl", "ALL PRIVILEGES")):
            user = f"{owner}_{role}"
            sql.extend(
                (f"CREATE USER '{user}'@'%' IDENTIFIED BY '{accounts[user]}';",
                 f"GRANT {grant} ON {schema}.* TO '{user}'@'%';")
            )
    # The internal mysql user needs to read the bind mount; the parent is private.
    seed.write_text("\n".join(sql) + "\n")
    seed.chmod(0o644)
    values = {
        "LAB_FLEET_IMAGE": args.fleet_image,
        "LAB_FLEET_PORT": args.port,
        "LAB_DPC_APK": args.dpc_apk.resolve(),
        "LAB_DATABASE_INIT": seed,
        "LAB_MYSQL_PASSWORD": secrets.token_hex(24),
        "LAB_REDIS_PASSWORD": secrets.token_hex(24),
        "LAB_APP_TOKEN_KEY": secrets.token_hex(32),
        "LAB_SERVER_PRIVATE_KEY": secrets.token_urlsafe(32),
        "LAB_DPC_SERVER_URL": args.server_url or f"http://127.0.0.1:{args.port}",
        **{f"LAB_{user.upper()}_PASSWORD": password for user, password in accounts.items()},
    }
    with open(args.directory / ".env", "x", opener=private_file) as env:
        for key, value in values.items():
            print(f"{key}={value}", file=env)


def private_file(name, flags):
    return os.open(name, flags, 0o600)


if __name__ == "__main__":
    main()
