"""Release manifest YAML serialization, parsing, and strict validation (stdlib-only)."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[1]
_COMPOSITION = json.loads((REPO_ROOT / "tooling/composition.json").read_text())

OFFICIAL_REPO_URL = _COMPOSITION["url"]
PINNED_FLEET_TAG = _COMPOSITION["tag"]
PINNED_FLEET_VERSION = PINNED_FLEET_TAG.removeprefix("fleet-")
PINNED_FLEET_COMMIT = _COMPOSITION["commit"]
PINNED_FLEET_TREE = _COMPOSITION["tree"]

PINNED_MYSQL_IMAGE = "mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00"
PINNED_REDIS_IMAGE = "redis:7.4.12-alpine@sha256:7f7d30b7fdd09467bac58198a1f166dd69789d348d4fe859cccb20e0cf287fbe"

# Upstream files touched ONLY inside isolated candidate build worktrees (never in upstream/fleet)
INTEGRATION_ANCHOR_FILES = [
    "cmd/fleet/serve.go",
    "server/datastore/mysql/android.go",
    "server/datastore/mysql/hosts.go",
    "server/datastore/mysql/labels.go",
    "server/fleet/hosts.go",
    "server/mdm/android/service/service.go",
    "server/service/frontend.go",
    "server/service/hosts.go",
    "server/service/labels.go",
    "server/service/transport.go",
    "frontend/components/AddHostsModal/PlatformWrapper/AndroidPanel/AndroidPanel.tsx",
    "frontend/index.scss",
    "frontend/interfaces/host.ts",
    "frontend/layouts/CoreLayout/CoreLayout.tsx",
    "frontend/pages/ManageControlsPage/ManageControlsPage.tsx",
    "frontend/pages/ManageControlsPage/OSSettings/OSSettings.tsx",
    "frontend/pages/ManageControlsPage/OSSettings/OSSettingsNavItems.tsx",
    "frontend/pages/ManageControlsPage/OSSettings/ProfileStatusAggregate/ProfileStatusAggregate.tsx",
    "frontend/pages/SoftwarePage/SoftwareAddPage/SoftwareAddPage.tsx",
    "frontend/pages/SoftwarePage/SoftwarePage.tsx",
    "frontend/pages/admin/IntegrationsPage/cards/MdmSettings/AndroidMdmPage/AndroidMdmPage.tsx",
    "frontend/pages/admin/IntegrationsPage/cards/MdmSettings/components/MdmSettingsSection/MdmSettingsSection.tsx",
    "frontend/pages/hosts/ManageHostsPage/HostTableConfig.tsx",
    "frontend/pages/hosts/ManageHostsPage/HostsPageConfig.tsx",
    "frontend/pages/hosts/ManageHostsPage/helpers.ts",
    "frontend/pages/hosts/details/HostDetailsPage/HostDetailsPage.tsx",
    "frontend/pages/hosts/details/cards/Vitals/Vitals.tsx",
    "frontend/router/index.tsx",
    "frontend/router/paths.ts",
    "frontend/templates/enroll-ota.html",
]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_outside_repo(path: Path, label: str = "output path") -> Path:
    resolved = path.resolve()
    root = REPO_ROOT.resolve()
    if resolved == root or root in resolved.parents:
        raise ValueError(f"{label} must be outside the Git repository ({root}): {resolved}")
    return resolved


def custom_migrations_info(repo_root: Path = REPO_ROOT) -> dict[str, Any]:
    db_dir = repo_root / "custom/database"
    files = sorted(db_dir.glob("[0-9]*.sql"))
    if not files:
        raise ValueError(f"no migration files found in {db_dir}")
    digest_entries = []
    h = hashlib.sha256()
    max_ver = 0
    for f in files:
        ver_str, _ = f.stem.split("_", 1)
        ver = int(ver_str)
        max_ver = max(max_ver, ver)
        file_sha = sha256_file(f)
        digest_entries.append({"file": f.name, "version": ver, "sha256": file_sha})
        h.update(f"{ver}:{file_sha}\n".encode())
    return {
        "schema_version": max_ver,
        "file_count": len(files),
        "journal_sha256": h.hexdigest(),
        "files": digest_entries,
    }


def android_dpc_info(repo_root: Path = REPO_ROOT) -> dict[str, Any]:
    gradle_path = repo_root / "android-dpc/app/build.gradle.kts"
    text = gradle_path.read_text()
    app_id = re.search(r'applicationId\s*=\s*"([^"]+)"', text)
    ver_code = re.search(r"versionCode\s*=\s*(\d+)", text)
    ver_name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not (app_id and ver_code and ver_name):
        raise ValueError(f"unable to parse Android DPC identity from {gradle_path}")
    return {
        "package_id": app_id.group(1),
        "version_code": int(ver_code.group(1)),
        "version_name": ver_name.group(1),
    }


def _format_scalar(val: Any) -> str:
    if val is None:
        return "null"
    if isinstance(val, bool):
        return "true" if val else "false"
    if isinstance(val, (int, float)):
        return str(val)
    text = str(val)
    if text == "" or any(ch in text for ch in (":", "#", "\n", "\r", '"', "'", "[", "]", "{", "}", ",")) \
            or text.strip() != text or text.lower() in ("true", "false", "null", "yes", "no"):
        return json.dumps(text)
    return text


def dump_yaml(data: Any, indent: int = 0) -> str:
    """Emit clean, deterministic YAML (stdlib-only) for release manifests."""
    pad = " " * indent
    lines: list[str] = []
    if isinstance(data, dict):
        for key, value in data.items():
            if isinstance(value, dict):
                if not value:
                    lines.append(f"{pad}{key}: {{}}")
                else:
                    lines.append(f"{pad}{key}:")
                    lines.append(dump_yaml(value, indent + 2))
            elif isinstance(value, list):
                if not value:
                    lines.append(f"{pad}{key}: []")
                else:
                    lines.append(f"{pad}{key}:")
                    lines.append(dump_yaml(value, indent + 2))
            else:
                lines.append(f"{pad}{key}: {_format_scalar(value)}")
    elif isinstance(data, list):
        for item in data:
            if isinstance(item, dict):
                items = list(item.items())
                if not items:
                    lines.append(f"{pad}- {{}}")
                else:
                    first_k, first_v = items[0]
                    if isinstance(first_v, (dict, list)):
                        lines.append(f"{pad}- {first_k}:")
                        lines.append(dump_yaml(first_v, indent + 4))
                    else:
                        lines.append(f"{pad}- {first_k}: {_format_scalar(first_v)}")
                    for k, v in items[1:]:
                        if isinstance(v, (dict, list)):
                            lines.append(f"{pad}  {k}:")
                            lines.append(dump_yaml(v, indent + 4))
                        else:
                            lines.append(f"{pad}  {k}: {_format_scalar(v)}")
            elif isinstance(item, list):
                lines.append(f"{pad}-")
                lines.append(dump_yaml(item, indent + 2))
            else:
                lines.append(f"{pad}- {_format_scalar(item)}")
    else:
        lines.append(f"{pad}{_format_scalar(data)}")
    return "\n".join(lines)


def _parse_scalar(raw: str) -> Any:
    s = raw.strip()
    if s == "null" or s == "~":
        return None
    if s == "true":
        return True
    if s == "false":
        return False
    if s == "{}":
        return {}
    if s == "[]":
        return []
    if (s.startswith('"') and s.endswith('"')) or (s.startswith("'") and s.endswith("'")):
        if s.startswith('"'):
            return json.loads(s)
        return s[1:-1]
    if re.fullmatch(r"-?\d+", s):
        return int(s)
    return s


def load_yaml(text: str) -> dict[str, Any]:
    """Parse the deterministic YAML subset emitted by dump_yaml (or JSON)."""
    stripped = text.strip()
    if not stripped:
        return {}
    if stripped.startswith("{"):
        return json.loads(stripped)

    raw_lines: list[tuple[int, str]] = []
    for raw in text.splitlines():
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        raw_lines.append((indent, raw.strip()))

    def parse_block(idx: int, min_indent: int) -> tuple[Any, int]:
        if idx >= len(raw_lines):
            return {}, idx
        indent, content = raw_lines[idx]
        if content.startswith("- "):
            arr: list[Any] = []
            while idx < len(raw_lines):
                cur_ind, cur_txt = raw_lines[idx]
                if cur_ind < min_indent or cur_ind != indent or not cur_txt.startswith("- "):
                    break
                after = cur_txt[2:]
                if ":" in after and not after.startswith('"') and not after.startswith("'"):
                    k, rest = after.split(":", 1)
                    obj: dict[str, Any] = {}
                    if rest.strip():
                        obj[k.strip()] = _parse_scalar(rest)
                        idx += 1
                    else:
                        idx += 1
                        val, idx = parse_block(idx, cur_ind + 4)
                        obj[k.strip()] = val
                    while idx < len(raw_lines) and raw_lines[idx][0] >= cur_ind + 2:
                        if raw_lines[idx][0] == cur_ind + 2 and not raw_lines[idx][1].startswith("- "):
                            sub_k, sub_rest = raw_lines[idx][1].split(":", 1)
                            if sub_rest.strip():
                                obj[sub_k.strip()] = _parse_scalar(sub_rest)
                                idx += 1
                            else:
                                idx += 1
                                sub_val, idx = parse_block(idx, cur_ind + 4)
                                obj[sub_k.strip()] = sub_val
                        else:
                            break
                    arr.append(obj)
                else:
                    arr.append(_parse_scalar(after))
                    idx += 1
            return arr, idx

        mapping: dict[str, Any] = {}
        while idx < len(raw_lines):
            cur_ind, cur_txt = raw_lines[idx]
            if cur_ind < min_indent or cur_ind != indent:
                break
            if cur_txt.startswith("- "):
                break
            if ":" not in cur_txt:
                raise ValueError(f"invalid YAML line: {cur_txt}")
            k, rest = cur_txt.split(":", 1)
            key = k.strip()
            if rest.strip():
                mapping[key] = _parse_scalar(rest)
                idx += 1
            else:
                idx += 1
                if idx < len(raw_lines) and raw_lines[idx][0] > cur_ind:
                    val, idx = parse_block(idx, raw_lines[idx][0])
                    mapping[key] = val
                else:
                    mapping[key] = {}
        return mapping, idx

    result, _ = parse_block(0, 0)
    if not isinstance(result, dict):
        raise ValueError("release manifest root must be a YAML mapping")
    return result


def validate_manifest(data: dict[str, Any], require_deployable: bool = True) -> list[str]:
    """Validate release-manifest.yaml structure and safety invariants. Returns list of errors."""
    errors: list[str] = []

    def require_keys(obj: Any, keys: tuple[str, ...], prefix: str) -> None:
        if not isinstance(obj, dict):
            errors.append(f"{prefix} must be a mapping")
            return
        for k in keys:
            if k not in obj or obj[k] in (None, ""):
                errors.append(f"missing required field: {prefix}.{k}")

    for top in (
        "schema_version", "release_id", "prepared_at_utc", "approval_prepare_ref",
        "deployable", "official_fleet", "platform_source", "integration_hooks",
        "images", "android_dpc", "database", "reports", "checks",
    ):
        if top not in data:
            errors.append(f"missing top-level field: {top}")

    rel_id = str(data.get("release_id", ""))
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}", rel_id) or rel_id == "latest":
        errors.append(f"invalid release_id: {rel_id!r}")

    require_keys(data.get("official_fleet"), ("repository", "version", "tag", "commit", "tree"), "official_fleet")
    require_keys(data.get("platform_source"), ("commit", "branch"), "platform_source")
    require_keys(data.get("integration_hooks"), ("candidate_script_sha256", "compose_script_sha256", "anchor_files"), "integration_hooks")
    require_keys(data.get("android_dpc"), ("package_id", "version_code", "version_name"), "android_dpc")
    require_keys(data.get("database"), ("fleet_custom_schema_version", "fleet_custom_journal_sha256"), "database")
    require_keys(
        data.get("reports"),
        ("build_report", "test_report", "security_report", "compatibility_report", "deployment_plan", "rollback_plan"),
        "reports",
    )

    if data.get("android_dpc", {}).get("package_id") != "com.fleet.dpc":
        errors.append("android_dpc.package_id must be com.fleet.dpc")

    images = data.get("images", {})
    if isinstance(images, dict):
        for svc in ("fleet", "remote_gateway"):
            svc_obj = images.get(svc)
            if not isinstance(svc_obj, dict):
                errors.append(f"images.{svc} must be a mapping")
                continue
            tag = str(svc_obj.get("tag", ""))
            if tag.endswith(":latest"):
                errors.append(f"images.{svc}.tag must never use :latest")
            if require_deployable:
                if not tag:
                    errors.append(f"images.{svc}.tag required for deployable release")
                if not str(svc_obj.get("image_id", "")).startswith("sha256:"):
                    errors.append(f"images.{svc}.image_id must be an immutable sha256 digest")
        for pinned_svc in ("mysql", "redis"):
            ref = str(images.get(pinned_svc, ""))
            if "@sha256:" not in ref or ":latest" in ref:
                errors.append(f"images.{pinned_svc} must be pinned with @sha256 digest (got {ref!r})")

    if require_deployable:
        if data.get("deployable") is not True:
            errors.append("manifest is marked deployable=false")
        if data.get("platform_source", {}).get("dirty") is True:
            errors.append("deployable release cannot be built from a dirty Git working tree")
        checks = data.get("checks", {})
        for gate in ("boundaries_passed", "go_tests_passed", "python_tests_passed", "license_quarantine_passed", "anchors_verified"):
            if checks.get(gate) is not True:
                errors.append(f"mandatory check failed or incomplete: checks.{gate}")
        if checks.get("blockers"):
            errors.append(f"open blockers prevent deployment: {checks.get('blockers')}")

    return errors
