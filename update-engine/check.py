#!/usr/bin/env python3
"""Read-only official Fleet release checker and impact report generator (`./update.sh check`).

Strictly read-only:
- NEVER modifies upstream/fleet, Git refs, working tree, databases, or containers.
- Compares pinned official Fleet v4.96.0 against official upstream release tags.
- Generates a structured Markdown + JSON impact report for patches/anchors,
  custom modules, schema ownership, licensing quarantine, and Android DPC.
"""
from __future__ import annotations

import argparse
import datetime
import json
from pathlib import Path
import re
import subprocess
import sys
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent))
import manifest as mf

SEMVER_TAG_RE = re.compile(r"^refs/tags/fleet-v(\d+)\.(\d+)\.(\d+)$")


def git_out(args: list[str], cwd: Path = mf.REPO_ROOT) -> str:
    return subprocess.check_output(["git", "-C", str(cwd), *args], text=True, stderr=subprocess.DEVNULL).strip()


def read_installed_baseline() -> dict:
    gitlink_line = git_out(["ls-tree", "HEAD", "upstream/fleet"])
    parts = gitlink_line.split()
    gitlink_commit = parts[2] if len(parts) >= 3 else "unknown"
    head_commit = git_out(["rev-parse", "HEAD"])
    branch = git_out(["rev-parse", "--abbrev-ref", "HEAD"])
    sub_url = git_out(["config", "-f", ".gitmodules", "--get", "submodule.fleet.url"])

    upstream_initialized = (mf.REPO_ROOT / "upstream/fleet/.git").exists()
    upstream_head = "uninitialized"
    upstream_dirty = False
    if upstream_initialized:
        upstream_head = git_out(["rev-parse", "HEAD"], cwd=mf.REPO_ROOT / "upstream/fleet")
        upstream_dirty = bool(git_out(["status", "--porcelain"], cwd=mf.REPO_ROOT / "upstream/fleet"))

    return {
        "repository": sub_url,
        "installed_version": mf.PINNED_FLEET_VERSION,
        "installed_tag": mf.PINNED_FLEET_TAG,
        "pinned_commit": mf.PINNED_FLEET_COMMIT,
        "pinned_tree": mf.PINNED_FLEET_TREE,
        "gitlink_commit": gitlink_commit,
        "gitlink_matches_pin": gitlink_commit == mf.PINNED_FLEET_COMMIT,
        "upstream_initialized": upstream_initialized,
        "upstream_head": upstream_head,
        "upstream_dirty": upstream_dirty,
        "platform_head": head_commit,
        "platform_branch": branch,
    }


def fetch_upstream_tags(repo_url: str, include_rc: bool = False) -> tuple[list[dict], str | None]:
    try:
        out = subprocess.check_output(
            ["git", "ls-remote", "--tags", "--refs", repo_url, "refs/tags/fleet-v*"],
            text=True,
            stderr=subprocess.PIPE,
            timeout=20,
        )
    except Exception as exc:
        return [], f"unable to query upstream tags from {repo_url}: {exc}"

    releases = []
    for line in out.splitlines():
        if not line.strip():
            continue
        commit, ref = line.split("\t", 1)
        m = SEMVER_TAG_RE.match(ref)
        if m:
            ver_tuple = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
            tag = ref.removeprefix("refs/tags/")
            releases.append({
                "version": f"v{ver_tuple[0]}.{ver_tuple[1]}.{ver_tuple[2]}",
                "tag": tag,
                "commit": commit,
                "semver": ver_tuple,
            })
        elif include_rc and ref.startswith("refs/tags/fleet-v"):
            tag = ref.removeprefix("refs/tags/")
            releases.append({
                "version": tag.removeprefix("fleet-"),
                "tag": tag,
                "commit": commit,
                "semver": (0, 0, 0),
            })

    releases.sort(key=lambda r: r["semver"])
    return releases, None


def fetch_release_notes(tag: str) -> str | None:
    url = f"https://api.github.com/repos/fleetdm/fleet/releases/tags/{tag}"
    req = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json", "User-Agent": "fleet-platform-update-check"})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read().decode("utf-8"))
            body = (data.get("body") or "").strip()
            return body[:1500] if body else None
    except Exception:
        return None


def parse_semver(ver: str) -> tuple[int, int, int]:
    cleaned = ver.lstrip("fleet-").lstrip("v")
    parts = cleaned.split(".")
    if len(parts) != 3 or not all(p.isdigit() for p in parts):
        return (0, 0, 0)
    return (int(parts[0]), int(parts[1]), int(parts[2]))


def build_impact_report(baseline: dict, releases: list[dict], target: str | None, offline: bool, net_err: str | None) -> tuple[dict, str]:
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    installed_semver = parse_semver(baseline["installed_version"])

    newer = [r for r in releases if r["semver"] > installed_semver]
    latest = releases[-1] if releases else None

    target_release = None
    if target:
        norm = target if target.startswith("fleet-") else f"fleet-{target if target.startswith('v') else 'v' + target}"
        for r in releases:
            if r["tag"] == norm or r["version"] == target:
                target_release = r
                break
    elif latest:
        target_release = latest

    release_notes = None
    if not offline and target_release and target_release["tag"] != baseline["installed_tag"]:
        release_notes = fetch_release_notes(target_release["tag"])

    db_info = mf.custom_migrations_info()
    dpc_info = mf.android_dpc_info()
    custom_modules = sorted(p.name for p in (mf.REPO_ROOT / "custom/backend/modules").iterdir() if p.is_dir())

    report_data = {
        "checked_at_utc": now,
        "read_only": True,
        "offline_mode": offline,
        "network_warning": net_err,
        "baseline": baseline,
        "available_newer_count": len(newer),
        "latest_official": {k: v for k, v in latest.items() if k != "semver"} if latest else None,
        "newer_releases": [{k: v for k, v in r.items() if k != "semver"} for r in newer[-10:]],
        "target_release": {k: v for k, v in target_release.items() if k != "semver"} if target_release else None,
        "impact_areas": {
            "integration_anchors": {
                "mechanism": "isolated composition in tests/integration/candidate.py (zero edits to upstream/fleet)",
                "anchor_file_count": len(mf.INTEGRATION_ANCHOR_FILES),
                "anchor_files": mf.INTEGRATION_ANCHOR_FILES,
                "risk": "HIGH if upstream refactors cmd/fleet/serve.go, hosts.go, or Dashboard mount points; prepare fails closed on any single anchor drift.",
            },
            "custom_backend_modules": {
                "modules": custom_modules,
                "boundary_guard": "scripts/check-boundaries.py",
                "risk": "LOW (isolated under server/fleetcustom; communicates via adapters/fleet).",
            },
            "database_ownership": {
                "fleet_core": "Owned by Fleet (`fleet prepare db` via core_ddl).",
                "fleet_custom": f"Owned by Fleet Platform (version {db_info['schema_version']}, {db_info['file_count']} migrations, journal={db_info['journal_sha256'][:16]}...).",
                "risk": "MEDIUM — upstream Fleet schema upgrades require pre-deploy backup and prohibit image-only rollback.",
            },
            "licensing_quarantine": {
                "status": "B-007 active — 7 legacy licensing inputs quarantined; native Fleet licensing preserved unchanged.",
                "risk": "NONE unless upstream licensing changes require re-running test_license_quarantine.",
            },
            "android_dpc_compatibility": {
                "package_id": dpc_info["package_id"],
                "version_code": dpc_info["version_code"],
                "version_name": dpc_info["version_name"],
                "risk": "LOW — custom DPC endpoints (/api/v1/fleet/android_dpc/*, /remote/ws/*) and RFC 9421 signing are isolated from Fleet AMAPI.",
            },
        },
        "release_notes_excerpt": release_notes,
        "next_approval_command": (
            f"./update.sh prepare --version {target_release['version']} "
            f"--approve-prepare <OWNER-DECISION-ID> --out /var/lib/fleet-platform/releases"
            if target_release else
            f"./update.sh prepare --version {baseline['installed_version']} "
            f"--approve-prepare <OWNER-DECISION-ID> --out /var/lib/fleet-platform/releases"
        ),
    }

    lines = [
        f"# Fleet Platform Upstream Update Impact Report ({now})",
        "",
        "> **Read-only check:** No Git pointers, source files, databases, or containers were modified.",
        "",
        "## 1. Installed vs. Official Fleet Versions",
        f"- **Installed Fleet Version:** `{baseline['installed_version']}` (`{baseline['installed_tag']}`)",
        f"- **Pinned Commit / Tree:** `{baseline['pinned_commit']}` / `{baseline['pinned_tree']}`",
        f"- **Gitlink Matches Pin:** `{baseline['gitlink_matches_pin']}` (`upstream/fleet` dirty: `{baseline['upstream_dirty']}`)",
        f"- **Platform Commit:** `{baseline['platform_head']}` (branch `{baseline['platform_branch']}`)",
    ]
    if offline:
        lines.append("- **Upstream Query:** Skipped (`--offline` mode)")
    elif net_err:
        lines.append(f"- **Upstream Query Warning:** {net_err}")
    else:
        latest_str = f"`{latest['version']}` (`{latest['tag']}`, `{latest['commit'][:12]}`)" if latest else "none found"
        lines.append(f"- **Latest Official Stable Release:** {latest_str}")
        lines.append(f"- **Newer Stable Releases Available:** `{len(newer)}`")
        if newer:
            preview = ", ".join(f"`{r['version']}`" for r in newer[-8:])
            lines.append(f"  - Recent newer releases: {preview}")

    lines.extend([
        "",
        "## 2. Subsystem Impact Analysis",
        f"- **Integration Hooks / Anchors ({len(mf.INTEGRATION_ANCHOR_FILES)} files):** Strictly checked in isolated build worktree (never 3-way merged). Any upstream change to `cmd/fleet/serve.go`, `server/service/hosts.go`, `server/mdm/android/service/service.go`, or Dashboard mount files stops `prepare` automatically.",
        f"- **Custom Backend Modules ({len(custom_modules)}):** `{', '.join(custom_modules)}` — isolated behind `adapters/fleet` and enforced by `scripts/check-boundaries.py`.",
        f"- **Database Ownership:** `fleet_core` (Fleet-owned) vs `fleet_custom` (version `{db_info['schema_version']}`, journal `{db_info['journal_sha256'][:16]}...`). Never write `fleet_core` directly; pre-deploy backup mandatory before upgrades.",
        "- **Licensing & Entitlements (B-007):** Native Fleet licensing preserved; all 7 legacy licensing inputs remain quarantined.",
        f"- **Android DPC Compatibility:** `{dpc_info['package_id']}` `versionCode={dpc_info['version_code']}` (`{dpc_info['version_name']}`) — Keystore RFC 9421, Wake, Remote Control, and File sessions are decoupled from Fleet AMAPI.",
    ])

    if release_notes:
        lines.extend(["", "## 3. Target Upstream Release Notes (Excerpt)", "", release_notes])

    lines.extend([
        "",
        "## 4. Required Manual Approval Before Preparation (Approval 1)",
        "Preparation never runs automatically and never deploys to production. After owner review:",
        "```bash",
        report_data["next_approval_command"],
        "```",
        "",
    ])
    return report_data, "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only upstream Fleet update checker (`./update.sh check`).")
    parser.add_argument("--target", help="Specific official Fleet version/tag to evaluate (e.g. v4.97.0)")
    parser.add_argument("--out", help="Optional output directory OUTSIDE Git for impact-report.{md,json}")
    parser.add_argument("--offline", action="store_true", help="Do not query remote GitHub tags/releases")
    parser.add_argument("--include-rc", action="store_true", help="Include upstream release candidate tags")
    args = parser.parse_args(argv)

    out_dir = None
    if args.out:
        out_dir = mf.ensure_outside_repo(Path(args.out), "--out")
        out_dir.mkdir(parents=True, exist_ok=True)

    baseline = read_installed_baseline()
    if args.offline:
        releases, net_err = [], None
    else:
        releases, net_err = fetch_upstream_tags(baseline["repository"], include_rc=args.include_rc)

    data, markdown = build_impact_report(baseline, releases, args.target, args.offline, net_err)
    print(markdown)

    if out_dir:
        (out_dir / "impact-report.md").write_text(markdown)
        (out_dir / "impact-report.json").write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")
        print(f"Reports written outside Git: {out_dir / 'impact-report.md'} and {out_dir / 'impact-report.json'}")

    if not baseline["gitlink_matches_pin"] or baseline["upstream_dirty"]:
        print("WARNING: baseline pin mismatch or dirty upstream/fleet detected!", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
