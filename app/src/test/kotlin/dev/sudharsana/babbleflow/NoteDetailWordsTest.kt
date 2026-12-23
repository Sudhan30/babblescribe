package dev.sudharsana.babbleflow

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The line of facts under a note: the word count follows the phone's language, and no word is said twice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoteDetailWordsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private fun entry(style: String? = null, outcome: String = "cleaned") =
        TranscriptEntry(id = "n", text = "a", original = "a", cleanupOutcome = outcome, cleanupStyle = style)

    private fun meta(words: Int) = transcriptMeta(app, entry(outcome = "none"), words).split(" · ").last()

    @Test fun english() { assertEquals("1 word", meta(1)); assertEquals("11 words", meta(11)) }
    @Test @Config(qualifiers = "es") fun spanish() { assertEquals("1 palabra", meta(1)); assertEquals("11 palabras", meta(11)) }
    @Test @Config(qualifiers = "fr") fun french() { assertEquals("1 mot", meta(1)); assertEquals("11 mots", meta(11)) }
    @Test @Config(qualifiers = "it") fun italian() { assertEquals("1 parola", meta(1)); assertEquals("11 parole", meta(11)) }
    @Test @Config(qualifiers = "ja") fun japanese() { assertEquals("11語", meta(11)) }
    @Test @Config(qualifiers = "pt-rBR") fun portuguese() { assertEquals("1 palavra", meta(1)); assertEquals("11 palavras", meta(11)) }
    @Test @Config(qualifiers = "ru") fun russian() {
        assertEquals("1 слово", meta(1)); assertEquals("3 слова", meta(3)); assertEquals("11 слов", meta(11)); assertEquals("21 слово", meta(21)); assertEquals("25 слов", meta(25))
    }
    @Test @Config(qualifiers = "tr") fun turkish() { assertEquals("11 sözcük", meta(11)) }
    @Test @Config(qualifiers = "zh-rCN") fun chinese() { assertEquals("11 个词", meta(11)) }

    private fun saysItOnce() {
        val line = transcriptMeta(app, entry(PolishStyles.POLISHED)).split(" · ")
        assertEquals(app.getString(R.string.insy_cleanup_polished), line.last())
        assertFalse(line.toString(), PolishStyles.displayName(app, PolishStyles.POLISHED) in line.dropLast(1))
    }
    @Test @Config(qualifiers = "ru") fun `in Russian the Polished style is said once`() = saysItOnce()
    @Test @Config(qualifiers = "tr") fun `in Turkish the Polished style is said once`() = saysItOnce()
    @Test fun `a note polished with the Polished style says Polished once`() {
        val line = transcriptMeta(app, entry(PolishStyles.POLISHED))
        assertEquals(line, 1, line.split(" · ").count { it == "Polished" })
    }
    @Test fun `a partly polished note still names the style`() {
        assertTrue(transcriptMeta(app, entry(PolishStyles.POLISHED, "partial")).endsWith("Partly polished · Polished"))
    }
}
