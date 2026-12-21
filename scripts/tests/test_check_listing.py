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
TREE = ROOT / "play" / "listing"
REAL = TREE / "en-US"
LOCALES = ["en-US", "es-ES", "fr-FR", "it-IT", "ja-JP", "pt-BR", "ru-RU", "tr-TR", "zh-CN"]
DISCLAIMER = "Not affiliated with ElevenLabs, OpenAI, OpenRouter, Groq, Anthropic or Google."


def run(*args):
    done = subprocess.run(["bash", str(SCRIPT), *map(str, args)], capture_output=True, text=True)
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
        self.edit("short_description.txt", lambda t: t.replace("No ads", "Multilingual", 1))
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
        self.edit("full_description.txt", lambda t: t.replace("My cloud key:", "My cloud key, ElevenLabs:", 1))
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

    def test_free_is_allowed_only_as_free_and_open_source_in_the_full_description(self):
        self.assertIn("Free and open source", (self.dir / "full_description.txt").read_text(encoding="utf-8"))
        self.edit("short_description.txt", lambda t: "Private voice typing. Free and open source.\n")
        self.expect_fail("claim Play does not allow")

    def test_tidy_and_clean_up_are_not_used_for_polishing(self):
        for bad in ("Polishing tidies words", "tidy your words", "Clean up text", "cleans up text", "cleanup"):
            with self.subTest(bad=bad):
                self.edit("full_description.txt", lambda t, bad=bad: t.replace("More features", f"More features. {bad}", 1))
                self.expect_fail("do not call polishing that")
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


class CheckEveryLanguageTest(unittest.TestCase):
    """Each case changes one language folder in a copy of the whole listing tree."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.tree = Path(self._tmp.name) / "listing"
        shutil.copytree(TREE, self.tree)

    def expect_fail(self, locale, name, fn, needle):
        path = self.tree / locale / name
        before = path.read_text(encoding="utf-8")
        path.write_text(fn(before), encoding="utf-8")
        code, output = run(self.tree)
        path.write_text(before, encoding="utf-8")
        self.assertEqual(1, code, output)
        self.assertIn(f"check-listing: {locale}: {needle}", output)

    def add(self, locale, words, needle):
        # A new line above the disclaimer, so only the added words can fail.
        def fn(text):
            body, last = text.rstrip("\n").rsplit("\n", 1)
            return f"{body}\n{words}\n\n{last}\n"

        self.expect_fail(locale, "full_description.txt", fn, needle)

    def test_the_real_tree_passes_and_reports_every_language(self):
        for args in ((), (self.tree,)):
            code, output = run(*args)
            self.assertEqual(0, code, output)
            for locale in LOCALES:
                self.assertIn(f"ok ({locale}: title", output)

    def test_an_over_long_file_fails_in_every_language(self):
        for locale in LOCALES:
            with self.subTest(locale=locale):
                self.expect_fail(locale, "title.txt", lambda t: t.strip() + "x" * 30 + "\n", "title is")
                self.expect_fail(locale, "short_description.txt", lambda t: t.strip() + "x" * 80 + "\n", "short description is")
                self.expect_fail(locale, "full_description.txt", lambda t: "x" * 4000 + "\n" + t, "full description is")

    def test_a_changed_disclaimer_fails_in_every_language(self):
        for locale in LOCALES:
            with self.subTest(locale=locale):
                self.expect_fail(locale, "full_description.txt", lambda t: t.replace("Groq", "Grok"), "the last line")

    def test_banned_wording_fails_in_each_language(self):
        cases = {
            "es-ES": ("traducción", "el mejor dictado", "limpiar el texto"),
            "fr-FR": ("traduction", "la meilleure dictée", "nettoyage du texte"),
            "it-IT": ("traduzione", "il migliore", "pulizia del testo"),
            "ja-JP": ("翻訳", "最高の音声入力", "クリーンアップ"),
            "pt-BR": ("tradução", "o melhor ditado", "limpeza do texto"),
            "ru-RU": ("перевод", "самый лучший ввод", "очистка текста"),
            "tr-TR": ("çeviri", "en iyi klavye", "metni temizler"),
            "zh-CN": ("翻译", "最好的输入法", "清理文字"),
        }
        self.assertEqual(set(LOCALES) - {"en-US"}, set(cases))
        for locale, (turning, claim, erase) in cases.items():
            with self.subTest(locale=locale):
                self.add(locale, turning, "forbidden term")
                self.add(locale, claim, "claim Play does not allow")
                self.add(locale, erase, "do not call polishing that")
                self.add(locale, "Murmur", "forbidden term")
                self.add(locale, "a\u2014b", "no dashes")

    def test_a_language_name_up_front_fails_in_each_language(self):
        names = {"es-ES": "Inglés", "fr-FR": "Anglais", "it-IT": "Inglese", "ja-JP": "英語", "pt-BR": "Inglês",
                 "ru-RU": "Английский", "tr-TR": "İngilizce", "zh-CN": "英语"}
        self.assertEqual(set(LOCALES) - {"en-US"}, set(names))
        for locale, name in names.items():
            with self.subTest(locale=locale):
                self.expect_fail(locale, "short_description.txt", lambda t, name=name: name + "\n", "no language is named")

    def test_a_turkish_dotted_capital_does_not_hide_a_claim(self):
        self.add("tr-TR", "En İyi klavye", "claim Play does not allow")

    def test_turkish_capitals_do_not_hide_banned_wording(self):
        for words, needle in (("EN İYİ", "claim Play does not allow"), ("ÇEVİRİ", "forbidden term"), ("Dİl öğrenme", "forbidden term")):
            with self.subTest(words=words):
                self.add("tr-TR", words, needle)

    def test_marks_of_a_claim_fail_in_every_other_language(self):
        for locale in LOCALES[1:]:
            for claim in ("#1", "100%", "100 %", "Best"):
                with self.subTest(locale=locale, claim=claim):
                    self.add(locale, claim, "claim Play does not allow")

    def test_an_english_claim_word_is_an_everyday_word_elsewhere(self):
        path = self.tree / "es-ES" / "short_description.txt"
        path.write_text("El audio no sale\n", encoding="utf-8")
        code, output = run(self.tree)
        self.assertEqual(0, code, output)

    def test_a_title_or_short_description_of_two_lines_fails(self):
        for locale in LOCALES:
            with self.subTest(locale=locale):
                self.expect_fail(locale, "title.txt", lambda t: "BabbleScribe\nx\n", "title and short description must be one line")
                self.expect_fail(locale, "short_description.txt", lambda t: "Private voice typing\nx\n", "title and short description must be one line")

    def test_an_empty_file_fails(self):
        for locale in LOCALES:
            for name in ("title.txt", "short_description.txt", "full_description.txt"):
                with self.subTest(locale=locale, name=name):
                    self.expect_fail(locale, name, lambda t: "", "a listing file is empty")

    def test_a_price_word_fails_in_a_short_description(self):
        words = {"es-ES": "Gratis", "fr-FR": "Gratuit", "it-IT": "Gratis", "ja-JP": "無料", "pt-BR": "Grátis",
                 "ru-RU": "Бесплатно", "tr-TR": "Ücretsiz", "zh-CN": "免费"}
        self.assertEqual(set(LOCALES) - {"en-US"}, set(words))
        for locale, word in words.items():
            with self.subTest(locale=locale):
                self.expect_fail(locale, "short_description.txt", lambda t, word=word: word + "\n", "claim Play does not allow")

    def test_a_missing_language_fails(self):
        shutil.rmtree(self.tree / "tr-TR")
        code, output = run(self.tree)
        self.assertEqual(1, code, output)
        self.assertIn("tr-TR is missing", output)

    def test_an_unexpected_folder_fails(self):
        shutil.copytree(self.tree / "es-ES", self.tree / "es-419")
        code, output = run(self.tree)
        self.assertEqual(1, code, output)
        self.assertIn("unexpected entry", output)


if __name__ == "__main__":
    unittest.main()
