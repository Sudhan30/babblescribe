package dev.sudharsana.babbleflow

/**
 * The outcome of planning turn mode: the chunks to transcribe, or a refusal when the plan would be far larger than the audio (by padded
 * audio, or by request count). On [Refused] nothing was built and the caller falls back to transcribing without speakers.
 */
sealed interface TurnChunking {
    class Ready(val chunks: List<SpeakerTurn>) : TurnChunking
    class Refused(val plannedMs: Long, val budgetMs: Long, val plannedChunks: Long, val chunkCap: Long) : TurnChunking
}

/**
 * Puts speakers on recognised text (ADR-011 section 3, "Alignment"). Pure: no clock, no I/O, never throws on odd input (unsorted,
 * zero length, overlapping or empty). Not wired into any flow yet.
 *
 * Four modes: [align] (word times), [alignSegments] (segment times only), [turnChunks] with [turnWords] (no times at all), and the part
 * helpers [partStartMs] and [placePart] that put 30 s Studio parts on the meeting clock.
 */
object SpeakerAligner {
    /** A word with no overlap takes the nearest turn when it lies within this distance. */
    const val NEAREST_TURN_MS = 1_000L
    /**
     * An island is absorbed by the speaker on both sides when it lasts under [ISLAND_MS], or when it has at most [ISLAND_WORDS] words and
     * lasts under [ISLAND_WORDS_MS]. A two word island of several seconds is a real interjection and is kept.
     */
    const val ISLAND_WORDS = 2
    const val ISLAND_MS = 600L
    const val ISLAND_WORDS_MS = 1_500L
    /** One speaker holding at least this share of a sentence's spoken time takes the whole sentence. */
    const val SNAP_SHARE = 0.8
    /** In segment mode a speaker holding at least this share of a segment's time gets a piece of it. */
    const val SPLIT_SHARE = 0.3
    const val PART_MS = 30_000L
    const val PART_OVERLAP_MS = 1_000L
    const val MERGE_GAP_MS = 1_000L
    const val MIN_TURN_MS = 1_000L
    const val MAX_TURN_MS = 30_000L
    const val PAD_MS = 150L
    /** The chunks of a turn plan may cover at most this many times the audio length. Real meetings use about 1.03; overlap floods use far more. */
    const val MAX_CHUNK_AUDIO_FACTOR = 2L
    /**
     * At most one chunk per this much audio, plus [CHUNK_SLACK]. A kept turn lasts at least [MIN_TURN_MS], so this only stops input where
     * every turn is about a second long: a lively meeting (a turn every 1.8 s) is planned, 2,500 requests to the hour at most.
     */
    const val MIN_MS_PER_CHUNK = 1_500L
    const val CHUNK_SLACK = 100L
    /** The most other speakers' time one chunk takes in when short turns join it; the label of those words is the chunk's. */
    const val MAX_ABSORBED_MS = 1_000L
    private const val TERMINATORS = ".?!…。！？｡।॥۔؟։‼⁇⁈⁉"
    private const val CLOSERS = "\"')]}”’»」』"
    private const val CLAUSE = ",;:、，；：،"

    /** The latest time any input is trusted to have: [audioMs] when given, never past the 8 hour store bound. Keeps loops and sums finite. */
    private fun limit(audioMs: Long?) = minOf(audioMs ?: MeetingValidator.MAX_MS, MeetingValidator.MAX_MS).coerceAtLeast(0L)

    /** Turns clamped to `[0, limit]`, empty and unnamed ones dropped, sorted by start then end. */
    private fun usableTurns(turns: List<SpeakerTurn>, max: Long = limit(null)) =
        turns.map { it.copy(startMs = it.startMs.coerceIn(0L, max), endMs = it.endMs.coerceIn(0L, max)) }
            .filter { it.endMs > it.startMs && it.speaker.isNotBlank() }.sortedWith(compareBy({ it.startMs }, { it.endMs }))

    /** Words clamped to `[0, limit]` (a word that ends before it starts has zero length), blank ones dropped, sorted by start then end. */
    private fun usableWords(words: List<TimedWord>, max: Long = limit(null)) = words.filter { it.text.isNotBlank() }.map {
        val start = it.startMs.coerceIn(0L, max)
        it.copy(startMs = start, endMs = maxOf(start, it.endMs.coerceIn(0L, max)))
    }.sortedWith(compareBy({ it.startMs }, { it.endMs }))

    // ---- words with times -------------------------------------------------------------------------------------------------

    /**
     * Returns [words] sorted by time, each with `speaker` set to the id of a turn in [turns] (null only when [turns] has no usable turn).
     * Blank words are dropped. Rules, in order: max overlap; nearest turn within [NEAREST_TURN_MS]; the previous word's speaker; island
     * smoothing; sentence snapping.
     */
    fun align(words: List<TimedWord>, turns: List<SpeakerTurn>): List<TimedWord> = align(words, turns, null)

    /**
     * A count of every read of the turns: through the turn list, and through each array the turn index keeps. With a [Work] given, the
     * turns reach the code only through counted accessors (a [CountedList], [CountedLongs] and [CountedInts]), so a scan anywhere, in the
     * index or beside it, adds to the count. Tests assert the count stays near linear, which no clock can do on a starved machine.
     * Production passes none and reads the plain list and arrays.
     */
    internal class Work { var steps = 0L }

    /** [base] with every read counted. */
    private class CountedList<T>(private val base: List<T>, private val work: Work) : AbstractList<T>() {
        override val size get() = base.size
        override fun get(index: Int): T { work.steps++; return base[index] }
    }
    internal class CountedLongs(private val a: LongArray, private val work: Work?) {
        val size get() = a.size
        operator fun get(i: Int): Long { if (work != null) work.steps++; return a[i] }
    }
    internal class CountedInts(private val a: IntArray, private val work: Work?) {
        val size get() = a.size
        operator fun get(i: Int): Int { if (work != null) work.steps++; return a[i] }
    }
    private fun <T> counted(list: List<T>, work: Work?): List<T> = if (work == null) list else CountedList(list, work)
    /** A list that can be changed, whose every read is counted. Handing out only this handle is what makes a rescan show up. */
    private class CountedMutableList<T>(private val base: MutableList<T>, private val work: Work) : AbstractMutableList<T>() {
        override val size get() = base.size
        override fun get(index: Int): T { work.steps++; return base[index] }
        override fun set(index: Int, element: T): T = base.set(index, element)
        override fun add(index: Int, element: T) = base.add(index, element)
        override fun removeAt(index: Int): T = base.removeAt(index)
    }
    private fun <T> countedMutable(list: MutableList<T>, work: Work?): MutableList<T> = if (work == null) list else CountedMutableList(list, work)

    internal fun align(words: List<TimedWord>, turns: List<SpeakerTurn>, work: Work?): List<TimedWord> {
        val ts = counted(usableTurns(turns), work)
        val ws = usableWords(words)
        if (ws.isEmpty()) return emptyList()
        val speakers = pickAll(ws, ts, work)
        if (speakers.none { it == null }) {
            smoothIslands(ws, speakers)
            snapSentences(ws, speakers)
        }
        return ws.mapIndexed { i, w -> w.copy(speaker = speakers[i]) }
    }

    private fun overlap(w: TimedWord, t: SpeakerTurn): Long =
        if (w.endMs == w.startMs) { if (w.startMs >= t.startMs && w.startMs < t.endMs) 1L else 0L }   // a zero length word counts as a point
        else maxOf(0L, minOf(w.endMs, t.endMs) - maxOf(w.startMs, t.startMs))

    private fun gap(w: TimedWord, t: SpeakerTurn): Long = when {
        w.endMs <= t.startMs -> t.startMs - w.endMs
        w.startMs >= t.endMs -> w.startMs - t.endMs
        else -> 0L
    }

    /**
     * [pick] for every word of [ws] through a [TurnIndex]: O((words + turns) log turns), with no scan over the turns that span or start
     * inside a word. **[ts] must be sorted** by start then end (what [usableTurns] returns); [ws] may be in any order. Same answers as
     * calling [pick] word by word; a test compares the two on random input.
     */
    internal fun pickAll(ws: List<TimedWord>, ts: List<SpeakerTurn>, work: Work? = null): Array<String?> {
        val out = arrayOfNulls<String>(ws.size)
        if (ts.isEmpty()) return out
        val index = TurnIndex(ts, work)
        for (i in ws.indices) out[i] = index.pick(ws[i], if (i > 0) out[i - 1] else null)
        return out
    }

    /** The earliest index of the largest value in any range `[l, r)`, by a sparse table: O(n log n) to build, O(1) per query. */
    internal class ArgMax(private val v: CountedLongs, work: Work? = null) {
        private val table: Array<CountedInts>
        init {
            val n = v.size
            val levels = if (n == 0) 0 else 32 - Integer.numberOfLeadingZeros(n)
            table = Array(levels) { CountedInts(IntArray(0), work) }
            if (n > 0) table[0] = CountedInts(IntArray(n) { it }, work)
            for (j in 1 until levels) {
                val half = 1 shl (j - 1)
                val level = IntArray(n - (1 shl j) + 1) { i -> val a = table[j - 1][i]; val b = table[j - 1][i + half]; if (v[b] > v[a]) b else a }
                table[j] = CountedInts(level, work)
            }
        }
        /** Requires `l < r`. On equal values the lower index wins: the left window's earliest is never after the right window's. */
        fun query(l: Int, r: Int): Int {
            val k = 31 - Integer.numberOfLeadingZeros(r - l)
            val a = table[k][l]; val b = table[k][r - (1 shl k)]
            return if (v[b] > v[a]) b else a
        }
        /** Every index in `[0, r)` whose value is above [floor], ascending, found without visiting the others: O(found). */
        fun above(r: Int, floor: Long): List<Int> {
            val found = ArrayList<Int>()
            val stack = ArrayDeque<Int>()
            if (r > 0) { stack.addLast(0); stack.addLast(r) }
            while (stack.isNotEmpty()) {
                val hi = stack.removeLast(); val lo = stack.removeLast()
                if (lo >= hi) continue
                val m = query(lo, hi)
                if (v[m] <= floor) continue
                found += m
                stack.addLast(lo); stack.addLast(m); stack.addLast(m + 1); stack.addLast(hi)
            }
            found.sort()
            return found
        }
    }

    /**
     * Turns sorted by start (then end), indexed for the questions alignment asks. With a running maximum of ends and binary searches, a
     * word's best turn is found without scanning the turns that merely span it: a turn that starts at or before the word and ends at or
     * after it covers it whole (the earliest wins). Otherwise the best partial overlap is one of: the largest end among turns that started
     * earlier; the longest turn that starts inside the word and ends inside it (a range maximum over turn lengths, because every turn
     * before the first one that ends past the word ends inside it); or that first turn that ends past the word (every later one overlaps
     * less). Otherwise the nearest turn is the one before (largest end) or the one after (first start).
     */
    internal class TurnIndex(val ts: List<SpeakerTurn>, private val work: Work? = null) {
        val n = ts.size
        private val starts = CountedLongs(LongArray(n) { ts[it].startMs }, work)
        private val ends = CountedLongs(LongArray(n) { ts[it].endMs }, work)
        private val lengths = CountedLongs(LongArray(n) { ts[it].endMs - ts[it].startMs }, work)
        private val latestEnd = CountedLongs(LongArray(n).also { var m = Long.MIN_VALUE; for (i in 0 until n) { m = maxOf(m, ends[i]); it[i] = m } }, work)
        private val longest = ArgMax(lengths, work)
        private val latest = ArgMax(ends, work)

        /** First index whose start is greater than [x] (or at least [x] when [orEqual]). */
        private fun firstStart(x: Long, orEqual: Boolean): Int {
            var lo = 0; var hi = n
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (if (orEqual) starts[mid] >= x else starts[mid] > x) hi = mid else lo = mid + 1 }
            return lo
        }
        /** First index whose running maximum end reaches [v] (exceeds it when [strict]): the first turn that itself ends that late. */
        private fun firstEnd(v: Long, strict: Boolean): Int {
            var lo = 0; var hi = n
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (if (strict) latestEnd[mid] > v else latestEnd[mid] >= v) hi = mid else lo = mid + 1 }
            return lo
        }
        /** The nearest turn within [NEAREST_TURN_MS] when nothing overlaps: the one before (largest end, earliest on a tie) or the first after [q]. */
        private fun nearest(w: TimedWord, p: Int, q: Int): Int {
            var bestGap = Long.MAX_VALUE; var bestIndex = -1
            if (p > 0) { bestGap = w.startMs - latestEnd[p - 1]; bestIndex = firstEnd(latestEnd[p - 1], false) }
            if (q < n && starts[q] - w.endMs < bestGap) { bestGap = starts[q] - w.endMs; bestIndex = q }
            return if (bestIndex >= 0 && bestGap <= NEAREST_TURN_MS) bestIndex else -1
        }

        /** The index of the turn [pick] would choose by overlap or nearness, or -1 when the word has neither. */
        fun indexOf(w: TimedWord): Int {
            val p = firstStart(w.startMs, false)   // turns [0, p) start at or before the word
            if (w.endMs == w.startMs) {   // a point: covered by the first turn that starts at or before it and ends after it
                val c = firstEnd(w.startMs, true)
                return if (c < p) c else nearest(w, p, p)
            }
            val c = firstEnd(w.endMs, false)
            if (c < p) return c
            val q = firstStart(w.endMs, true)   // turns [p, q) start inside the word
            var bestOverlap = 0L; var index = -1
            if (p > 0 && latestEnd[p - 1] > w.startMs) { bestOverlap = latestEnd[p - 1] - w.startMs; index = firstEnd(latestEnd[p - 1], false) }
            val past = firstEnd(w.endMs, true)   // the first turn that ends after the word; it starts inside it, or it would cover the word
            val inside = minOf(past, q)
            if (p < inside) { val m = longest.query(p, inside); if (lengths[m] > bestOverlap) { bestOverlap = lengths[m]; index = m } }
            if (past in p until q && w.endMs - starts[past] > bestOverlap) { bestOverlap = w.endMs - starts[past]; index = past }
            return if (index >= 0) index else nearest(w, p, q)
        }

        /** The speaker [pick] would choose for [w], given the speaker of the word before it. */
        fun pick(w: TimedWord, previous: String?): String? {
            val index = indexOf(w)
            return if (index >= 0) ts[index].speaker else previous ?: ts.first().speaker
        }

        /** The turns that overlap the span `[start, end]` (start before end), in index order: those starting before [end] that end after [start]. */
        fun overlapping(start: Long, end: Long): List<Int> = latest.above(firstStart(end, true), start)
    }

    internal fun pick(w: TimedWord, ts: List<SpeakerTurn>, previous: String?): String? {
        if (ts.isEmpty()) return null
        var best: SpeakerTurn? = null; var bestOverlap = 0L
        for (t in ts) { val o = overlap(w, t); if (o > bestOverlap) { best = t; bestOverlap = o } }   // strict: the earlier turn wins a tie
        if (best != null) return best.speaker
        var near: SpeakerTurn? = null; var nearGap = Long.MAX_VALUE
        for (t in ts) { val g = gap(w, t); if (g < nearGap) { near = t; nearGap = g } }
        if (near != null && nearGap <= NEAREST_TURN_MS) return near.speaker
        return previous ?: ts.first().speaker
    }

    private class Run(val from: Int, val to: Int, val speaker: String?)

    private fun runs(speakers: Array<String?>): List<Run> {
        val result = mutableListOf<Run>(); var from = 0
        for (i in 1..speakers.size) if (i == speakers.size || speakers[i] != speakers[from]) { result += Run(from, i, speakers[from]); from = i }
        return result
    }

    /** A run under [ISLAND_MS], or of at most [ISLAND_WORDS] words under [ISLAND_WORDS_MS], between two runs of one other speaker takes that speaker. One pass. */
    private fun smoothIslands(ws: List<TimedWord>, speakers: Array<String?>) {
        val rs = runs(speakers)
        for (r in 1 until rs.size - 1) {
            val before = rs[r - 1]; val run = rs[r]; val after = rs[r + 1]
            if (before.speaker != after.speaker) continue
            val duration = ws[run.to - 1].endMs - ws[run.from].startMs
            val short = duration < ISLAND_MS || (run.to - run.from <= ISLAND_WORDS && duration < ISLAND_WORDS_MS)
            if (short) for (i in run.from until run.to) speakers[i] = before.speaker
        }
    }

    private fun endsSentence(text: String): Boolean {
        val t = text.trimEnd().trimEnd { it in CLOSERS }
        return t.isNotEmpty() && t.last() in TERMINATORS
    }

    /**
     * A speaker change inside a sentence moves the whole sentence to the speaker holding [SNAP_SHARE] of its spoken time. A sentence is
     * the words up to and including one that ends with sentence punctuation; words after the last such mark, and a transcript with no
     * punctuation at all, are not snapped.
     */
    private fun snapSentences(ws: List<TimedWord>, speakers: Array<String?>) {
        var from = 0
        for (i in ws.indices) {
            if (!endsSentence(ws[i].text)) continue
            val range = from..i; from = i + 1
            if (range.map { speakers[it] }.distinct().size < 2) continue
            val time = HashMap<String, Long>(); val count = HashMap<String, Long>()
            for (k in range) {
                val s = speakers[k]!!
                time[s] = (time[s] ?: 0L) + maxOf(0L, ws[k].endMs - ws[k].startMs); count[s] = (count[s] ?: 0L) + 1
            }
            val spoken = time.values.sum()
            val weights = if (spoken > 0) time else count   // all zero length words: count words instead
            val total = weights.values.sum()
            val top = weights.maxByOrNull { it.value } ?: continue
            if (top.value.toDouble() >= SNAP_SHARE * total) for (k in range) speakers[k] = top.key
        }
    }

    // ---- segment times only -------------------------------------------------------------------------------------------------

    /**
     * Segment mode. A segment goes to the speaker whose turns overlap it most; when two or more speakers each hold at least [SPLIT_SHARE]
     * of its time, its text is split at the space or punctuation nearest each change's share of the characters. Each result piece is a
     * [TimedWord] whose times are the piece's share of the segment. With no turn, speakers are null.
     */
    fun alignSegments(segments: List<TimedSegment>, turns: List<SpeakerTurn>): List<TimedWord> = alignSegments(segments, turns, null)

    internal fun alignSegments(segments: List<TimedSegment>, turns: List<SpeakerTurn>, work: Work?): List<TimedWord> {
        val ts = counted(usableTurns(turns), work)
        val max = limit(null)
        val out = mutableListOf<TimedWord>()
        var previous: String? = null
        val clamped = segments.filter { it.text.isNotBlank() }.map {
            val start = it.startMs.coerceIn(0L, max); it.copy(startMs = start, endMs = maxOf(start, it.endMs.coerceIn(0L, max)))
        }
        val index = if (ts.isEmpty()) null else TurnIndex(ts, work)
        for (seg in clamped.sortedWith(compareBy({ it.startMs }, { it.endMs }))) {
            val end = seg.endMs; val text = seg.text.trim(); val d = end - seg.startMs
            val whole = TimedWord(text, seg.startMs, end)
            val windows = if (d > 0 && index != null) index.overlapping(seg.startMs, end).map { k ->
                val t = ts[k]; Triple(t.speaker, maxOf(seg.startMs, t.startMs), minOf(end, t.endMs))
            } else emptyList()
            val totals = LinkedHashMap<String, Long>()
            windows.forEach { (s, lo, hi) -> totals[s] = (totals[s] ?: 0L) + (hi - lo) }
            val qualifying = totals.filterValues { it.toDouble() >= SPLIT_SHARE * d }.keys
            if (qualifying.size < 2) {
                val speaker = totals.maxByOrNull { it.value }?.key ?: index?.pick(whole, previous)
                out += whole.copy(speaker = speaker); previous = speaker ?: previous
                continue
            }
            // Consecutive windows of the same qualifying speaker form one piece; the change falls midway between two pieces.
            class Piece(val speaker: String, val lo: Long, var hi: Long)
            val pieces = mutableListOf<Piece>()
            for ((s, lo, hi) in windows) {
                if (s !in qualifying) continue
                val last = pieces.lastOrNull()
                if (last != null && last.speaker == s) last.hi = maxOf(last.hi, hi) else pieces += Piece(s, lo, hi)
            }
            val breaks = breakPoints(text)   // one forward scan of the text for every cut of this segment
            val cuts = IntArray(pieces.size + 1); cuts[pieces.size] = text.length
            for (p in 1 until pieces.size) {
                val boundary = (pieces[p - 1].hi + pieces[p].lo) / 2
                val target = ((boundary - seg.startMs).toDouble() / d * text.length).toInt().coerceIn(0, text.length)
                cuts[p] = maxOf(cuts[p - 1], nearestBreak(breaks, target))
            }
            for (p in pieces.indices) {
                val piece = text.substring(cuts[p], cuts[p + 1]).trim()
                if (piece.isEmpty()) continue
                val from2 = seg.startMs + d * cuts[p] / text.length; val to2 = seg.startMs + d * cuts[p + 1] / text.length
                out += TimedWord(piece, from2, to2, pieces[p].speaker)
            }
            previous = pieces.last().speaker
        }
        return out
    }

    /** Every index where a cut leaves a space or clause or sentence punctuation at the break, ascending. One scan of [text]. */
    internal fun breakPoints(text: String): IntArray {
        var found = IntArray(16); var size = 0
        for (i in 1 until text.length) {
            if (text[i - 1].isWhitespace() || text[i].isWhitespace() || text[i - 1] in TERMINATORS || text[i - 1] in CLAUSE) {
                if (size == found.size) found = found.copyOf(size * 2)
                found[size++] = i
            }
        }
        return found.copyOf(size)
    }

    /** The break point nearest [target] (the lower one on a tie), or [target] itself when [breaks] is empty. Binary search. */
    internal fun nearestBreak(breaks: IntArray, target: Int): Int {
        if (breaks.isEmpty()) return target
        var lo = 0; var hi = breaks.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (breaks[mid] >= target) hi = mid else lo = mid + 1 }
        val after = breaks.getOrNull(lo); val before = breaks.getOrNull(lo - 1)
        return when { after == null -> before!!; before == null -> after; target - before <= after - target -> before; else -> after }
    }

    /** The break nearest [target]; see [breakPoints] and [nearestBreak]. Kept for callers with a single cut. */
    internal fun snapToBreak(text: String, target: Int): Int = nearestBreak(breakPoints(text), target)

    // ---- no times at all (turn mode) ----------------------------------------------------------------------------------------

    /**
     * The chunks to transcribe one by one when the speech steps cannot give times. A chunk is one speaker's turn, never a window that
     * spans speakers, because without word times nothing could say who said what inside it. Same speaker less than [MERGE_GAP_MS] apart
     * merge; a turn under [MIN_TURN_MS] joins its nearer neighbour (the previous one on a tie), taking that neighbour's speaker, but only a neighbour that is a real turn (at least [MIN_TURN_MS] on its own) and has not taken in more than [MAX_ABSORBED_MS] of other speakers' time, so a quick exchange of short turns stays separate chunks instead of being swallowed by the first speaker; a turn over
     * [MAX_TURN_MS] is cut into chunks of at most that length that overlap by [PART_OVERLAP_MS]; each chunk is padded by [PAD_MS] on both
     * sides, within 0 and [audioMs] when given. A lone short turn stays.
     *
     * Each chunk becomes a request, so the plan is bounded twice, and either bound makes nothing get built and [TurnChunking.Refused] come
     * back: the audio sent (the chunks, the overlap between cut parts, and the padding of every chunk) over [MAX_CHUNK_AUDIO_FACTOR]
     * times the audio length, as with many overlapping long turns; or more than one chunk per [MIN_MS_PER_CHUNK] of audio plus
     * [CHUNK_SLACK], as with a turn every 400 ms.
     */
    fun turnChunks(turns: List<SpeakerTurn>, audioMs: Long? = null): TurnChunking = turnChunks(turns, audioMs, null)

    internal fun turnChunks(turns: List<SpeakerTurn>, audioMs: Long?, work: Work?): TurnChunking {
        val max = limit(audioMs)
        // Every list the pass reads is a counted handle (see [Work]), so a scan back over any of them shows in the step count.
        val merged = countedMutable(mergeSameSpeaker(counted(usableTurns(turns, max), work)).toMutableList(), work)
        val kept = countedMutable(ArrayList<SpeakerTurn>(), work)
        /** For each kept turn, how much other speakers' time it has taken in. A turn that took in [MAX_ABSORBED_MS] takes in no more. */
        val absorbed = countedMutable(ArrayList<Long>(), work)
        fun keepTurn(t: SpeakerTurn, extra: Long) {
            val last = kept.lastOrNull()
            // Same speaker turns merge, but not when that would put more than [MAX_ABSORBED_MS] of other speakers' time into one chunk.
            if (last != null && last.speaker == t.speaker && t.startMs - last.endMs < MERGE_GAP_MS && absorbed[absorbed.lastIndex] + extra <= MAX_ABSORBED_MS) {
                kept[kept.lastIndex] = last.copy(endMs = maxOf(last.endMs, t.endMs)); absorbed[absorbed.lastIndex] = absorbed[absorbed.lastIndex] + extra
            } else { kept += t; absorbed += extra }
        }
        /** Whether kept turn [j] is a real turn of its own (at least [MIN_TURN_MS] without what it took in), so a short turn may join it. */
        fun canTake(j: Int, length: Long) = kept[j].let { it.endMs - it.startMs } - absorbed[j] >= MIN_TURN_MS && absorbed[j] + length <= MAX_ABSORBED_MS
        // One pass. A short turn joins the previous turn or the next one, whichever is nearer, only when that one is a real turn that has not
        // already taken in other speakers' time beyond [MAX_ABSORBED_MS]. Otherwise it stays a chunk of its own, so a quick exchange of short
        // turns keeps every speaker instead of being swallowed by whoever came first.
        var carry = 0L   // what the previous short turn added to the start of merged[i]
        for (i in merged.indices) {
            val cur = merged[i]; val extra = carry; carry = 0L
            val length = cur.endMs - cur.startMs
            if (length >= MIN_TURN_MS) { keepTurn(cur, extra); continue }
            val before = kept.lastOrNull(); val after = if (i + 1 < merged.size) merged[i + 1] else null
            val beforeOk = before != null && canTake(kept.lastIndex, length)
            val afterOk = after != null && after.endMs - after.startMs >= MIN_TURN_MS && length <= MAX_ABSORBED_MS
            when {
                beforeOk && (!afterOk || cur.startMs - before!!.endMs <= after!!.startMs - cur.endMs) -> {
                    kept[kept.lastIndex] = before!!.copy(endMs = maxOf(before.endMs, cur.endMs)); absorbed[absorbed.lastIndex] = absorbed[absorbed.lastIndex] + length
                }
                afterOk -> { merged[i + 1] = after!!.copy(startMs = minOf(after.startMs, cur.startMs)); carry = length }
                else -> keepTurn(cur, extra)   // no real neighbour to join: it stays
            }
        }
        val budget = MAX_CHUNK_AUDIO_FACTOR * max
        val chunkCap = max / MIN_MS_PER_CHUNK + CHUNK_SLACK
        var planned = 0L; var plannedChunks = 0L
        for (t in kept) {
            val len = t.endMs - t.startMs
            val chunks = if (len <= MAX_TURN_MS) 1L else 1L + (len - MAX_TURN_MS + (MAX_TURN_MS - PART_OVERLAP_MS) - 1) / (MAX_TURN_MS - PART_OVERLAP_MS)
            planned += len + (chunks - 1) * PART_OVERLAP_MS + chunks * 2 * PAD_MS   // what is sent: the cut overlaps and the padding too
            plannedChunks += chunks
            if (planned > budget || plannedChunks > chunkCap) return TurnChunking.Refused(planned, budget, plannedChunks, chunkCap)
        }
        val out = ArrayList<SpeakerTurn>(kept.size)
        for (t in kept) {
            var s = t.startMs
            while (t.endMs - s > MAX_TURN_MS) {   // never `s + MAX_TURN_MS`: that can overflow
                out += SpeakerTurn(t.speaker, s, s + MAX_TURN_MS)
                s = s + MAX_TURN_MS - PART_OVERLAP_MS
            }
            out += SpeakerTurn(t.speaker, s, t.endMs)
        }
        return TurnChunking.Ready(out.map { it.copy(startMs = maxOf(0L, it.startMs - PAD_MS), endMs = minOf(it.endMs + PAD_MS, max)) })
    }

    private fun keep(kept: MutableList<SpeakerTurn>, t: SpeakerTurn) {
        val last = kept.lastOrNull()
        if (last != null && last.speaker == t.speaker && t.startMs - last.endMs < MERGE_GAP_MS) kept[kept.lastIndex] = last.copy(endMs = maxOf(last.endMs, t.endMs))
        else kept += t
    }

    private fun mergeSameSpeaker(sorted: List<SpeakerTurn>): List<SpeakerTurn> = ArrayList<SpeakerTurn>().also { out -> sorted.forEach { keep(out, it) } }

    /** One [TimedWord] per transcribed turn chunk (blank text skipped), carrying the chunk's speaker and span, ready for [SpeakerSegments.build]. */
    fun turnWords(texts: List<Pair<SpeakerTurn, String>>): List<TimedWord> =
        texts.filter { it.second.isNotBlank() }.map { (t, text) -> TimedWord(text.trim(), t.startMs, t.endMs, t.speaker) }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }))

    // ---- parts on the meeting clock -----------------------------------------------------------------------------------------

    /** Where part [index] starts on the meeting clock: 0 for the first, then `index * 30 s - 1 s` (the overlap). */
    fun partStartMs(index: Int): Long { require(index >= 0) { "Part index" }; return if (index == 0) 0L else index * PART_MS - PART_OVERLAP_MS }

    /**
     * Moves the words of part [index] (times relative to the part) onto the meeting clock. For a part after the first, words whose midpoint
     * falls before `index * 30 s` belong to the previous part and are dropped; this replaces the text based overlap removal.
     */
    fun placePart(index: Int, words: List<TimedWord>): List<TimedWord> {
        val offset = partStartMs(index); val boundary = index * PART_MS
        return words.map { it.copy(startMs = it.startMs + offset, endMs = it.endMs + offset) }
            .filter { index == 0 || (it.startMs + it.endMs) / 2 >= boundary }
    }
}
