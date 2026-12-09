"""Tests for the collect step of scripts/render_review.sh, through its hidden --collect-only mode.
The script runs from a directory full of ordinary files, so an unquoted * in a family list would expand to those file names.
Run: python3 -I -m unittest discover -s scripts/tests"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent.parent / "render_review.sh"
# The audit names a folder after what it drew, not after the test, so the names here are folder names.
FOLDERS = ("light-412x892-1.0-populated", "dark-412x892-1.0-populated")
SCREENS = ["home", "home-bottom", "settings", "typing-keyboard", "typing-mic", "more-about", "language-dialog", "history", "stray-note"]


class CollectStep(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        tmp = Path(self._tmp.name)
        self.checkout, self.dest, self.cwd = tmp / "checkout", tmp / "dest", tmp / "cwd"
        for cfg in FOLDERS:
            d = self.checkout / "artifacts" / "ui-audit" / cfg
            d.mkdir(parents=True)
            for name in SCREENS:
                (d / f"{name}.png").write_bytes(f"{cfg}/{name}".encode())
        (self.checkout / "artifacts" / "ui-audit" / "capture-test").mkdir()
        (self.checkout / "artifacts" / "ui-audit" / "findings.jsonl").write_text("{}")
        # Ordinary files whose names an unquoted * or typing-* or *-dialog would turn into the patterns.
        self.cwd.mkdir()
        for name in ("AGENTS.md", "README.md", "typing-notes.txt", "x-dialog"):
            (self.cwd / name).write_text("x")

    def run_collect(self, *args):
        return subprocess.run(
            ["bash", str(SCRIPT), *args, "--collect-only", str(self.checkout), str(self.dest)],
            cwd=self.cwd, capture_output=True, text=True,
        )

    def copied(self, cfg):
        return sorted(p.stem for p in (self.dest / cfg).glob("*.png"))

    def test_default_family_copies_every_screen_of_every_folder(self):
        r = self.run_collect("--configs", "normalLight normalDark")
        self.assertEqual(r.returncode, 0, r.stderr)
        for cfg in FOLDERS:
            self.assertEqual(self.copied(cfg), sorted(SCREENS))
        self.assertEqual((self.dest / FOLDERS[1] / "home.png").read_bytes(), f"{FOLDERS[1]}/home".encode())
        self.assertFalse((self.dest / "capture-test").exists())
        self.assertEqual(sorted(p.name for p in self.dest.iterdir()), sorted(FOLDERS))

    def test_family_with_glob_patterns_copies_exactly_its_screens(self):
        r = self.run_collect("--family", "settings", "--configs", "normalLight normalDark")
        self.assertEqual(r.returncode, 0, r.stderr)
        for cfg in FOLDERS:
            self.assertEqual(self.copied(cfg), ["more-about", "settings", "typing-keyboard", "typing-mic"])

    def test_suffix_glob_family_copies_the_dialog(self):
        r = self.run_collect("--family", "pickers", "--configs", "normalLight normalDark")
        self.assertEqual(r.returncode, 0, r.stderr)
        for cfg in FOLDERS:
            self.assertEqual(self.copied(cfg), ["language-dialog"])

    def test_fewer_folders_than_configs_fails_loudly(self):
        r = self.run_collect("--configs", "normalLight normalDark ownerFontScale")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("only 2 drew pictures", r.stderr)
        self.assertIn("Check", r.stderr)

    def test_no_render_at_all_fails_loudly(self):
        shutil.rmtree(self.checkout / "artifacts" / "ui-audit" / FOLDERS[0])
        shutil.rmtree(self.checkout / "artifacts" / "ui-audit" / FOLDERS[1])
        r = self.run_collect("--configs", "normalLight")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("only 0 drew pictures", r.stderr)

    def test_folder_without_a_matching_picture_fails_loudly(self):
        for p in (self.checkout / "artifacts" / "ui-audit" / FOLDERS[0]).glob("home*.png"):
            p.unlink()
        r = self.run_collect("--family", "home", "--configs", "normalLight normalDark")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn(FOLDERS[0], r.stderr)
        self.assertIn("Check", r.stderr)

    def test_audit_is_forced_to_rerun(self):
        # Gradle does not see the capture variables as inputs, so only --rerun keeps a second run from being UP-TO-DATE.
        text = SCRIPT.read_text()
        line = next(l for l in text.splitlines() if "./gradlew :app:testOssDebugUnitTest" in l)
        self.assertIn("--rerun", line)


if __name__ == "__main__":
    unittest.main()
