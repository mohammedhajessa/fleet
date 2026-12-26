"""Verify the approved pin and test a disposable source composition offline."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
UP = ROOT / "upstream/fleet"
PIN = json.loads((ROOT / "tooling/composition.json").read_text())
TARGET = "server/fleetcustom"


def git(*args, cwd=ROOT):
    return subprocess.check_output(["git", "--no-optional-locks", *args], cwd=cwd).decode().strip()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify(plan):
    require(plan["overlays"] == {"custom/backend": TARGET} and plan["patches"] == [],
            "unexpected composition inputs")
    require(plan["services"] == ["fleet", "remote-gateway", "mysql", "redis"], "runtime drift")
    require(git("config", "-f", ".gitmodules", "--get", "submodule.fleet.url") == plan["url"]
            and git("config", "-f", ".gitmodules", "--get", "submodule.fleet.path") == "upstream/fleet",
            "wrong upstream")
    require(git("ls-tree", "HEAD", "upstream/fleet").split() ==
            ["160000", "commit", plan["commit"], "upstream/fleet"], "wrong Gitlink")
    require(not UP.is_symlink() and UP.resolve() == UP and
            git("rev-parse", "HEAD", "HEAD^{tree}", cwd=UP).splitlines() ==
            [plan["commit"], plan["tree"]], "unexpected Fleet source")
    require(not git("status", "--porcelain", "--untracked-files=all", cwd=UP), "dirty upstream")
    require(not git("status", "--porcelain", "--", "custom", "patches", "tooling",
                    "scripts", "tests/foundation.go", ".gitmodules"), "uncommitted composition inputs")
    require(not git("ls-files", "patches"), "patch inputs require separate review")
    for path in git("ls-files").splitlines():
        require(not path.endswith((".apk", ".jks", ".p12", ".key", ".idsig", ".class"))
                and not set(path.split("/")) & {"artifacts", ".gradle", "node_modules"},
                "generated or private file tracked")


def test(source):
    subprocess.run(["go", "test", "-tags=fleetembedded", "-mod=readonly", "-count=1", "./server/fleetcustom/..."],
                   cwd=source, check=True, env=dict(os.environ, GOPROXY="off",
                   GOWORK="off", GOTOOLCHAIN="local", GOFLAGS="", CGO_ENABLED="0"))


def install_probe(source):
    # Only the validation export gets this call. Production startup stays untouched.
    cmd = source / "cmd/fleet"
    serve = cmd / "serve.go"
    original = subprocess.check_output(["git", "show", PIN["commit"] + ":cmd/fleet/serve.go"], cwd=UP)
    anchor = b"\tvar ds fleet.Datastore = mds\n"
    require(serve.resolve() == serve and serve.read_bytes() == original and original.count(anchor) == 1,
            "unexpected serve.go")
    call = (b'\tif err := checkFoundation(cmd.Context(), dbConns.Primary.DB); err != nil {\n'
            b'\t\tinitFatal(err, "foundation ownership check")\n\t\treturn\n\t}\n')
    with (cmd / "foundation_validation.go").open("xb") as target:
        target.write(subprocess.check_output(["git", "show", "HEAD:tests/foundation.go"], cwd=ROOT))
    serve.write_bytes(original.replace(anchor, call + anchor))


def install_enrollment_ui(source, script):
    template = source / "frontend/templates/enroll-ota.html"
    require(not template.is_symlink() and template.is_file(), "unexpected enrollment template")
    data = template.read_bytes()
    require(data.count(b"const getPlatform = () =>") == 1, "unexpected enrollment template")
    anchor = b"        const platform = getPlatform();\n\n        if (isFullyManaged)"
    require(data.count(anchor) == 1, "enrollment mount drift")
    template.write_bytes(data.replace(anchor, script + b"\n" + anchor))


def run(destination=None, enrollment_ui=False):
    require(not enrollment_ui or destination is not None, "UI requires a disposable export")
    verify(PIN)
    # A private index materializes the pinned tree without mutating upstream refs or index.
    with tempfile.TemporaryDirectory(prefix="fleet-foundation-") as work:
        source = Path(work) / "source" if destination is None else destination.resolve()
        require(not source.is_relative_to(ROOT), "validation export must be outside the repository")
        source.mkdir()
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(work) / "index"))
        for args in [["read-tree", PIN["commit"]], ["checkout-index", "--all", "--prefix", str(source)+"/"]]:
            subprocess.run(["git", *args], cwd=UP, env=env, check=True)
        dst = source / TARGET
        require(dst.resolve() == dst and not dst.exists(), "target collision")
        require((source / "go.mod").read_text().startswith("module github.com/fleetdm/fleet/v4\n"),
                "unexpected Fleet Go module")
        digest = hashlib.sha256()
        for row in git("ls-tree", "-r", "HEAD:custom/backend").splitlines():
            mode, kind, oid, path = row.split(maxsplit=3)
            require(mode == "100644" and kind == "blob" and (path.endswith(".go") or path == "go.mod"),
                    "only Go source allowed")
            if path == "go.mod":
                continue
            target = dst / path
            require(target.resolve().is_relative_to(dst), "path escape")
            target.parent.mkdir(parents=True, exist_ok=True)
            data = subprocess.check_output(["git", "cat-file", "blob", oid], cwd=ROOT)
            with target.open("xb") as stream:
                stream.write(data)
            digest.update(row.encode() + b"\n")
        print("Fleet", PIN["commit"], "overlay index SHA256", digest.hexdigest(), flush=True)
        if destination is not None:
            install_probe(source)
            if enrollment_ui:
                install_enrollment_ui(source, subprocess.check_output(
                    ["git", "show", "HEAD:custom/dashboard/enrollment.js"], cwd=ROOT))
        test(source)
    verify(PIN)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--validation-source", type=Path,
                        help="create a fresh external lab export with the test-only startup probe")
    parser.add_argument("--enrollment-ui", action="store_true", help="include the DPC validation mount")
    args = parser.parse_args()
    run(args.validation_source, args.enrollment_ui)
