package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test

class SpeakerAlignerTest {
    private fun w(text: String, s: Long, e: Long, speaker: String? = null) = TimedWord(text, s, e, speaker)
    private fun t(speaker: String, s: Long, e: Long) = SpeakerTurn(speaker, s, e)
    /** The chunks of a plan that must be ready. */
    private fun chunks(turns: List<SpeakerTurn>, audioMs: Long? = null): List<SpeakerTurn> {
        val plan = SpeakerAligner.turnChunks(turns, audioMs)
        assertTrue("plan was refused", plan is TurnChunking.Ready)
        return (plan as TurnChunking.Ready).chunks
    }
    private fun speakers(words: List<TimedWord>) = words.map { it.speaker }
    /** Consecutive words 300 ms long, 300 ms apart, from [start]. */
    private fun run(start: Long, vararg texts: String) = texts.mapIndexed { i, x -> w(x, start + i * 300L, start + i * 300L + 300) }

    // ---- empty and trivial input ----
    @Test fun `no words and no turns give nothing`() {
        assertEquals(emptyList<TimedWord>(), SpeakerAligner.align(emptyList(), emptyList()))
        assertEquals(emptyList<TimedWord>(), SpeakerAligner.align(emptyList(), listOf(t("a", 0, 1000))))
        assertEquals(emptyList<TimedWord>(), SpeakerAligner.alignSegments(emptyList(), emptyList()))
        assertEquals(emptyList<SpeakerTurn>(), chunks(emptyList()))
        assertTrue(SpeakerSegments.build(emptyList()).segments.isEmpty())
    }
    @Test fun `words with no turns keep a null speaker and still build one speaker`() {
        val out = SpeakerAligner.align(run(0, "hello", "there"), emptyList())
        assertEquals(listOf<String?>(null, null), speakers(out))
        val built = SpeakerSegments.build(out)
        assertEquals(listOf("A"), built.segments.map { it.key }); assertEquals("hello there", built.segments.single().text)
    }
    @Test fun `blank words are dropped`() {
        val out = SpeakerAligner.align(listOf(w("  ", 0, 100), w("hi", 100, 300)), listOf(t("a", 0, 1000)))
        assertEquals(listOf("hi"), out.map { it.text })
    }
    @Test fun `a single speaker gets every word`() {
        val out = SpeakerAligner.align(run(0, "one", "two", "three", "four"), listOf(t("s0", 0, 5000)))
        assertEquals(List(4) { "s0" }, speakers(out))
    }
    @Test fun `turns that are empty or have a blank speaker are ignored`() {
        val out = SpeakerAligner.align(run(0, "hi"), listOf(t("x", 100, 100), t("", 0, 1000), t("real", 0, 1000)))
        assertEquals(listOf("real"), speakers(out))
    }

    // ---- overlap rules ----
    @Test fun `a word straddling a boundary goes to the turn it overlaps most`() {
        val turns = listOf(t("a", 0, 1000), t("b", 1000, 2000))
        assertEquals("a", SpeakerAligner.align(listOf(w("x", 600, 1100)), turns).single().speaker)   // 400 vs 100
        assertEquals("b", SpeakerAligner.align(listOf(w("x", 900, 1600)), turns).single().speaker)   // 100 vs 600
    }
    @Test fun `an exact tie goes to the earlier turn`() {
        val turns = listOf(t("b", 1000, 2000), t("a", 0, 1000))   // given out of order
        assertEquals("a", SpeakerAligner.align(listOf(w("x", 500, 1500)), turns).single().speaker)
    }
    @Test fun `overlapping turns give each word to the larger overlap`() {
        val turns = listOf(t("a", 0, 3000), t("b", 2000, 5000))
        val out = SpeakerAligner.align(listOf(w("x", 1000, 1500), w("y", 2200, 2700), w("z", 2900, 4000)), turns)
        // x only in a; y: a 500 vs b 500 tie goes to a; z: a 100 vs b 1000
        assertEquals(listOf("a", "a", "b"), speakers(out))
        // y sits wholly inside the overlap but overlaps b more when it ends later
        assertEquals("b", SpeakerAligner.align(listOf(w("y", 2800, 3600)), turns).single().speaker)
    }
    @Test fun `a gap inside one second takes the nearest turn but a longer gap takes the previous word`() {
        val turns = listOf(t("a", 0, 1000), t("b", 6000, 7000))
        val out = SpeakerAligner.align(listOf(w("one.", 100, 500), w("near.", 5200, 5500), w("far.", 3000, 3200)), turns)
        assertEquals(listOf("one.", "far.", "near."), out.map { it.text })
        assertEquals(listOf("a", "a", "b"), speakers(out))   // far: 2000 and 2800 from the turns, so the previous word's a
    }
    @Test fun `the one second limit is inclusive and a gap just past it falls back`() {
        val turns = listOf(t("a", 0, 1000), t("b", 6000, 7000))
        // s ends 1001 ms before b starts: previous word's speaker (a). r is exactly 1000 ms before: nearest turn (b).
        val out = SpeakerAligner.align(listOf(w("p.", 100, 500), w("s.", 4800, 4999), w("r", 5000, 5000)), turns)
        assertEquals(listOf("p.", "s.", "r"), out.map { it.text })
        assertEquals(listOf("a", "a", "b"), speakers(out))
    }
    @Test fun `words beyond the last turn take the previous speaker, or the last turn when close`() {
        val turns = listOf(t("a", 0, 1000), t("b", 1000, 2000))
        val out = SpeakerAligner.align(listOf(w("in", 1100, 1500), w("close", 2500, 2800), w("late", 9000, 9300)), turns)
        assertEquals(listOf("b", "b", "b"), speakers(out))
    }
    @Test fun `a word before the first turn takes that turn when far, as there is no previous word`() {
        val out = SpeakerAligner.align(listOf(w("early", 0, 200)), listOf(t("a", 9000, 10000), t("b", 10000, 11000)))
        assertEquals("a", out.single().speaker)
    }
    @Test fun `zero length words count as a point inside a turn`() {
        val turns = listOf(t("a", 0, 1000), t("b", 1000, 2000))
        val out = SpeakerAligner.align(listOf(w("x", 500, 500), w("y", 1000, 1000), w("z", 1500, 1500)), turns)
        assertEquals(listOf("a", "b", "b"), speakers(out))   // a turn's end is exclusive
        assertEquals("a", SpeakerAligner.align(listOf(w("e", 1000, 1000)), listOf(t("a", 0, 1000))).single().speaker)   // on the end: nearest, gap 0
    }
    @Test fun `a word that ends before it starts is treated as zero length`() {
        val out = SpeakerAligner.align(listOf(w("odd", 800, 700)), listOf(t("a", 0, 1000)))
        assertEquals(800L, out.single().endMs); assertEquals("a", out.single().speaker)
    }
    @Test fun `unsorted words and turns give the same answer as sorted ones`() {
        val words = run(0, "a1", "a2", "a3", "a4") + run(5000, "b1", "b2", "b3", "b4")
        val turns = listOf(t("a", 0, 2000), t("b", 5000, 7000))
        val sorted = SpeakerAligner.align(words, turns)
        assertEquals(sorted, SpeakerAligner.align(words.reversed(), turns.reversed()))
        assertEquals(words.map { it.text }, sorted.map { it.text })
        assertEquals(listOf("a", "a", "a", "a", "b", "b", "b", "b"), speakers(sorted))
    }
    @Test fun `a speaker already on the input word is ignored`() {
        assertEquals("a", SpeakerAligner.align(listOf(w("x", 0, 100, "stale")), listOf(t("a", 0, 1000))).single().speaker)
    }

    // ---- smoothing ----
    @Test fun `a one word island between the same speaker is absorbed`() {
        val words = run(0, "we", "should", "ship", "yes", "the", "build", "now")
        val turns = listOf(t("a", 0, 900), t("b", 900, 1200), t("a", 1200, 2200))
        assertEquals(List(7) { "a" }, speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `an island of three words that lasts 600 ms or more is kept`() {
        val words = run(0, "w1", "w2", "w3") + run(900, "x1", "x2", "x3") + run(1800, "y1", "y2", "y3")
        val turns = listOf(t("a", 0, 900), t("b", 900, 1800), t("a", 1800, 2700))
        assertEquals(listOf("a", "a", "a", "b", "b", "b", "a", "a", "a"), speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `a short island of many words under 600 ms is absorbed`() {
        // Four words in 400 ms: more than two words, but under 600 ms. The flanks are small enough that sentence snapping cannot hide the rule.
        val islands = listOf(w("i1", 1000, 1100), w("i2", 1100, 1200), w("i3", 1200, 1300), w("i4", 1300, 1400))
        val words = run(400, "a1", "a2") + islands + run(1400, "a3", "a4")
        val turns = listOf(t("a", 400, 1000), t("b", 1000, 1400), t("a", 1400, 2000))
        assertEquals(List(8) { "a" }, speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `an island of two words is absorbed when it lasts under 1500 ms`() {
        val words = run(0, "a1", "a2", "a3") + listOf(w("b1", 900, 1500), w("b2", 1500, 2100)) + run(2100, "a4", "a5", "a6")   // 1.2 s
        val turns = listOf(t("a", 0, 900), t("b", 900, 2100), t("a", 2100, 3000))
        assertEquals(List(8) { "a" }, speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `an island of two words that lasts 1500 ms or more is kept`() {
        val words = run(0, "a1", "a2", "a3") + listOf(w("b1", 900, 1900), w("b2", 1900, 2900)) + run(2900, "a4", "a5", "a6")   // 2 s
        val turns = listOf(t("a", 0, 900), t("b", 900, 2900), t("a", 2900, 3800))
        assertEquals(listOf("a", "a", "a", "b", "b", "a", "a", "a"), speakers(SpeakerAligner.align(words, turns)))
        val edge = run(0, "a1", "a2", "a3") + listOf(w("b1", 900, 1650), w("b2", 1650, 2400)) + run(2400, "a4", "a5", "a6")   // exactly 1500 ms
        assertEquals(listOf("a", "a", "a", "b", "b", "a", "a", "a"),
            speakers(SpeakerAligner.align(edge, listOf(t("a", 0, 900), t("b", 900, 2400), t("a", 2400, 3300)))))
    }
    @Test fun `an island of five words that lasts 400 ms is absorbed`() {
        val islands = (0 until 5).map { w("i$it", 1000 + it * 80L, 1000 + it * 80L + 80) }   // 1000 to 1400
        val words = run(400, "a1", "a2") + islands + run(1400, "a3", "a4")
        val turns = listOf(t("a", 400, 1000), t("b", 1000, 1400), t("a", 1400, 2000))
        assertEquals(List(9) { "a" }, speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `a transcript with no punctuation keeps a surviving island turn`() {
        // b holds 900 ms of 5900 (15 percent): sentence snapping would hand b's words to a, but nothing marks a sentence here.
        val words = run(0, "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "a10", "a11", "a12") + run(3600, "b1", "b2", "b3") + run(4500, "a13", "a14", "a15", "a16")
        val turns = listOf(t("a", 0, 3600), t("b", 3600, 4500), t("a", 4500, 5700))
        val out = speakers(SpeakerAligner.align(words, turns))
        assertEquals(listOf("b", "b", "b"), out.subList(12, 15)); assertEquals(3, out.count { it == "b" })
        // the same words with a full stop at the end of the transcript are one sentence and snap
        val stopped = words.dropLast(1) + words.last().copy(text = "a16.")
        assertEquals(List(19) { "a" }, speakers(SpeakerAligner.align(stopped, turns)))
    }
    @Test fun `words after the last sentence mark are not snapped`() {
        val words = listOf(w("x.", 0, 1000), w("y", 1000, 4000), w("z", 4000, 4500), w("zz", 4500, 5000))
        val turns = listOf(t("a", 0, 1000), t("a", 1000, 4500), t("b", 4500, 5000))
        assertEquals(listOf("a", "a", "a", "b"), speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `an island between two different speakers is kept`() {
        val words = run(0, "a1", "a2", "a3") + run(900, "b1") + run(1200, "c1", "c2", "c3")
        val turns = listOf(t("a", 0, 900), t("b", 900, 1200), t("c", 1200, 2100))
        assertEquals(listOf("a", "a", "a", "b", "c", "c", "c"), speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `a speaker at the start or end is never an island`() {
        val words = run(0, "hi") + run(300, "b1", "b2", "b3", "b4", "b5", "b6") + run(2100, "bye")
        val turns = listOf(t("a", 0, 300), t("b", 300, 2100), t("c", 2100, 2400))
        val out = speakers(SpeakerAligner.align(words, turns))
        assertEquals("a", out.first()); assertEquals("c", out.last())
    }
    @Test fun `a sentence split between speakers goes to the one with at least 80 percent`() {
        // "I think we should wait. Okay sure." The turn change falls after "should", inside the first sentence.
        val words = listOf(w("I", 0, 400), w("think", 400, 900), w("we", 900, 1300), w("should", 1300, 1900), w("wait.", 2200, 2600),
            w("Okay", 3500, 4000), w("sure.", 4000, 4600))
        val turns = listOf(t("a", 0, 1950), t("b", 1950, 2600), t("b", 3300, 4700))
        // a holds 1900 of 2300 ms in the first sentence (83 percent): the whole sentence is a's. The second sentence stays b's.
        assertEquals(listOf("a", "a", "a", "a", "a", "b", "b"), speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `a sentence split with no 80 percent holder is left split`() {
        val words = listOf(w("one", 0, 500), w("two", 500, 1000), w("three", 1000, 1500), w("four.", 1500, 2000))
        val turns = listOf(t("a", 0, 1000), t("b", 1000, 2000))
        assertEquals(listOf("a", "a", "b", "b"), speakers(SpeakerAligner.align(words, turns)))
    }
    @Test fun `sentence snapping honours script equivalents and trailing quotes`() {
        // The danda ends the first sentence; "sure" in the second belongs to b and is not pulled over.
        val words = listOf(w("one", 0, 1000), w("two", 1000, 2000), w("three", 2000, 3000), w("four", 3000, 4000), w("five।", 4000, 4300),
            w("next", 5000, 5500))
        val turns = listOf(t("a", 0, 4100), t("b", 4100, 4300), t("b", 5000, 5500))
        assertEquals(listOf("a", "a", "a", "a", "a", "b"), speakers(SpeakerAligner.align(words, turns)))
        val quoted = listOf(w("one", 0, 1000), w("two", 1000, 2000), w("three", 2000, 3000), w("four", 3000, 4000), w("five.\"", 4000, 4300), w("next", 5000, 5500))
        assertEquals(listOf("a", "a", "a", "a", "a", "b"), speakers(SpeakerAligner.align(quoted, turns)))
    }
    @Test fun `snapping counts words when every word has zero length`() {
        val words = listOf(w("a", 100, 100), w("b", 200, 200), w("c", 300, 300), w("d", 400, 400), w("e.", 500, 500))
        val turns = listOf(t("x", 0, 450), t("y", 450, 600))
        // Four of five words are x (exactly 80 percent) and there is no spoken time to weigh: the whole sentence goes to x.
        assertEquals(List(5) { "x" }, speakers(SpeakerAligner.align(words, turns)))
    }

    // ---- segment mode ----
    @Test fun `a segment inside one turn goes to its speaker whole`() {
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment("hello world", 1000, 1400)), listOf(t("a", 0, 1500), t("b", 1500, 3000)))
        assertEquals(listOf("hello world"), out.map { it.text }); assertEquals(listOf<String?>("a"), speakers(out))
    }
    @Test fun `a segment with one speaker under 30 percent is not split`() {
        // b holds 20 percent
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment("one two three four five", 0, 1000)), listOf(t("a", 0, 800), t("b", 800, 1000)))
        assertEquals(1, out.size); assertEquals("a", out.single().speaker)
    }
    @Test fun `a segment with two speakers over 30 percent each is split near the boundary share of characters`() {
        val text = "yes I agree with that so what next"
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment(text, 0, 1000)), listOf(t("a", 0, 500), t("b", 500, 1000)))
        assertEquals(listOf<String?>("a", "b"), speakers(out))
        assertEquals(text, out.joinToString(" ") { it.text })
        assertTrue("first piece '${out[0].text}'", out[0].text.length in 14..20)   // half of 34 characters, snapped to a space
        assertEquals(0L, out[0].startMs); assertEquals(1000L, out[1].endMs); assertEquals(out[0].endMs, out[1].startMs)
    }
    @Test fun `a 30 percent holder splits but a 29 percent one does not`() {
        val turns = { b: Long -> listOf(t("a", 0, 1000 - b), t("b", 1000 - b, 1000)) }
        assertEquals(2, SpeakerAligner.alignSegments(listOf(TimedSegment("aaa bbb ccc ddd", 0, 1000)), turns(300)).size)
        assertEquals(1, SpeakerAligner.alignSegments(listOf(TimedSegment("aaa bbb ccc ddd", 0, 1000)), turns(299)).size)
    }
    @Test fun `a segment with no overlapping turn takes the nearest turn or none`() {
        assertEquals("a", SpeakerAligner.alignSegments(listOf(TimedSegment("later", 1500, 1800)), listOf(t("a", 0, 1000))).single().speaker)
        assertNull(SpeakerAligner.alignSegments(listOf(TimedSegment("alone", 0, 500)), emptyList()).single().speaker)
    }
    @Test fun `a zero length segment still gets a speaker`() {
        assertEquals("b", SpeakerAligner.alignSegments(listOf(TimedSegment("blip", 1500, 1500)), listOf(t("a", 0, 1000), t("b", 1000, 2000))).single().speaker)
    }
    @Test fun `segment pieces cut on punctuation with no spaces`() {
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment("今天天气很好。明天有雨", 0, 1000)), listOf(t("a", 0, 500), t("b", 500, 1000)))
        assertEquals(listOf("今天天气很好。", "明天有雨"), out.map { it.text })
    }
    @Test fun `unsorted segments come out in time order`() {
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment("second", 2000, 2500), TimedSegment("first", 0, 500)), listOf(t("a", 0, 1000), t("b", 2000, 3000)))
        assertEquals(listOf("first", "second"), out.map { it.text }); assertEquals(listOf<String?>("a", "b"), speakers(out))
    }

    // ---- turn mode ----
    @Test fun `turn chunks merge the same speaker under a second apart`() {
        val out = chunks(listOf(t("a", 0, 2000), t("a", 2900, 5000), t("a", 6500, 9000)))
        assertEquals(listOf(t("a", 0, 5150), t("a", 6350, 9150)), out)   // 900 ms merges, 1500 ms does not; then padded
    }
    @Test fun `turn chunks join a turn under a second to its nearer neighbour`() {
        val out = chunks(listOf(t("a", 0, 5000), t("b", 5100, 5900), t("a", 6000, 9000)), audioMs = 20_000)
        // the 800 ms b turn joins a (tie on the gap goes to the previous turn); the two a turns are then adjacent and merge
        assertEquals(listOf(t("a", 0, 9150)), out)
    }
    @Test fun `a short turn joins the nearer neighbour with that neighbour's speaker`() {
        val out = chunks(listOf(t("a", 0, 5000), t("b", 5800, 6000), t("c", 6100, 9000)))
        assertEquals(listOf(t("a", 0, 5150), t("c", 5650, 9150)), out)
    }
    @Test fun `a turn of exactly a second is kept, one of 999 ms joins its neighbour`() {
        assertEquals(listOf(t("a", 0, 5150), t("b", 5850, 7150), t("a", 7850, 11_150)), chunks(listOf(t("a", 0, 5000), t("b", 6000, 7000), t("a", 8000, 11_000))))
        // the 999 ms turn is 1000 ms from the previous turn and 1001 ms from the next: the previous wins and takes the speaker
        assertEquals(listOf(t("a", 0, 7149), t("a", 7850, 11_150)), chunks(listOf(t("a", 0, 5000), t("b", 6000, 6999), t("a", 8000, 11_000))))
    }
    @Test fun `a lone short turn stays`() {
        assertEquals(listOf(t("a", 850, 1500)), chunks(listOf(t("a", 1000, 1350))))
    }
    @Test fun `a turn over 30 seconds is cut into chunks that overlap by one second`() {
        val out = chunks(listOf(t("a", 10_000, 75_000)), audioMs = 80_000)
        // raw chunks: 10-40, 39-69, 68-75 seconds; then padded by 150 ms
        assertEquals(listOf(t("a", 9_850, 40_150), t("a", 38_850, 69_150), t("a", 67_850, 75_150)), out)
        assertTrue(out.all { it.endMs - it.startMs <= 30_300 })
    }
    @Test fun `a turn of exactly 30 seconds is one chunk`() {
        assertEquals(1, chunks(listOf(t("a", 0, 30_000))).size)
        assertEquals(2, chunks(listOf(t("a", 0, 30_001))).size)
    }
    @Test fun `padding stays within the audio`() {
        val out = chunks(listOf(t("a", 50, 5000), t("b", 6000, 9990)), audioMs = 10_000)
        assertEquals(0L, out.first().startMs); assertEquals(10_000L, out.last().endMs)
        assertEquals(10_000L + 150, chunks(listOf(t("a", 0, 10_000))).single().endMs)   // no audio length given
    }
    @Test fun `turn chunks sort unsorted turns and drop empty ones`() {
        val out = chunks(listOf(t("b", 5000, 9000), t("a", 0, 4000), t("z", 7000, 7000)))
        assertEquals(listOf("a", "b"), out.map { it.speaker })
    }
    @Test fun `turn words carry the chunk speaker and build one segment per speaker run`() {
        val words = SpeakerAligner.turnWords(listOf(t("b", 5000, 9000) to " reply ", t("a", 0, 4000) to "hello there", t("a", 4000, 4500) to "  "))
        assertEquals(listOf("hello there", "reply"), words.map { it.text })
        val built = SpeakerSegments.build(words)
        assertEquals(listOf("A", "B"), built.segments.map { it.key }); assertEquals(listOf("a", "b"), built.speakers.map { it.sourceId })
    }

    // ---- parts on the meeting clock ----
    @Test fun `part start is zero then thirty seconds a part minus the overlap`() {
        assertEquals(0L, SpeakerAligner.partStartMs(0)); assertEquals(29_000L, SpeakerAligner.partStartMs(1)); assertEquals(59_000L, SpeakerAligner.partStartMs(2))
        assertThrows(IllegalArgumentException::class.java) { SpeakerAligner.partStartMs(-1) }
    }
    @Test fun `part zero keeps every word`() {
        val out = SpeakerAligner.placePart(0, listOf(w("a", 0, 100), w("b", 29_500, 30_500)))
        assertEquals(listOf(0L, 29_500L), out.map { it.startMs })
    }
    @Test fun `a later part drops words whose midpoint is before its boundary and shifts the rest`() {
        // Part 1 starts at 29 s; boundary 30 s. Relative 0-1000 s is meeting 29.0-30.0 s: midpoint 29.5 s, dropped.
        val out = SpeakerAligner.placePart(1, listOf(w("dup", 0, 1000), w("edge", 500, 1500), w("keep", 1200, 2000), w("on", 1000, 1000)))
        assertEquals(listOf("edge", "keep", "on"), out.map { it.text })   // edge: midpoint exactly 30 s stays; on: 30 s stays
        assertEquals(listOf(29_500L, 30_200L, 30_000L), out.map { it.startMs })
        assertEquals(listOf(30_500L, 31_000L, 30_000L), out.map { it.endMs })
    }
    @Test fun `the boundary scales with the part index`() {
        val out = SpeakerAligner.placePart(2, listOf(w("drop", 0, 1500), w("keep", 1000, 2200)))   // meeting 59.0-60.5 and 60.0-61.2
        assertEquals(listOf("keep"), out.map { it.text })   // first midpoint 59.75 s is before 60 s
    }

    // ---- segments ----
    @Test fun `ids become A B C in order of first appearance and talk time sums`() {
        val words = listOf(w("x", 0, 500, "zed"), w("y", 600, 1000, "amy"), w("z", 1100, 1300, "zed"))
        val built = SpeakerSegments.build(words)
        assertEquals(listOf("A", "B"), built.speakers.map { it.key }); assertEquals(listOf("zed", "amy"), built.speakers.map { it.sourceId })
        assertEquals(listOf(700L, 400L), built.speakers.map { it.talkMs })
        assertEquals(listOf("A", "B", "A"), built.segments.map { it.key })
    }
    @Test fun `keys run past Z to AA`() {
        assertEquals("Z", SpeakerSegments.key(25)); assertEquals("AA", SpeakerSegments.key(26)); assertEquals("AF", SpeakerSegments.key(31))
        assertThrows(IllegalArgumentException::class.java) { SpeakerSegments.key(52) }
    }
    @Test fun `speakers past the 32nd share the OTHERS key and no real speaker absorbs their time`() {
        val words = (0 until 40).map { w("w$it", it * 100L, it * 100L + 50, "s$it") }
        val built = SpeakerSegments.build(words)
        assertEquals(33, built.speakers.size)
        assertEquals("AF", built.speakers[31].key); assertEquals("s31", built.speakers[31].sourceId); assertEquals(50L, built.speakers[31].talkMs)
        assertEquals(SpeakerSegments.OTHERS, built.speakers.last().key); assertEquals(8 * 50L, built.speakers.last().talkMs)
        assertEquals(listOf("AF", SpeakerSegments.OTHERS), built.segments.takeLast(2).map { it.key })
        assertTrue(SpeakerSegments.KEY.matches("OTHERS")); assertFalse(SpeakerSegments.KEY.matches("OTHER")); assertFalse(SpeakerSegments.KEY.matches("a"))
    }
    @Test fun `a pause of 20 seconds starts a new segment but 19999 ms does not`() {
        val a = SpeakerSegments.build(listOf(w("one", 0, 500, "s"), w("two", 500 + SpeakerSegments.PAUSE_MS - 1, 30_000, "s")))
        val b = SpeakerSegments.build(listOf(w("one", 0, 500, "s"), w("two", 500 + SpeakerSegments.PAUSE_MS, 30_000, "s")))
        assertEquals(1, a.segments.size); assertEquals(2, b.segments.size)
        assertEquals(listOf("A", "A"), b.segments.map { it.key })
    }
    @Test fun `a segment is cut past 180 seconds`() {
        val words = (0 until 40).map { w("w$it", it * 5000L, it * 5000L + 4000, "s") }   // 1 s apart; w35 ends at 179 s, w36 at 184 s
        val segments = SpeakerSegments.build(words).segments
        assertEquals(2, segments.size); assertEquals(36, segments[0].text.split(" ").size)   // w0..w35
        assertTrue(segments[0].endMs - segments[0].startMs <= SpeakerSegments.MAX_SEGMENT_MS)
    }
    @Test fun `a segment is cut past 3000 characters but one long item is kept whole`() {
        val words = (0 until 60).map { w("x".repeat(99), it * 100L, it * 100L + 90, "s") }
        val built = SpeakerSegments.build(words).segments
        assertTrue(built.all { it.text.length <= SpeakerSegments.MAX_SEGMENT_CHARS }); assertEquals(2, built.size); assertEquals(30, built[0].text.split(" ").size)
        assertEquals(1, SpeakerSegments.build(listOf(w("y".repeat(3500), 0, 9000, "s"))).segments.size)
    }
    @Test fun `a word with no speaker takes the previous one's and leading ones the first known`() {
        val built = SpeakerSegments.build(listOf(w("a", 0, 100), w("b", 100, 200, "x"), w("c", 200, 300), w("d", 300, 400, "y")))
        assertEquals(listOf("A", "B"), built.segments.map { it.key }); assertEquals("a b c", built.segments[0].text)
    }
    @Test fun `words join without spaces next to CJK text and before punctuation`() {
        val built = SpeakerSegments.build(listOf(w("今天", 0, 100, "s"), w("很好", 100, 200, "s"), w("ok", 200, 300, "s"), w(",", 300, 400, "s"), w("fine", 400, 500, "s")))
        assertEquals("今天很好ok, fine", built.segments.single().text)
    }

    // ---- 2 hour input ----
    @Test fun `alignment of 18000 words against 20000 turns stays near linear`() {
        val words = (0 until 18_000).map { w("w$it.", it * 400L, it * 400L + 300) }
        val turns = (0 until 20_000).map { t("s${it % 4}", it * 360L, it * 360L + 360) }
        val work = SpeakerAligner.Work()
        var out = emptyList<TimedWord>()
        val ms = timed { out = SpeakerAligner.align(words, turns, work) }
        assertEquals(18_000, out.size); assertNotNull(out.last().speaker)
        assertNearLinear(work, 20_000, ms)
    }
    @Test fun `turn chunks of 20000 turns finish in well under a second`() {
        val turns = (0 until 20_000).map { t("s${(it / 10) % 3}", it * 1_000L, it * 1_000L + if (it % 5 == 0) 200 else 900) }   // runs of ten merge
        val start = System.nanoTime()
        val out = chunks(turns, audioMs = 20_100_000)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(out.isNotEmpty()); assertTrue("took $ms ms", ms < 1_000)
    }

    // ---- hostile and out of range times ----
    @Test fun `a turn ending at Long MAX_VALUE or at 1e12 finishes fast with bounded chunks`() {
        listOf(Long.MAX_VALUE, 1_000_000_000_000L).forEach { end ->
            val start = System.nanoTime()
            val out = chunks(listOf(t("a", 0, end)))
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("took $ms ms", ms < 1_000)
            assertTrue("${out.size} chunks", out.size <= MeetingValidator.MAX_MS / 29_000 + 2)
            assertEquals(MeetingValidator.MAX_MS, out.last().endMs); assertTrue(out.all { it.startMs >= 0 && it.endMs - it.startMs <= 30_300 })
        }
        assertEquals(MeetingValidator.MAX_MS, chunks(listOf(t("a", Long.MIN_VALUE, Long.MAX_VALUE))).last().endMs)
    }
    @Test fun `the audio length caps turn chunks`() {
        val out = chunks(listOf(t("a", 0, Long.MAX_VALUE)), audioMs = 100_000)
        assertEquals(100_000L, out.last().endMs); assertEquals(4, out.size)
        assertTrue(chunks(listOf(t("a", 200_000, 300_000)), audioMs = 100_000).isEmpty())   // wholly past the audio
    }
    @Test fun `negative and enormous times are clamped on words, turns and segments`() {
        val out = SpeakerAligner.align(listOf(w("neg", -40, 100), w("huge", Long.MAX_VALUE - 5, Long.MAX_VALUE), w("flip", 500, Long.MIN_VALUE)), listOf(t("a", -1000, 1000)))
        assertEquals(listOf("neg", "flip", "huge"), out.map { it.text })
        assertEquals(0L, out[0].startMs); assertEquals(500L, out[1].endMs)   // ends before it starts: zero length
        assertEquals(MeetingValidator.MAX_MS, out[2].startMs); assertEquals(MeetingValidator.MAX_MS, out[2].endMs)
        assertTrue(out.all { it.startMs >= 0 && it.endMs <= MeetingValidator.MAX_MS })
        val seg = SpeakerAligner.alignSegments(listOf(TimedSegment("late", Long.MAX_VALUE - 1, Long.MAX_VALUE), TimedSegment("neg", -9, 50)), listOf(t("a", 0, 1000)))
        assertTrue(seg.all { it.startMs in 0..MeetingValidator.MAX_MS && it.endMs in it.startMs..MeetingValidator.MAX_MS })
        assertEquals("a", seg.first { it.text == "neg" }.speaker)
    }
    @Test fun `the sweep gives the same speakers as asking word by word`() {
        // Times on a coarse grid so that ties, touching edges, nested turns, duplicates and zero length words are all common.
        val random = java.util.Random(11)
        repeat(400) { round ->
            val grid = if (round % 2 == 0) 100L else 7L
            val span = 30
            val turns = (0 until 1 + random.nextInt(25)).map {
                val s0 = random.nextInt(span) * grid; SpeakerTurn("s${random.nextInt(4)}", s0, s0 + random.nextInt(span) * grid)
            }.filter { it.endMs > it.startMs }.sortedWith(compareBy({ it.startMs }, { it.endMs }))
            val words = (0 until 1 + random.nextInt(60)).map {
                val s0 = random.nextInt(span + 12) * grid; w("w$it", s0, s0 + (if (random.nextInt(4) == 0) 0 else random.nextInt(6) * grid))
            }.sortedWith(compareBy({ it.startMs }, { it.endMs }))
            if (turns.isEmpty()) return@repeat
            val fast = SpeakerAligner.pickAll(words, turns)
            val slow = arrayOfNulls<String>(words.size)
            for (i in words.indices) slow[i] = SpeakerAligner.pick(words[i], turns, if (i > 0) slow[i - 1] else null)
            assertArrayEquals("round $round turns=$turns words=$words", slow, fast)
        }
    }
    @Test fun `20000 overlapping long turns against 18000 words stay fast`() {
        val words = (0 until 18_000).map { w("w$it.", it * 400L, it * 400L + 300) }
        val turns = (0 until 20_000).map { t("s${it % 4}", it * 300L, 7_200_000) }   // every turn runs to the end: all of them overlap each word
        val work = SpeakerAligner.Work()
        var out = emptyList<TimedWord>()
        val ms = timed { out = SpeakerAligner.align(words, turns, work) }
        assertEquals(18_000, out.size); assertNearLinear(work, 20_000, ms)
        assertEquals("s0", out[0].speaker)   // the earliest covering turn wins each word
    }

    // ---- survivors found by the audit ----
    @Test fun `a short turn equidistant from both neighbours joins the previous one`() {
        val out = chunks(listOf(t("a", 0, 5000), t("b", 5100, 5300), t("c", 5400, 9000)))
        assertEquals(listOf(t("a", 0, 5450), t("c", 5250, 9150)), out)   // not c: the tie goes to the previous turn
    }
    @Test fun `the joiner counts toward the 3000 character limit`() {
        val over = SpeakerSegments.build(listOf(w("x".repeat(1500), 0, 100, "s"), w("y".repeat(1500), 100, 200, "s"))).segments   // 1500 + 1 + 1500 = 3001
        assertEquals(2, over.size)
        val exact = SpeakerSegments.build(listOf(w("x".repeat(1499), 0, 100, "s"), w("y".repeat(1500), 100, 200, "s"))).segments  // 1499 + 1 + 1500 = 3000
        assertEquals(1, exact.size); assertEquals(3000, exact.single().text.length)
    }

    // ---- delta audit ----
    @Test fun `2000 overlapping full length turns are refused, not planned`() {
        val turns = (0 until 2_000).map { t(if (it % 2 == 0) "a" else "b", 0, Long.MAX_VALUE) }
        val start = System.nanoTime()
        val plan = SpeakerAligner.turnChunks(turns)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(plan is TurnChunking.Refused); assertTrue("took $ms ms", ms < 500)
        plan as TurnChunking.Refused
        assertTrue(plan.plannedMs > plan.budgetMs); assertEquals(2 * MeetingValidator.MAX_MS, plan.budgetMs)
        // the budget follows the audio length
        assertTrue(SpeakerAligner.turnChunks(listOf(t("a", 0, 60_000), t("b", 0, 60_000), t("a", 0, 60_000)), audioMs = 60_000) is TurnChunking.Refused)
    }
    @Test fun `overlapping turns of one speaker merge and stay planned`() {
        val plan = SpeakerAligner.turnChunks((0 until 2_000).map { t("a", 0, Long.MAX_VALUE) })
        assertTrue(plan is TurnChunking.Ready); assertTrue((plan as TurnChunking.Ready).chunks.size <= 1_000)
    }
    @Test fun `a real hour with a turn every 1_8 seconds is planned`() {
        val turns = (0 until 2_000).map { t("s${it % 3}", it * 1_800L, it * 1_800L + 1_600) }   // 3600 s, no overlap
        assertEquals(2_000, chunks(turns, audioMs = 3_600_000).size)
    }
    @Test fun `a busy hour of 2000 turns with short interjections is planned and each interjection goes to the speaker before it`() {
        // a speaker holds 1.7 s, then another cuts in for 700 ms: the interjection joins the turn before it (100 ms gap, against 1.1 s to the next)
        val turns = (0 until 2_000).map { i -> if (i % 4 == 3) t("b", i * 1_800L, i * 1_800L + 700) else t("a${i % 4}", i * 1_800L, i * 1_800L + 1_700) }
        val plan = SpeakerAligner.turnChunks(turns, audioMs = 3_600_000)
        assertTrue(plan is TurnChunking.Ready)
        val out = (plan as TurnChunking.Ready).chunks
        assertEquals("1,500 real turns, no chunk of its own for the 500 interjections", 1_500, out.size)
        assertTrue("no interjection kept its own label", out.none { it.speaker == "b" })
        // turn 3 is b (5400 to 6100): a2's chunk (3600 to 5300) now runs to 6100, and a0 (7200 on) is untouched
        assertEquals(t("a2", 3_450, 6_250), out[2]); assertEquals(t("a0", 7_050, 9_050), out[3])
        assertTrue(out.all { it.endMs - it.startMs <= 30_300 })
    }
    @Test fun `twenty back to back 700 ms turns from four speakers after a long turn keep their speakers`() {
        // before the fix every one of them became part of the long turn "x" (16 s labelled x)
        val turns = listOf(t("x", 0, 5_000)) + (0 until 20).map { t("s${it % 4}", 5_000L + it * 700, 5_000L + (it + 1) * 700) }
        val out = chunks(turns, audioMs = 60_000)
        assertEquals(listOf("x") + (1 until 20).map { "s${it % 4}" }, out.map { it.speaker })
        assertEquals("x takes in only the first short turn (s0, 700 ms)", t("x", 0, 5_850), out[0])
        assertEquals(t("s1", 5_550, 6_550), out[1])
    }
    @Test fun `twenty short turns from four speakers with no long neighbour each stay a chunk of their own`() {
        val turns = (0 until 20).map { t("s${it % 4}", it * 700L, (it + 1) * 700L) }
        assertEquals((0 until 20).map { "s${it % 4}" }, chunks(turns, audioMs = 20_000).map { it.speaker })
    }
    @Test fun `a chunk takes in at most one second of other speakers, the next short turn goes to the next real turn`() {
        val out = chunks(listOf(t("x", 0, 5_000), t("y", 5_000, 5_900), t("z", 5_900, 6_800), t("w", 6_800, 12_000)), audioMs = 20_000)
        assertEquals(listOf(t("x", 0, 6_050), t("w", 5_750, 12_150)), out)   // y joined x, z joined w
        // y (600 ms) joins x; z (600 ms) would take x past 1 s, so z goes to w even though w is 2.8 s away and x is next to it
        val tight = chunks(listOf(t("x", 0, 5_000), t("y", 5_000, 5_600), t("z", 5_600, 6_200), t("w", 9_000, 14_000)), audioMs = 20_000)
        assertEquals(listOf(t("x", 0, 5_750), t("w", 5_450, 14_150)), tight)
    }
    @Test fun `same speaker turns do not merge past the absorb cap, so no chunk holds more than a second of other speakers`() {
        // A (1.2 s), then six interjections of 0.9 s by b, c, d, each followed by A again: before the fix this became ONE A chunk holding 5.4 s of others
        val others = mutableListOf<SpeakerTurn>(); val turns = mutableListOf<SpeakerTurn>(); var at = 0L
        for (k in 0 until 6) {
            turns += t("A", at, at + 1_200); at += 1_200
            val other = t(listOf("b", "c", "d")[k % 3], at, at + 900); others += other; turns += other; at += 900
        }
        turns += t("A", at, at + 1_200)
        val out = chunks(turns, audioMs = at + 5_000)
        assertTrue("${out.size} chunks", out.size > 1)
        for (chunk in out) {
            // chunks are padded by 150 ms on each side, so look at the unpadded span
            val inside = others.filter { it.startMs >= chunk.startMs + 150 && it.endMs <= chunk.endMs - 150 }.sumOf { it.endMs - it.startMs }
            assertTrue("$chunk holds ${inside} ms of other speakers", inside <= SpeakerAligner.MAX_ABSORBED_MS)
        }
    }
    @Test fun `a short turn does not join a short turn`() {
        assertEquals(listOf("a", "b"), chunks(listOf(t("a", 0, 500), t("b", 500, 900)), audioMs = 5_000).map { it.speaker })
    }
    @Test fun `a turn every 1_5 seconds for an hour is planned, every second is refused by the request count`() {
        val lively = (0 until 2_400).map { t(if (it % 2 == 0) "a" else "b", it * 1_500L, it * 1_500L + 1_400) }
        assertTrue(SpeakerAligner.turnChunks(lively, audioMs = 3_600_000) is TurnChunking.Ready)
        val relentless = (0 until 3_600).map { t(if (it % 2 == 0) "a" else "b", it * 1_000L, it * 1_000L + 1_000) }
        val plan = SpeakerAligner.turnChunks(relentless, audioMs = 3_600_000)
        assertTrue(plan is TurnChunking.Refused)
    }
    @Test fun `a turn every 1 second for 8 hours is refused by the request count, not just the audio`() {
        // 28,800 back to back 1 s turns fill 8 hours: padded audio stays under the budget, but that is 28,800 requests.
        val turns = (0 until 28_800).map { t(if (it % 2 == 0) "a" else "b", it * 1_000L, it * 1_000L + 1_000) }
        val start = System.nanoTime()
        val plan = SpeakerAligner.turnChunks(turns)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue(plan is TurnChunking.Refused); assertTrue("took $ms ms", ms < 5_000)
        plan as TurnChunking.Refused
        assertTrue(plan.plannedMs <= plan.budgetMs); assertTrue(plan.plannedChunks > plan.chunkCap)
        assertEquals(MeetingValidator.MAX_MS / 1_500 + 100, plan.chunkCap)
        // a refusal is the caller's cue to transcribe without speakers; it carries no chunks
        assertTrue(SpeakerAligner.turnChunks(turns.take(1_000), audioMs = 3_600_000) is TurnChunking.Ready)
    }
    @Test fun `padding counts toward the audio budget`() {
        // 100 chunks of 1 s each is 100 s of speech, 130 s with padding: one turn of 1 s repeated 70 times over 100 s of audio is 91 s, under
        // a 200 s budget; 700 times (all overlapping, alternating speakers) is far over it.
        assertTrue(SpeakerAligner.turnChunks((0 until 70).map { t(if (it % 2 == 0) "a" else "b", 0, 1_000) }, audioMs = 100_000) is TurnChunking.Ready)
        assertTrue(SpeakerAligner.turnChunks((0 until 700).map { t(if (it % 2 == 0) "a" else "b", 0, 1_000) }, audioMs = 100_000) is TurnChunking.Refused)
    }
    @Test fun `the plan is capped at twice the audio, counting the cut overlaps`() {
        fun plan(len: Long, count: Int) = SpeakerAligner.turnChunks((0 until count).map { t(if (it % 2 == 0) "a" else "b", 0, len) }, audioMs = 100_000)
        // 100 s cut at 30 s needs 4 chunks: 100 s + 3 s of overlap + 4 x 0.3 s of padding = 104.2 s for one turn, 208.4 s for two against 200 s.
        assertTrue(plan(100_000, 1) is TurnChunking.Ready)
        assertEquals(208_400L, (plan(100_000, 2) as TurnChunking.Refused).plannedMs)
        assertEquals(200_000L, (plan(100_000, 2) as TurnChunking.Refused).budgetMs)
        assertTrue(plan(90_000, 2) is TurnChunking.Ready)   // 2 x 94.2 s
    }
    @Test fun `a long text with 20000 windows cuts in one pass`() {
        val text = "word ".repeat(20_000).trim()   // about 100,000 characters
        val turns = (0 until 20_000).map { t(if (it % 2 == 0) "a" else "b", it * 5L, it * 5L + 5) }
        val start = System.nanoTime()
        val out = SpeakerAligner.alignSegments(listOf(TimedSegment(text, 0, 100_000)), turns)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertEquals(20_000, out.size); assertEquals(text.replace(" ", ""), out.joinToString("") { it.text }.replace(" ", ""))
        assertTrue("took $ms ms", ms < 1_000)
    }
    @Test fun `break points are found once and the nearest wins, the lower on a tie`() {
        val breaks = SpeakerAligner.breakPoints("ab cd,ef gh")
        assertArrayEquals(intArrayOf(2, 3, 6, 8, 9), breaks)   // before and after each space, after the comma
        assertEquals(3, SpeakerAligner.nearestBreak(breaks, 4)); assertEquals(6, SpeakerAligner.nearestBreak(breaks, 7))   // 7 is 1 from 6 and 1 from 8: the lower
        assertEquals(2, SpeakerAligner.nearestBreak(breaks, 0)); assertEquals(9, SpeakerAligner.nearestBreak(breaks, 50)); assertEquals(5, SpeakerAligner.nearestBreak(IntArray(0), 5))
    }

    // ---- hostile probes: deterministic step counts, with a loose clock only as a backstop ----
    /**
     * The assertion that matters is on [SpeakerAligner.Work.steps], which a starved machine cannot change: at most [STEPS_PER_NLOGN] times
     * n log2 n, where n is the larger of the word (or segment) count and the turn count. Every read of the turns is counted, index build included; the indexed code takes about half of that;
     * a scan over the turns that span or start inside each word took 200 to 800 million steps on these inputs.
     */
    private val STEPS_PER_NLOGN = 24L
    /** A backstop only, large enough for the slowest CI runner. It cannot tell good code from bad, the step count does. */
    private val BACKSTOP_MS = 10_000
    private fun timed(block: () -> Unit): Long { val start = System.nanoTime(); block(); return (System.nanoTime() - start) / 1_000_000 }
    private val DAY8 = MeetingValidator.MAX_MS
    private fun spread(count: Int, speakers: Int = 4) = (0 until count).map { t("s${it % speakers}", it * (DAY8 / count), it * (DAY8 / count) + 1_000) }
    private fun budget(n: Int) = STEPS_PER_NLOGN * n * (32 - Integer.numberOfLeadingZeros(n))
    private fun assertNearLinear(work: SpeakerAligner.Work, n: Int, ms: Long) {
        assertTrue("took only ${work.steps} steps for $n items: the turns were read without being counted", work.steps >= n)
        assertTrue("took ${work.steps} steps, the limit is ${budget(n)}", work.steps <= budget(n))
        assertTrue("took $ms ms", ms < BACKSTOP_MS)
    }

    @Test fun `probe 1 20000 words spanning 8 hours against 20000 turns`() {
        val words = (0 until 20_000).map { w("w$it", it.toLong(), DAY8) }
        var out = emptyList<TimedWord>(); val work = SpeakerAligner.Work()
        val ms = timed { out = SpeakerAligner.align(words, spread(20_000), work) }
        assertEquals(20_000, out.size); assertNearLinear(work, 20_000, ms)
    }
    @Test fun `probe 2 one 8 hour turn, 20000 turns and 20000 segments`() {
        val turns = listOf(t("long", 0, DAY8)) + spread(20_000)
        val segments = (0 until 20_000).map { TimedSegment("seg $it text", it * (DAY8 / 20_000), it * (DAY8 / 20_000) + 800) }
        var out = emptyList<TimedWord>(); val work = SpeakerAligner.Work()
        val ms = timed { out = SpeakerAligner.alignSegments(segments, turns, work) }
        assertTrue(out.size >= 20_000);   // each segment overlaps the long turn and its own short one, so most split in two
        assertNearLinear(work, 20_001, ms)
    }
    @Test fun `probe 3 20000 zero length segments past 8 hours`() {
        val segments = (0 until 20_000).map { TimedSegment("late $it", DAY8 + 5 + it, DAY8 + 5 + it) }
        var out = emptyList<TimedWord>(); val work = SpeakerAligner.Work()
        val ms = timed { out = SpeakerAligner.alignSegments(segments, spread(20_000), work) }
        assertEquals(20_000, out.size); assertNearLinear(work, 20_000, ms)
        assertTrue(out.all { it.startMs == DAY8 && it.speaker != null })
    }
    @Test fun `probe 4 the step count grows near linearly, not with the square`() {
        fun steps(n: Int): Long {
            val work = SpeakerAligner.Work()
            SpeakerAligner.align((0 until n).map { w("w$it", it.toLong(), DAY8) }, spread(n), work)
            return work.steps
        }
        val small = steps(5_000); val large = steps(20_000)
        // 4 times the input: n log n grows about 4.6 times; a quadratic scan grows 16 times.
        assertTrue("took $small steps", small > 0)
        assertTrue("grew ${large.toDouble() / small} times for 4 times the input", large < 6 * small)
    }
    @Test fun `probe 6 the turn merge step reads each turn a constant number of times`() {
        fun steps(n: Int): Long {
            val work = SpeakerAligner.Work()
            // short interjections (700 ms) and same speaker neighbours, so every branch of the merge pass runs
            val turns = (0 until n).map { i -> val at = i * (DAY8 / n); if (i % 3 == 2) t("b", at, at + 700) else t("a${i % 2}", at, at + 1_200) }
            SpeakerAligner.turnChunks(turns, null, work)
            return work.steps
        }
        val small = steps(5_000); val large = steps(20_000)
        assertTrue("took $large steps for 20,000 turns: the turns were read without being counted", large >= 20_000)
        assertTrue("took $large steps for 20,000 turns", large <= 12L * 20_000)
        assertTrue("grew ${large.toDouble() / small} times for 4 times the input", large < 5 * small)
    }
    @Test fun `probe 5 segment steps grow near linearly, not with the square`() {
        fun steps(n: Int): Long {
            val work = SpeakerAligner.Work()
            val segments = (0 until n).map { TimedSegment("seg $it text", it * (DAY8 / n), it * (DAY8 / n) + 800) }
            SpeakerAligner.alignSegments(segments, listOf(t("long", 0, DAY8)) + spread(n), work)
            return work.steps
        }
        val small = steps(5_000); val large = steps(20_000)
        assertTrue("took $small steps", small > 0)
        assertTrue("grew ${large.toDouble() / small} times for 4 times the input", large < 6 * small)
    }
    @Test fun `the range maximum table agrees with a scan, earliest on a tie`() {
        val random = java.util.Random(3)
        repeat(100) {
            val v = LongArray(1 + random.nextInt(60)) { random.nextInt(8).toLong() }
            val table = SpeakerAligner.ArgMax(SpeakerAligner.CountedLongs(v, null))
            repeat(40) {
                val l = random.nextInt(v.size); val r = l + 1 + random.nextInt(v.size - l)
                val expected = (l until r).maxWithOrNull(compareBy<Int>({ v[it] }, { -it }))!!
                assertEquals(expected, table.query(l, r))
            }
            val floor = random.nextInt(8).toLong(); val r = random.nextInt(v.size + 1)
            assertEquals((0 until r).filter { v[it] > floor }, table.above(r, floor))
        }
    }
    @Test fun `overlapping turns found by the index match a scan`() {
        val random = java.util.Random(9)
        repeat(200) {
            val turns = (0 until 1 + random.nextInt(30)).map { val a = random.nextInt(50) * 10L; SpeakerTurn("s", a, a + 1 + random.nextInt(40) * 10L) }
                .sortedWith(compareBy({ it.startMs }, { it.endMs }))
            val index = SpeakerAligner.TurnIndex(turns)
            repeat(20) {
                val a = random.nextInt(55) * 10L; val b = a + 1 + random.nextInt(30) * 10L
                assertEquals(turns.indices.filter { turns[it].startMs < b && turns[it].endMs > a }, index.overlapping(a, b))
            }
        }
    }
}
