"""TE against the real Fleet HTTP listener and custom schema."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
from pathlib import Path
import subprocess
import time
import uuid
from urllib.error import HTTPError
from urllib.request import Request

from native_tl import API, admin, scope

BASE = "/api/v1/fleet/android_dpc"


def sql(query):
    return subprocess.check_output(
        ["docker", "--context", "default", "exec", "-i",
         "fleet-platform-integration-mysql-1", "sh", "-ec",
         'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -u root -BN'],
        input=query, text=True).strip()


def call(api, path, body=None):
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    req = Request(api.url + BASE + path, data, headers)
    try:
        reply = api.http.open(req, timeout=10)
    except HTTPError as err:
        reply = err
    with reply:
        raw = reply.read()
        json_type = reply.headers.get_content_type() == "application/json"
        value = json.loads(raw) if raw and json_type else raw
        return reply.code, value


def expect(api, path, body, status):
    code, value = call(api, path, body)
    if code != status:
        raise AssertionError(f"{path}: {code} != {status}")
    return value


def bootstrap_managed(api, secret, assignment):
    return expect(api, "/bootstrap", {
        "enroll_secret": secret,
        "management_mode": "device_owner",
        "assignment_to": assignment,
    }, 200)


def enroll_request(api, secret, assignment):
    bootstrap = bootstrap_managed(api, secret, assignment)
    return {
        "token": bootstrap["enrollment_token"],
        "device_identifier": "android-" + uuid.uuid4().hex,
        "assignment_to": assignment.strip(),
        "management_mode": "device_owner",
        "dpc_version": "1.0.0",
        "hostname": "Lab DPC",
    }, bootstrap


def bound_host(device, team=None):
    team_clause = "h.team_id IS NULL" if team is None else f"h.team_id={int(team)}"
    return int(sql(
        "SELECT h.id FROM fleet_custom.enrollment e JOIN fleet_custom.reservations r USING (operation_id) "
        "JOIN fleet_core.hosts h ON h.id=r.host_id AND h.uuid=BIN_TO_UUID(r.proposed_uuid) "
        f"WHERE e.device_identifier='{device}' AND r.state='active' AND r.generation=1 "
        f"AND h.platform='android' AND h.platform_like='fleet-dpc' AND {team_clause} "
        "AND h.node_key IS NULL AND h.osquery_host_id IS NULL AND h.orbit_node_key IS NULL;"
    ))


def assignment_write(api, token, host_id, assignment, status=200):
    result, _ = api.request(f"{BASE}/devices/{host_id}/assignment", token,
                            {"assignment_to": assignment}, status, method="PUT")
    if status == 200 and result != {"device": {"host_id": host_id, "assignment_to": assignment}}:
        raise AssertionError("assignment response did not match authorized write")


def test_scoped_assignment(api, admin_token, password_file):
    scope(api, admin_token, password_file)
    teams = {team["name"]: team["id"] for team in api.api("/fleets", admin_token)[0]["fleets"]}
    a, b = teams["Fixture A"], teams["Fixture B"]
    tokens = {role: api.api("/login", body={
        "email": f"{role}@fleet-platform.invalid",
        "password": password_file.read_text(),
    })[0]["token"] for role in ("maintainer", "observer")}
    targets = {}
    for team in (a, b):
        secrets, _ = api.api(f"/fleets/{team}/secrets", admin_token)
        secret = secrets["secrets"][0]["secret"]
        request, _ = enroll_request(api, secret, "P403-" + uuid.uuid4().hex)
        expect(api, "/enroll", request, 200)
        targets[team] = bound_host(request["device_identifier"], team)

    new_assignment = "P403-" + uuid.uuid4().hex
    assignment_write(api, None, targets[a], new_assignment, 401)
    assignment_write(api, tokens["observer"], targets[a], new_assignment, 401)
    assignment_write(api, tokens["maintainer"], targets[b], new_assignment, 401)
    assignment_write(api, tokens["maintainer"], targets[a], new_assignment)
    assignment_write(api, tokens["maintainer"], targets[a], new_assignment)
    if sql("SELECT assignment_to FROM fleet_custom.enrollment JOIN fleet_custom.reservations USING (operation_id) "
           f"WHERE host_id={targets[a]} AND state='active';") != new_assignment:
        raise AssertionError("scoped assignment was not persisted")
    print("TE: correct-team maintainer and idempotent retry passed; anonymous, observer and wrong-team denied")


def test_recovery(api, admin_token, enroll_secret, host_id, request, old_digest):
    api.api(f"/hosts/{host_id}", admin_token, method="DELETE")
    api.api(f"/hosts/{host_id}", admin_token, expect=404)
    deadline = time.monotonic() + 20
    while sql(
        "SELECT CONCAT(r.state,':',r.generation,':',e.released,':',e.secret_digest IS NULL) "
        f"FROM fleet_custom.reservations r JOIN fleet_custom.enrollment e USING (operation_id) WHERE r.host_id={host_id};"
    ) != "revoked:2:1:1":
        if time.monotonic() > deadline:
            raise AssertionError("deleted Fleet host was not reconciled")
        time.sleep(0.5)
    if "secret" in expect(api, "/enroll", request, 409):
        raise AssertionError("revoked enrollment returned a credential")
    fresh = bootstrap_managed(api, enroll_secret, request["assignment_to"])
    recovered = expect(api, "/enroll", dict(request, token=fresh["enrollment_token"]), 200)
    if hashlib.sha256(recovered["secret"].encode()).hexdigest().upper() == old_digest:
        raise AssertionError("old credential disclosed during recovery")
    if bound_host(request["device_identifier"]) == host_id:
        raise AssertionError("deleted Fleet host reused")
    print("TE: native deletion, digest revocation and one-time recovery with a new Fleet identity passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=19184)
    parser.add_argument("--admin-password-file", required=True, type=Path)
    parser.add_argument("--apk-sha256", required=True)
    args = parser.parse_args()

    api = API(args.port)
    admin_token = admin(api, args.admin_password_file)
    spec, _ = api.api("/spec/enroll_secret", admin_token)
    enroll_secret = spec["spec"]["secrets"][0]["secret"]
    assignment = "P403-" + uuid.uuid4().hex
    expect(api, "/bootstrap", {"enroll_secret": "invalid", "management_mode": "profile_owner",
                                "assignment_to": ""}, 401)
    expect(api, "/bootstrap", {"enroll_secret": enroll_secret,
                                "management_mode": "device_owner", "assignment_to": ""}, 400)
    expect(api, "/bootstrap", {"enroll_secret": enroll_secret,
                                "management_mode": "profile_owner", "assignment_to": ""}, 200)
    request, bootstrap = enroll_request(api, enroll_secret, f"  {assignment}  ")
    if not bootstrap["enrollment_token"] or not bootstrap.get("provisioning_payload"):
        raise AssertionError("managed bootstrap contract")
    qr = json.loads(bootstrap["provisioning_payload"])
    checksum = base64.urlsafe_b64encode(bytes.fromhex(args.apk_sha256)).rstrip(b"=").decode()
    if (qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"] != checksum
            or qr["android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION"] != api.url + BASE + "/apk"):
        raise AssertionError("provisioning APK URL or checksum")
    code, apk = call(api, "/apk")
    if code != 200 or not isinstance(apk, bytes) or hashlib.sha256(apk).hexdigest() != args.apk_sha256:
        raise AssertionError("APK route")

    identifier = request["device_identifier"]
    # Concurrent first enrollment produces one credential and one Fleet host.
    with ThreadPoolExecutor(6) as pool:
        replies = list(pool.map(lambda _: call(api, "/enroll", request), range(6)))
    granted = [value for code, value in replies if code == 200]
    denied = [code for code, _ in replies if code != 200]
    if len(granted) != 1 or denied != [409] * 5 or not granted[0].get("secret"):
        raise AssertionError(f"enrollment race: {[code for code, _ in replies]}")
    if any("secret" in value for code, value in replies if code == 409):
        raise AssertionError("retry returned a credential")
    host_id = bound_host(identifier)
    host, _ = api.api(f"/hosts/{host_id}", admin_token)
    if host["host"]["platform"] != "android" or host["host"]["uuid"] == identifier:
        raise AssertionError("Fleet host authority")

    # Neither the original nor a fresh token discloses the stored credential.
    expect(api, "/enroll", request, 409)
    fresh = expect(api, "/bootstrap", {"enroll_secret": enroll_secret,
                                        "management_mode": "device_owner",
                                        "assignment_to": assignment}, 200)
    expect(api, "/enroll", dict(request, token=fresh["enrollment_token"]), 409)
    other = dict(request, token=fresh["enrollment_token"],
                 device_identifier="android-" + uuid.uuid4().hex)
    expect(api, "/enroll", other, 409)
    expected = hashlib.sha256(granted[0]["secret"].encode()).hexdigest().upper()
    if sql("SELECT HEX(secret_digest) FROM fleet_custom.enrollment "
           f"WHERE device_identifier='{identifier}' AND NOT released;") != expected:
        raise AssertionError("credential storage")
    print("TE: real HTTP bootstrap, single first activation, duplicate/fresh-token denial, "
          "Fleet host authority and custom mapping verified")
    assignment_write(api, admin_token, host_id, assignment)
    test_recovery(api, admin_token, enroll_secret, host_id, request, expected)
    cfg, _ = api.api("/config", admin_token)
    if cfg["license"]["tier"] == "premium":
        test_scoped_assignment(api, admin_token, args.admin_password_file)


if __name__ == "__main__":
    main()
