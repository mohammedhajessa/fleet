"""Static client checks and synthetic routing examples. No network or device use."""
import json
from pathlib import Path
import subprocess
import unittest
from uuid import UUID

ROOT = Path(__file__).resolve().parents[1]
FIX = json.loads((ROOT / "tests/fixtures/protocol.json").read_text())
APP = ROOT / "android-dpc/app/src/main/java/com/fleet/dpc"


def official(path):
    pin = json.loads((ROOT / "tooling/composition.json").read_text())["commit"]
    return subprocess.check_output(["git", "-C", ROOT / "upstream/fleet", "show",
                                    f"{pin}:{path}"], text=True)


def classify(path):
    # Model fixed mounts only. All unrecognized routes fall through to Fleet.
    for group in ("dpc", "wake", "remote", "files", "dashboard"):
        if path in FIX[group]:
            return group
    return "native"


class Compatibility(unittest.TestCase):
    def test_native_precedence(self):
        handler = official("server/mdm/android/service/handler.go")
        paths = official("frontend/router/paths.ts")
        self.assertIn("/api/_version_/fleet/android_enterprise", handler)
        self.assertIn("/api/v1/fleet/android_enterprise/pubsub", handler)
        self.assertIn("/hosts/${id}/details", paths)
        for route in FIX["native"] + ["/remote/ws/wake-other", "/hosts/7/remote/extra"]:
            self.assertEqual(classify(route), "native")
        for group in ("dashboard", "remote", "wake", "files", "dpc"):
            for route in FIX[group]:
                self.assertEqual(classify(route), group)

    def test_client_fields_and_paths(self):
        source = "\n".join(p.read_text() for p in APP.rglob("*.kt"))
        for token in FIX["dpc"] + FIX["wake"] + FIX["files"][:1] + list(FIX["heartbeat"]) + list(FIX["results"]):
            self.assertIn('"'+token+'"', source, token)
        self.assertNotIn("os_info", FIX["heartbeat"])
        self.assertIn("os_info", FIX["heartbeat"]["inventory_baseline"])
        identifiers = set()
        for lane, key in [("results","command_uuid"),("file_results","request_uuid")]:
            self.assertIn('"'+key+'"', source)
            identifiers.add(UUID(FIX["results"][lane][0][key]))
        self.assertEqual(len(identifiers), 2)

    def test_import_identity(self):
        import re
        gradle = (ROOT / "android-dpc/app/build.gradle.kts").read_text()
        manifest = (ROOT / "android-dpc/app/src/main/AndroidManifest.xml").read_text()
        self.assertIn('applicationId = "com.fleet.dpc"', gradle)
        self.assertIn('versionName = "1.0.0"', gradle)
        m = re.search(r"^\s*versionCode\s*=\s*(\d+)\s*$", gradle, re.MULTILINE)
        self.assertIsNotNone(m, "missing numeric versionCode")
        self.assertGreaterEqual(int(m.group(1)), 152)
        self.assertIn("FleetDeviceAdminReceiver", manifest)

