"""Tests for scripts/check_key_pages.py. No test touches the network. Run: python3 -m unittest discover -s scripts/tests"""
import sys
import unittest
import urllib.error
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import check_key_pages as check  # noqa: E402

SOURCE = '''
val CONNECTION_PRESETS = listOf(
    ConnectionPreset("Alpha", ConnectionKind.X, "https://alpha.example/v1",
        keyPage = "https://alpha.example/keys", keyCheck = null),
    ConnectionPreset("Beta", ConnectionKind.X, "https://beta.example/v1", note = "Use a key."),
    ConnectionPreset("Gamma", ConnectionKind.X, "", keyPage = "http://gamma.example/keys"),
)
'''


class CheckKeyPagesTest(unittest.TestCase):
    def test_presets_reads_each_block_and_its_own_key_page(self):
        self.assertEqual([("Alpha", "https://alpha.example/keys"), ("Beta", ""), ("Gamma", "http://gamma.example/keys")], check.presets(SOURCE))

    def test_the_real_source_lists_every_preset(self):
        rows = check.presets(check.SOURCE.read_text(encoding="utf-8"))
        self.assertIn("OpenRouter", [t for t, _ in rows])
        self.assertIn("Custom Anthropic Messages API", [t for t, _ in rows])
        self.assertEqual(len(rows), len({t for t, _ in rows}))

    def test_classify(self):
        self.assertEqual("ok", check.classify(200)[0])
        self.assertEqual("FAIL", check.classify(301, "https://x")[0])
        self.assertEqual("FAIL", check.classify(308)[0])
        self.assertEqual("warn", check.classify(302, "https://x/login")[0])
        self.assertEqual("FAIL", check.classify(404)[0])
        self.assertEqual("FAIL", check.classify(410)[0])
        self.assertEqual("warn", check.classify(403)[0])
        self.assertEqual("FAIL", check.classify(500)[0])

    def run_with(self, fetch_page, text=SOURCE):
        lines = []
        status = check.run(text, fetch_page, lines.append)
        return status, lines

    def test_a_missing_and_a_non_https_page_are_reported(self):
        status, lines = self.run_with(lambda url: (200, ""))
        self.assertEqual(1, status)
        self.assertTrue(any(l.startswith("skip") and "Beta" in l for l in lines))
        self.assertTrue(any(l.startswith("FAIL") and "Gamma" in l and "not https" in l for l in lines))
        self.assertIn("1 key pages checked, 1 failed", lines[-1])

    def test_all_ok_exits_zero(self):
        text = SOURCE.replace('keyPage = "http://gamma.example/keys"', "")
        status, _ = self.run_with(lambda url: (200, ""), text)
        self.assertEqual(0, status)

    def test_a_moved_page_fails_and_an_unreachable_page_fails(self):
        text = SOURCE.replace('keyPage = "http://gamma.example/keys"', "")
        self.assertEqual(1, self.run_with(lambda url: (301, "https://alpha.example/new"), text)[0])

        def down(url):
            raise urllib.error.URLError("offline")
        status, lines = self.run_with(down, text)
        self.assertEqual(1, status)
        self.assertTrue(any("could not check" in l for l in lines))

    def test_no_presets_found_fails(self):
        self.assertEqual(1, self.run_with(lambda url: (200, ""), "nothing here")[0])

    def test_fetch_is_never_called_for_a_preset_without_a_page(self):
        calls = []
        text = SOURCE.replace('keyPage = "http://gamma.example/keys"', "")
        self.run_with(lambda url: calls.append(url) or (200, ""), text)
        self.assertEqual(["https://alpha.example/keys"], calls)


if __name__ == "__main__":
    unittest.main()
