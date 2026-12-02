package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

/** The pass builder keeps a pass under 1,800,000 bytes with a deterministic prefix of segments (ADR-011 section 3). Pure. */
class MeetingPassBuilderTest {
    private val step = SpeakerStepInfo("ON_DEVICE", "phone", "This phone", "pyannote3-campplus-v1")
    private fun source(id: String = "p1") = MeetingPassBuilder.Source(id, 5, "v1", PassMode.PHONE_WORDS, step, emptyList(), "en", 3_600_000)
    private fun built(count: Int, textLength: Int = 900, truncated: Boolean = false): SpeakerSegments.Built {
        val segments = List(count) { SpeakerSegment(if (it % 2 == 0) "A" else "B", it * 1_000L, it * 1_000L + 900, "x".repeat(textLength - it.toString().length) + it) }
        return SpeakerSegments.Built(segments, listOf(SpeakerInfo("A", "s0", 1_000_000), SpeakerInfo("B", "s1", 900_000)), truncated)
    }
    private fun size(p: SpeakerPass) = p.json().toString().toByteArray(Charsets.UTF_8).size

    @Test fun `a pass under the bound is whole and not truncated`() {
        val pass = MeetingPassBuilder.build(source(), built(50))
        assertEquals(50, pass.segments.size); assertFalse(pass.truncated)
        assertFalse("the field is absent when false", pass.json().has("truncated"))
    }

    @Test fun `a pass over the bound keeps the longest prefix that fits and says it was cut`() {
        val full = built(3_000)   // about 2.8 MB
        assertTrue(size(MeetingPassBuilder.build(source(), full, Int.MAX_VALUE)) > MeetingPassBuilder.MAX_BYTES)
        val pass = MeetingPassBuilder.build(source(), full)
        assertTrue(pass.truncated)
        assertTrue("under the bound", size(pass) <= MeetingPassBuilder.MAX_BYTES)
        assertEquals("a prefix, in time order, never the middle", full.segments.take(pass.segments.size), pass.segments)
        // The longest prefix: one more segment would not fit.
        val one = SpeakerPass(pass.id, pass.createdAt, pass.versionId, pass.mode, pass.speakerStep, emptyList(), emptyList(), pass.language, pass.audioMs,
            pass.speakers, full.segments.take(pass.segments.size + 1), emptyList(), emptyMap(), true)
        assertTrue("the next segment would break the bound", size(one) > MeetingPassBuilder.MAX_BYTES)
        assertEquals("speakers and talk time still describe the whole meeting", full.speakers, pass.speakers)
        assertEquals(pass.segments.last().endMs, MeetingPassBuilder.cutAtMs(pass))
    }

    @Test fun `the same input always gives the same pass`() {
        val a = MeetingPassBuilder.build(source(), built(3_000)); val b = MeetingPassBuilder.build(source(), built(3_000))
        assertEquals(a.json().toString(), b.json().toString())
    }

    @Test fun `a small bound is honoured exactly at the edge`() {
        val full = built(20, textLength = 100)
        val whole = size(MeetingPassBuilder.build(source(), full))
        assertFalse(MeetingPassBuilder.build(source(), full, whole).truncated)
        val cut = MeetingPassBuilder.build(source(), full, whole - 1)
        assertTrue(cut.truncated); assertEquals(19, cut.segments.size)
        assertTrue(size(cut) <= whole - 1)
    }

    @Test fun `a segment count cut by the segment builder is flagged too`() {
        val pass = MeetingPassBuilder.build(source(), built(10, truncated = true))
        assertTrue(pass.truncated); assertEquals(10, pass.segments.size)
    }

    @Test fun `multibyte text counts as bytes, not characters`() {
        val full = SpeakerSegments.Built(List(700) { SpeakerSegment("A", it * 1_000L, it * 1_000L + 900, "語".repeat(900)) }, listOf(SpeakerInfo("A", "s0", 1)), false)
        val pass = MeetingPassBuilder.build(source(), full)
        assertTrue(size(pass) <= MeetingPassBuilder.MAX_BYTES)
        assertTrue("2.7 bytes a character: it had to cut", pass.truncated)
    }

    @Test fun `a built pass leaves room for later edits under the store bound`() {
        val pass = MeetingPassBuilder.build(source(), built(3_000))
        val edited = pass.copy(moves = List(MeetingValidator.MAX_MOVES) { SpeakerMove(it % pass.segments.size, "B") }, merges = mapOf("B" to "A"))
        assertTrue("5,000 moves and a merge still fit", size(edited) <= MeetingStore.MAX_PASS)
    }

    @Test fun `an empty build is an empty pass`() {
        val pass = MeetingPassBuilder.build(source(), SpeakerSegments.Built(emptyList(), emptyList()))
        assertTrue(pass.segments.isEmpty()); assertFalse(pass.truncated)
    }
}
