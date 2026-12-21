package dev.sudharsana.babbleflow

import org.junit.Assert.assertEquals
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

    @Test fun `a thousand entries over a long transcript stay quick`() {
        val words = (0 until 1_000).map { "Name$it | nme$it, naem number$it, ${"abcdefghij"[it % 10]}lias$it" }
        val said = StringBuilder()
        var i = 0
        while (said.length < 100_000) { said.append("then nme").append(i % 1_000).append(" spoke about the plan and left. "); i++ }
        val started = System.nanoTime()
        val out = DictionaryCorrector(words).correct(said.toString())
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(out.startsWith("then Name0 spoke") && "nme" !in out)
        assertTrue("took $ms ms", ms < 5_000)
    }
}
