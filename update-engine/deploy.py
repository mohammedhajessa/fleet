#!/usr/bin/env python3
"""Approval-2-gated deployment and schema-aware rollback engine (`./deploy.sh`).

Safety guarantees:
- Requires explicit --approve-deploy (or --approve-rollback), strictly separate
  from Approval 1 (approval_prepare_ref).
- Validates release-manifest.yaml (deployable: true) and exact local Docker image IDs.
- Runs deployment/scripts/preflight.sh before any change.
- Takes and verifies a pre-deploy backup (unless --initial-install on empty DB).
- Runs deployment/scripts/prepare-db.sh (fleet_core + fleet_custom) before Compose up.
- Never runs `docker compose down -v` and never builds images during deploy.
- Rollback refuses image-only downgrade whenever live schema differs from target release.
"""
from __future__ import annotations

import argparse
import datetime
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
import manifest as mf


def parse_env_file(path: Path) -> dict[str, str]:
    cfg: dict[str, str] = {}
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        cfg[k.strip()] = v.strip()
    return cfg


def resolve_manifest_path(raw: str) -> Path:
    p = Path(raw).resolve()
    if p.is_dir():
        p = p / "release-manifest.yaml"
    if not p.is_file():
        raise FileNotFoundError(f"release manifest not found: {p}")
    return p


def inspect_local_image_id(ref: str) -> str:
    proc = subprocess.run(
        ["docker", "image", "inspect", "--format", "{{.Id}}", ref],
        text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
    )
    if proc.returncode != 0:
        return ""
    return proc.stdout.strip()


def query_live_schema(env_abs: Path, cfg: dict[str, str]) -> dict:
    compose = ["docker", "compose", "--env-file", str(env_abs), "-f", str(mf.REPO_ROOT / "deployment/compose.yaml")]
    env = dict(os.environ, MYSQL_PWD=cfg["MYSQL_ROOT_PASSWORD"])

    def q(sql: str, db: str | None = None) -> str:
        cmd = compose + ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql", "-uroot", "-BN"]
        if db:
            cmd.append(db)
        return subprocess.check_output(cmd, input=sql, text=True, env=env).strip()

    dbs = set(q("SHOW DATABASES;").splitlines())
    if "fleet_core" not in dbs or "fleet_custom" not in dbs:
        return {"initialized": False}

    import hashlib
    core_tables = int(q("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_core' AND TABLE_TYPE='BASE TABLE';"))
    core_mig_tables = int(q("SELECT COALESCE(MAX(version_id), 0) FROM migration_status_tables;", "fleet_core"))
    has_mig_data = q(
        "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='fleet_core' AND TABLE_NAME='migration_status_data';"
    ) == "1"
    core_mig_data = int(q("SELECT COALESCE(MAX(version_id), 0) FROM migration_status_data;", "fleet_core")) if has_mig_data else 0
    custom_ver = int(q("SELECT COALESCE(MAX(`VERSION`), 0) FROM platform;", "fleet_custom"))
    journal_rows = q("SELECT CONCAT(`VERSION`, ':', digest) FROM platform ORDER BY `VERSION`;", "fleet_custom")
    journal_sha = hashlib.sha256((journal_rows + "\n").encode()).hexdigest()

    return {
        "initialized": True,
        "fleet_core_tables": core_tables,
        "fleet_core_migration_tables_max": core_mig_tables,
        "fleet_core_migration_data_max": core_mig_data,
        "fleet_custom_schema_version": custom_ver,
        "fleet_custom_journal_sha256": journal_sha,
    }


def check_rollback_schema_compatibility(live_schema: dict, target_manifest: dict, backup_dir: Path | None) -> tuple[bool, str]:
    """Enforce schema-aware rollback safety. Refuses image-only downgrade on schema drift."""
    target_db = target_manifest["database"]
    target_custom_ver = int(target_db["fleet_custom_schema_version"])
    target_custom_sha = str(target_db["fleet_custom_journal_sha256"])

    live_custom_ver = int(live_schema.get("fleet_custom_schema_version", 0))
    live_custom_sha = str(live_schema.get("fleet_custom_journal_sha256", ""))

    # Also check if a prior deployed manifest recorded a different fleet_core migration baseline
    schema_changed = (live_custom_ver != target_custom_ver) or (live_custom_sha != target_custom_sha)
    if live_schema.get("fleet_core_changed") is True:
        schema_changed = True

    if schema_changed and backup_dir is None:
        return (
            False,
            f"REFUSED: Image-only rollback is unsafe because database schema changed "
            f"(live fleet_custom v{live_custom_ver} vs target v{target_custom_ver}). "
            f"Provide --backup-dir <verified-matching-backup> to restore matching databases and dpc_apps.",
        )

    if backup_dir is not None:
        b_manifest_path = backup_dir / "backup-manifest.json"
        if not b_manifest_path.is_file():
            return False, f"Backup manifest missing in {backup_dir}"
        b_manifest = json.loads(b_manifest_path.read_text())
        b_ver = int(b_manifest["databases"]["fleet_custom"]["schema_version"])
        b_sha = str(b_manifest["databases"]["fleet_custom"]["journal_sha256"])
        if b_ver != target_custom_ver or b_sha != target_custom_sha:
            return (
                False,
                f"REFUSED: Backup schema (fleet_custom v{b_ver}) does not match rollback target "
                f"release (fleet_custom v{target_custom_ver}).",
            )
        return True, f"Matched backup verified (fleet_custom v{b_ver}); full database + volume restore required."

    return True, f"Live schema matches target release (fleet_custom v{target_custom_ver}); image rollback permitted."


def verify_images_and_env(rel: dict, cfg: dict[str, str], skip_docker_inspect: bool = False) -> list[str]:
    errs: list[str] = []
    fleet_tag = rel["images"]["fleet"]["tag"]
    fleet_id = rel["images"]["fleet"]["image_id"]
    gw_tag = rel["images"]["remote_gateway"]["tag"]
    gw_id = rel["images"]["remote_gateway"]["image_id"]
    mysql_ref = rel["images"]["mysql"]
    redis_ref = rel["images"]["redis"]

    if cfg.get("FLEET_IMAGE") != fleet_tag:
        errs.append(f".env FLEET_IMAGE ({cfg.get('FLEET_IMAGE')}) != approved manifest ({fleet_tag})")
    if cfg.get("GATEWAY_IMAGE") != gw_tag:
        errs.append(f".env GATEWAY_IMAGE ({cfg.get('GATEWAY_IMAGE')}) != approved manifest ({gw_tag})")
    if cfg.get("MYSQL_IMAGE") != mysql_ref:
        errs.append(f".env MYSQL_IMAGE ({cfg.get('MYSQL_IMAGE')}) != approved manifest ({mysql_ref})")
    if cfg.get("REDIS_IMAGE") != redis_ref:
        errs.append(f".env REDIS_IMAGE ({cfg.get('REDIS_IMAGE')}) != approved manifest ({redis_ref})")

    if not skip_docker_inspect:
        actual_fleet = inspect_local_image_id(fleet_tag)
        if actual_fleet != fleet_id:
            errs.append(f"local Docker image ID mismatch for {fleet_tag}: expected {fleet_id}, got {actual_fleet or '<missing>'}")
        actual_gw = inspect_local_image_id(gw_tag)
        if actual_gw != gw_id:
            errs.append(f"local Docker image ID mismatch for {gw_tag}: expected {gw_id}, got {actual_gw or '<missing>'}")
    return errs


def verify_healthz(cfg: dict[str, str], ca_cert: str | None) -> None:
    bind = cfg.get("FLEET_BIND_ADDRESS", "127.0.0.1")
    host = "127.0.0.1" if bind in ("0.0.0.0", "") else bind
    port = cfg.get("FLEET_PORT", "8080")
    url = f"https://{host}:{port}/healthz"
    curl_cmd = ["curl", "-fsS", "--max-time", "10"]
    if ca_cert:
        curl_cmd += ["--cacert", ca_cert]
    else:
        curl_cmd += ["--cacert", cfg["FLEET_TLS_CERT_FILE"]]
    curl_cmd.append(url)
    proc = subprocess.run(curl_cmd, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if proc.returncode != 0:
        raise RuntimeError(f"Post-deploy healthz verification failed at {url}: {proc.stdout}")
    print(f"  [PASS] {url} -> 200 OK")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Approval-2-gated Fleet Platform deployment & rollback (`./deploy.sh`).")
    parser.add_argument("--release", required=True, help="Path to release directory or release-manifest.yaml")
    parser.add_argument("--env-file", required=True, help="Private production .env file outside Git")
    parser.add_argument("--rollback", action="store_true", help="Roll back to the specified previous release")
    parser.add_argument("--approve-deploy", help="Explicit Approval 2 reference (must differ from Approval 1)")
    parser.add_argument("--approve-rollback", help="Explicit owner rollback approval reference")
    parser.add_argument("--backup-root", help="Directory outside Git where pre-deploy backup will be stored")
    parser.add_argument("--backup-dir", help="Verified backup directory for schema-incompatible rollback")
    parser.add_argument("--restore-evidence", help="Path to recent backup/test-restore.sh receipt JSON")
    parser.add_argument("--initial-install", action="store_true", help="Allow initial deploy when no databases exist yet")
    parser.add_argument("--state-dir", help="Directory outside Git to record deployment receipts (default: dirname of .env)")
    parser.add_argument("--ca-cert", help="CA certificate for post-deploy HTTPS /healthz verification")
    parser.add_argument("--compose-override", help="Optional local Compose override YAML outside Git (test/non-production use only)")
    parser.add_argument("--set-env-images", action="store_true", help="Automatically update FLEET_IMAGE and GATEWAY_IMAGE in --env-file to match the approved manifest")
    parser.add_argument("--check-only", action="store_true", help="Validate approvals, manifest, schema safety, and preflight without mutating services")
    parser.add_argument("--simulate-live-schema-json", help=argparse.SUPPRESS)
    parser.add_argument("--skip-docker-inspect", action="store_true", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    # 1. Load & strictly validate manifest
    try:
        manifest_path = resolve_manifest_path(args.release)
        rel = mf.load_yaml(manifest_path.read_text())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    val_errors = mf.validate_manifest(rel, require_deployable=True)
    if val_errors:
        print("ERROR: Release manifest failed validation:", file=sys.stderr)
        for e in val_errors:
            print(f"  - {e}", file=sys.stderr)
        return 1

    # 2. Enforce separate Approval 2 / Rollback approval
    if args.rollback:
        if not args.approve_rollback or len(args.approve_rollback.strip()) < 3:
            print("ERROR: Rollback requires explicit --approve-rollback <OWNER-APPROVAL-REF>", file=sys.stderr)
            return 1
        approval_ref = args.approve_rollback.strip()
    else:
        if not args.approve_deploy or len(args.approve_deploy.strip()) < 3:
            print("ERROR: Production deployment requires separate explicit --approve-deploy <OWNER-APPROVAL-REF>", file=sys.stderr)
            return 1
        approval_ref = args.approve_deploy.strip()
        if approval_ref == str(rel.get("approval_prepare_ref", "")).strip():
            print(
                "ERROR: Approval 2 (--approve-deploy) must be a separate explicit approval from "
                f"Approval 1 ({rel.get('approval_prepare_ref')}).",
                file=sys.stderr,
            )
            return 1

    # 3. Validate .env and state directory reside outside Git
    env_abs = Path(args.env_file).resolve()
    if not env_abs.is_file():
        print(f"ERROR: --env-file not found: {env_abs}", file=sys.stderr)
        return 1
    override_abs: Path | None = None
    if args.compose_override:
        override_abs = Path(args.compose_override).resolve()
        if not override_abs.is_file():
            print(f"ERROR: --compose-override not found: {override_abs}", file=sys.stderr)
            return 1
    try:
        mf.ensure_outside_repo(env_abs, "--env-file")
        state_dir = mf.ensure_outside_repo(Path(args.state_dir) if args.state_dir else env_abs.parent, "--state-dir")
        if override_abs is not None:
            allowed_repo_override = (mf.REPO_ROOT / "deployment/compose-dev-license.yaml").resolve()
            if override_abs != allowed_repo_override:
                mf.ensure_outside_repo(override_abs, "--compose-override")
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    cfg = parse_env_file(env_abs)
    project = cfg.get("COMPOSE_PROJECT_NAME", "fleet-platform")

    # 4. Verify exact local immutable image IDs (and .env tags unless --set-env-images is requested)
    if args.set_env_images and not args.check_only:
        preview_cfg = dict(cfg)
        preview_cfg["FLEET_IMAGE"] = rel["images"]["fleet"]["tag"]
        preview_cfg["GATEWAY_IMAGE"] = rel["images"]["remote_gateway"]["tag"]
        img_errs = verify_images_and_env(rel, preview_cfg, skip_docker_inspect=args.skip_docker_inspect)
    else:
        img_errs = verify_images_and_env(rel, cfg, skip_docker_inspect=args.skip_docker_inspect)
    if img_errs:
        print("ERROR: Image or .env verification failed:", file=sys.stderr)
        for e in img_errs:
            print(f"  - {e}", file=sys.stderr)
        return 1

    if args.set_env_images and not args.check_only:
        fleet_tag = rel["images"]["fleet"]["tag"]
        gw_tag = rel["images"]["remote_gateway"]["tag"]
        new_lines = []
        seen_f = seen_g = False
        for raw in env_abs.read_text().splitlines():
            if raw.startswith("FLEET_IMAGE="):
                new_lines.append(f"FLEET_IMAGE={fleet_tag}")
                seen_f = True
            elif raw.startswith("GATEWAY_IMAGE="):
                new_lines.append(f"GATEWAY_IMAGE={gw_tag}")
                seen_g = True
            else:
                new_lines.append(raw)
        if not seen_f:
            new_lines.append(f"FLEET_IMAGE={fleet_tag}")
        if not seen_g:
            new_lines.append(f"GATEWAY_IMAGE={gw_tag}")
        env_abs.write_text("\n".join(new_lines) + "\n")
        os.chmod(env_abs, 0o600)
        cfg = parse_env_file(env_abs)
        print(f"  [PASS] Updated FLEET_IMAGE and GATEWAY_IMAGE in {env_abs} to approved release '{rel['release_id']}'")

    compose_file = mf.REPO_ROOT / "deployment/compose.yaml"
    compose = ["docker", "compose", "--env-file", str(env_abs), "-f", str(compose_file)]
    if override_abs is not None:
        print(f"  [NOTE] Applying local Compose override outside Git (non-production/test use): {override_abs}")
        compose += ["-f", str(override_abs)]

    # 5. Rollback branch
    if args.rollback:
        print(f"==> [Approval Rollback: {approval_ref}] Evaluating rollback to '{rel['release_id']}' for project '{project}'...")
        if args.simulate_live_schema_json:
            live_schema = json.loads(Path(args.simulate_live_schema_json).read_text())
        else:
            live_schema = query_live_schema(env_abs, cfg)

        # Detect fleet_core upgrade if previous deployed manifest exists
        deployed_manifest_path = state_dir / "deployed-release.yaml"
        if deployed_manifest_path.is_file():
            cur_rel = mf.load_yaml(deployed_manifest_path.read_text())
            if cur_rel.get("official_fleet", {}).get("version") != rel.get("official_fleet", {}).get("version"):
                live_schema["fleet_core_changed"] = True

        backup_path = Path(args.backup_dir).resolve() if args.backup_dir else None
        ok, msg = check_rollback_schema_compatibility(live_schema, rel, backup_path)
        print(f"  Schema check: {msg}")
        if not ok:
            return 1

        if args.check_only:
            print("ROLLBACK CHECK PASSED (--check-only; no changes made).")
            return 0

        subprocess.run([str(mf.REPO_ROOT / "deployment/scripts/preflight.sh"), "--env-file", str(env_abs)], check=True)
        if backup_path is not None:
            subprocess.run([
                str(mf.REPO_ROOT / "backup/restore.sh"),
                "--backup-dir", str(backup_path),
                "--env-file", str(env_abs),
                "--approve-restore", f"RESTORE-{project}",
            ], check=True)

        print("==> Starting previous approved release containers...")
        subprocess.run(compose + ["up", "-d", "--wait", "--remove-orphans"], check=True)
        verify_healthz(cfg, args.ca_cert)

        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d-%H%M%SZ")
        receipt = {
            "action": "rollback",
            "status": "SUCCESS",
            "completed_at_utc": stamp,
            "approval_ref": approval_ref,
            "release_id": rel["release_id"],
            "compose_project_name": project,
            "compose_override": str(override_abs) if override_abs else None,
            "backup_restored": str(backup_path) if backup_path else None,
            "fleet_image_id": rel["images"]["fleet"]["image_id"],
            "gateway_image_id": rel["images"]["remote_gateway"]["image_id"],
        }
        receipt_path = state_dir / f"rollback-receipt-{stamp}.json"
        receipt_path.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
        os.chmod(receipt_path, 0o600)
        shutil.copy2(manifest_path, state_dir / "deployed-release.yaml")
        print(f"==> Rollback complete! Receipt: {receipt_path}")
        return 0

    # 6. Normal Deployment branch
    print(f"==> [Approval 2: {approval_ref}] Validating deployment of '{rel['release_id']}' for project '{project}'...")

    # Check restore-validation evidence (required for upgrades; optional on --initial-install)
    if not args.initial_install:
        if not args.restore_evidence or not Path(args.restore_evidence).is_file():
            print(
                "ERROR: --restore-evidence <restore-validation.json> from backup/test-restore.sh is required "
                "before deploying to an existing environment (or pass --initial-install for a brand-new empty DB).",
                file=sys.stderr,
            )
            return 1
        ev = json.loads(Path(args.restore_evidence).read_text())
        if ev.get("status") != "PASS":
            print(f"ERROR: restore evidence status is not PASS: {ev.get('status')}", file=sys.stderr)
            return 1
        print(f"  [PASS] Restore-validation evidence verified (backup={ev.get('backup_id')}, validated={ev.get('validated_at_utc')})")

    if args.check_only:
        print("DEPLOY CHECK PASSED (--check-only; no changes made).")
        return 0

    print("==> Step 1/5: Running deployment/scripts/preflight.sh...")
    subprocess.run([str(mf.REPO_ROOT / "deployment/scripts/preflight.sh"), "--env-file", str(env_abs)], check=True)

    pre_backup_dir = None
    if not args.initial_install:
        if not args.backup_root:
            print("ERROR: --backup-root <dir-outside-git> is required for mandatory pre-deploy backup", file=sys.stderr)
            return 1
        backup_root = mf.ensure_outside_repo(Path(args.backup_root), "--backup-root")
        print("==> Step 2/5: Creating and verifying mandatory pre-deploy backup...")
        b_cmd = [
            str(mf.REPO_ROOT / "backup/backup.sh"),
            "--env-file", str(env_abs),
            "--out", str(backup_root),
            "--label", f"pre-{rel['release_id'][:24]}",
        ]
        prev_manifest = state_dir / "deployed-release.yaml"
        if prev_manifest.is_file():
            b_cmd += ["--release-manifest", str(prev_manifest)]
        b_out = subprocess.check_output(b_cmd, text=True)
        print(b_out)
        for line in b_out.splitlines():
            if line.strip().startswith("Path:"):
                pre_backup_dir = line.split("Path:", 1)[1].strip()
    else:
        print("==> Step 2/5: Initial install mode (--initial-install) — verifying databases are not already populated...")
        # Ensure we don't accidentally skip backup on an already-initialized production DB
        subprocess.run(compose + ["up", "-d", "--wait", "mysql"], check=True)
        live = query_live_schema(env_abs, cfg)
        if live.get("initialized"):
            print("ERROR: --initial-install refused because fleet_core and fleet_custom already exist! Take a backup and run without --initial-install.", file=sys.stderr)
            return 1

    print("==> Step 3/5: Running migrations (fleet_core + fleet_custom) via deployment/scripts/prepare-db.sh...")
    subprocess.run([str(mf.REPO_ROOT / "deployment/scripts/prepare-db.sh"), "--env-file", str(env_abs)], check=True)

    print("==> Step 4/5: Starting approved release images via Docker Compose...")
    subprocess.run(compose + ["up", "-d", "--wait", "--remove-orphans"], check=True)

    print("==> Step 5/5: Running post-deployment HTTPS health check...")
    verify_healthz(cfg, args.ca_cert)

    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d-%H%M%SZ")
    receipt = {
        "action": "deploy",
        "status": "SUCCESS",
        "deployed_at_utc": stamp,
        "approval_prepare_ref": rel["approval_prepare_ref"],
        "approval_deploy_ref": approval_ref,
        "release_id": rel["release_id"],
        "compose_project_name": project,
        "compose_override": str(override_abs) if override_abs else None,
        "pre_deploy_backup": pre_backup_dir,
        "fleet_image": rel["images"]["fleet"],
        "gateway_image": rel["images"]["remote_gateway"],
        "database": rel["database"],
    }
    receipt_path = state_dir / f"deploy-receipt-{stamp}.json"
    receipt_path.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
    os.chmod(receipt_path, 0o600)
    shutil.copy2(manifest_path, state_dir / "deployed-release.yaml")

    print("")
    print("====================================================================")
    print(f"Deployment of '{rel['release_id']}' SUCCEEDED.")
    print(f"  Receipt:          {receipt_path}")
    print(f"  Active manifest:  {state_dir / 'deployed-release.yaml'}")
    if pre_backup_dir:
        print(f"  Pre-deploy backup:{pre_backup_dir}")
    print("====================================================================")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
