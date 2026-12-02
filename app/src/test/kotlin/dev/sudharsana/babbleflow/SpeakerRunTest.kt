package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class SpeakerRunTest {

    // ---- windows ----
    @Test fun `a short meeting is one window`() {
        val w = SpeakerRun.plan(10 * 60_000); assertEquals(1, w.size); assertEquals(0L, w[0].startMs); assertEquals(10 * 60_000L, w[0].endMs)
        assertEquals(1, SpeakerRun.plan(SpeakerRun.WINDOW_MS + 5_000).size)   // a tail too short to be a window is absorbed
    }
    @Test fun `windows overlap by exactly the overlap and cover the meeting`() {
        val total = 2L * 3_600_000; val w = SpeakerRun.plan(total)
        assertEquals(0L, w.first().startMs); assertEquals(total, w.last().endMs)
        for (i in 1 until w.size) assertEquals(SpeakerRun.OVERLAP_MS, w[i - 1].endMs - w[i].startMs)
        assertTrue(w.all { it.endMs - it.startMs <= SpeakerRun.WINDOW_MS + 2 * SpeakerRun.OVERLAP_MS })
        assertEquals(w.indices.toList(), w.map { it.index })
    }
    @Test fun `no audio is no windows`() { assertTrue(SpeakerRun.plan(0).isEmpty()); assertTrue(SpeakerRun.plan(-5).isEmpty()) }
    @Test fun `a window must be longer than four overlaps`() { assertThrows(IllegalArgumentException::class.java) { SpeakerRun.plan(100_000, 10_000, 5_000) } }

    // ---- linking ----
    @Test fun `cosine is 1 for the same direction, 0 for different or empty`() {
        assertEquals(1f, SpeakerRun.cosine(floatArrayOf(1f, 0f), floatArrayOf(3f, 0f)), 1e-6f); assertEquals(0f, SpeakerRun.cosine(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f)), 1e-6f)
        assertEquals(0f, SpeakerRun.cosine(FloatArray(0), FloatArray(0)), 0f); assertEquals(0f, SpeakerRun.cosine(floatArrayOf(1f), floatArrayOf(1f, 2f)), 0f); assertEquals(0f, SpeakerRun.cosine(floatArrayOf(0f, 0f), floatArrayOf(1f, 0f)), 0f)
    }
    private fun v(i: Int) = FloatArray(4).also { it[i] = 1f }
    @Test fun `with no count the pass never invents more than the no count cap`() {
        val l = SpeakerRun.Linker(null)
        val ids = l.assign(List(12) { i -> FloatArray(12).also { it[i] = 1f } })
        assertEquals(SpeakerRun.NO_COUNT_CAP, l.count)
        assertTrue(ids.all { it in 0 until SpeakerRun.NO_COUNT_CAP })
        assertEquals("a count from the user is its own cap", 12, SpeakerRun.Linker(12).also { it.assign(List(12) { i -> FloatArray(12).also { v -> v[i] = 1f } }) }.count)
        assertEquals(1.0f, SpeakerRun.CLUSTER_THRESHOLD, 0f)
    }
    @Test fun `a returning voice keeps its label whatever order the window numbered it`() {
        val l = SpeakerRun.Linker(null)
        assertArrayEquals(intArrayOf(0, 1, 2), l.assign(listOf(v(0), v(1), v(2))))
        assertArrayEquals("local numbering is shuffled", intArrayOf(2, 0, 1), l.assign(listOf(v(2), v(0), v(1))))
        assertArrayEquals(intArrayOf(3, 1), l.assign(listOf(v(3), v(1)))); assertEquals(4, l.count)
    }
    @Test fun `two local speakers never take the same known speaker`() {
        val l = SpeakerRun.Linker(null); l.assign(listOf(v(0)))
        val ids = l.assign(listOf(floatArrayOf(1f, 0.01f, 0f, 0f), floatArrayOf(1f, 0.02f, 0f, 0f)))
        assertEquals(2, ids.toSet().size)
    }
    @Test fun `at the speaker count the leftover goes to the most alike voice, not a new one`() {
        val l = SpeakerRun.Linker(2); l.assign(listOf(v(0), v(1)))
        val ids = l.assign(listOf(floatArrayOf(0.9f, 0.1f, 0.4f, 0.4f))); assertEquals(0, ids[0]); assertEquals(2, l.count)
    }
    @Test fun `a speaker with no usable voice is a new one, or speaker 0 at the cap`() {
        val l = SpeakerRun.Linker(null); assertArrayEquals(intArrayOf(0, 1), l.assign(listOf(v(0), null)))
        val capped = SpeakerRun.Linker(1); capped.assign(listOf(v(0))); assertArrayEquals(intArrayOf(0), capped.assign(listOf(null)))
    }
    @Test fun `a voice below the threshold is a new person`() {
        val l = SpeakerRun.Linker(null); l.assign(listOf(v(0)))
        assertEquals(1, l.assign(listOf(floatArrayOf(0.3f, 1f, 0f, 0f)))[0])
    }

    // ---- the whole pass ----
    @Test fun `two hours with four voices keep one label per person, with no gap or overlap at the window edges`() {
        // 20 s turns cycling through four voices; in the second hour voice 0 is silent for a long stretch
        val schedule = { t: Int -> if (t in 4_000..5_400) (t / 20) % 3 + 1 else (t / 20) % 4 }
        val total = 7_200
        val progress = mutableListOf<Int>()
        val result = SpeakerRun.run(fixturePcm(total, schedule), total * 1000L, null, FixtureBackend()) { progress += it }
        val byVoice = labelsByVoice(result, schedule)
        assertEquals("four people", 4, result.speakers); assertEquals(4, byVoice.keys.size)
        assertTrue("one label per voice: $byVoice", byVoice.values.all { it.size == 1 })
        assertEquals("a different label for every voice", 4, byVoice.values.map { it.single() }.toSet().size)
        for (i in 1 until result.turns.size) {
            val a = result.turns[i - 1]; val b = result.turns[i]
            assertTrue("no overlap at $i", b.startMs >= a.endMs); assertTrue("no gap inside speech at $i", b.startMs == a.endMs || b.startMs - a.endMs < 1_000)
        }
        assertEquals(0L, result.turns.first().startMs); assertEquals(total * 1000L, result.turns.last().endMs)
        assertEquals(100, progress.last()); assertTrue(progress == progress.sorted())
    }
    @Test fun `a turn that crosses a window edge is one turn`() {
        val windows = SpeakerRun.plan(40 * 60_000L, 20 * 60_000L, 5_000L)
        val edge = (windows[0].endMs / 1000).toInt()
        // one voice speaks from before the edge to after it
        val schedule = { t: Int -> if (t in (edge - 60)..(edge + 60)) 1 else 0 }
        val result = SpeakerRun.run(fixturePcm(2_400, schedule), 2_400_000L, null, FixtureBackend(), windowMs = 20 * 60_000L, overlapMs = 5_000L)
        val across = result.turns.filter { it.startMs < edge * 1000L && it.endMs > edge * 1000L }
        assertEquals(1, across.size); assertEquals((edge - 60) * 1000L, across[0].startMs); assertEquals((edge + 61) * 1000L, across[0].endMs)
    }
    @Test fun `a given speaker count goes to every window and is capped in the labels`() {
        val backend = FixtureBackend()
        val result = SpeakerRun.run(fixturePcm(2_400) { (it / 20) % 3 }, 2_400_000L, 3, backend, windowMs = 20 * 60_000L, overlapMs = 5_000L)
        assertTrue(backend.calls.size >= 2); assertTrue(backend.calls.all { it.second == 3 }); assertEquals(3, result.speakers)
        val unknown = FixtureBackend(); SpeakerRun.run(fixturePcm(120) { 0 }, 120_000L, null, unknown); assertTrue(unknown.calls.all { it.second == null })
    }
    @Test fun `a voice with too little speech to embed still gets labelled`() {
        val schedule = { t: Int -> if (t % 100 < 50) 0 else -1 }
        val result = SpeakerRun.run(fixturePcm(300, schedule), 300_000L, null, FixtureBackend(noEmbedding = setOf(0)))
        assertTrue(result.turns.isNotEmpty()); assertEquals(1, result.speakers)
    }
    @Test fun `silence is no turns`() {
        val result = SpeakerRun.run(fixturePcm(60) { -1 }, 60_000L, null, FixtureBackend()); assertTrue(result.turns.isEmpty()); assertEquals(0, result.speakers)
    }
    @Test fun `audio shorter than it was said to be shortens the last window`() {
        val result = SpeakerRun.run(fixturePcm(30) { 0 }, 600_000L, null, FixtureBackend())
        assertEquals(30_000L, result.turns.last().endMs)
    }
    @Test fun `under a second of audio is nothing to label`() {
        assertTrue(SpeakerRun.run(ByteArrayInputStream(ByteArray(10_000)), 60_000L, null, FixtureBackend()).turns.isEmpty())
        assertTrue(SpeakerRun.run(ByteArrayInputStream(ByteArray(0)), 60_000L, null, FixtureBackend()).turns.isEmpty())
    }
    @Test fun `it is cancelled between windows`() {
        var windows = 0
        val backend = object : DiarizerBackend {
            override fun diarize(samples: FloatArray, numClusters: Int?, threshold: Float): List<RawTurn> { windows++; return emptyList() }
            override fun embed(samples: FloatArray): FloatArray? = null
        }
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            SpeakerRun.run(fixturePcm(2_400) { 0 }, 2_400_000L, null, backend, windowMs = 20 * 60_000L, overlapMs = 5_000L, cancelled = { windows >= 1 })
        }
        assertEquals(1, windows)
    }
    @Test fun `a speaker count outside 1 to 32 is refused`() {
        for (bad in listOf(0, 33, -1)) assertThrows(IllegalArgumentException::class.java) { SpeakerRun.run(fixturePcm(10) { 0 }, 10_000L, bad, FixtureBackend()) }
    }
    @Test fun `a backend that throws ends the run with its error`() {
        val boom = object : DiarizerBackend {
            override fun diarize(samples: FloatArray, numClusters: Int?, threshold: Float): List<RawTurn> = throw IllegalStateException("model")
            override fun embed(samples: FloatArray): FloatArray? = null
        }
        assertThrows(IllegalStateException::class.java) { SpeakerRun.run(fixturePcm(10) { 0 }, 10_000L, null, boom) }
    }
}
