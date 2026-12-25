"""Validate the dependency direction of every custom Go package, including tests."""
import json
from pathlib import Path
import subprocess

backend = Path(__file__).resolve().parents[1] / "custom/backend"
base = "github.com/fleetdm/fleet/v4/server/fleetcustom/"
packages = subprocess.check_output(["go","list","-mod=readonly","-json=ImportPath,Imports,TestImports,XTestImports","./..."], cwd=backend, text=True)
stdlib = set(subprocess.check_output(["go","list","std"], cwd=backend, text=True).split())
decoder = json.JSONDecoder()
seen = set()
while packages.strip():
    obj, end = decoder.raw_decode(packages.lstrip())
    packages = packages.lstrip()[end:]
    name = obj["ImportPath"].removeprefix(base)
    seen.add(name)
    allowed = set(stdlib)
    if name == "app" or name.startswith(("adapters/", "modules/")):
        allowed.add(base + "contracts")
    if name == "app":
        allowed.add(base + "adapters/fleet")
        allowed.add(base + "storage")
        allowed.add(base + "modules/android")
    if name == "modules/android":
        # RFC 9421/9530 implementation already pinned by Fleet v4.96.0.
        allowed.add("github.com/remitly-oss/httpsig-go")
        # RFC 6455 upgrade and framing use Fleet's existing pinned library.
        allowed.add("github.com/gorilla/websocket")
    if name in ("modules/remote", "modules/filemanagement"):
        # RFC 6455 upgrade and framing use Fleet's existing pinned library.
        allowed.add("github.com/gorilla/websocket")
    for key in ["Imports", "TestImports", "XTestImports"]:
        for dep in obj.get(key) or []:
            if dep not in allowed and dep != obj["ImportPath"]:
                raise SystemExit(f"unapproved dependency {name} -> {dep}")
if not {"app","adapters/fleet","storage","contracts"} <= seen:
    raise SystemExit("missing foundation package")
print("Checked dependency direction:", sorted(seen))
