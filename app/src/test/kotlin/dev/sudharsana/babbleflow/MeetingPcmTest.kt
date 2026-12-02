package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The audio object and the rolling cursor a pass reads with (ADR-011 section 3, "MeetingAudio is a stream"). Synthetic audio only. */
class MeetingPcmTest {
    /** 16 kHz audio where the sample at millisecond `t` is `t` (low 15 bits), so a slice says where it came from. */
    private fun segments(seconds: Int, segmentSeconds: Int = 5): List<ByteArray> {
        val total = seconds * 16_000
        val all = ByteArray(total * 2) { 0 }
        for (i in 0 until total) { val v = (i / 16) and 0xFFFF; all[2 * i] = v.toByte(); all[2 * i + 1] = (v shr 8).toByte() }
        return all.toList().chunked(segmentSeconds * 32_000).map { it.toByteArray() }
    }
    private fun ms(pcm: ByteArray, atByte: Int) = (pcm[atByte].toInt() and 255) or ((pcm[atByte + 1].toInt() and 255) shl 8)
    private fun cursor(seconds: Int = 60, loads: IntArray = IntArray(1)) = MeetingPcm.Cursor(16_000) { loads[0]++; segments(seconds).map { it.copyOf() }.asSequence() }

    @Test fun `the audio streams every segment in order and reports its length`() {
        val record = VoiceRecording("r1", 1, 16_000, chunks = 12, frames = 60L * 16_000)
        val audio = MeetingPcm.audio(record) { segments(60).map { it.copyOf() }.asSequence() }
        assertEquals(60_000L, audio.totalMs)
        val out = ByteArrayOutputStream().also(audio.feed).toByteArray()
        assertEquals(60 * 32_000, out.size)
        assertEquals(30_000, ms(out, 30_000 * 32))
    }

    @Test fun `audio at another rate is converted to 16 kHz while it streams`() {
        val source = ByteArray(48_000 * 2 * 5) { if (it % 2 == 0) 0 else 8 }
        val out = ByteArrayOutputStream(); MeetingPcm.stream(48_000, sequenceOf(source), out)
        assertEquals(5 * 16_000 * 2, out.size())
    }

    @Test fun `the cursor returns the asked range from several segments`() {
        val c = cursor()
        val a = c.read(4_000, 7_000)   // crosses the 5 s segment edge
        assertEquals(3_000 * 32, a.size); assertEquals(4_000, ms(a, 0)); assertEquals(6_999, ms(a, a.size - 32))
        val b = c.read(20_000, 50_000)
        assertEquals(30_000 * 32, b.size); assertEquals(20_000, ms(b, 0)); assertEquals(49_999, ms(b, b.size - 32))
    }

    @Test fun `chunks read in time order decrypt each segment once`() {
        val loads = IntArray(1); val c = cursor(loads = loads)
        var start = 0L
        while (start + 10_000 <= 60_000) { val r = c.read(start, start + 10_000); assertEquals(start.toInt(), ms(r, 0)); start += 9_000 }
        assertEquals("one pass over the segments, never a restart", 1, loads[0])
    }

    @Test fun `a range before the buffer restarts the read and is still right`() {
        val loads = IntArray(1); val c = cursor(loads = loads)
        c.read(40_000, 45_000)
        val back = c.read(1_000, 2_000)
        assertEquals(1_000, ms(back, 0)); assertEquals(2, loads[0])
    }

    @Test fun `a range past the end is clamped and an empty range is empty`() {
        val c = cursor(seconds = 10)
        assertEquals(2_000 * 32, c.read(8_000, 30_000).size)
        assertEquals(0, c.read(20_000, 25_000).size)
        assertEquals(0, cursor().read(5_000, 5_000).size)
    }
}
