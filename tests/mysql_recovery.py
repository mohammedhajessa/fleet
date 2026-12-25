"""Disposable TD exercise. No connection parameters, host mounts or published ports."""
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
import os
from pathlib import Path
import secrets
import subprocess
import time

IMAGE = "mysql@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00"
SQL = Path(__file__).resolve().parents[1] / "custom/database"
STEPS = [SQL / name for name in ("001_reservations.sql", "002_outbox.sql",
                                  "003_enrollment_tokens.sql", "004_enrollment.sql",
                                  "005_device_reports.sql", "006_device_commands.sql",
                                  "007_device_signing_keys.sql", "008_device_request_replays.sql",
                                  "009_device_key_activations.sql", "010_device_key_recoveries.sql",
                                   "011_device_command_wakes.sql", "012_device_key_rotations.sql",
                                   "013_dpc_apps.sql", "014_dpc_app_assignments.sql",
                                   "015_dpc_app_assignments.sql", "016_dpc_profiles.sql",
                                   "017_dpc_profile_targets.sql", "018_dpc_host_profile_states.sql",
                                   "019_dpc_remote_sessions.sql", "020_dpc_remote_session_audit.sql",
                                   "021_dpc_file_sessions.sql", "022_dpc_file_audit.sql")]
RUNTIME_TABLES = list(dict.fromkeys(step.stem.split("_", 1)[1] for step in STEPS))


def check(condition, message):
    if not condition:
        raise AssertionError(message)


class Fixture:
    def __init__(self):
        self.password = {u: secrets.token_hex(24) for u in ("root", "ddl", "app")}
        self.container = subprocess.check_output([
            "docker", "run", "--pull=never", "-d", "--network=none",
            "--tmpfs", "/var/lib/mysql:rw,size=768m", "-e", "MYSQL_ROOT_PASSWORD",
            IMAGE, "--skip-networking"], text=True,
            env=dict(os.environ, MYSQL_ROOT_PASSWORD=self.password["root"])).strip()

    def run(self, sql, user="root", *, denied=None, dump=False):
        command = (["mysqldump", "--single-transaction", "--skip-comments",
                    "--hex-blob", "--set-gtid-purged=OFF", "--databases", "fleet_custom"]
                   if dump else ["mysql", "-N", "-B", "--binary-mode", "-u", user])
        proc = subprocess.run(["docker", "exec", "-i", "-e", "MYSQL_PWD",
                               self.container, *command], input=sql, text=True,
                              env=dict(os.environ, MYSQL_PWD=self.password[user]),
                              capture_output=True, timeout=20)
        if denied:
            check(proc.returncode and f"ERROR {denied} " in proc.stderr, "unexpected denial")
        elif proc.returncode:
            # Print only the error code: statements may contain temporary passwords.
            raise RuntimeError(" ".join(proc.stderr.split()[:2]))
        return proc.stdout.strip()

    def start(self):
        for _ in range(60):
            try:
                # The entrypoint runs a temporary server before exec'ing mysqld.
                if subprocess.check_output(["docker", "exec", self.container, "cat",
                                            "/proc/1/comm"]).strip() == b"mysqld":
                    version = self.run("SELECT VERSION()")
                    break
            except RuntimeError:
                pass
            time.sleep(1)
        else:
            raise RuntimeError("MySQL startup timeout")
        check(version.startswith("8.4."), "wrong MySQL version")
        print("MySQL", version)
        self.run(f"""CREATE DATABASE fleet_custom;
            CREATE USER ddl@localhost IDENTIFIED BY '{self.password["ddl"]}';
            CREATE USER app@localhost IDENTIFIED BY '{self.password["app"]}';
            GRANT CREATE, ALTER, REFERENCES, SELECT, INSERT ON fleet_custom.* TO ddl@localhost;""")

    def close(self):
        subprocess.run(["docker", "rm", "-f", self.container], check=True,
                       stdout=subprocess.DEVNULL)

    def custom(self, sql, user="ddl", **kwargs):
        return self.run("USE fleet_custom;\n" + sql, user, **kwargs)

    def migrate(self, interrupt=False, steps=STEPS):
        tables = set(self.custom("SHOW TABLES").splitlines())
        if not tables:
            self.custom("CREATE TABLE platform (id INT PRIMARY KEY, digest CHAR(64) NOT NULL)")
            tables.add("platform")
        check("platform" in tables, "missing journal")
        rows = self.custom("SELECT id,digest FROM platform ORDER BY id").splitlines()
        plan = [(p.stem.split("_", 1)[1], p.read_bytes()) for p in steps]
        expected = [f"{i}\t{sha256(data).hexdigest()}" for i, (_, data) in enumerate(plan, 1)]
        check(rows == expected[:len(rows)], "journal drift")
        check(tables == {"platform", *(name for name, _ in plan[:len(rows)])}, "partial DDL")
        for i in range(len(rows), len(plan)):
            self.custom(plan[i][1].decode())
            if interrupt:
                return
            self.custom(f"INSERT INTO platform VALUES ({i+1},'{expected[i].split()[1]}')")

    def grant_runtime(self):
        for table, grant in self.runtime_grants().items():
            self.run(f"GRANT {grant} ON fleet_custom.{table} TO app@localhost")

    def verify_runtime(self):
        grants = self.run("SHOW GRANTS", "app").splitlines()
        expected = {"GRANT USAGE ON *.* TO `app`@`localhost`"}
        for table, grant in self.runtime_grants().items():
            expected.add(f"GRANT {grant} ON `fleet_custom`.`{table}` TO `app`@`localhost`")
        check(set(grants) == expected, "privilege drift")

    @staticmethod
    def runtime_grants():
        return {table: ("SELECT, INSERT, UPDATE, DELETE" if table == "device_command_wakes"
                        else "SELECT, INSERT, DELETE" if table == "device_request_replays"
                        else "SELECT, INSERT, UPDATE")
                for table in RUNTIME_TABLES}


def rejects(action, reason):
    try:
        action()
    except AssertionError as error:
        if str(error) == reason:
            return
        raise
    raise AssertionError("accepted " + reason)


def race(action):
    with ThreadPoolExecutor(4) as pool:
        return list(pool.map(lambda _: action(), range(4)))


def coordination(db):
    def app(sql, **kwargs):
        return db.custom(sql, "app", **kwargs)

    def operation(name):
        return (SQL / "operations" / f"{name}.sql").read_text()

    identity = """SET @operation='op', @fingerprint=UNHEX(SHA2('request',256)),
        @uuid=UNHEX(REPEAT('ab',16)), @team=2, @generation=1;"""
    reserve = identity + operation("reserve")
    check(race(lambda: app(reserve)) == ["1"] * 4, "reservation race")
    check(app(reserve.replace("request", "conflict")) == "0", "conflicting retry")
    check(app(reserve.replace("'op'", "'other'")) == "0", "UUID collision")
    observation = identity + """SET @observed_id=7, @observed_team=2,
        @observed_uuid=@uuid, @outcome='unique';"""
    reconcile = operation("reconcile")
    activate = observation + reconcile
    app(observation.replace("'unique'", "'unavailable'") + reconcile)
    app(activate.removesuffix("COMMIT;\n"))  # Disconnect before COMMIT.
    check(app("SELECT state FROM reservations; SELECT COUNT(*) FROM outbox") == "reserved\n0",
          "partial activation")
    race(lambda: app(activate))
    check(app("SELECT COUNT(*) FROM outbox") == "1", "duplicate or missing event")
    claim = "SET @event='op', @lease_seconds=30;" + operation("claim")
    finish = "SET @event='op', @epoch={};" + operation("complete")
    for epoch in (1, 2):
        check(sorted(race(lambda: app(claim))) == ["", "", "", str(epoch)], "lease race")
        if epoch == 1:
            db.custom("UPDATE outbox SET lease_until=NOW(6)-INTERVAL 1 SECOND", "root")
            check(app(finish.format(1)) == "0", "expired writer")
    check(app(finish.format(1)) == "0", "stale epoch")
    check(sorted(race(lambda: app(finish.format(2)))) == ["0", "0", "0", "1"], "duplicate effect")
    app("INSERT INTO outbox(event_id,operation_id,generation) VALUES ('pending','op',1)")
    for i, change in enumerate([("@outcome='unique'", "@outcome='ambiguous'"),
                                ("@observed_team=2", "@observed_team=3"),
                                ("@observed_uuid=@uuid", "@observed_uuid=NULL")]):
        def candidate(statement):
            return statement.replace("'op'", f"'case{i}'").replace("'ab'", f"'b{i}'")
        check(app(candidate(reserve)) == "1", "second reservation")
        app(candidate(observation).replace(*change) + reconcile)
        app(candidate(observation) + reconcile)
        check(app(f"SELECT state,generation FROM reservations WHERE operation_id='case{i}'")
              == "quarantined\t2", "ambiguous mapping reopened")
    check(app("SELECT COUNT(*) FROM outbox") == "2", "quarantine emitted event")
    check(app(reserve.replace("'op'", "'collision'").replace("'ab'", "'cd'")) == "1",
          "host collision reservation")
    app(observation.replace("'op'", "'collision'").replace("'ab'", "'cd'") + reconcile,
        denied=1062)
    check(app("SELECT state FROM reservations WHERE operation_id='collision'") == "reserved",
          "duplicate host activated")
    print("reservation, lost commit, replay, expiry, takeover and single completion passed")


def exercise(db):
    db.start()
    db.migrate(interrupt=True)
    rejects(db.migrate, "partial DDL")
    # Discard only the interrupted, empty disposable schema. Never repair its journal.
    db.run("DROP DATABASE fleet_custom; CREATE DATABASE fleet_custom")
    db.migrate(steps=STEPS[:1])
    db.migrate()
    db.migrate()
    db.grant_runtime()
    db.verify_runtime()
    db.custom("DELETE FROM platform", "app", denied=1142)
    db.run("GRANT DELETE ON fleet_custom.platform TO app@localhost")
    rejects(db.verify_runtime, "privilege drift")
    db.run("REVOKE DELETE ON fleet_custom.platform FROM app@localhost")
    db.verify_runtime()
    coordination(db)
    witness = """SELECT * FROM platform ORDER BY id;
        SELECT operation_id,HEX(fingerprint),HEX(proposed_uuid),host_id,team_id,generation,state
        FROM reservations ORDER BY operation_id; SELECT * FROM outbox ORDER BY event_id;"""
    before = db.custom(witness)
    expected_tables = db.custom("SHOW CREATE TABLE reservations; SHOW CREATE TABLE outbox")
    backup = db.run("", dump=True)
    db.run("REVOKE UPDATE ON fleet_custom.outbox FROM app@localhost")
    rejects(db.verify_runtime, "privilege drift")
    db.custom("UPDATE outbox SET epoch=9", "app", denied=1142)
    db.custom("UPDATE platform SET digest='changed' WHERE id=1", "root")
    rejects(db.migrate, "journal drift")
    db.custom("DELETE FROM platform WHERE id=1", "root")
    rejects(db.migrate, "journal drift")
    db.run("DROP DATABASE fleet_custom")
    db.run(backup)
    db.migrate()
    check(db.custom(witness) == before, "restore mismatch")
    check(db.custom("SHOW CREATE TABLE reservations; SHOW CREATE TABLE outbox") == expected_tables,
          "schema restore mismatch")
    db.grant_runtime()
    db.verify_runtime()
    db.custom("""SET @operation='op', @generation=1, @outcome='deleted',
        @fingerprint=UNHEX(SHA2('request',256));""" +
        (SQL / "operations/reconcile.sql").read_text(), "app")
    check(db.custom("""SELECT COUNT(*) FROM outbox e JOIN reservations r USING(operation_id)
        WHERE e.generation=r.generation AND r.state='active'""") == "0", "revocation fence")
    print("drift, revoked writes, custom restore, generation fence passed; witness",
          sha256(before.encode()).hexdigest())


if __name__ == "__main__":
    fixture = Fixture()
    try:
        exercise(fixture)
    finally:
        fixture.close()
