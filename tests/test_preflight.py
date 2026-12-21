"""Extraction prerequisites, without loading historical patch content."""
import json
from pathlib import Path
import re
import sqlite3
import unittest

from test_contracts import official

ROOT = Path(__file__).resolve().parents[1]


class Preflight(unittest.TestCase):
    def test_license_quarantine(self):
        ledger = json.loads((ROOT / "docs/patches/patch-ledger.json").read_text())
        held = {key for key, row in ledger.items() if row["primary"] == "LICENSE_REVIEW"}
        self.assertEqual(held, set("A01 B01 C01 P01 P36 P37 P42".split()))
        self.assertEqual(held, {k for k, row in ledger.items() if "L" in row["behavior"]})
        plan = json.loads((ROOT / "tooling/composition.json").read_text())
        self.assertEqual(plan["patches"], [])
        self.assertEqual(plan["overlays"], {"custom/backend": "server/fleetcustom"})

    def test_native_candidate_selection(self):
        # Exercise only the portable SELECT. MySQL collation and writes require TD/TV.
        source = official("server/datastore/mysql/android.go")
        query, = re.findall(r"`(SELECT id FROM hosts WHERE uuid = [^`]+)`", source)
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("CREATE TABLE hosts(id INTEGER PRIMARY KEY, uuid TEXT, platform TEXT,"
                   "node_key TEXT, team_id INTEGER)")
        db.executemany("INSERT INTO hosts VALUES (?, 'shared', ?, ?, ?)", [
            (1, "linux", "other", 1), (2, "", "orbit", 2), (3, "android", "android/shared", 3)])
        self.assertEqual(db.execute(query, ("shared", "android/shared")).fetchall(), [(3,)])
        self.assertEqual(db.execute(query, ("shared", "different")).fetchall(), [(2,)])
        self.assertEqual(db.execute(query, ("unknown", "orbit")).fetchall(), [])
