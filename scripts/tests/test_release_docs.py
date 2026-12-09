"""Pins what AGENTS.md and docs/RELEASING.md say about publishing and checking a GitHub release.
Run: python3 -I -m unittest discover -s scripts/tests"""
import importlib.util
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
REPO_FLAG = "--repo Sudhan30/babblescribe"
DOCS = ("AGENTS.md", "docs/RELEASING.md")
FINGERPRINT_PREFIX = "69:F9:A8:5E"

spec = importlib.util.spec_from_file_location("build_site", ROOT / "scripts" / "build_site.py")
build_site = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_site)


def lines(name):
    return (ROOT / name).read_text().splitlines()


class ReleaseDocs(unittest.TestCase):
    def test_every_gh_release_command_names_the_public_repo(self):
        for name in DOCS:
            for verb in ("gh release create", "gh release download", "gh release edit"):
                hits = [line for line in lines(name) if verb in line]
                self.assertTrue(hits, f"{name} has no '{verb}' line")
                for line in hits:
                    self.assertIn(REPO_FLAG, line, f"{name}: '{verb}' must name the repository: {line.strip()}")

    def test_releases_are_full_releases(self):
        for name in DOCS:
            for line in lines(name):
                if "gh release" in line:
                    self.assertNotIn("--prerelease", line.replace("do not pass `--prerelease`", ""), f"{name}: {line.strip()}")

    def test_the_release_is_created_as_a_draft_pinned_to_the_built_commit(self):
        for name in DOCS:
            for line in lines(name):
                if "gh release create" in line:
                    self.assertIn("--draft", line, f"{name}: {line.strip()}")
                    self.assertIn("--target <full commit sha>", line, f"{name}: {line.strip()}")
            self.assertIn("git rev-parse HEAD", (ROOT / name).read_text(), name)

    def test_the_draft_is_checked_before_it_is_published(self):
        for name in DOCS:
            text = (ROOT / name).read_text()
            order = [text.index(marker) for marker in ("gh release create", "gh release download", "sha256sum -c", "apksigner verify")]
            self.assertEqual(order, sorted(order), f"{name}: create, download, sha256sum, apksigner out of order")
            check = text.index("on-phone checklist", order[-1])  # the phone check follows the signer check
            publish = text.index("gh release edit")
            self.assertLess(check, publish, f"{name}: the phone check must come before the publish step")
            self.assertIn("--draft=false", text[publish:publish + 200], name)

    def test_signer_check_never_accepts_a_prefix(self):
        for name in DOCS:
            text = (ROOT / name).read_text()
            self.assertIsNone(re.search(r"(?i)\b(start|starts|starting|begin|begins|beginning)\b[^.\n]{0,40}69:F9", text),
                              f"{name} accepts a fingerprint prefix")

    def test_the_four_byte_prefix_only_appears_inside_the_full_value(self):
        full = build_site.APP_CERT_SHA256
        for name in DOCS:
            for line in lines(name):
                if FINGERPRINT_PREFIX in line:
                    self.assertIn(full, line, f"{name} shows only a prefix of the certificate: {line.strip()}")

    def test_releasing_fingerprint_equals_the_pinned_certificate(self):
        text = (ROOT / "docs/RELEASING.md").read_text()
        block = text.split("### Fingerprints (public values)", 1)[1]
        release = block.split("**Release key**", 1)[1].split("**Debug keystore**", 1)[0]
        found = re.findall(r"SHA-256 `([0-9A-F:]+)`", release)
        self.assertEqual(found, [build_site.APP_CERT_SHA256])

    def test_docs_point_at_the_scripts_that_check_a_release(self):
        releasing = (ROOT / "docs/RELEASING.md").read_text()
        agents = (ROOT / "AGENTS.md").read_text()
        for text in (releasing, agents):
            self.assertIn("RELEASE_TAG=vX.Y.Z", text)
            self.assertIn("scripts/changelog_section.py", text)
        self.assertIn("scripts/check_apk_signer.py", releasing)

    def test_release_build_needs_a_tag(self):
        for name in DOCS:
            self.assertIn("`RELEASE_TAG` is required", (ROOT / name).read_text(), name)

    def test_releasing_says_the_owner_checks_developer_verification(self):
        text = (ROOT / "docs/RELEASING.md").read_text()
        self.assertRegex(text, r"(?s)owner must check before 2027.{0,120}Android developer verification")


if __name__ == "__main__":
    unittest.main()
