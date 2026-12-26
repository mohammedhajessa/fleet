"""Automated tests for Phase 6 manual update engine, deployment gates, and backup verification."""
from __future__ import annotations

import copy
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "update-engine"))
import manifest as mf  # noqa: E402
import prepare as prep  # noqa: E402


def sample_manifest() -> dict:
    db_info = mf.custom_migrations_info(ROOT)
    dpc_info = mf.android_dpc_info(ROOT)
    return {
        "schema_version": 1,
        "release_id": "v4.96.0-rc1",
        "prepared_at_utc": "2026-12-26T18:00:00Z",
        "approval_prepare_ref": "D-066-prepare",
        "deployable": True,
        "official_fleet": {
            "repository": mf.OFFICIAL_REPO_URL,
            "version": mf.PINNED_FLEET_VERSION,
            "tag": mf.PINNED_FLEET_TAG,
            "commit": mf.PINNED_FLEET_COMMIT,
            "tree": mf.PINNED_FLEET_TREE,
        },
        "platform_source": {
            "commit": "9fca616000000000000000000000000000000000",
            "branch": "main",
            "dirty": False,
        },
        "integration_hooks": {
            "candidate_script_sha256": mf.sha256_file(ROOT / "tests/integration/candidate.py"),
            "compose_script_sha256": mf.sha256_file(ROOT / "scripts/compose.py"),
            "anchor_files": list(mf.INTEGRATION_ANCHOR_FILES),
            "patch_series_count": 0,
        },
        "images": {
            "fleet": {
                "tag": "fleet-platform:v4.96.0-rc1",
                "image_id": "sha256:" + "a" * 64,
                "base_image": "node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623",
                "binary_sha256": "b" * 64,
                "healthcheck_sha256": "c" * 64,
            },
            "remote_gateway": {
                "tag": "fleet-platform-gateway:v4.96.0-rc1",
                "image_id": "sha256:" + "d" * 64,
                "base_image": "scratch",
                "binary_sha256": "e" * 64,
            },
            "mysql": mf.PINNED_MYSQL_IMAGE,
            "redis": mf.PINNED_REDIS_IMAGE,
        },
        "android_dpc": {
            "package_id": dpc_info["package_id"],
            "version_code": dpc_info["version_code"],
            "version_name": dpc_info["version_name"],
            "apk_sha256": "f" * 64,
            "apk_update_required": False,
        },
        "database": {
            "fleet_core_migration_baseline": mf.PINNED_FLEET_VERSION,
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
            "anchors_verified": True,
            "boundaries_passed": True,
            "go_tests_passed": True,
            "python_tests_passed": True,
            "license_quarantine_passed": True,
            "scss_native_tokens_passed": True,
            "known_issues": [],
            "blockers": [],
        },
    }


def make_synthetic_backup(bdir: Path, custom_version: int, custom_journal_sha: str, leak_secret: bool = False, truncate_sql: bool = False) -> None:
    bdir.mkdir(parents=True, exist_ok=True)
    os.chmod(bdir, 0o700)

    core_sql = (
        "-- MySQL dump 10.13\n"
        "CREATE DATABASE `fleet_core`;\n"
        "CREATE TABLE `migration_status_tables` (`version_id` bigint);\n"
        "CREATE TABLE `migration_status_data` (`version_id` bigint);\n"
        "-- Dump completed on 2026-12-26 18:00:00\n"
    )
    custom_sql = (
        "-- MySQL dump 10.13\n"
        "CREATE DATABASE `fleet_custom`;\n"
        "CREATE TABLE `platform` (`VERSION` int PRIMARY KEY, `digest` char(64));\n"
        + ("" if truncate_sql else "-- Dump completed on 2026-12-26 18:00:00\n")
    )
    with gzip.open(bdir / "fleet_core.sql.gz", "wt") as f:
        f.write(core_sql)
    with gzip.open(bdir / "fleet_custom.sql.gz", "wt") as f:
        f.write(custom_sql)

    with tarfile.open(bdir / "dpc_apps.tar.gz", "w:gz") as tf:
        payload = b"dummy-apk-catalog-entry"
        info = tarfile.TarInfo(name="sample.bin")
        info.size = len(payload)
        tf.addfile(info, io.BytesIO(payload))

    cfg_meta = {
        "captured_at_utc": "20261226-180000Z",
        "compose_project_name": "fleet-test",
        "secrets_redacted": not leak_secret,
        "non_secret_config": {
            "COMPOSE_PROJECT_NAME": "fleet-test",
            "MYSQL_ROOT_PASSWORD": "plain-secret-oops" if leak_secret else "<REDACTED>",
        },
    }
    (bdir / "config-metadata.json").write_text(json.dumps(cfg_meta, indent=2) + "\n")

    artifacts = {}
    for name in ("fleet_core.sql.gz", "fleet_custom.sql.gz", "dpc_apps.tar.gz", "config-metadata.json"):
        p = bdir / name
        artifacts[name] = {"size_bytes": p.stat().st_size, "sha256": mf.sha256_file(p)}

    bmanifest = {
        "schema_version": 1,
        "backup_id": bdir.name,
        "created_at_utc": "20261226-180000Z",
        "compose_project_name": "fleet-test",
        "databases": {
            "fleet_core": {"table_count": 247, "migration_status_tables_max": 1, "migration_status_data_max": 1},
            "fleet_custom": {"table_count": 23, "schema_version": custom_version, "journal_sha256": custom_journal_sha},
        },
        "volumes": {"dpc_apps": {"volume_name": "fleet-test_dpc_apps", "file_count": 1}},
        "artifacts": artifacts,
    }
    (bdir / "backup-manifest.json").write_text(json.dumps(bmanifest, indent=2) + "\n")

    lines = []
    for name in sorted(list(artifacts.keys()) + ["backup-manifest.json"]):
        lines.append(f"{mf.sha256_file(bdir / name)}  {name}")
    (bdir / "SHA256SUMS").write_text("\n".join(lines) + "\n")


class Phase6EngineTests(unittest.TestCase):
    def test_manifest_yaml_roundtrip_and_validation(self):
        orig = sample_manifest()
        rendered = mf.dump_yaml(orig)
        parsed = mf.load_yaml(rendered)
        self.assertEqual(parsed, orig)
        self.assertEqual(mf.validate_manifest(parsed, require_deployable=True), [])

        bad_latest = copy.deepcopy(orig)
        bad_latest["images"]["fleet"]["tag"] = "fleet-platform:latest"
        self.assertTrue(any(":latest" in e for e in mf.validate_manifest(bad_latest)))

        bad_dirty = copy.deepcopy(orig)
        bad_dirty["platform_source"]["dirty"] = True
        self.assertTrue(any("dirty" in e for e in mf.validate_manifest(bad_dirty)))

        bad_deployable = copy.deepcopy(orig)
        bad_deployable["deployable"] = False
        self.assertTrue(any("deployable=false" in e for e in mf.validate_manifest(bad_deployable)))

        bad_pkg = copy.deepcopy(orig)
        bad_pkg["android_dpc"]["package_id"] = "com.example.wrong"
        self.assertTrue(any("com.fleet.dpc" in e for e in mf.validate_manifest(bad_pkg)))

    def test_update_check_is_strictly_readonly(self):
        head_before = subprocess.check_output(["git", "-C", str(ROOT), "rev-parse", "HEAD"], text=True).strip()
        gitlink_before = subprocess.check_output(["git", "-C", str(ROOT), "ls-tree", "HEAD", "upstream/fleet"], text=True).strip()

        with tempfile.TemporaryDirectory(prefix="p6-check-") as tmp:
            out_dir = Path(tmp) / "reports"
            proc = subprocess.run(
                [str(ROOT / "update.sh"), "check", "--offline", "--out", str(out_dir)],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            self.assertTrue((out_dir / "impact-report.md").is_file())
            data = json.loads((out_dir / "impact-report.json").read_text())
            self.assertTrue(data["read_only"])
            self.assertEqual(data["baseline"]["pinned_commit"], mf.PINNED_FLEET_COMMIT)
            self.assertEqual(data["impact_areas"]["android_dpc_compatibility"]["package_id"], "com.fleet.dpc")

            # Must refuse writing reports inside Git repository
            in_repo = subprocess.run(
                [str(ROOT / "update.sh"), "check", "--offline", "--out", str(ROOT / "update-engine")],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(in_repo.returncode, 0)

        head_after = subprocess.check_output(["git", "-C", str(ROOT), "rev-parse", "HEAD"], text=True).strip()
        gitlink_after = subprocess.check_output(["git", "-C", str(ROOT), "ls-tree", "HEAD", "upstream/fleet"], text=True).strip()
        self.assertEqual(head_before, head_after)
        self.assertEqual(gitlink_before, gitlink_after)

    def test_prepare_enforces_approval_and_strict_anchors(self):
        # Missing Approval 1
        proc = subprocess.run(
            [str(ROOT / "update.sh"), "prepare", "--version", "v4.96.0", "--out", "/tmp/unused"],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertNotEqual(proc.returncode, 0)

        # Reject --version latest
        proc2 = subprocess.run(
            [str(ROOT / "update.sh"), "prepare", "--version", "latest", "--approve-prepare", "D-TEST", "--out", "/tmp/unused"],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertNotEqual(proc2.returncode, 0)

        # Reject --out inside Git repository
        proc3 = subprocess.run(
            [str(ROOT / "update.sh"), "prepare", "--version", "v4.96.0", "--approve-prepare", "D-TEST", "--out", str(ROOT / "artifacts")],
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        self.assertNotEqual(proc3.returncode, 0)

        # Strict anchor check fails closed when upstream file is missing or drifted (never 3-way merges)
        with tempfile.TemporaryDirectory(prefix="p6-anchor-") as tmp:
            ok, missing, msg = prep.verify_anchors_strict(Path(tmp))
            self.assertFalse(ok)
            self.assertTrue(len(missing) > 0)
            self.assertIn("Missing expected upstream anchor files", msg)

    def test_deploy_enforces_separate_approval_and_schema_safe_rollback(self):
        with tempfile.TemporaryDirectory(prefix="p6-deploy-") as tmp:
            tdir = Path(tmp)
            rel = sample_manifest()
            rel_path = tdir / "release-manifest.yaml"
            rel_path.write_text(mf.dump_yaml(rel) + "\n")

            env_path = tdir / ".env"
            env_path.write_text(
                f"COMPOSE_PROJECT_NAME=fleet-test\n"
                f"FLEET_IMAGE={rel['images']['fleet']['tag']}\n"
                f"GATEWAY_IMAGE={rel['images']['remote_gateway']['tag']}\n"
                f"MYSQL_IMAGE={rel['images']['mysql']}\n"
                f"REDIS_IMAGE={rel['images']['redis']}\n"
            )

            # 1. Missing Approval 2
            r1 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--release", str(rel_path), "--env-file", str(env_path), "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(r1.returncode, 0)

            # 2. Approval 2 == Approval 1 must be refused
            r2 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-deploy", "D-066-prepare", "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(r2.returncode, 0)
            self.assertIn("separate explicit approval", r2.stderr)

            # 3. Missing restore evidence on upgrade must be refused
            r3 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-deploy", "D-067-deploy", "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(r3.returncode, 0)
            self.assertIn("--restore-evidence", r3.stderr)

            # 4. Valid separate Approval 2 + PASS restore evidence succeeds in --check-only
            ev_path = tdir / "restore-validation.json"
            ev_path.write_text(json.dumps({"status": "PASS", "backup_id": "backup-1", "validated_at_utc": "2026-12-26T18:00:00Z"}))
            r4 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-deploy", "D-067-deploy", "--restore-evidence", str(ev_path),
                 "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertEqual(r4.returncode, 0, r4.stdout + r4.stderr)

            # 5. Rollback safety: live schema ahead of target (v23 vs v22) MUST refuse image-only rollback
            live_ahead = tdir / "live-ahead.json"
            live_ahead.write_text(json.dumps({
                "initialized": True,
                "fleet_custom_schema_version": rel["database"]["fleet_custom_schema_version"] + 1,
                "fleet_custom_journal_sha256": "0" * 64,
            }))
            r5 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--rollback", "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-rollback", "D-068-rollback", "--simulate-live-schema-json", str(live_ahead),
                 "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(r5.returncode, 0)
            self.assertIn("Image-only rollback is unsafe", r5.stdout + r5.stderr)

            # 6. Rollback with mismatched backup version MUST be refused
            bad_bdir = tdir / "backup-wrong"
            make_synthetic_backup(bad_bdir, rel["database"]["fleet_custom_schema_version"] + 1, "0" * 64)
            r6 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--rollback", "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-rollback", "D-068-rollback", "--simulate-live-schema-json", str(live_ahead),
                 "--backup-dir", str(bad_bdir), "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(r6.returncode, 0)
            self.assertIn("does not match rollback target", r6.stdout + r6.stderr)

            # 7. Rollback with matching verified backup PASSES schema check
            good_bdir = tdir / "backup-match"
            make_synthetic_backup(good_bdir, rel["database"]["fleet_custom_schema_version"], rel["database"]["fleet_custom_journal_sha256"])
            r7 = subprocess.run(
                [str(ROOT / "deploy.sh"), "--rollback", "--release", str(rel_path), "--env-file", str(env_path),
                 "--approve-rollback", "D-068-rollback", "--simulate-live-schema-json", str(live_ahead),
                 "--backup-dir", str(good_bdir), "--check-only", "--skip-docker-inspect"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertEqual(r7.returncode, 0, r7.stdout + r7.stderr)

    def test_backup_verify_and_restore_gates(self):
        db_info = mf.custom_migrations_info(ROOT)
        with tempfile.TemporaryDirectory(prefix="p6-bkp-") as tmp:
            tdir = Path(tmp)

            # 1. Valid backup passes verify.sh
            good = tdir / "backup-good"
            make_synthetic_backup(good, db_info["schema_version"], db_info["journal_sha256"])
            p_ok = subprocess.run(
                [str(ROOT / "backup/verify.sh"), "--backup-dir", str(good)],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertEqual(p_ok.returncode, 0, p_ok.stdout + p_ok.stderr)

            # 2. Tampered file fails SHA256SUMS
            tampered = tdir / "backup-tampered"
            make_synthetic_backup(tampered, db_info["schema_version"], db_info["journal_sha256"])
            (tampered / "dpc_apps.tar.gz").write_bytes(b"corrupted")
            p_bad_sha = subprocess.run(
                [str(ROOT / "backup/verify.sh"), "--backup-dir", str(tampered)],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(p_bad_sha.returncode, 0)
            self.assertIn("SHA-256 mismatch", p_bad_sha.stdout)

            # 3. Truncated SQL dump fails completeness check
            trunc = tdir / "backup-trunc"
            make_synthetic_backup(trunc, db_info["schema_version"], db_info["journal_sha256"], truncate_sql=True)
            p_trunc = subprocess.run(
                [str(ROOT / "backup/verify.sh"), "--backup-dir", str(trunc)],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(p_trunc.returncode, 0)
            self.assertIn("Dump completed", p_trunc.stdout)

            # 4. Unredacted secret in config-metadata.json fails verify.sh
            leaked = tdir / "backup-leaked"
            make_synthetic_backup(leaked, db_info["schema_version"], db_info["journal_sha256"], leak_secret=True)
            p_leak = subprocess.run(
                [str(ROOT / "backup/verify.sh"), "--backup-dir", str(leaked)],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(p_leak.returncode, 0)
            self.assertIn("unredacted secret", p_leak.stdout)

            # 5. restore.sh refuses wrong confirmation token
            env_file = tdir / ".env"
            env_file.write_text("COMPOSE_PROJECT_NAME=fleet-prod\nMYSQL_ROOT_PASSWORD=x\n")
            p_rst = subprocess.run(
                [str(ROOT / "backup/restore.sh"), "--backup-dir", str(good), "--env-file", str(env_file),
                 "--approve-restore", "WRONG-TOKEN"],
                text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            )
            self.assertNotEqual(p_rst.returncode, 0)
            self.assertIn("RESTORE-fleet-prod", p_rst.stderr)


if __name__ == "__main__":
    unittest.main()
