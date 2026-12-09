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
        """Check each command, not each line: one line can hold two commands, and one --repo must not cover the other."""
        for name in DOCS:
            for verb in ("gh release create", "gh release download", "gh release edit", "gh release delete"):
                hits = [line for line in lines(name) if verb in line]
                self.assertTrue(hits, f"{name} has no '{verb}' line")
                for line in hits:
                    for command in re.findall(re.escape(verb) + r"[^`]*", line):
                        self.assertIn(REPO_FLAG, command, f"{name}: '{verb}' must name the repository: {command.strip()}")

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
            line_start = text.rfind("\n", 0, publish) + 1
            before = text[line_start:publish]
            self.assertRegex(before, r"(?i)\bonly (when|after)\b", f"{name}: publishing must be conditional on the checks")
            self.assertRegex(before, r"(?i)\bpass(es)?\b", f"{name}: the condition must say the checks pass")
            self.assertRegex(before, r"(?i)\b(step|steps)\b", f"{name}: the condition must name the checks")

    def test_signer_check_never_accepts_a_prefix(self):
        for name in DOCS:
            text = (ROOT / name).read_text()
            self.assertIsNone(re.search(r"(?i)\b(start|starts|starting|begin|begins|beginning)\b[^.\n]{0,40}69:F9", text),
                              f"{name} accepts a fingerprint prefix")

    def test_no_sentence_about_the_certificate_digest_talks_of_a_prefix(self):
        """Any sentence that names the SHA-256, certificate or fingerprint must not use a word that means "only part of it",
        whether or not it spells out the bytes. Say "the full value" and name no part."""
        partial = re.compile(r"(?i)\b(first|prefix|prefixes|start|starts|starting|begin|begins|beginning|leading|opening|initial|head|short|shortened|partial|part|bytes?)\b")
        subject = re.compile(r"(?i)sha-?256|certificate|fingerprint")
        for name in DOCS:
            for line in lines(name):
                for sentence in re.split(r"(?<=[.!?])\s+", line):
                    if subject.search(sentence):
                        self.assertIsNone(partial.search(sentence), f"{name} talks of part of the digest: {sentence.strip()}")

    def test_every_sentence_that_compares_the_certificate_digest_says_full(self):
        """Naming no part is not enough: a sentence that tells the reader to match or compare the SHA-256 must say "full"."""
        compares = re.compile(r"(?i)\b(equal|equals|match|matches|compare|compares|compared|same|agree|agrees)\b")
        subject = re.compile(r"(?i)(?=.*sha-?256)(?=.*(certificate|fingerprint))")
        for name in DOCS:
            found = 0
            for line in lines(name):
                for sentence in re.split(r"(?<=[.!?])\s+", line):
                    if subject.search(sentence) and compares.search(sentence):
                        found += 1
                        self.assertRegex(sentence, r"(?i)\bfull\b|\bin full\b", f"{name}: say 'full value': {sentence.strip()}")
            self.assertGreaterEqual(found, 1, f"{name} has no sentence that compares the certificate digest")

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

    def test_docs_name_every_check_the_release_script_makes(self):
        for name in DOCS:
            text = (ROOT / name).read_text()
            for phrase in ("git fetch --tags", "uncommitted or untracked", "does not point at `HEAD`", "Built commit: <full sha>",
                           "released section", "previous release tag"):
                self.assertIn(phrase, text, f"{name} does not mention: {phrase}")

    def test_release_build_needs_a_tag(self):
        for name in DOCS:
            self.assertIn("`RELEASE_TAG` is required", (ROOT / name).read_text(), name)

    def test_the_play_bundle_command_carries_the_tag(self):
        """--bundle stops without RELEASE_TAG (build-release.sh), so no doc may show the bare command."""
        for name in DOCS + ("docs/HANDOFF.md",):
            for number, line in enumerate((ROOT / name).read_text().splitlines(), start=1):
                for found in re.finditer(r"(?:make bundle|scripts/build-release\.sh --bundle)", line):
                    self.assertTrue(line[:found.start()].endswith("RELEASE_TAG=vX.Y.Z "),
                                    f"{name}:{number} shows the bundle command without RELEASE_TAG: {line.strip()[:120]}")

    def test_docs_name_the_one_override_for_a_released_section_and_say_when_not_to_use_it(self):
        for name in DOCS:
            text = (ROOT / name).read_text()
            self.assertIn("ALLOW_RELEASED_CHANGELOG_EDIT", text, name)
            self.assertIn("exact name of the previous release tag", text, name)
        releasing = (ROOT / "docs/RELEASING.md").read_text()
        self.assertIn("### Correcting a released changelog section", releasing)
        section = releasing.split("### Correcting a released changelog section", 1)[1].split("\n## ", 1)[0]
        for phrase in ("Do not use it", "private detail", "what was corrected", "reviewed pull request"):
            self.assertIn(phrase, section)

    def test_docs_say_the_bundle_needs_its_tag_to_exist_and_the_override_never_prints_removed_text(self):
        releasing = (ROOT / "docs/RELEASING.md").read_text()
        agents = (ROOT / "AGENTS.md").read_text()
        self.assertIn("exist and point at `HEAD`", releasing)
        self.assertIn("exists and points at `HEAD`", agents)
        self.assertIn("It never prints the text that was removed", releasing)
        self.assertIn("never the removed text", agents)
        for phrase in ("`licenses/`", "`.git/info/exclude`", "global excludes file"):
            self.assertIn(phrase, releasing)

    def test_releasing_says_the_owner_checks_developer_verification(self):
        text = (ROOT / "docs/RELEASING.md").read_text()
        self.assertRegex(text, r"(?s)owner must check before 2027.{0,120}Android developer verification")


if __name__ == "__main__":
    unittest.main()
