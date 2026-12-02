package dev.sudharsana.babbleflow

/**
 * One recognised word (or, in segment mode, a piece of text) with meeting time in milliseconds. [speaker] is a provider or cluster id.
 * [gapBefore] is the text a provider put between the previous word and this one (Scribe `spacing` entries): `""` or `" "`. Null means the provider
 * did not say, and [SpeakerSegments.joinGap] decides.
 */
data class TimedWord(val text: String, val startMs: Long, val endMs: Long, val speaker: String? = null, val gapBefore: String? = null)

/** Who spoke when, from a speaker engine that finds turns only. [speaker] is a provider or cluster id, not a display key. */
data class SpeakerTurn(val speaker: String, val startMs: Long, val endMs: Long)

/** A stretch of recognised text with a start and an end but no word times. */
data class TimedSegment(val text: String, val startMs: Long, val endMs: Long)

/** One paragraph of the speaker view. [key] is a letter label (`A`, `B`, ... `AA`), never a person's name. */
data class SpeakerSegment(val key: String, val startMs: Long, val endMs: Long, val text: String)

/** One speaker of a pass: the display [key], the provider or cluster id it came from, and total talk time. */
data class SpeakerInfo(val key: String, val sourceId: String, val talkMs: Long)

/** A line the user moved to another speaker: [index] into the pass's segments, [key] the new speaker. */
data class SpeakerMove(val index: Int, val key: String)

/** Letter labels and the rules that cut aligned words into paragraphs (ADR-011 section 3, "Segments"). Pure. */
object SpeakerSegments {
    const val MAX_SPEAKERS = 32
    /** The key of every speaker past [MAX_SPEAKERS]; shown later as "Other speakers". Their talk time is summed under it. */
    const val OTHERS = "OTHERS"
    /**
     * A pause of at least this long inside one speaker's turn starts a new segment. Short pauses never split a turn: one block per speaker turn, so a
     * person's continuous speech reads as one paragraph under the time they began.
     */
    const val PAUSE_MS = 20_000L
    /** A turn longer than this is still cut, so a huge monologue breaks into paragraphs. */
    const val MAX_SEGMENT_MS = 180_000L
    /** A paragraph past this size is cut at a word. */
    const val MAX_SEGMENT_CHARS = 3_000
    val KEY = Regex("[A-Z]{1,2}|$OTHERS")

    /** `A`..`Z` for 0..25, then `AA`, `AB`, ... for 26..51. */
    fun key(index: Int): String {
        require(index in 0..51) { "Speaker index out of range" }
        return if (index < 26) ('A' + index).toString() else "A" + ('A' + index - 26)
    }

    private fun keyAt(index: Int) = if (index >= MAX_SPEAKERS) OTHERS else key(index)

    /** [truncated] is true only for pathological input: more than [MeetingValidator.MAX_SEGMENTS] segments were needed and the rest were dropped. */
    class Built(val segments: List<SpeakerSegment>, val speakers: List<SpeakerInfo>, val truncated: Boolean = false)

    /**
     * Builds segments and the speaker list from [words] in time order (the aligner's output). Ids become A, B, C in order of first
     * appearance; speakers past [MAX_SPEAKERS] share the [OTHERS] key, so no real speaker absorbs strangers' talk time. A word with no
     * speaker takes the previous word's; leading ones take the first known speaker's, and when none is known every word belongs to `A`.
     * Blank words are skipped. A new segment starts when the speaker changes, after a pause of [PAUSE_MS], past [MAX_SEGMENT_MS] or past
     * [MAX_SEGMENT_CHARS] (a single longer item is kept whole, up to the store's [MeetingValidator.MAX_SEGMENT_TEXT]; a longer one is split
     * at a space, or else at a character boundary that never falls inside a surrogate pair).
     *
     * Provider ids over [MeetingValidator.MAX_TEXT] characters are replaced by a short hash in [SpeakerInfo.sourceId]. Everything returned satisfies the store's contract (`MeetingStore.putPass` accepts it) for any input of ordinary size: times are
     * clamped to `[0, MeetingValidator.MAX_MS]`, and talk time is the union of a speaker's word intervals, so overlapping words are not
     * counted twice. Only the 2 MB payload bound can still refuse a pass, for a transcript of millions of characters.
     */
    fun build(words: List<TimedWord>): Built {
        val max = MeetingValidator.MAX_MS
        val items = words.filter { it.text.isNotBlank() }.flatMap { w ->
            val start = w.startMs.coerceIn(0L, max); val end = maxOf(start, w.endMs.coerceIn(0L, max))
            val text = w.text.trim()
            if (text.length <= MeetingValidator.MAX_SEGMENT_TEXT) listOf(TimedWord(text, start, end, w.speaker, w.gapBefore)) else splitLong(text, start, end, w.speaker, w.gapBefore)
        }
        if (items.isEmpty()) return Built(emptyList(), emptyList())
        val firstKnown = items.firstNotNullOfOrNull { it.speaker }
        val order = LinkedHashMap<String, Int>()
        val source = arrayOfNulls<String>(MAX_SPEAKERS + 1)   // the last slot is OTHERS
        val intervals = Array(MAX_SPEAKERS + 1) { ArrayList<LongArray>() }
        var previous = firstKnown ?: ""
        val keyed = items.map { w ->
            val id = w.speaker ?: previous
            previous = id
            val index = minOf(order.getOrPut(id) { order.size }, MAX_SPEAKERS)
            if (source[index] == null) source[index] = boundedId(id)
            intervals[index] += longArrayOf(w.startMs, w.endMs)
            index to w
        }
        val segments = mutableListOf<SpeakerSegment>()
        var truncated = false
        var cur = -1; var start = 0L; var end = 0L; val text = StringBuilder()
        fun flush() {
            if (text.isEmpty()) return
            if (segments.size < MeetingValidator.MAX_SEGMENTS) segments += SpeakerSegment(keyAt(cur), start, end, text.toString()) else truncated = true
        }
        for ((index, w) in keyed) {
            val joiner = if (text.isEmpty()) "" else w.gapBefore ?: joinGap(text.last(), w.text.first())
            val breakHere = text.isNotEmpty() && (index != cur || w.startMs - end >= PAUSE_MS || w.endMs - start > MAX_SEGMENT_MS ||
                text.length + joiner.length + w.text.length > MAX_SEGMENT_CHARS)
            if (breakHere) { flush(); text.setLength(0) }
            if (text.isEmpty()) { cur = index; start = w.startMs; end = w.endMs } else { end = maxOf(end, w.endMs); text.append(joiner) }
            text.append(w.text)
        }
        flush()
        val speakers = (0..MAX_SPEAKERS).filter { source[it] != null }.map { SpeakerInfo(keyAt(it), source[it]!!, union(intervals[it])) }
        return Built(segments, speakers, truncated)
    }

    /** A provider id the store would refuse for its length becomes `~` and the first 16 hex digits of its SHA-256: short, stable and recognisable. */
    private fun boundedId(id: String): String {
        if (id.length <= MeetingValidator.MAX_TEXT) return id
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
        return "~" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Total length of the union of [spans] (`[start, end]` pairs), so overlapping words count once. */
    private fun union(spans: List<LongArray>): Long {
        var total = 0L; var from = -1L; var to = -1L
        for (span in spans.sortedBy { it[0] }) {
            if (span[0] > to) { if (to > from) total += to - from; from = span[0]; to = span[1] } else to = maxOf(to, span[1])
        }
        return total + maxOf(0L, to - from)
    }

    /** Cuts one very long item into pieces of at most the store's text bound, at a space when one is near, with times shared by character. */
    private fun splitLong(text: String, start: Long, end: Long, speaker: String?, gapBefore: String? = null): List<TimedWord> {
        val limit = MeetingValidator.MAX_SEGMENT_TEXT
        val pieces = ArrayList<TimedWord>()
        var from = 0
        while (from < text.length) {
            var to = minOf(text.length, from + limit)
            if (to < text.length) {
                val space = text.lastIndexOf(' ', to - 1)
                if (space > from + limit / 2) to = space + 1
                else if (Character.isHighSurrogate(text[to - 1]) && Character.isLowSurrogate(text[to])) to--   // never inside a pair
            }
            val piece = text.substring(from, to).trim()
            if (piece.isNotEmpty()) pieces += TimedWord(piece, start + (end - start) * from / text.length, start + (end - start) * to / text.length, speaker, if (pieces.isEmpty()) gapBefore else null)
            from = to
        }
        return pieces
    }

    /** No space next to Han, Hiragana, Katakana or Hangul text, and none before closing or sentence punctuation; one space otherwise. */
    internal fun joinGap(before: Char, after: Char): String =
        if (isUnspaced(before) || isUnspaced(after) || after in ",.;:!?)]}%、。，！？।؟") "" else " "

    private fun isUnspaced(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS || block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA || block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION || block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
    }
}
