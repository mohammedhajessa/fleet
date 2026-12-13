"""Run P4-03 end-to-end in the isolated Ubuntu WSL Compose project."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

HERE = Path(__file__).resolve().parent
IMAGE_BASE = "fleet-platform-lab:p403-"


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("candidate", type=Path, help="private candidate directory")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--lab", required=True, type=Path, help="existing private integration lab")
    parser.add_argument("--dev-license", action="store_true", help="use Fleet's native lab-only development license")
    args = parser.parse_args()

    candidate = args.candidate.resolve()
    build = json.loads((candidate / "build.json").read_text())
    if build["binary_sha256"] != sha(candidate / "fleet") or build["apk_sha256"] != sha(args.apk):
        raise ValueError("candidate inputs do not match the build receipt")
    tier = "development-premium" if args.dev_license else "free"
    tag = f"{IMAGE_BASE}{build['binary_sha256'][:12]}-{tier}"
    context = Path(tempfile.mkdtemp(prefix="docker-", dir=candidate))
    (context / "Dockerfile").write_bytes((HERE / "Dockerfile").read_bytes())
    (context / "fleet").write_bytes((candidate / "fleet").read_bytes())
    subprocess.run(["docker", "--context", "default", "build", "--network=none", "--build-arg",
                    "FLEET_REVISION=" + build["fleet_source"], "--build-arg",
                    "FLEET_BINARY_SHA256=" + build["binary_sha256"],
                    "-t", tag, context], check=True)

    # Reuse the existing namespaced lab volumes and credentials. Replacing the
    # MySQL volume would discard synthetic fixture history without authorization.
    lab = candidate / "lab"
    lab.mkdir(exist_ok=True)
    source_lab = args.lab.resolve()
    envfile = lab / ".env"
    values = dict(line.split("=", 1) for line in source_lab.joinpath(".env").read_text().splitlines())
    port = values.get("LAB_FLEET_PORT", "19184")
    values.update(LAB_FLEET_IMAGE=tag, LAB_DPC_APK=str(args.apk.resolve()),
                  LAB_DPC_SERVER_URL=f"http://127.0.0.1:{port}")
    envfile.write_text("".join(f"{key}={value}\n" for key, value in values.items()))
    envfile.chmod(0o600)
    shutil.copyfile(source_lab / "admin.pass", lab / "admin.pass")
    (lab / "admin.pass").chmod(0o600)
    env = {key: os.environ[key] for key in ("PATH", "HOME")}
    subprocess.run(["python3", "-B", HERE / "prepare.py", lab], env=env, check=True)

    compose = ["docker", "--context", "default", "compose", "-p", "fleet-platform-integration",
                "--env-file", str(envfile), "-f", str(HERE / "compose.yaml")]
    if args.dev_license:
        override = lab / "development.yaml"
        override.write_text("services:\n  fleet:\n    command: [serve, --dev_license]\n")
        compose += ["-f", str(override)]
    subprocess.run(compose + ["up", "-d", "fleet"], env=env, check=True)
    for _ in range(40):
        probe = subprocess.run(["curl", "--noproxy", "*", "--max-time", "2", "-fsS",
                                values["LAB_DPC_SERVER_URL"] + "/healthz"],
                               capture_output=True)
        if probe.returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError("Fleet did not become healthy")

    subprocess.run(["python3", "-B", HERE / "enrollment_lab.py",
                    "--port", port,
                    "--admin-password-file", str(lab / "admin.pass"),
                    "--apk-sha256", build["apk_sha256"]], env=env, check=True)
    image = subprocess.check_output(["docker", "--context", "default", "image", "inspect",
                                     "--format", "{{.Id}}", tag], text=True, env=env).strip()
    print(f"P4-03 enrollment smoke passed: {image}, Fleet {build['fleet_source']}, "
          f"binary {build['binary_sha256']}, APK {build['apk_sha256']}", flush=True)


if __name__ == "__main__":
    main()
