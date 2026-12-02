"""Run scripts/check-listing.sh against the real listing and against deliberately bad copies of it.

Each bad case changes one thing and must fail with a message that names the rule, so a rule that
stops working is caught here. Run: python3 -I -m unittest discover -s scripts/tests
"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
SCRIPT = ROOT / "scripts" / "check-listing.sh"
REAL = ROOT / "play" / "listing" / "en-US"
DISCLAIMER = "Not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google."


def run(directory):
    done = subprocess.run(["bash", str(SCRIPT), str(directory)], capture_output=True, text=True)
    return done.returncode, done.stderr + done.stdout


class CheckListingTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.dir = Path(self._tmp.name)
        self.reset()

    def reset(self):
        for name in ("title.txt", "short_description.txt", "full_description.txt"):
            shutil.copy(REAL / name, self.dir / name)

    def edit(self, name, fn):
        path = self.dir / name
        path.write_text(fn(path.read_text(encoding="utf-8")), encoding="utf-8")

    def expect_fail(self, needle):
        code, output = run(self.dir)
        self.assertEqual(1, code, output)
        self.assertIn(needle, output)

    def test_the_real_listing_passes(self):
        code, output = run(REAL)
        self.assertEqual(0, code, output)

    def test_every_forbidden_term_fails(self):
        terms = [
            "Babbel", "language learning", "learn a language", "learn languages", "translate", "translation", "translated", "tutor",
            "fluency", "lessons", "practise speaking", "practice speaking",
            "BabbleFlow", "Murmur", "Kural", "OpenWhispr", "Phone Whisper",
        ]
        for term in terms:
            with self.subTest(term=term):
                self.edit("full_description.txt", lambda t, term=term: t.replace("More features", f"More features and {term}", 1))
                self.expect_fail("forbidden term")
                self.reset()

    def test_a_forbidden_term_in_the_title_or_short_description_fails(self):
        self.edit("short_description.txt", lambda t: t.strip() + " and translation\n")
        self.expect_fail("forbidden term")

    def test_missing_disclaimer_fails(self):
        self.edit("full_description.txt", lambda t: t.replace(DISCLAIMER, ""))
        self.expect_fail("last line of the full description")

    def test_a_changed_disclaimer_fails(self):
        self.edit("full_description.txt", lambda t: t.replace("Groq, ", ""))
        self.expect_fail("last line of the full description")

    def test_text_after_the_disclaimer_fails(self):
        self.edit("full_description.txt", lambda t: t + "\nOne more thing.\n")
        self.expect_fail("last line of the full description")

    def test_multilingual_in_the_first_paragraph_fails(self):
        self.edit("full_description.txt", lambda t: t.replace("Speak, and", "Speak in a multilingual way, and", 1))
        self.expect_fail("multilingual")

    def test_multilingual_in_the_short_description_fails(self):
        self.edit("short_description.txt", lambda t: t.replace("AI polishing", "multilingual polishing", 1))
        self.expect_fail("multilingual")

    def test_multilingual_after_the_first_paragraph_is_fine(self):
        self.assertIn("multilingual", (self.dir / "full_description.txt").read_text(encoding="utf-8").lower())
        self.assertEqual(0, run(self.dir)[0])

    def test_a_language_named_up_front_fails(self):
        self.edit("full_description.txt", lambda t: t.replace("Speak, and", "Speak in Tamil, and", 1))
        self.expect_fail("no language is named")

    def test_length_overruns_fail(self):
        self.edit("title.txt", lambda t: "BabbleScribe: Private Voice Typing App\n")
        self.expect_fail("title is")
        self.reset()
        self.edit("short_description.txt", lambda t: t.strip() + " Plus more words to run over.\n")
        self.expect_fail("short description is")
        self.reset()
        self.edit("full_description.txt", lambda t: t.replace(DISCLAIMER, "x" * 4000 + "\n" + DISCLAIMER))
        self.expect_fail("full description is")

    def test_exact_length_limits_pass(self):
        (self.dir / "title.txt").write_text("BabbleScribe" + "x" * 18 + "\n")
        (self.dir / "short_description.txt").write_text("Private voice typing" + "x" * 60 + "\n")
        self.assertEqual(0, run(self.dir)[0])

    def test_must_lead_with_private_voice_typing(self):
        self.edit("short_description.txt", lambda t: "Voice typing for any app.\n")
        self.expect_fail("must start with")
        self.reset()
        self.edit("full_description.txt", lambda t: t.replace("Private voice typing", "Voice typing", 1))
        self.expect_fail("must start with")

    def test_the_name_is_one_word_with_that_case(self):
        for bad in ("Babble Scribe", "Babble-Scribe", "Babblescribe", "BABBLESCRIBE", "babblescribe"):
            with self.subTest(bad=bad):
                self.edit("full_description.txt", lambda t, bad=bad: t.replace("Speak, and BabbleScribe", f"Speak, and {bad}", 1))
                self.expect_fail("one word")
                self.reset()

    def test_the_title_must_name_the_app(self):
        self.edit("title.txt", lambda t: "Voice Typing\n")
        self.expect_fail("title must name")

    def test_the_provider_is_named_only_as_speech_to_text(self):
        self.edit("full_description.txt", lambda t: t.replace("Your own provider:", "Your own provider, ElevenLabs:", 1))
        self.expect_fail("ElevenLabs may only appear")
        self.reset()
        self.edit("full_description.txt", lambda t: t.replace("ElevenLabs speech to text", "a speech service"))
        self.expect_fail("ElevenLabs speech to text")

    def test_dashes_as_separators_fail(self):
        for bad in (" - ", " – ", "—", "--"):
            with self.subTest(bad=bad):
                self.edit("full_description.txt", lambda t, bad=bad: t.replace("More features", f"More{bad}features", 1))
                self.expect_fail("dashes")
                self.reset()

    def test_a_hyphen_inside_a_word_is_fine(self):
        self.edit("full_description.txt", lambda t: t.replace("More features", "More up-to-date features", 1))
        self.assertEqual(0, run(self.dir)[0])

    def test_claims_play_rejects_fail(self):
        for bad in ("the best dictation app", "#1 choice", "fastest typing", "most accurate", "100% private", "a perfect fit", "Download now", "free forever"):
            with self.subTest(bad=bad):
                self.edit("full_description.txt", lambda t, bad=bad: t.replace("More features", f"More features, {bad}", 1))
                self.expect_fail("claim Play does not allow")
                self.reset()

    def test_emoji_and_all_caps_fail(self):
        self.edit("full_description.txt", lambda t: t.replace("More features", "More features \U0001F3A4", 1))
        self.expect_fail("no emoji")
        self.reset()
        self.edit("full_description.txt", lambda t: t.replace("More features", "MORE FEATURES", 1))
        self.expect_fail("ALL CAPS")

    def test_a_missing_file_fails(self):
        (self.dir / "short_description.txt").unlink()
        self.expect_fail("is missing")


if __name__ == "__main__":
    unittest.main()
