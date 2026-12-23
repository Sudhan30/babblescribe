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

    def run_chinese(self, strings, plurals=""):
        with tempfile.TemporaryDirectory() as directory:
            res = Path(directory)
            for name in ("values", "values-zh-rCN"):
                (res / name).mkdir()
                (res / name / "strings.xml").write_text(HEADER + strings + "</resources>\n", encoding="utf-8")
            (res / "values-zh-rCN" / "plurals.xml").write_text(HEADER + plurals + "</resources>\n", encoding="utf-8")
            with contextlib.redirect_stdout(io.StringIO()) as out:
                code = check.check(res)
            return code, out.getvalue()

    def test_half_width_punctuation_next_to_chinese_fails(self):
        for text in ("好,好", "好;", "好:%1$s", "删除?", "好!", "OK,好", "删除\\?", "“开启”:好", "%1$s,%2$s", "%1$s: %2$s", "OK, 好", "%1$s: 好",
                     "包(30 MB)", "(已筛选)", "%1$s (好)", "(30 MB)。"):
            code, out = self.run_chinese(f'<string name="a">{text}</string>\n')
            self.assertEqual(1, code, text)
            self.assertIn("values-zh-rCN: half width punctuation next to Chinese in a", out, text)

    def test_latin_numbers_urls_and_literal_marks_pass(self):
        for text in (
            "最多 100,000 个，02:00 左右",
            "请使用 https:// 地址",
            "以 ? 开头的部分",
            "例如：Kavya | Kavia, Kaavya。",
            "%1$s/%2$s (Whisper)",
            "OpenAI, Groq",
            "Apache License 2.0: notice",
        ):
            code, out = self.run_chinese(f'<string name="a">{text}</string>\n')
            self.assertEqual(0, code, f"{text}: {out}")

    def test_the_formal_you_and_plural_items_are_checked(self):
        plural = '<plurals name="p"><item quantity="other">您有 %1$d 条,好</item></plurals>\n'
        code, out = self.run_chinese("", plural)
        self.assertEqual(1, code)
        self.assertIn("half width punctuation next to Chinese in p:other", out)
        self.assertIn("formal you (U+60A8) in p:other", out)


if __name__ == "__main__":
    unittest.main()
