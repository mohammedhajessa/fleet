"""Native Fleet entitlement and scope cases on the loopback Compose fixture."""
import argparse
import json
import os
from pathlib import Path
import secrets
from urllib.error import HTTPError
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

PIN = json.loads((Path(__file__).resolve().parents[2] / "tooling/composition.json").read_text())["commit"]


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class API:
    def __init__(self, port):
        self.url = f"http://127.0.0.1:{port}"
        self.http = build_opener(ProxyHandler({}), NoRedirect())

    def request(self, path, token=None, body=None, expect=200, method=None):
        headers = {}
        if token:
            headers["Authorization"] = "Bearer " + token
        if body is not None:
            headers["Content-Type"] = "application/json"
        req = Request(self.url + path, None if body is None else json.dumps(body).encode(), headers, method=method)
        try:
            reply = self.http.open(req, timeout=10)
        except HTTPError as err:
            reply = err
        with reply:
            if reply.code != expect:
                raise AssertionError(f"{req.get_method()} {path}: {reply.code} != {expect}")
            value = reply.read()
            if value and reply.headers.get_content_type() == "application/json":
                value = json.loads(value)
            return value, reply.headers

    def api(self, path, token=None, body=None, expect=200, method=None):
        return self.request("/api/v1/fleet" + path, token, body, expect, method)


def admin(api, private):
    email = "operator@fleet-platform.invalid"
    if not private.exists():
        password = secrets.token_urlsafe(32) + "!1"
        fd = os.open(private, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w") as file:
            file.write(password)
        api.request("/api/v1/setup", body={
            "admin": {"name": "Fixture Operator", "email": email, "password": password},
            "org_info": {"org_name": "Platform Integration Fixture"},
            "server_url": api.url,
            "osquery_enroll_secret": secrets.token_urlsafe(32),
        })
    return api.api("/login", body={"email": email, "password": private.read_text()})[0]["token"]


def scope(api, admin_token, private):
    # The lab keeps these synthetic fleets for repeat runs.
    expected = {"Fixture A", "Fixture B"}
    fleets = {fleet["name"]: fleet["id"] for fleet in api.api("/fleets", admin_token)[0]["fleets"]}
    for name in sorted(expected - fleets.keys()):
        fleets[name] = api.api("/fleets", admin_token, {"name": name})[0]["fleet"]["id"]
    a, b = fleets["Fixture A"], fleets["Fixture B"]
    for role in ("maintainer", "observer"):
        email = f"{role}@fleet-platform.invalid"
        users = api.api("/users", admin_token)[0]["users"]
        existing = next((user for user in users if user["email"] == email), None)
        if existing is None:
            api.api("/users/admin", admin_token,
                    {"email": email, "name": role, "password": private.read_text(),
                     "admin_forced_password_reset": False, "fleets": [{"id": a, "role": role}]})
        elif existing["force_password_reset"]:
            api.api(f'/users/{existing["id"]}/require_password_reset', admin_token, {"require": False})
        token = api.api("/login", body={"email": email, "password": private.read_text()})[0]["token"]
        visible = api.api("/fleets", token)[0]["fleets"]
        if {fleet["id"] for fleet in visible} != {a}:
            raise AssertionError(f"{role} saw a fleet outside its scope")
        api.api(f"/fleets/{a}", token)
        api.api(f"/fleets/{b}", token, expect=403)
    print("Premium: maintainer and observer confined to their assigned fleet")


def check(api, path, expected):
    rev, _ = api.request("/version")
    if not isinstance(rev, dict) or rev.get("revision") != PIN:
        raise AssertionError("wrong Fleet source")
    who = admin(api, path)
    html, _ = api.request("/login")
    if b"<script" not in html:
        raise AssertionError("embedded Dashboard shell missing")
    api.api("/hosts", expect=401)
    api.api("/hosts", token="invalid", expect=401)
    api.api("/hosts", who)
    cfg, headers = api.api("/config", who)
    license_info = cfg["license"]
    expired = headers.get("X-Fleet-License", "").lower() == "expired"
    expected_tier = "free" if expected == "free" else "premium"
    if (license_info["tier"], expired) != (expected_tier, expected == "expired"):
        raise AssertionError("unexpected native tier or expiration")
    api.api("/fleets", expect=401)
    if expected == "free":
        api.api("/fleets", who, expect=402)
        api.api("/fleets", who, body={"name": "Forbidden fixture"}, expect=402)
    else:
        api.api("/fleets", who)
        if expected == "premium":
            scope(api, who, path)
    print(f"{expected}: native tier/header, authenticated hosts, anonymous/invalid denial, "
          "fleet list and embedded Dashboard shell verified")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("free", "premium", "expired"))
    parser.add_argument("--port", default=19184, type=int)
    parser.add_argument("--admin-password-file", required=True, type=Path)
    args = parser.parse_args()
    check(API(args.port), args.admin_password_file, args.mode)
