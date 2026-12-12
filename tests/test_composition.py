import copy
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import compose


class CompositionTests(unittest.TestCase):
    def test_strict_inputs(self):
        for key, value in [("patches", ["unexpected.patch"]),
                           ("overlays", {"custom/backend": "../escape"}),
                           ("overlays", {"custom/dashboard": "frontend"}),
                           ("services", ["fleet", "api"])]:
            plan = copy.deepcopy(compose.PIN)
            plan[key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                compose.verify(plan)

    def test_wrong_gitlink(self):
        with patch.object(compose, "git", side_effect=[compose.PIN["url"], "upstream/fleet", "160000 commit stale upstream/fleet"]):
            with self.assertRaisesRegex(ValueError, "Gitlink"):
                compose.verify(compose.PIN)

    def test_upstream_edits(self):
        pin = compose.PIN
        responses = [pin["url"], "upstream/fleet", f"160000 commit {pin['commit']} upstream/fleet",
                     pin["commit"]+"\n"+pin["tree"], " M cmd/fleet/serve.go"]
        with patch.object(compose, "git", side_effect=responses):
            with self.assertRaisesRegex(ValueError, "dirty upstream"):
                compose.verify(pin)

    def test_private_artifacts(self):
        pin = compose.PIN
        responses = [pin["url"], "upstream/fleet", f"160000 commit {pin['commit']} upstream/fleet",
                     pin["commit"]+"\n"+pin["tree"], "", "", "", "app/keys.jks"]
        with patch.object(compose, "git", side_effect=responses):
            with self.assertRaisesRegex(ValueError, "private file"):
                compose.verify(pin)
