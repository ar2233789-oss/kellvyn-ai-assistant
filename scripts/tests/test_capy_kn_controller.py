import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))\nimport capy_kn_controller as controller


class ControllerStateTests(unittest.TestCase):
    def test_request_id_is_safe_and_stable(self):
        self.assertEqual(controller.make_request_id("brain / sprint #1"), "kn-lab-brain---sprint--1")
        self.assertEqual(controller.make_request_id("brain / sprint #1"), controller.make_request_id("brain / sprint #1"))

    def test_recovery_key_is_stable_and_changes_with_activity(self):
        state = {"mission_id": "kn-brain"}
        first = controller.recovery_key(state, "failed", "2026-12-09T00:00:00Z")
        again = controller.recovery_key(state, "failed", "2026-12-09T00:00:00Z")
        later = controller.recovery_key(state, "failed", "2026-12-09T00:01:00Z")
        self.assertEqual(first, again)
        self.assertNotEqual(first, later)
        self.assertLessEqual(len(first), 64)

    def test_state_schema_is_enforced(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            path.write_text(json.dumps({"schema": "wrong"}), encoding="utf-8")
            with patch.object(controller, "STATE_PATH", path):
                with self.assertRaises(controller.ControllerError):
                    controller.read_state()

    def test_state_write_is_atomic_and_timestamped(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            with patch.object(controller, "STATE_PATH", path):
                state = {"schema": "kn-capy-mission/v1", "mission_id": "test"}
                controller.write_state(state)
                loaded = json.loads(path.read_text(encoding="utf-8"))
                self.assertEqual(loaded["mission_id"], "test")
                self.assertIn("updated_at_utc", loaded)
                self.assertFalse(path.with_suffix(".json.tmp").exists())


if __name__ == "__main__":
    unittest.main()
