"""Tests for scripts/check_locales.py. Run: python3 -I -m unittest discover -s scripts/tests"""
import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_locales as check  # noqa: E402

HEADER = '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'


class CheckLocalesTest(unittest.TestCase):
    def run_check(self, english, spanish):
        with tempfile.TemporaryDirectory() as directory:
            res = Path(directory)
            for name, body in (("values", english), ("values-es", spanish)):
                (res / name).mkdir()
                (res / name / "strings.xml").write_text(HEADER + body + "</resources>\n", encoding="utf-8")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = check.check(res)
            return code, out.getvalue()

    def test_matching_locales_pass(self):
        code, out = self.run_check('<string name="a">A</string>\n', '<string name="a">A</string>\n')
        self.assertEqual(0, code, out)

    def test_main_checks_the_play_folder_too(self):
        with tempfile.TemporaryDirectory() as tmp:
            for flavor, translated in (("main", ["a"]), ("play", [])):
                for folder, names in (("values", ["a"]), ("values-fr", translated)):
                    path = Path(tmp) / flavor / folder
                    path.mkdir(parents=True)
                    strings = "".join(f'<string name="{n}">x</string>' for n in names)
                    (path / "strings.xml").write_text(f"<resources>{strings}</resources>")
            old = check.RES, check.PLAY_RES
            check.RES, check.PLAY_RES = Path(tmp) / "main", Path(tmp) / "play"
            try:
                with contextlib.redirect_stdout(io.StringIO()) as out:
                    self.assertEqual(check.main(), 1)
                self.assertIn("fr: missing key a", out.getvalue())
            finally:
                check.RES, check.PLAY_RES = old

    def test_a_missing_key_fails(self):
        code, out = self.run_check('<string name="a">A</string>\n', "")
        self.assertEqual(1, code)
        self.assertIn("es: missing key a", out)

    def test_a_developer_only_key_is_not_required_in_a_locale(self):
        english = '<string name="a">A</string>\n<string name="dev" translatable="false">Debug %1$d</string>\n'
        code, out = self.run_check(english, '<string name="a">A</string>\n')
        self.assertEqual(0, code, out)

    def test_a_locale_that_still_carries_a_developer_only_key_fails(self):
        english = '<string name="a">A</string>\n<string name="dev" translatable="false">Debug</string>\n'
        spanish = '<string name="a">A</string>\n<string name="dev">Depuracion</string>\n'
        code, out = self.run_check(english, spanish)
        self.assertEqual(1, code)
        self.assertIn("es: extra key dev", out)

    def test_a_translatable_key_marked_true_is_still_required(self):
        code, out = self.run_check('<string name="a" translatable="true">A</string>\n', "")
        self.assertEqual(1, code)
        self.assertIn("es: missing key a", out)


if __name__ == "__main__":
    unittest.main()
