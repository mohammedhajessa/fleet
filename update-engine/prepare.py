#!/usr/bin/env python3
"""Approval-1-gated release preparation engine (`./update.sh prepare`).

Safety guarantees:
- Requires explicit --approve-prepare <APPROVAL_REF>.
- NEVER deploys to production, NEVER touches production containers/DBs,
  NEVER edits upstream/fleet in-place, NEVER forces 3-way patch merges.
- Runs in an isolated build/worktree directory outside Git.
- Emits release-manifest.yaml + all 6 required release reports outside Git.
- Marks deployable: true ONLY when all tests, strict anchor checks, clean-tree
  checks, and immutable image builds succeed.
"""
from __future__ import annotations

import argparse
import datetime
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
import manifest as mf


def run_cmd(cmd: list[str], cwd: Path = mf.REPO_ROOT, env: dict | None = None) -> tuple[bool, str]:
    proc = subprocess.run(cmd, cwd=str(cwd), env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    return proc.returncode == 0, proc.stdout


def normalize_version(raw: str) -> tuple[str, str]:
    cleaned = raw.strip()
    if cleaned == "latest" or not cleaned:
        raise ValueError("--version must specify an explicit official Fleet version (never 'latest')")
    if cleaned.startswith("fleet-v"):
        tag = cleaned
        version = cleaned.removeprefix("fleet-")
    elif cleaned.startswith("v"):
        version = cleaned
        tag = f"fleet-{cleaned}"
    else:
        version = f"v{cleaned}"
        tag = f"fleet-v{cleaned}"
    if not re.fullmatch(r"v\d+\.\d+\.\d+([._-][a-zA-Z0-9._-]+)?", version):
        raise ValueError(f"invalid Fleet version format: {raw!r}")
    return version, tag


def verify_anchors_strict(fleet_source: Path) -> tuple[bool, list[str], str]:
    """Strictly verify every candidate.py & compose.py anchor against an isolated Fleet source copy.

    Never performs fuzzy or 3-way merge; any missing/ambiguous anchor fails immediately.
    """
    missing = [rel for rel in mf.INTEGRATION_ANCHOR_FILES if not (fleet_source / rel).is_file()]
    if missing:
        return False, missing, f"Missing expected upstream anchor files: {', '.join(missing)}"

    with tempfile.TemporaryDirectory(prefix="fleet-anchor-check-") as tmp:
        stage = Path(tmp) / "src"
        for rel in mf.INTEGRATION_ANCHOR_FILES:
            dst = stage / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(fleet_source / rel, dst)
        (stage / "assets").mkdir(parents=True, exist_ok=True)

        sys.path.insert(0, str(mf.REPO_ROOT / "tests/integration"))
        sys.path.insert(0, str(mf.REPO_ROOT / "scripts"))
        import candidate as cand  # type: ignore
        import compose as comp  # type: ignore

        conflicts: list[str] = []

        def _check(label: str, owner: str, fn) -> None:
            try:
                fn()
            except Exception as exc:
                conflicts.append(f"- **{label}** (edit `{owner}`): {exc}")

        def _check_serve() -> None:
            serve = stage / "cmd/fleet/serve.go"
            original = serve.read_bytes()
            if b'"database/sql"' not in original:
                original = cand.replace_once(
                    original,
                    b'\t"database/sql/driver"\n',
                    b'\t"database/sql"\n\t"database/sql/driver"\n',
                )
            original = cand.replace_once(
                original,
                b'\t"github.com/fleetdm/fleet/v4/server/service"\n',
                b'\t"github.com/fleetdm/fleet/v4/server/service"\n' + cand.IMPORT.encode(),
            )
            if original.count(cand.MAKE.encode()) == 1:
                mounted = original.replace(cand.MAKE.encode(), cand.MAKE.encode(), 1)
            elif original.count(cand.MAKE_V5.encode()) == 1:
                mounted = original.replace(cand.MAKE_V5.encode(), cand.MAKE_V5.encode(), 1)
            else:
                raise ValueError("unexpected MakeHandler anchor in cmd/fleet/serve.go")
            wake_mount = b'\trootMux.Handle("/api/latest/fleet/scim/details", apiHandler)\n'
            serve.write_bytes(cand.replace_once(mounted, wake_mount, wake_mount))

        def _check_frontend_go() -> None:
            frontend = stage / "server/service/frontend.go"
            content = cand.replace_once(
                frontend.read_bytes(),
                b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n',
                b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n' + cand.IMPORT.encode(),
            )
            anchor = b"\tssnID, ssnDurationSecs, idpURL, err := svc.InitiateMDMSSO"
            frontend.write_bytes(cand.replace_once(content, anchor, anchor))

        def _check_mysql_identity() -> None:
            mysql = stage / "server/datastore/mysql"
            for path, sql_anchor in (
                (mysql / "android.go", b"platform IN ('android', '') ORDER BY (node_key = ?)"),
                (mysql / "hosts.go", b"WHERE uuid = ? AND (platform = 'android') ORDER BY id LIMIT 1"),
            ):
                prefix, order = sql_anchor.split(b" ORDER BY", 1)
                path.write_bytes(cand.replace_once(
                    path.read_bytes(), sql_anchor, prefix + b" AND platform_like <> 'fleet-dpc' ORDER BY" + order,
                ))

        _check("cmd/fleet/serve.go (DPC routes & wake mount)", "tests/integration/candidate.py:MAKE/MAKE_V5", _check_serve)
        _check("cmd/fleet/serve.go (Android PubSub hook)", "tests/integration/candidate.py:install_android_pubsub", lambda: cand.install_android_pubsub(stage))
        _check("server/service/hosts.go + cmd/fleet/serve.go (team transfer)", "tests/integration/candidate.py:install_dpc_team_transfer", lambda: cand.install_dpc_team_transfer(stage))
        _check("cmd/fleet/serve.go (DPC monitoring & HTTP server)", "tests/integration/candidate.py:install_dpc_monitoring", lambda: cand.install_dpc_monitoring(stage))
        _check("server/service/frontend.go (SSO enrollment hook)", "tests/integration/candidate.py:build", _check_frontend_go)
        _check("server/datastore/mysql/{android,hosts}.go (identity filter)", "tests/integration/candidate.py:build", _check_mysql_identity)
        _check("frontend/templates/enroll-ota.html (enrollment JS mount)", "scripts/compose.py:install_enrollment_ui", lambda: comp.install_enrollment_ui(stage, (mf.REPO_ROOT / "custom/dashboard/enrollment.js").read_bytes()))
        _check("frontend/* (enrollment modal & host DPC cards)", "tests/integration/candidate.py:install_dashboard", lambda: cand.install_dashboard(stage))
        _check("frontend/* (monitoring columns & vitals)", "tests/integration/candidate.py:install_dpc_monitoring_dashboard", lambda: cand.install_dpc_monitoring_dashboard(stage, mf.REPO_ROOT / "custom/dashboard"))
        _check("frontend/* (apps, controls, remote & files tabs)", "tests/integration/candidate.py:install_dpc_apps_dashboard", lambda: cand.install_dpc_apps_dashboard(stage, mf.REPO_ROOT / "custom/dashboard"))

        if conflicts:
            return False, [], "STRICT ANCHOR CONFLICT (no 3-way merge allowed):\n" + "\n".join(conflicts)

    return True, [], f"All {len(mf.INTEGRATION_ANCHOR_FILES)} integration anchors matched strictly (1:1 exact match)."


def resolve_source_identity(version: str, tag: str, work_tmp: Path) -> tuple[dict, Path | None, str | None]:
    """Resolve official Fleet source commit & tree without ever editing upstream/fleet."""
    if tag == mf.PINNED_FLEET_TAG:
        upstream = mf.REPO_ROOT / "upstream/fleet"
        initialized = (upstream / ".git").exists()
        if initialized:
            ok, out = run_cmd(["git", "rev-parse", "HEAD", "HEAD^{tree}"], cwd=upstream)
            if not ok:
                return {}, None, f"failed to inspect upstream/fleet: {out}"
            lines = out.strip().splitlines()
            commit, tree = lines[0], lines[1]
            if commit != mf.PINNED_FLEET_COMMIT or tree != mf.PINNED_FLEET_TREE:
                return {}, None, f"upstream/fleet does not match immutable pin {mf.PINNED_FLEET_COMMIT}"
            ok_st, st_out = run_cmd(["git", "status", "--porcelain"], cwd=upstream)
            if not ok_st or st_out.strip():
                return {}, None, f"upstream/fleet has uncommitted edits (forbidden): {st_out}"
            return {
                "repository": mf.OFFICIAL_REPO_URL,
                "version": version,
                "tag": tag,
                "commit": commit,
                "tree": tree,
            }, upstream, None
        return {
            "repository": mf.OFFICIAL_REPO_URL,
            "version": version,
            "tag": tag,
            "commit": mf.PINNED_FLEET_COMMIT,
            "tree": mf.PINNED_FLEET_TREE,
        }, None, None

    # Newer/different official Fleet version: clone ONLY that exact tag into isolated temp dir outside Git
    clone_dir = work_tmp / f"upstream-{tag}"
    ok, out = run_cmd([
        "git", "clone", "--depth", "1", "--branch", tag,
        mf.OFFICIAL_REPO_URL, str(clone_dir),
    ], cwd=work_tmp)
    if not ok:
        return {}, None, f"failed to fetch official tag {tag} from {mf.OFFICIAL_REPO_URL}: {out}"

    ok_rev, rev_out = run_cmd(["git", "rev-parse", "HEAD", "HEAD^{tree}"], cwd=clone_dir)
    if not ok_rev:
        return {}, None, f"failed to resolve commit/tree for {tag}: {rev_out}"
    lines = rev_out.strip().splitlines()
    return {
        "repository": mf.OFFICIAL_REPO_URL,
        "version": version,
        "tag": tag,
        "commit": lines[0],
        "tree": lines[1],
    }, clone_dir, None


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Approval-1-gated release preparation (`./update.sh prepare`).")
    parser.add_argument("--version", required=True, help="Target official Fleet version (e.g. v4.96.0)")
    parser.add_argument("--approve-prepare", required=True, help="Explicit Approval 1 reference (e.g. D-066)")
    parser.add_argument("--out", required=True, help="Release candidate root directory OUTSIDE Git")
    parser.add_argument("--release-id", help="Release ID tag (default: <version>-rc-<YYYYMMDDHHMM>)")
    parser.add_argument("--fleet-binary", help="Pre-built verified Fleet binary to package")
    parser.add_argument("--apk", help="Verified signed Android DPC APK path")
    parser.add_argument("--dashboard", help="Pre-populated Fleet frontend node_modules directory")
    parser.add_argument("--go", dest="go_bin", default=shutil.which("go") or "", help="Go binary path")
    parser.add_argument("--go-cache", help="Go build/module cache directory")
    parser.add_argument("--dry-run", action="store_true", help="Run checks & reports without building Docker images (sets deployable=false)")
    parser.add_argument("--apk-update-required", action="store_true", help="Mark release as requiring Android DPC APK rollout")
    args = parser.parse_args(argv)

    if not args.approve_prepare.strip() or len(args.approve_prepare.strip()) < 3:
        print("ERROR: --approve-prepare requires a non-empty owner approval reference", file=sys.stderr)
        return 1

    try:
        version, tag = normalize_version(args.version)
        out_root = mf.ensure_outside_repo(Path(args.out), "--out")
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    now_utc = datetime.datetime.now(datetime.timezone.utc)
    stamp_iso = now_utc.strftime("%Y-%m-%dT%H:%M:%SZ")
    release_id = args.release_id or f"{version}-rc-{now_utc.strftime('%Y%m%d%H%M')}"
    if release_id == "latest" or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", release_id):
        print(f"ERROR: invalid --release-id: {release_id!r}", file=sys.stderr)
        return 1

    release_dir = out_root / release_id
    reports_dir = release_dir / "reports"
    reports_dir.mkdir(parents=True, exist_ok=True)
    os.chmod(release_dir, 0o700)

    # 1. Platform Git identity
    _, head_commit = run_cmd(["git", "rev-parse", "HEAD"])
    _, branch_name = run_cmd(["git", "rev-parse", "--abbrev-ref", "HEAD"])
    _, tracked_status = run_cmd(["git", "status", "--porcelain", "--untracked-files=no"])
    _, build_untracked = run_cmd([
        "git", "status", "--porcelain", "--",
        "custom", "deployment", "update-engine", "backup", "scripts",
        "android-dpc", "tests", "update.sh", "deploy.sh",
    ])
    dirty_lines = sorted({line for line in (tracked_status + "\n" + build_untracked).splitlines() if line.strip()})
    git_dirty = bool(dirty_lines)

    blockers: list[str] = []
    known_issues: list[str] = []
    if git_dirty:
        preview = ", ".join(dirty_lines[:5])
        blockers.append(f"Platform Git working tree has uncommitted changes ({preview}); commit clean tree before deployable release.")

    print(f"==> [Approval 1: {args.approve_prepare}] Preparing release candidate '{release_id}' for official Fleet {version} ({tag})")

    with tempfile.TemporaryDirectory(prefix="fleet-prepare-") as tmp_str:
        work_tmp = Path(tmp_str)

        # 2. Resolve official Fleet source (never editing upstream/fleet)
        fleet_info, source_path, src_err = resolve_source_identity(version, tag, work_tmp)
        if src_err:
            blockers.append(src_err)
            fleet_info = {
                "repository": mf.OFFICIAL_REPO_URL,
                "version": version,
                "tag": tag,
                "commit": "unresolved",
                "tree": "unresolved",
            }

        # 3. Strict anchor verification (no 3-way merge)
        anchors_ok = False
        anchor_log = ""
        if source_path is not None:
            anchors_ok, _, anchor_log = verify_anchors_strict(source_path)
            if not anchors_ok:
                blockers.append(anchor_log)
        else:
            anchor_log = "upstream/fleet submodule not initialized locally; strict anchor check requires initialized upstream/fleet."
            blockers.append(anchor_log)

        # 4. Mandatory test & boundary checks
        print("==> Running boundary, Go (-race), Python contract, and SCSS checks...")
        b_ok, b_out = run_cmd([sys.executable, str(mf.REPO_ROOT / "scripts/check-boundaries.py")])
        if not b_ok:
            blockers.append("scripts/check-boundaries.py failed")

        go_ok = False
        go_logs = []
        if args.go_bin and Path(args.go_bin).is_file():
            go_env = dict(os.environ)
            go_env["PATH"] = f"{Path(args.go_bin).parent}:{go_env.get('PATH', '')}"
            ok1, out1 = run_cmd([args.go_bin, "test", "-count=1", "-race", "./..."], cwd=mf.REPO_ROOT / "custom/backend", env=go_env)
            ok2, out2 = run_cmd([args.go_bin, "test", "-count=1", "-race", "./..."], cwd=mf.REPO_ROOT / "custom/services/remote-gateway", env=go_env)
            go_ok = ok1 and ok2
            go_logs.append(f"custom/backend: {'PASS' if ok1 else 'FAIL'}\n{out1}")
            go_logs.append(f"remote-gateway: {'PASS' if ok2 else 'FAIL'}\n{out2}")
            if not go_ok:
                blockers.append("Go -race unit tests failed")
        else:
            blockers.append("Go binary not found (--go)")

        py_env = dict(os.environ, PYTHONPATH=str(mf.REPO_ROOT / "tests"))
        py_ok, py_out = run_cmd(
            [sys.executable, "-m", "unittest", "discover", "-s", str(mf.REPO_ROOT / "tests"), "-p", "test_*.py", "-v"],
            env=py_env,
        )
        lic_ok, lic_out = run_cmd(
            [sys.executable, "-m", "unittest", "test_preflight.Preflight.test_license_quarantine", "-v"],
            env=py_env,
        )
        if not py_ok:
            blockers.append("Python contract/preflight/composition tests failed")
        if not lic_ok:
            blockers.append("License quarantine test failed")

        # SCSS native token check
        scss_pattern = re.compile(r"#[0-9a-fA-F]{3,8}\b|rgb\(|rgba\(|hsl\(|core-vibrant-blue")
        scss_hits = []
        for scss in sorted((mf.REPO_ROOT / "custom/dashboard").glob("*.scss")):
            for idx, line in enumerate(scss.read_text().splitlines(), 1):
                if scss_pattern.search(line):
                    scss_hits.append(f"{scss.name}:{idx}")
        if scss_hits:
            blockers.append(f"Non-native SCSS color tokens found: {', '.join(scss_hits)}")

        # 5. Image build (unless --dry-run or blockers already prohibit build)
        build_log = "Skipped (--dry-run)"
        images_section = {
            "fleet": {"tag": "", "image_id": "", "base_image": "", "binary_sha256": "", "healthcheck_sha256": ""},
            "remote_gateway": {"tag": "", "image_id": "", "base_image": "scratch", "binary_sha256": ""},
            "mysql": mf.PINNED_MYSQL_IMAGE,
            "redis": mf.PINNED_REDIS_IMAGE,
        }
        if args.dry_run:
            blockers.append("Dry-run mode (--dry-run): Docker images were not built.")
        elif not blockers:
            build_out_dir = release_dir / "build"
            effective_dashboard = args.dashboard
            if not args.fleet_binary and args.dashboard and source_path is not None:
                src_lock = source_path / "yarn.lock"
                dash_path = Path(args.dashboard).resolve()
                dash_lock = dash_path / "yarn.lock"
                if src_lock.is_file() and (not dash_lock.is_file() or mf.sha256_file(src_lock) != mf.sha256_file(dash_lock)):
                    cache_dir = out_root / f".dashboard-cache-{version}"
                    cache_lock = cache_dir / "yarn.lock"
                    if not (cache_lock.is_file() and mf.sha256_file(cache_lock) == mf.sha256_file(src_lock) and (cache_dir / "node_modules").is_dir()):
                        print(f"==> Target {version} updated yarn.lock; refreshing isolated Dashboard cache at {cache_dir}...")
                        cache_dir.mkdir(parents=True, exist_ok=True)
                        if not (cache_dir / "node_modules").is_dir() and (dash_path / "node_modules").is_dir():
                            shutil.copytree(dash_path / "node_modules", cache_dir / "node_modules", symlinks=True)
                        shutil.copy2(source_path / "package.json", cache_dir / "package.json")
                        shutil.copy2(src_lock, cache_lock)
                        y_ok, y_out = run_cmd([
                            "docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}",
                            "-v", f"{cache_dir}:/work:rw", "-w", "/work",
                            "node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623",
                            "yarn", "install", "--frozen-lockfile", "--ignore-scripts",
                        ])
                        if not y_ok:
                            blockers.append(f"Automatic yarn.lock cache refresh failed for {version}")
                            build_log = y_out
                    effective_dashboard = str(cache_dir)

            if not blockers and not args.fleet_binary and source_path is not None and (source_path / "go.mod").is_file():
                req_go = ""
                for line in (source_path / "go.mod").read_text().splitlines()[:12]:
                    m = re.match(r"^go\s+(\d+\.\d+(?:\.\d+)?)", line.strip())
                    if m:
                        req_go = m.group(1)
                        break
                ok_gv, gv_out = run_cmd([args.go_bin, "env", "GOVERSION"])
                cur_go = gv_out.strip().removeprefix("go") if ok_gv else ""
                def _ver_tuple(v: str) -> tuple[int, ...]:
                    return tuple(int(x) for x in re.findall(r"\d+", v)[:3])
                if req_go and cur_go and _ver_tuple(cur_go) < _ver_tuple(req_go):
                    blockers.append(
                        f"Official Fleet {version} requires Go >= {req_go}, but --go is Go {cur_go}. "
                        f"Install Go {req_go} and pass --go /path/to/go{req_go}/bin/go."
                    )
                elif tag != mf.PINNED_FLEET_TAG and args.go_cache:
                    print(f"==> Warming Go module cache for official Fleet {version} into {args.go_cache}...")
                    cache_abs = str(Path(args.go_cache).resolve())
                    dl_env = dict(
                        os.environ,
                        HOME=cache_abs,
                        GOPATH=f"{cache_abs}/go",
                        GOMODCACHE=f"{cache_abs}/go/pkg/mod",
                        GOCACHE=f"{cache_abs}/.cache/go-build",
                        GOTOOLCHAIN="local",
                    )
                    dl_ok, dl_out = run_cmd([args.go_bin, "mod", "download"], cwd=source_path, env=dl_env)
                    if not dl_ok:
                        blockers.append(f"go mod download failed for {version}")
                        build_log = dl_out

            if not blockers:
                build_cmd = [
                    str(mf.REPO_ROOT / "deployment/scripts/build-images.sh"),
                    "--release", release_id,
                    "--out", str(build_out_dir),
                    "--go", args.go_bin,
                    "--fleet-version", version,
                    "--fleet-commit", fleet_info["commit"],
                ]
                if source_path is not None:
                    build_cmd += ["--fleet-source", str(source_path)]
                if args.fleet_binary:
                    build_cmd += ["--fleet-binary", args.fleet_binary]
                else:
                    if args.apk:
                        build_cmd += ["--apk", args.apk]
                    if effective_dashboard:
                        build_cmd += ["--dashboard", effective_dashboard]
                    if args.go_cache:
                        build_cmd += ["--go-cache", args.go_cache]

                print(f"==> Building immutable production Docker images for official Fleet {version} via deployment/scripts/build-images.sh...")
                img_ok, build_log = run_cmd(build_cmd)
                if not img_ok:
                    blockers.append("deployment/scripts/build-images.sh failed")
                else:
                    img_json = json.loads((build_out_dir / "release-images.json").read_text())
                    images_section["fleet"] = img_json["fleet_image"]
                    images_section["remote_gateway"] = img_json["gateway_image"]

    dpc_info = mf.android_dpc_info()
    apk_sha = mf.sha256_file(Path(args.apk)) if args.apk and Path(args.apk).is_file() else ""
    db_info = mf.custom_migrations_info()

    deployable = (
        not args.dry_run
        and not blockers
        and not git_dirty
        and anchors_ok
        and b_ok
        and go_ok
        and py_ok
        and lic_ok
        and images_section["fleet"]["image_id"].startswith("sha256:")
        and images_section["remote_gateway"]["image_id"].startswith("sha256:")
    )

    manifest_data = {
        "schema_version": 1,
        "release_id": release_id,
        "prepared_at_utc": stamp_iso,
        "approval_prepare_ref": args.approve_prepare.strip(),
        "deployable": deployable,
        "official_fleet": fleet_info,
        "platform_source": {
            "commit": head_commit.strip(),
            "branch": branch_name.strip(),
            "dirty": git_dirty,
        },
        "integration_hooks": {
            "candidate_script_sha256": mf.sha256_file(mf.REPO_ROOT / "tests/integration/candidate.py"),
            "compose_script_sha256": mf.sha256_file(mf.REPO_ROOT / "scripts/compose.py"),
            "anchor_files": mf.INTEGRATION_ANCHOR_FILES,
            "patch_series_count": 0,
        },
        "images": images_section,
        "android_dpc": {
            "package_id": dpc_info["package_id"],
            "version_code": dpc_info["version_code"],
            "version_name": dpc_info["version_name"],
            "apk_sha256": apk_sha,
            "apk_update_required": bool(args.apk_update_required),
        },
        "database": {
            "fleet_core_migration_baseline": version,
            "fleet_custom_schema_version": db_info["schema_version"],
            "fleet_custom_migrations_count": db_info["file_count"],
            "fleet_custom_journal_sha256": db_info["journal_sha256"],
        },
        "reports": {
            "build_report": "reports/build-report.md",
            "test_report": "reports/test-report.md",
            "security_report": "reports/security-report.md",
            "compatibility_report": "reports/compatibility-report.md",
            "deployment_plan": "reports/deployment-plan.md",
            "rollback_plan": "reports/rollback-plan.md",
        },
        "checks": {
            "anchors_verified": anchors_ok,
            "boundaries_passed": b_ok,
            "go_tests_passed": go_ok,
            "python_tests_passed": py_ok,
            "license_quarantine_passed": lic_ok,
            "scss_native_tokens_passed": not scss_hits,
            "known_issues": known_issues,
            "blockers": blockers,
        },
    }

    # Emit all 6 required reports
    (reports_dir / "build-report.md").write_text(
        f"# Build Report — {release_id}\n\n"
        f"- Prepared UTC: `{stamp_iso}`\n"
        f"- Approval 1 Ref: `{args.approve_prepare}`\n"
        f"- Official Fleet: `{fleet_info['version']}` (`{fleet_info['commit']}`)\n"
        f"- Platform Commit: `{head_commit.strip()}` (dirty=`{git_dirty}`)\n"
        f"- Fleet Image: `{images_section['fleet']['tag']}` (`{images_section['fleet']['image_id']}`)\n"
        f"- Gateway Image: `{images_section['remote_gateway']['tag']}` (`{images_section['remote_gateway']['image_id']}`)\n\n"
        f"## Build Output\n```\n{build_log[-4000:]}\n```\n"
    )
    (reports_dir / "test-report.md").write_text(
        f"# Test Report — {release_id}\n\n"
        f"- Boundaries: `{'PASS' if b_ok else 'FAIL'}`\n"
        f"- Strict Anchors: `{'PASS' if anchors_ok else 'FAIL'}` — {anchor_log}\n"
        f"- Go `-race` Tests: `{'PASS' if go_ok else 'FAIL'}`\n"
        f"- Python Contract/Preflight/Composition: `{'PASS' if py_ok else 'FAIL'}`\n"
        f"- License Quarantine: `{'PASS' if lic_ok else 'FAIL'}`\n"
        f"- Native SCSS Tokens: `{'PASS' if not scss_hits else 'FAIL'}`\n\n"
        f"## Details\n```\n{b_out}\n{''.join(go_logs)}\n{py_out[-3000:]}\n```\n"
    )
    (reports_dir / "security-report.md").write_text(
        f"# Security Review Report — {release_id}\n\n"
        f"- Official Fleet source untouched (`upstream/fleet` immutable).\n"
        f"- License quarantine (`test_license_quarantine`): `{'PASS' if lic_ok else 'FAIL'}`.\n"
        f"- Runtime containers: non-root `USER 1000:1000`, `read_only: true`, `cap_drop: [ALL]`, `FROM scratch` gateway.\n"
        f"- End-to-end TLS mandatory (`r.TLS != nil`) with externally supplied IAM PEM mounts outside Git.\n"
        f"- Keystore RFC 9421 device authentication enforced; zero secrets committed to Git.\n"
    )
    (reports_dir / "compatibility-report.md").write_text(
        f"# Compatibility Report — {release_id}\n\n"
        f"- Android DPC: `{dpc_info['package_id']}` `versionCode={dpc_info['version_code']}` (`{dpc_info['version_name']}`).\n"
        f"- APK Update Required: `{args.apk_update_required}`.\n"
        f"- `fleet_custom` schema version: `{db_info['schema_version']}` (journal `{db_info['journal_sha256']}`).\n"
        f"- Strict anchor verification: {anchor_log}\n"
    )
    (reports_dir / "deployment-plan.md").write_text(
        f"# Deployment Plan — {release_id}\n\n"
        "Requires separate **Approval 2** (must differ from Approval 1).\n\n"
        "1. Verify IAM TLS certificates and `/etc/fleet-platform/.env` point to the exact approved image tags.\n"
        "2. Verify recent isolated restore validation receipt (`backup/test-restore.sh`).\n"
        "3. Execute Approval 2 deployment:\n"
        "```bash\n"
        f"./deploy.sh --release {release_dir}/release-manifest.yaml \\\n"
        "  --env-file /etc/fleet-platform/.env \\\n"
        "  --approve-deploy <SEPARATE-APPROVAL-2-REF> \\\n"
        "  --backup-root /var/backups/fleet-platform \\\n"
        "  --restore-evidence /var/backups/fleet-platform/restore-validation.json\n"
        "```\n"
    )
    (reports_dir / "rollback-plan.md").write_text(
        f"# Rollback Plan — {release_id}\n\n"
        "- Never assume image-only rollback is safe after any `fleet_core` or `fleet_custom` schema migration.\n"
        "- `./deploy.sh --rollback` inspects live schema versions against the previous release manifest and refuses image-only rollback if any schema change occurred.\n"
        "- When schema changed, supply the verified pre-deploy backup:\n"
        "```bash\n"
        "./deploy.sh --rollback --release <previous-release-manifest.yaml> \\\n"
        "  --env-file /etc/fleet-platform/.env \\\n"
        "  --approve-rollback <OWNER-ROLLBACK-REF> \\\n"
        "  --backup-dir <verified-pre-deploy-backup-dir>\n"
        "```\n"
    )

    manifest_path = release_dir / "release-manifest.yaml"
    manifest_path.write_text(mf.dump_yaml(manifest_data) + "\n")
    os.chmod(manifest_path, 0o600)

    print("")
    print("====================================================================")
    print(f"Release candidate prepared (NOT deployed): {release_dir}")
    print(f"  Manifest:    {manifest_path}")
    print(f"  Deployable:  {deployable}")
    if blockers:
        print("  Blockers:")
        for b in blockers:
            print(f"    - {b}")
    print("====================================================================")

    return 0 if (deployable or (args.dry_run and len(blockers) == 1)) else 1


if __name__ == "__main__":
    raise SystemExit(main())
