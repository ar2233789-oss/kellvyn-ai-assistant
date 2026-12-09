import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import capy_kn_controller as controller


class ControllerStateTests(unittest.TestCase):
    def test_request_id_is_safe_and_stable(self):
        self.assertEqual(controller.make_request_id("brain / sprint #1"), "kn-lab-brain---sprint--1")
        self.assertEqual(controller.make_request_id("brain / sprint #1"), controller.make_request_id("brain / sprint #1"))
        self.assertLessEqual(len(controller.make_request_id("x" * 500)), 128)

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

    def _write_active_state(self, path, **extra):
        state = {
            "schema": "kn-capy-mission/v1",
            "mission_id": "kn-brain",
            "mission_status": "active",
            "thread_id": "jam_test",
            "thread_status": "working",
            "last_recovery_key": None,
        }
        state.update(extra)
        path.write_text(json.dumps(state), encoding="utf-8")
        return state

    def test_completed_mission_never_polls_or_restarts_thread(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            state = self._write_active_state(path, mission_status="completed")
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api"
            ) as mocked_api:
                controller.recover()
                mocked_api.assert_not_called()
                saved = json.loads(path.read_text(encoding="utf-8"))
                self.assertEqual(saved["mission_status"], "completed")

    def test_waiting_thread_is_not_interrupted_or_reprompted(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            self._write_active_state(path, thread_status="waiting")
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api", return_value={"status": "waiting"}
            ) as mocked_api:
                controller.recover()
                mocked_api.assert_called_once_with("GET", "/threads/jam_test")
                saved = json.loads(path.read_text(encoding="utf-8"))
                self.assertEqual(saved["thread_status"], "waiting")
                self.assertEqual(saved["mission_status"], "active")

    def test_waiting_thread_with_needs_you_is_recorded_as_human_block(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            self._write_active_state(path, thread_status="waiting")
            thread = {
                "status": "waiting",
                "needsYou": True,
                "ask": {"kind": "conversation", "text": "Choose an option"},
                "lastActivityAt": "2026-12-09T10:00:00Z",
            }
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api", return_value=thread
            ) as mocked_api:
                controller.recover()
                mocked_api.assert_called_once_with("GET", "/threads/jam_test")
                saved = json.loads(path.read_text(encoding="utf-8"))
                self.assertTrue(saved["human_action_required"])
                self.assertEqual(saved["last_error"], "Capy is explicitly waiting for a human decision.")
                self.assertEqual(saved["thread_status"], "waiting")

    def test_dispatch_does_not_create_a_duplicate_active_thread(self):
        existing = {
            "schema": "kn-capy-mission/v1",
            "mission_id": "kn-brain-completion-2026-12-09",
            "mission_status": "active",
            "project_id": "project-123",
            "thread_id": "jam_existing",
            "thread_status": "working",
        }
        values = {
            "MISSION_ID": "kn-brain-completion-2026-12-09",
            "MISSION_TEXT": "Complete the KN brain.",
            "CAPY_PROJECT_ID": "project-123",
        }
        with patch.object(controller, "required_env", side_effect=lambda key: values[key]), patch.object(
            controller, "read_state", return_value=existing
        ), patch.object(controller, "api", return_value={"status": "working"}) as mocked_api, patch.object(
            controller, "write_state"
        ) as mocked_write:
            controller.dispatch()
            mocked_api.assert_called_once_with("GET", "/threads/jam_existing")
            mocked_write.assert_called_once()

    def test_failed_thread_gets_one_idempotent_recovery_message(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            self._write_active_state(path)
            thread = {
                "status": "failed",
                "lastActivityAt": "2026-12-09T00:00:00Z",
                "updatedAt": "2026-12-09T00:00:00Z",
                "needsYou": False,
                "ask": None,
            }
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api", side_effect=[thread, {"id": "receipt-123456789", "deduped": False}]
            ) as mocked_api:
                controller.recover()
                self.assertEqual(mocked_api.call_count, 2)
                self.assertEqual(mocked_api.call_args_list[1].args[0], "POST")
                self.assertEqual(mocked_api.call_args_list[1].args[1], "/threads/jam_test/message")
                self.assertEqual(mocked_api.call_args_list[1].args[2]["delivery"], "interrupt")
                saved = json.loads(path.read_text(encoding="utf-8"))
                self.assertEqual(saved["last_message_receipt"], "receipt-123456789")
                self.assertIsNotNone(saved["last_recovery_key"])

    def test_human_decision_stops_automatic_recovery(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            self._write_active_state(path)
            thread = {
                "status": "idle",
                "lastActivityAt": "2026-12-09T00:00:00Z",
                "needsYou": True,
                "ask": {"kind": "conversation", "text": "Approve this change?"},
            }
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api", return_value=thread
            ) as mocked_api:
                controller.recover()
                mocked_api.assert_called_once_with("GET", "/threads/jam_test")
                saved = json.loads(path.read_text(encoding="utf-8"))
                self.assertTrue(saved["human_action_required"])
                self.assertEqual(saved["mission_status"], "active")

    def test_duplicate_recovery_signal_is_suppressed(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "active-mission.json"
            thread = {
                "status": "failed",
                "lastActivityAt": "2026-12-09T00:00:00Z",
                "needsYou": False,
                "ask": None,
            }
            state = self._write_active_state(path)
            state["last_recovery_key"] = controller.recovery_key(
                state, "failed", "2026-12-09T00:00:00Z"
            )
            path.write_text(json.dumps(state), encoding="utf-8")
            with patch.object(controller, "STATE_PATH", path), patch.object(
                controller, "api", return_value=thread
            ) as mocked_api:
                controller.recover()
                mocked_api.assert_called_once_with("GET", "/threads/jam_test")


if __name__ == "__main__":
    unittest.main()
