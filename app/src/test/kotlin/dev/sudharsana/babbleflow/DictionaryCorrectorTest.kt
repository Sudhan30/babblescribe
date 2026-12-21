package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryCorrectorTest {
    private fun table(words: List<String>, vararg rows: Pair<String, String>) {
        val corrector = DictionaryCorrector(words)
        rows.forEach { (said, expected) -> assertEquals(said, expected, corrector.correct(said)) }
    }

    @Test fun `english words and phrases, any case, punctuation and possessives kept`() = table(
        listOf("Kavya | Kavia, Kaavya", "BabbleScribe | babble scribe"),
        "ask Kavia" to "ask Kavya",
        "KAVIA, kaavya." to "Kavya, Kavya.",
        "\"Kavia\" (kaavya)?" to "\"Kavya\" (Kavya)?",
        "Kavia's note and Kavia\u2019s" to "Kavya's note and Kavya\u2019s",
        "open Babble   Scribe now" to "open BabbleScribe now",
        "Kavia-led, Kaavya..." to "Kavia-led, Kavya...",
    )

    @Test fun `only whole words and whole phrases on one line`() = table(
        listOf("Ann | An", "BabbleScribe | babble scribe", "Don | Dun"),
        "Andy and banana" to "Andy and banana",
        "An2 2An An_x x.An" to "An2 2An An_x x.An",
        "write to an.example.com or x@an.org or an/path" to "write to an.example.com or x@an.org or an/path",
        "An. An, an: an" to "Ann. Ann, Ann: Ann",
        "babble. Scribe" to "babble. Scribe",
        "babble, scribe" to "babble, scribe",
        "babble\nscribe" to "babble\nscribe",
        "babblescribes" to "babblescribes",
        "Dun't Dun'ts" to "Dun't Don'ts",
        "l'An" to "l'Ann",
    )

    @Test fun `turkish dotted and dotless i`() = table(
        listOf("İstanbul | istanbul bul", "Işık | ışık hanım", "Sıra | Sirah"),
        "İSTANBUL BUL" to "İstanbul",
        "istanbul bul'dan" to "İstanbul'dan",
        "IŞIK HANIM geldi" to "Işık geldi",
        "SIRAH" to "Sıra",
        "sırah" to "sırah",
    )

    @Test fun `russian whole words, without guessing endings`() = table(
        listOf("Кавья | кавия", "Нижний Новгород | нижний новгород град"),
        "спроси Кавия, потом КАВИЯ" to "спроси Кавья, потом Кавья",
        "кавияна" to "кавияна",
        "нижний новгород град!" to "Нижний Новгород!",
    )

    @Test fun `tamil vowel signs are part of the word`() = table(
        listOf("கவியா | கவிய"),
        "கவிய வந்தார்." to "கவியா வந்தார்.",
        "கவியுடன் கவியை" to "கவியுடன் கவியை",
    )

    @Test fun `japanese replaces where punctuation or a script change ends the word`() = table(
        listOf("カビヤ | カビア", "花子 | 華子", "木 | 気"),
        "カビアさんは来ます" to "カビヤさんは来ます",
        "今日はカビア、明日も。" to "今日はカビヤ、明日も。",
        "Kaviaとカビア" to "Kaviaとカビヤ",
        "カビアーノ" to "カビアーノ",
        "アカビア" to "アカビア",
        "華子さん" to "花子さん",
        "華子様々" to "華子様々",
        "気です。気" to "気です。木",
    )

    @Test fun `chinese replaces only next to something that is not chinese`() = table(
        listOf("章伟 | 张伟"),
        "张伟，你好" to "章伟，你好",
        "请问张伟在吗" to "请问张伟在吗",
    )

    @Test fun `the longest spelling wins, in one pass`() = table(
        listOf("York | Yorc", "New York | new yorc", "red | redd", "Blue Sky | red sky"),
        "new yorc and yorc" to "New York and York",
        "redd sky" to "red sky",
        "red sky" to "Blue Sky",
    )

    @Test fun `a term that holds its own spelling is not doubled`() = table(
        listOf("Kavya Raman | Kavya, Raman", "Ann Marie | Ann", "Marie | Mari"),
        "Kavya Raman and Kavya" to "Kavya Raman and Kavya Raman",
        "kavya raman" to "kavya raman",
        "Ann Marie, ann" to "Ann Marie, Ann Marie",
    )

    @Test fun `a longer spelling may hold a whole term`() = table(listOf("Annmarie | Ann Marie", "Ann"), "Ann Marie met Ann" to "Annmarie met Ann")

    @Test fun `spellings with punctuation, and decomposed accents`() = table(
        listOf("C++ | c plus plus", "Node.js | node js", "Élodie | Elodi", "Zoë | Zoe\u0308y"),
        "c plus plus and node js." to "C++ and Node.js.",
        "Elodi" to "Élodie",
        "Zo\u00ebY" to "Zoë",
    )

    @Test fun `an empty dictionary or one with no spellings changes nothing`() {
        val text = "Zoe\u0308 said kavia"
        assertSame(text, DictionaryCorrector(emptyList()).correct(text))
        assertSame(text, DictionaryCorrector(listOf("Kavya")).correct(text))
        assertSame("nothing matched, so the text is not even normalised", text, DictionaryCorrector(listOf("A | qq")).correct(text))
        assertEquals("", DictionaryCorrector(listOf("A | b")).correct(""))
    }

    @Test fun `a snippet cue or trigger that was said is left alone, and a misheard cue is corrected`() {
        val snippets = SnippetIndex.build(listOf(Snippet("a", "home address", "12 Lane", 1, 1)), "snippet")
        val corrector = DictionaryCorrector(listOf("Adress | address", "Snip It | snippet", "Huset | home", "snippet | snippit"), snippets)
        assertEquals("snippet home address", corrector.correct("snippit home address"))
        assertEquals("Huset is here", corrector.correct("home is here"))
    }

    @Test fun `a voice command is neither broken nor created`() {
        val corrector = DictionaryCorrector(listOf("Babel | babble", "Kavya | Kavia"), commandPhrase = "hey babble")
        assertEquals("hey babble write to Kavya", corrector.correct("hey babble write to Kavia"))
        val creating = DictionaryCorrector(listOf("babble | bable"), commandPhrase = "hey babble")
        assertEquals("hey bable make it short", creating.correct("hey bable make it short"))
    }

    @Test fun `a spelling that adds or drops a negation is never replaced, and the other spellings still work`() {
        val words = listOf("now | not, naw", "can | can't", "Noh | no", "Nott | not", "do | don’t", "வருவேன் | வரமாட்டேன்", "आना | नहीं", "Kavya | Kavia")
        val corrector = DictionaryCorrector(words)
        for (said in listOf("do not pay", "I can't go", "I can’t go", "no, stop", "do not send it", "don’t", "வரமாட்டேன்", "नहीं")) assertEquals(said, corrector.correct(said))
        assertEquals("now do not ask Kavya", corrector.correct("naw do not ask Kavia"))
        // The other way round: the term is the negation.
        assertEquals("send it", DictionaryCorrector(listOf("not | nott", "can't | cant", "no | know")).correct("send it"))
        assertEquals("I know", DictionaryCorrector(listOf("no | know")).correct("I know"))
    }

    @Test fun `a negation in any app language or script is refused`() {
        val pairs = listOf(
            "now" to "not", "siempre" to "nunca", "toujours" to "jamais", "je peux" to "je ne peux pas", "con" to "non", "então" to "não",
            "на" to "не", "да" to "нет", "evet" to "değil", "var" to "yok", "evet" to "DEĞİL", "evet" to "HAYIR", "行く" to "行かない", "ます" to "ません", "要" to "不要", "有" to "没有",
            "now" to "\uFF4E\uFF4F\uFF54",
            "வருவேன்" to "வரமாட்டேன்", "வந்தது" to "வரவில்லை", "வந்து" to "வராமல்", "வரும்" to "வராது", "உண்டு" to "இல்லை", "வேண்டும்" to "வேண்டாம்",
            "आना" to "नहीं", "হ্যাঁ" to "না", "ఉంది" to "లేదు", "ಇದೆ" to "ಇಲ್ಲ", "ഉണ്ട്" to "ഇല്ല", "نعم" to "لا", "ใช่" to "ไม่",
        )
        for ((term, spelling) in pairs) {
            assertTrue("$term | $spelling", DictionaryRules.changesNegation(term, spelling))
            assertTrue("$spelling | $term", DictionaryRules.changesNegation(spelling, term))
        }
    }

    @Test fun `names that hold a negative piece or are a left out word are accepted and replaced`() {
        val pairs = listOf(
            "Mattarella" to "Matarella", "Mattar" to "Matar", "ராதா" to "ராடா", "தில்லை" to "திலை", "சுவாமிநாதன்" to "சுவாமிநாடன்",
            "নাসির" to "লাসির", "యదు" to "యడు",
            "Nada" to "Nadda", "Mai" to "Mae", "Sem" to "Semm", "Nasir" to "Naseer", "章伟" to "张伟", "Kavya" to "Kavia",
        )
        for ((term, spelling) in pairs) {
            assertFalse("$term | $spelling", DictionaryRules.changesNegation(term, spelling))
            assertEquals(term, DictionaryCorrector(listOf("$term | $spelling")).correct(spelling))
        }
    }

    @Test fun `a number can be a word and still needs a lettered spelling`() {
        val corrector = DictionaryCorrector(listOf("911 | nine one one", "24/7 | twenty four seven"))
        assertEquals("call 911, open 24/7", corrector.correct("call nine one one, open twenty four seven"))
        assertNull(DictionaryRules.unusable(Dictionary.parseEntries("911 | nine one one")))
        assertEquals(DictionaryRules.Problem.ONLY_DIGITS_OR_PUNCTUATION, DictionaryRules.unusable(Dictionary.parseEntries("Emergency | 911"))!!.problem)
    }

    @Test fun `curly and straight apostrophes match each other`() {
        assertEquals("O'Brien, O'Brien, O'Brien", DictionaryCorrector(listOf("O'Brien | O'Brian")).correct("O'Brian, O\u2019Brian, O\u02bcBrian"))
    }

    @Test fun `a word that would call a snippet is never put in`() {
        val snippets = SnippetIndex.build(listOf(Snippet("a", "home address", "12 Lane", 1, 1)), "snippet")
        val corrector = DictionaryCorrector(listOf("snippet home address | hello", "Kavya | Kavia"), snippets)
        assertEquals("hello Kavya", corrector.correct("hello Kavia"))
    }

    @Test fun `a second command phrase is a command change`() {
        val corrector = DictionaryCorrector(listOf("babble | bable"), commandPhrase = "hey babble")
        assertEquals("hey babble say hey bable", corrector.correct("hey babble say hey bable"))
    }

    @Test fun `over long words and spellings do nothing, and only ten spellings of one word are used`() {
        val long = "x".repeat(DictionaryRules.TERM_MAX + 1)
        assertEquals("a $long", DictionaryCorrector(listOf("$long | a", "Ok | $long")).correct("a $long"))
        val many = DictionaryCorrector(listOf("Z | " + (0..10).joinToString { "w${('a' + it)}" }))
        assertEquals("Z wk", many.correct("wa wk"))
    }

    @Test fun `a result past the note limit returns the text as it was`() {
        val corrector = DictionaryCorrector(listOf("y".repeat(100) + " | a"))
        val said = "a ".repeat(2_000)
        assertSame(said, corrector.correct(said))
    }

    @Test fun `only so many spellings are kept for one beginning`() {
        val words = (0 until 1_001).map { "T$it | qq$it" }
        val corrector = DictionaryCorrector(words)
        assertEquals("T999 qq1000", corrector.correct("qq999 qq1000"))
    }

    @Test fun `a long run can be stopped`() {
        var calls = 0
        val said = "kavia ".repeat(5_000)
        assertThrows(IllegalStateException::class.java) { DictionaryCorrector(listOf("Kavya | Kavia")).correct(said) { if (++calls == 3) error("stop") } }
        assertEquals(3, calls)
    }

    @Test fun `the editor names the line whose spellings would do nothing`() {
        fun check(line: String) = DictionaryRules.unusable(Dictionary.parseEntries("Kubera\n$line"))
        assertEquals(DictionaryRules.Problem.NEGATION, check("now | not")!!.problem)
        assertEquals("now", check("now | not")!!.other)
        assertEquals(DictionaryRules.Problem.TOO_LONG, check("Ok | " + "x".repeat(101))!!.problem)
        assertEquals(DictionaryRules.Problem.TOO_MANY_ALIASES, check("Z | " + (0..10).joinToString { "w${('a' + it)}" })!!.problem)
        assertEquals(DictionaryRules.Problem.SEPARATOR, check("a | b | c")!!.problem)
        assertNull(check("Kavya | Kavia"))
        assertEquals(DictionaryRules.Problem.NEGATION, DictionaryRules.check(Dictionary.Entry("Noh", listOf("no")), emptyList()).problem)
    }

    @Test fun `a thousand entries over a long transcript stay quick`() {
        val words = (0 until 1_000).map { "Name$it | nme$it, naem number$it, ${"abcdefghij"[it % 10]}lias$it" }
        val said = StringBuilder()
        var i = 0
        while (said.length < 80_000) { said.append("then nme").append(i % 1_000).append(" spoke about the plan and left. "); i++ }
        val started = System.nanoTime()
        val out = DictionaryCorrector(words).correct(said.toString())
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(out.startsWith("then Name0 spoke") && "nme" !in out)
        assertTrue("took $ms ms", ms < 5_000)
    }
}
