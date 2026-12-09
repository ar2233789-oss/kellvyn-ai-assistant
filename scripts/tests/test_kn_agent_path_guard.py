import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import kn_agent_path_guard as guard


LOCK = """# approved interface
799f46b8e431a5c374d4137b62205081b1f93c78 src/components/kellvyn/KellvynApp.tsx
bc7de61c36a3c46fc90b9962600cb48d6c3ed2c8 android/app/src/main/java/com/kellvyn/assistant/MainActivity.java
"""


class KNAgentPathGuardTests(unittest.TestCase):
    def setUp(self):
        self.locked = guard.parse_interface_lock(LOCK)

    def test_parse_interface_lock(self):
        self.assertEqual(
            self.locked["src/components/kellvyn/KellvynApp.tsx"],
            "799f46b8e431a5c374d4137b62205081b1f93c78",
        )
        self.assertEqual(len(self.locked), 2)

    def test_rejects_empty_or_malformed_lock(self):
        with self.assertRaises(guard.GuardError):
            guard.parse_interface_lock("# no entries")
        with self.assertRaises(guard.GuardError):
            guard.parse_interface_lock("not-a-hash file.txt")

    def test_rejects_duplicate_lock_paths(self):
        duplicate = LOCK + "799f46b8e431a5c374d4137b62205081b1f93c78 src/components/kellvyn/KellvynApp.tsx\n"
        with self.assertRaises(guard.GuardError):
            guard.parse_interface_lock(duplicate)

    def test_blocks_locked_ui_file(self):
        self.assertTrue(guard.is_protected("src/components/kellvyn/KellvynApp.tsx", set(self.locked)))

    def test_blocks_layout_menu_animation_and_styles(self):
        for path in (
            "src/styles.css",
            "src/routes/index.tsx",
            "android/app/src/main/res/layout/activity_main.xml",
            "android/app/src/main/res/menu/main.xml",
            "android/app/src/main/res/anim/fade_in.xml",
            "android/app/src/main/res/drawable-night/bg.xml",
        ):
            with self.subTest(path=path):
                self.assertTrue(guard.is_protected(path, set(self.locked)))

    def test_allows_native_brain_and_tests(self):
        for path in (
            "android/app/src/main/java/com/kellvyn/assistant/neural/KellvynTransformerLanguageModel.kt",
            "android/app/src/test/java/com/kellvyn/assistant/neural/KellvynTransformerLanguageModelTest.kt",
            "docs/agent-control/PROGRESS.md",
        ):
            with self.subTest(path=path):
                self.assertFalse(guard.is_protected(path, set(self.locked)))

    def test_preexisting_lock_drift_is_distinguished_from_new_modification(self):
        expected = "a" * 40
        base_blob = "b" * 40
        self.assertEqual(guard.locked_blob_status(expected, base_blob, base_blob), "BASELINE_DRIFT")
        self.assertEqual(guard.locked_blob_status(base_blob, base_blob, base_blob), "MATCH")

    def test_locked_file_change_relative_to_base_is_blocked(self):
        self.assertEqual(guard.locked_blob_status("a" * 40, "b" * 40, "c" * 40), "MODIFIED")

    def test_interface_lock_itself_is_protected(self):
        self.assertTrue(guard.is_protected(".github/interface-lock.sha", set(self.locked)))


if __name__ == "__main__":
    unittest.main()
