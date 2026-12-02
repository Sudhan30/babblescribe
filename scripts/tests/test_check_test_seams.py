"""Tests for scripts/check_test_seams.py. Run: python3 -m unittest discover -s scripts/tests"""
import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_test_seams as check  # noqa: E402


class CheckTestSeamsTest(unittest.TestCase):
    def scan(self, files):
        with tempfile.TemporaryDirectory() as directory:
            for name, text in files.items():
                path = Path(directory) / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
            return check.violations(directory)

    def test_the_public_constructor_passes(self):
        self.assertEqual([], self.scan({"play/kotlin/A.kt": "val d = DriveAppData(::token)\nval e = DriveAppData { tokenProvider() }\nval f = DriveAppData({ \"a,b\" })"}))

    def test_a_call_with_the_test_arguments_fails_in_every_main_source_set(self):
        call = "val d = DriveAppData({ \"t\" }, url, tls, { pause(it) }, { })"
        for source_set in ("main", "play", "oss", "playDebug"):
            found = self.scan({f"{source_set}/kotlin/A.kt": call})
            self.assertEqual(1, len(found), source_set)
            self.assertIn("A.kt:1", found[0])

    def test_commas_inside_lambdas_and_strings_are_not_arguments(self):
        self.assertEqual([], self.scan({"main/A.kt": "val d = DriveAppData(provider(a, b))\nval e = DriveAppData({ listOf(1, 2).first().toString() })\nval f = DriveAppData(\"x, y\")"}))

    def test_multiline_calls_are_found(self):
        self.assertEqual(1, len(self.scan({"main/A.kt": "val d = DriveAppData(\n    token,\n    origin,\n)"})))

    def test_test_source_sets_and_the_class_itself_are_skipped(self):
        call = "val d = DriveAppData({ \"t\" }, url, tls, pause, cancel)"
        self.assertEqual([], self.scan({"testPlay/kotlin/A.kt": call, "test/kotlin/B.kt": call, "androidTest/C.kt": call, "play/kotlin/DriveAppData.kt": call}))

    def test_main_reports_and_exits_one(self):
        with tempfile.TemporaryDirectory() as directory:
            (Path(directory) / "main").mkdir()
            (Path(directory) / "main/A.kt").write_text("val d = DriveAppData(a, b, c)")
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                self.assertEqual(1, check.main(["--root", directory]))
            self.assertIn("A.kt:1", err.getvalue())

    def test_the_repository_is_clean(self):
        self.assertEqual([], check.violations(check.ROOT / "app/src"))


if __name__ == "__main__":
    unittest.main()
