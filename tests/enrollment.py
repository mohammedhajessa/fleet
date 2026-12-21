"""Build and run TE on a disposable MySQL socket, with the pinned upstream module."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from mysql_recovery import STEPS, Fixture, check, sha256

ROOT = Path(__file__).resolve().parents[1]


def main():
    import argparse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", default=".", help="Go test selection")
    args = parser.parse_args()
    manifest = json.loads((ROOT / "docs/android/android-release-manifest.json").read_text())
    apk = ROOT / "artifacts/android/152/fleet-dpc-152-experimental.apk"
    check(sha256(apk.read_bytes()).hexdigest() == manifest["sha256"], "APK drift")
    with tempfile.TemporaryDirectory() as work:
        target = Path(work) / "server/fleetcustom"
        shutil.copytree(ROOT / "custom/backend", target, ignore=shutil.ignore_patterns("go.mod"))
        for name in ("enrollment_test.go", "key_activation_test.go", "trusted_enrollment_test.go"):
            shutil.copy(ROOT / "tests" / name, target / "modules/android")
        for name in ("go.mod", "go.sum"):
            shutil.copy(ROOT / "upstream/fleet" / name, work)
        binary = Path(work) / "enrollment.test"
        subprocess.run(["go", "test", "-mod=readonly", "-c", "-o", binary,
                        "./server/fleetcustom/modules/android"], cwd=work, check=True,
                       env=dict(os.environ, CGO_ENABLED="0", GOPROXY="off", GOWORK="off",
                                GOTOOLCHAIN="local"))
        db = Fixture()
        try:
            db.start()
            db.migrate(steps=STEPS[:4])
            db.migrate()
            db.grant_runtime()
            db.verify_runtime()
            for path, name in ((binary, "enrollment.test"), (apk, "fixture.apk")):
                subprocess.run(["docker", "cp", path, f"{db.container}:/tmp/{name}"], check=True)
            subprocess.run(["docker", "exec", "-e", "FIXTURE_PASSWORD", db.container,
                             "/tmp/enrollment.test", "-test.v", "-test.timeout=60s", "-test.run=" + args.run],
                           env=dict(os.environ, FIXTURE_PASSWORD=db.password["app"]), check=True)
        finally:
            db.close()


if __name__ == "__main__":
    main()
