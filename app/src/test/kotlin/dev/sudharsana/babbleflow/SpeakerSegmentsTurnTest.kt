package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** One block per speaker turn: a short pause never splits one person's speech (G-001). */
class SpeakerSegmentsTurnTest {
    private fun w(text: String, start: Long, end: Long, who: String = "s") = TimedWord(text, start, end, who)

    @Test fun `pauses under 20 seconds inside one turn make one segment starting at the turn start`() {
        val built = SpeakerSegments.build(listOf(w("Hello", 5_000, 5_400), w("there", 7_600, 8_000), w("again", 14_000, 14_400), w("friend", 30_000, 30_400)))
        val one = built.segments.single()
        assertEquals("Hello there again friend", one.text)
        assertEquals("the turn keeps its first time", 5_000L, one.startMs); assertEquals(30_400L, one.endMs)
    }

    @Test fun `a pause of 20 seconds or more still starts a new block for the same speaker`() {
        val built = SpeakerSegments.build(listOf(w("before", 0, 400), w("after", 20_400, 20_800)))
        assertEquals(listOf("before", "after"), built.segments.map { it.text })
        assertEquals(listOf("A", "A"), built.segments.map { it.key })
        assertEquals("19 s and a bit stays joined", 1, SpeakerSegments.build(listOf(w("before", 0, 400), w("after", 20_399, 20_800))).segments.size)
    }

    @Test fun `a change of speaker always starts a new block however short the pause`() {
        val built = SpeakerSegments.build(listOf(w("one", 0, 300, "x"), w("two", 300, 600, "y"), w("three", 700, 900, "x"), w("four", 1_000, 1_200, "x")))
        assertEquals(listOf("A" to "one", "B" to "two", "A" to "three four"), built.segments.map { it.key to it.text })
    }

    @Test fun `a very long monologue still breaks into paragraphs`() {
        val words = (0 until 400).map { w("word$it", it * 1_000L, it * 1_000L + 500) }   // 400 s of steady talk, no pause
        val built = SpeakerSegments.build(words)
        assertTrue("broke at the length limit", built.segments.size >= 2)
        assertTrue(built.segments.all { it.endMs - it.startMs <= SpeakerSegments.MAX_SEGMENT_MS + 1_000 })
        val text = SpeakerSegments.build((0 until 700).map { w("wordy$it", it * 100L, it * 100L + 50) }).segments
        assertTrue("broke at the size limit", text.size >= 2 && text.all { it.text.length <= SpeakerSegments.MAX_SEGMENT_CHARS })
        assertEquals(words.joinToString(" ") { it.text }, built.segments.joinToString(" ") { it.text })
    }

    @Test fun `the limits are the ones the view relies on`() {
        assertEquals(20_000L, SpeakerSegments.PAUSE_MS)
        assertTrue(SpeakerSegments.MAX_SEGMENT_CHARS <= MeetingValidator.MAX_SEGMENT_TEXT)
    }
}
