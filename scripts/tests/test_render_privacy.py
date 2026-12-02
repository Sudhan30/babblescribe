"""Tests for scripts/render_privacy.py: a golden render, and the --check drift guard.

If the renderer or its stylesheet changes on purpose, regenerate the golden page:
    python3 -I scripts/render_privacy.py --source scripts/tests/fixtures/privacy_sample.md \
        --target scripts/tests/fixtures/privacy_sample.html
"""
import hashlib
import importlib.util
import re
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
spec = importlib.util.spec_from_file_location("render_privacy", ROOT / "scripts" / "render_privacy.py")
render_privacy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(render_privacy)


class RenderPrivacyTest(unittest.TestCase):
    def test_golden_render(self):
        source = (HERE / "fixtures" / "privacy_sample.md").read_bytes()
        golden = (HERE / "fixtures" / "privacy_sample.html").read_text(encoding="utf-8")
        self.assertEqual(golden, render_privacy.render(source))

    def test_unsafe_link_and_markup_are_not_live(self):
        page = render_privacy.render(b"# T\n\n[x](javascript:alert(1)) <script>alert(1)</script>\n")
        self.assertNotIn('href="javascript', page)
        self.assertNotIn("<script>", page)

    def test_the_page_carries_the_source_hash(self):
        source = (ROOT / "PRIVACY.md").read_bytes()
        page = render_privacy.render(source)
        found = re.search(r'<meta name="policy-sha256" content="([0-9a-f]{64})">', page)
        self.assertIsNotNone(found)
        self.assertEqual(hashlib.sha256(source).hexdigest(), found.group(1))

    def test_check_passes_when_the_page_is_current(self):
        self.assertEqual(0, render_privacy.main(["--check"]), "docs/privacy.html is stale: run scripts/render_privacy.py")

    def test_check_fails_when_the_source_changed_without_regenerating(self):
        with tempfile.TemporaryDirectory() as tmp:
            source, target = Path(tmp) / "PRIVACY.md", Path(tmp) / "privacy.html"
            source.write_text("# Policy\n\nOne.\n", encoding="utf-8")
            args = ["--source", str(source), "--target", str(target)]
            self.assertEqual(1, render_privacy.main(["--check", *args]), "a missing page must fail")
            self.assertEqual(0, render_privacy.main(args))
            self.assertEqual(0, render_privacy.main(["--check", *args]))
            source.write_text("# Policy\n\nOne, edited.\n", encoding="utf-8")
            self.assertEqual(1, render_privacy.main(["--check", *args]))
            self.assertEqual(0, render_privacy.main(args))
            self.assertEqual(0, render_privacy.main(["--check", *args]))


if __name__ == "__main__":
    unittest.main()
