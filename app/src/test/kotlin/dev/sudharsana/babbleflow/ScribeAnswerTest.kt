package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/** The Scribe answer parser (ADR-011 M7): fixtures for the real shape, the spacing join rule, and every bound. Robolectric, for `android.util.JsonReader`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScribeAnswerTest {
    private fun parse(json: String, totalMs: Long = 600_000) = ScribeAnswer.parse(ByteArrayInputStream(json.toByteArray()), totalMs)
    private fun w(text: String, s: Double, e: Double, speaker: String? = "speaker_0", type: String? = "word") =
        buildString { append("""{"text":${q(text)},"start":$s,"end":$e""");if (type != null) append(""","type":"$type""""); if (speaker != null) append(""","speaker_id":"$speaker""""); append("}") }
    private fun sp(text: String = " ") = """{"text":${q(text)},"start":0,"end":0,"type":"spacing"}"""
    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    private fun answer(vararg entries: String, extra: String = "") = """{"language_code":"eng","text":"x"$extra,"words":[${entries.joinToString(",")}]}"""

    @Test fun `words keep their text, times and speaker, and unknown types are skipped`() {
        val p = parse(answer(w("Hi", 0.0, 0.4), sp(), w("there", 0.5, 0.9, "speaker_1"), w("(laughs)", 1.0, 1.5, null, "audio_event"), w("odd", 1.6, 1.7, null, "mystery")))
        assertEquals(listOf("Hi", "there"), p.words!!.map { it.text }); assertEquals(listOf(0L, 500L), p.words!!.map { it.startMs })
        assertEquals(listOf("speaker_0", "speaker_1"), p.words!!.map { it.speaker }); assertEquals("en", p.language)
    }

    @Test fun `a word with no type is a word`() {
        assertEquals(listOf("a"), parse(answer(w("a", 0.0, 1.0, type = null))).words!!.map { it.text })
    }

    @Test fun `spacing entries decide the joins, so an unspaced script is joined with nothing`() {
        // Scribe gives a spacing entry between spaced words and none inside unspaced text.
        val p = parse(answer(w("Hello,", 0.0, 0.5), sp(), w("world", 0.6, 1.0), w("。", 1.0, 1.1), w("今日", 1.2, 1.5), w("は", 1.5, 1.6)))
        assertEquals(listOf(null, " ", "", "", ""), p.words!!.map { it.gapBefore })
        assertEquals("Hello, world。今日は", SpeakerSegments.build(p.words!!).segments.single().text)
    }

    @Test fun `spacing replaces the rule even where the rule would disagree`() {
        // The rule would put no space before a full stop and none next to Han text; the provider's spacing wins in both places.
        val p = parse(answer(w("a", 0.0, 0.1), sp(), w(".", 0.2, 0.3), sp(), w("中", 0.4, 0.5), sp(), w("b", 0.6, 0.7)))
        assertEquals("a . 中 b", SpeakerSegments.build(p.words!!).segments.single().text)
    }

    @Test fun `any whitespace is one space and an empty spacing is none`() {
        val p = parse(answer(w("a", 0.0, 0.1), sp("\n\n"), w("b", 0.2, 0.3), sp(""), w("c", 0.4, 0.5), sp(" "), sp(" "), w("d", 0.6, 0.7)))
        assertEquals("a bc d", SpeakerSegments.build(p.words!!).segments.single().text)
    }

    @Test fun `with no spacing entries at all the app's own rule decides`() {
        val p = parse(answer(w("Hello", 0.0, 0.5), w("world", 0.6, 1.0), w(".", 1.0, 1.1)))
        assertTrue(p.words!!.all { it.gapBefore == null })
        assertEquals("Hello world.", SpeakerSegments.build(p.words!!).segments.single().text)
    }

    @Test fun `bad entries are skipped and good ones kept`() {
        val p = parse(answer(
            w("ok", 0.0, 1.0), """{"text":"","start":1,"end":2}""", """{"text":"nostart","end":2}""", """{"text":"neg","start":-1,"end":2}""",
            """{"text":"big","start":2000000,"end":2000001}""", """7""", """null""", """{"text":${q("x".repeat(101))},"start":3,"end":4}""",
            w("a\u0007‮b", 4.0, 5.0), w("late", 99999.0, 99999.5),
        ))
        assertEquals(listOf("ok", "ab"), p.words!!.map { it.text })
    }

    @Test fun `times are held to the meeting, an end before a start is lifted and a string number works`() {
        val p = parse("""{"words":[{"text":"a","start":"1.5","end":"1.0","speaker_id":"s"},{"text":"b","start":599.9,"end":9999,"speaker_id":"s"}]}""", totalMs = 600_000)
        assertEquals(1500L to 1500L, p.words!![0].startMs to p.words!![0].endMs)
        assertEquals(601_000L, p.words!![1].endMs)
    }

    @Test fun `words out of order are put in order`() {
        val p = parse(answer(w("two", 2.0, 2.5), w("one", 1.0, 1.5)))
        assertEquals(listOf("one", "two"), p.words!!.map { it.text })
    }

    @Test fun `more words than the bound refuses the whole answer, never half`() {
        val many = (0 until ScribeAnswer.MAX_WORDS + 1).joinToString(",") { w("x", 0.0, 0.1) }
        assertTrue(parse("""{"words":[$many]}""").invalid)
        val exactly = (0 until ScribeAnswer.MAX_WORDS).joinToString(",") { w("x", 0.0, 0.1) }
        assertEquals(ScribeAnswer.MAX_WORDS, parse("""{"words":[$exactly]}""").words!!.size)
    }

    @Test fun `more entries than the bound refuses the answer even when most are not words`() {
        val e = (0..ScribeAnswer.MAX_ENTRIES).joinToString(",") { """{"type":"audio_event","text":"x"}""" }
        assertTrue(parse("""{"words":[$e]}""").invalid)
    }

    @Test fun `text, usage and language are optional and odd ones are dropped`() {
        assertNull(parse("""{"words":[]}""").language)
        val p = parse("""{"language_code":"zzz","audio_duration_secs":-5,"words":[]}""")
        assertNull(p.language); assertNull(p.usage)
        assertEquals(3_000L, parse("""{"audio_duration_secs":3,"words":[]}""").usage?.audioMs)
        assertNull(parse("""{"audio_duration_secs":1e12,"words":[]}""").usage)
    }

    @Test fun `things that are not an answer are invalid or have no words`() {
        for (bad in listOf("", "nope", "[1]", "{\"words\":[", "{\"words\":[{\"text\":\"a\",\"start\":1,}]}", "{'words':[]}", "{\"words\":[1 2]}")) assertTrue(bad, parse(bad).invalid)
        assertNull(parse("""{"text":"hi"}""").words); assertNull(parse("""{"words":"x"}""").words); assertNull(parse("""{"words":{"a":1}}""").words)
    }

    @Test fun `unknown fields and deep nesting are skipped`() {
        val p = parse("""{"transcription_id":"t","additional_formats":[{"a":[[[1,2,{"b":null}]]]}],"words":[${w("a", 0.0, 1.0)}],"x":{"words":[1]}}""")
        assertEquals(listOf("a"), p.words!!.map { it.text })
    }

    @Test fun `a stream past the cap throws instead of being read to its end`() {
        val endless = object : java.io.InputStream() { override fun read() = 'a'.code; override fun read(b: ByteArray, o: Int, l: Int) = l.also { b.fill('a'.code.toByte(), o, o + l) } }
        assertThrows(AnswerTooLarge::class.java) { ScribeAnswer.parse(CappedStream(java.io.SequenceInputStream(ByteArrayInputStream("""{"text":"""".toByteArray()), endless), 10_000), 1000) }
        // At the cap exactly it is fine.
        val body = """{"words":[]}""".toByteArray()
        assertNotNull(ScribeAnswer.parse(CappedStream(ByteArrayInputStream(body), body.size.toLong()), 1000).words)
        assertThrows(AnswerTooLarge::class.java) { ScribeAnswer.parse(CappedStream(ByteArrayInputStream(body), body.size - 1L), 1000) }
    }
}
