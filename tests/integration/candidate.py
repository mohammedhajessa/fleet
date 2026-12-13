"""Build a disposable Fleet candidate with the P4-03 registration in WSL."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
PIN = "74050d0ebf40a13febb3b1a1d9273072a9a9a9a0"
# Two independently generated Gate 3 Dashboard exports match this digest.
DASHBOARD = "2bfab15fd6483011a56ff1bd08f79742fab3aebc8db8347a3f044d6854ba2350"
TARGET = Path("server/fleetcustom")
IMPORT = '\tembedded "github.com/fleetdm/fleet/v4/server/fleetcustom/adapters/fleet"\n'
MAKE = ("apiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, redisPool, carveStore,\n"
        "\t\t\t[]endpointer.HandlerRoutesFunc{android_service.GetRoutes(svc, eeAndroidSvc), activityRoutes, "
        "notificationsRoutes, acmeRoutes, chartRoutes}, extra...)")


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def replace_once(contents, old, new):
    if contents.count(old) != 1:
        raise ValueError(f"unexpected anchor: {old[:80]!r}")
    return contents.replace(old, new, 1)


def install_dashboard(source, dashboard):
    template = Path("frontend/templates/react.tmpl")
    assets = dashboard / "assets"
    entries = [dashboard / template, *sorted(assets.rglob("*"))]
    hashed = hashlib.sha256()
    for path in entries:
        if path.is_symlink():
            raise ValueError("unexpected symlink in the Dashboard export")
        if path.is_file():
            hashed.update(str(path.relative_to(dashboard)).encode() + b"\0" + bytes.fromhex(sha(path)))
    if hashed.hexdigest() != DASHBOARD:
        raise ValueError("Dashboard export differs from the verified Fleet build")
    shutil.copyfile(dashboard / template, source / template)
    shutil.copytree(assets, source / "assets", dirs_exist_ok=True)


def build(source, apk, binary, go_bin, cache):
    serve = source / "cmd/fleet/serve.go"
    original = serve.read_bytes()
    if b'"database/sql"' not in original:
        original = original.replace(b'\t"database/sql/driver"\n',
                                    b'\t"database/sql"\n\t"database/sql/driver"\n', 1)
    original = original.replace(b'\t"github.com/fleetdm/fleet/v4/server/service"\n',
                                b'\t"github.com/fleetdm/fleet/v4/server/service"\n' + IMPORT.encode(), 1)
    if original.count(MAKE.encode()) != 1:
        raise ValueError("unexpected MakeHandler anchor")
    hook = ("\t\tvar dpcDB *sql.DB\n\t\tdpcDB, dpcErr := embedded.CustomDatabase()\n"
            "\t\tif dpcErr != nil {\n\t\t\tinitFatal(dpcErr, \"custom enrollment database\")\n\t\t}\n"
            "\t\tdpcAPK, dpcErr := os.ReadFile(os.Getenv(\"FLEET_DPC_APK\"))\n"
            "\t\tif dpcErr != nil {\n\t\t\tinitFatal(dpcErr, \"DPC APK\")\n\t\t}\n")
    replacement = ("\t\tapiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, "
                   "redisPool, carveStore,\n"
                   "\t\t\t[]endpointer.HandlerRoutesFunc{android_service.GetRoutes(svc, eeAndroidSvc), "
                   "activityRoutes, notificationsRoutes, acmeRoutes, chartRoutes, "
                    "embedded.DPCRoutes(ctx, logger, ds, redisWrapperDS, svc, config, "
                    "redis_key_value.New(redisPool), clock.C, dpcDB, dpcAPK, "
                   "os.Getenv(\"FLEET_DPC_SERVER_URL\"))}, "
                   "extra...)")
    serve.write_bytes(original.replace(MAKE.encode(), (hook + replacement).encode(), 1))

    frontend = source / "server/service/frontend.go"
    content = replace_once(
        frontend.read_bytes(), b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n',
        b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n' + IMPORT.encode(),
    )
    anchor = b"\tssnID, ssnDurationSecs, idpURL, err := svc.InitiateMDMSSO"
    frontend.write_bytes(replace_once(content, anchor, b"\trequestURL += embedded.DPCEnrollmentReturnQuery(r)\n" + anchor))

    # Keep Fleet's UUID-based native Android matching away from DPC rows.
    # The marker is set only by the DPC host adapter and carries no credentials.
    mysql = source / "server/datastore/mysql"
    for path, anchor in (
        (mysql / "android.go", b"platform IN ('android', '') ORDER BY (node_key = ?)"),
        (mysql / "hosts.go", b"WHERE uuid = ? AND (platform = 'android') ORDER BY id LIMIT 1"),
    ):
        prefix, order = anchor.split(b" ORDER BY", 1)
        path.write_bytes(replace_once(
            path.read_bytes(), anchor, prefix + b" AND platform_like <> 'fleet-dpc' ORDER BY" + order,
        ))

    sys.path.insert(0, str(ROOT / "scripts"))
    import compose
    compose.install_enrollment_ui(source, (ROOT / "custom/dashboard/enrollment.js").read_bytes())

    version = "github.com/fleetdm/fleet/v4/server/version"
    flags = ("-s -w -X " + version + ".appName=fleet -X " + version + ".version=4.96.0 -X "
             + version + ".revision=" + PIN + " -X " + version + ".goVersion=go1.27.3")
    # Build inside the verified offline toolchain image (provides gcc for CGO).
    command = ("set -e; export CGO_ENABLED=1 GOTOOLCHAIN=local GOPROXY=off GOWORK=off; "
               "/opt/go/bin/go run -mod=readonly github.com/kevinburke/go-bindata/go-bindata "
               "-pkg=bindata -tags full -o=server/bindata/generated.go "
               "frontend/templates/ assets/... server/mail/templates; "
               "/opt/go/bin/go build -mod=readonly -trimpath -tags fleetembedded,full,fts5,netgo "
               "-ldflags '" + flags + "' -o /out/fleet ./cmd/fleet")
    subprocess.run(["docker", "--context", "default", "run", "--rm", "--pull=never", "--network=none",
                    "--user", f"{os.getuid()}:{os.getgid()}",
                    "-v", f"{source}:/src:rw", "-v", f"{go_bin.parent.parent}:/opt/go:ro",
                    "-v", f"{cache}:/home/lab:rw",
                    "-v", f"{binary.parent}:/out:rw", "-e", "HOME=/home/lab",
                    "-e", "PATH=/opt/go/bin:/usr/local/bin:/usr/bin:/bin",
                    "-w", "/src", "node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623",
                    "bash", "-ec", command], check=True)
    return {"fleet_source": PIN, "fleet_serve_sha256": sha(serve),
            "fleet_frontend_sha256": sha(frontend),
            "dashboard_sha256": DASHBOARD, "binary_sha256": sha(binary), "apk_sha256": sha(apk)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="new private Linux directory")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--fleet-source", type=Path, default=ROOT / "upstream/fleet")
    parser.add_argument("--dashboard", type=Path, required=True, help="verified Gate 3 Dashboard export")
    parser.add_argument("--go", type=Path, default=Path.home() / "foundation-lab/go/bin/go")
    parser.add_argument("--cache", type=Path, default=Path.home() / "foundation-lab/cache")
    args = parser.parse_args()
    if not args.directory.is_absolute() or any((p / ".git").exists() for p in args.directory.resolve().parents):
        parser.error("use an absolute directory outside the checkout")
    args.directory.mkdir(mode=0o700, exist_ok=True)
    source = args.directory / "source"
    source.mkdir()
    archive = args.directory / "fleet-source.tar"
    subprocess.run(["git", "-C", args.fleet_source, "archive", "-o", archive, PIN], check=True)
    subprocess.run(["tar", "xf", archive, "-C", source], check=True)
    archive.unlink()
    install_dashboard(source, args.dashboard)
    dst = source / TARGET
    shutil.copytree(ROOT / "custom/backend", dst, ignore=shutil.ignore_patterns("go.mod"))
    receipt = build(source, args.apk, args.directory / "fleet", args.go, args.cache)
    (args.directory / "build.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    main()
