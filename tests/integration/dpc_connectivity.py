"""Verify DPC status, filtered pages and counts on the isolated HTTPS lab."""
import argparse
import ssl
from pathlib import Path
from urllib.request import HTTPSHandler, ProxyHandler, build_opener

from native_tl import API, NoRedirect, admin


def verify(api, token, host_id, team_id, expected, native=None):
    base = "/api/latest/fleet"
    scope = "platform=android" + (f"&fleet_id={team_id}" if team_id is not None else "")
    native = native or {}

    def get(path):
        return api.request(base + path, token)[0]

    host = get(f"/hosts/{host_id}")["host"]
    assert host["mdm"]["android_provider"] == "fleet_dpc", "wrong provider"
    assert host["status"] == expected, "native details disagree with expected DPC connectivity"
    if expected == "unknown":
        assert host["mdm"]["android_dpc"]["last_seen"] is None, "fresh fixture already has a report"
    for native_id, status in native.items():
        control = get(f"/hosts/{native_id}")["host"]
        assert control["status"] == status, "native-provider status changed"
        assert not (control.get("mdm") or {}).get("android_dpc"), "Custom reporting data leaked into native provider"
    summary = get(f"/host_summary?{scope}")
    expected_hosts = {host_id: expected, **native}
    for status in ("online", "offline", "unknown"):
        query = f"{scope}&status={status}"
        count = get(f"/hosts/count?{query}")["count"]
        matching = {host: state for host, state in expected_hosts.items() if state == status}
        assert count == len(matching), f"{status}: wrong count {count}"
        rows = {}
        for page in range(count + 1):
            entries = get(f"/hosts?{query}&per_page=1&page={page}")["hosts"]
            assert len(entries) == int(page < count), f"{status}: wrong page size"
            for entry in entries:
                assert entry["id"] not in rows, f"{status}: duplicate row across pages"
                rows[entry["id"]] = entry["status"]
        assert rows == matching, f"{status}: filtered hosts or status disagree"
        assert summary[f"{status}_count"] == count, f"{status}: summary/list disagree"
    print(f"DPC {expected}: detail, list/pagination, count and summary agree; {len(native)} native Android controls unchanged.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cert", type=Path, required=True)
    parser.add_argument("--admin-password-file", type=Path, required=True)
    parser.add_argument("--port", type=int, default=19184)
    parser.add_argument("--host", type=int, default=4)
    parser.add_argument("--team", type=int, default=2)
    parser.add_argument("expected", choices=("unknown", "online", "offline"))
    args = parser.parse_args()
    assert args.admin_password_file.is_file(), "fixture must already be configured"
    api = API(args.port)
    api.url = f"https://localhost:{args.port}"
    api.http = build_opener(
        ProxyHandler({}), HTTPSHandler(context=ssl.create_default_context(cafile=args.cert)), NoRedirect()
    )
    verify(api, admin(api, args.admin_password_file), args.host, args.team, args.expected)
