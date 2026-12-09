"""Public text must not say every polished result is checked for a changed negation.

Since 0.33.3 a polishing reply from a cloud connection skips that one check (the owner's decision of
2026-12-02; DictationCleanupRoute.skipsNegationCheck). The site FAQ, llms.txt, the store listing and
AGENTS.md must say so, or say nothing about negation for polishing. Run:
python3 -I -m unittest discover -s scripts/tests
"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
KOTLIN = ROOT / "app/src/main/kotlin/dev/sudharsana/babbleflow/AutomaticCleanup.kt"

# The public places that describe polishing results. docs/adr/0009 keeps the old text as history on purpose.
PUBLIC = [
    "site/index.html",
    "scripts/build_site.py",
    "play/listing/en-US/full_description.txt",
    "AGENTS.md",
]

# A sentence that says a polished result (or any rewrite) is refused for a negation, with no exception named.
RETIRED = [
    r"drops or adds a negation, or writes in a script you did not use",
    r"must refuse an output that drops or adds a negation\.",
    r"drops or adds a negation[^.]*is refused",
]


def read(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


class PolishingClaimsTest(unittest.TestCase):
    def test_no_public_text_claims_every_polished_result_is_checked_for_a_negation(self):
        for rel in PUBLIC:
            text = " ".join(read(rel).split())
            for pattern in RETIRED:
                self.assertIsNone(re.search(pattern, text), f"{rel} again claims a negation check on every result: {pattern}")

    def test_the_cloud_exception_is_named_where_agents_state_the_rule(self):
        text = read("AGENTS.md")
        self.assertIn("DictationCleanupRoute.skipsNegationCheck", text)
        self.assertIn("2026-12-02", text)
        self.assertIn("cloud connection", text)

    def test_the_adr_records_the_amendment(self):
        text = read("docs/adr/0009-polishing-styles.md")
        status = text.split("## Status", 1)[1].split("\n---", 1)[0]
        self.assertIn("Amended 2026-12-02", status)
        self.assertIn("skipsNegationCheck", status)

    def test_number_and_time_checks_are_not_claimed_for_every_reply(self):
        # A Custom answer never reaches the invented number or time checks, so only Light and Polished keep them.
        status = read("docs/adr/0009-polishing-styles.md").split("## Status", 1)[1].split("\n---", 1)[0]
        for text in (" ".join(status.split()), " ".join(read("AGENTS.md").split())):
            self.assertIsNone(re.search(r"number, time and length checks run on every reply", text))
            self.assertIsNone(re.search(r"every other check still runs on a cloud reply", text))

    def test_the_code_still_has_the_exception_the_docs_describe(self):
        # If the exception is removed from the code, the docs above must change in the same PR.
        self.assertIn("fun skipsNegationCheck()", KOTLIN.read_text(encoding="utf-8"))

    def test_polishing_is_still_described_as_off_by_default(self):
        self.assertIn("off by default", read("site/index.html"))
        self.assertIn("Off by default", read("scripts/build_site.py"))


if __name__ == "__main__":
    unittest.main()
