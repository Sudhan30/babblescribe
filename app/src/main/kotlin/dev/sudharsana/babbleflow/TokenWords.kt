package dev.sudharsana.babbleflow

/**
 * Words with times from a phone model's tokens (ADR-011 M3b). A transducer or CTC model (Parakeet) reports each token's start time in seconds
 * and, for a TDT model, how long it lasted. SentencePiece marks the start of a word with `▁`; a token without it continues the word before it,
 * so a script that is written without spaces gives long words, and a word over [TimedSpeechParser.MAX_WORD_CHARS] means no times at all. Times are chunk relative milliseconds.
 *
 * This reads results only and never guesses: when the tokens do not spell exactly the recognized text, when the counts or times are not
 * usable (a token past the end of its chunk, more than [TimedSpeechParser.MAX_WORDS] words, a word longer than [TimedSpeechParser.MAX_WORD_CHARS]), or when there are none (Whisper and Moonshine report none), the answer is null and the step returns text only.
 */
internal object TokenWords {
    const val MAX_TOKENS = 20_000
    private const val MARK = '▁'
    /** Without a reported duration a word lasts until the next one starts, but never longer than this (a pause is not speech). */
    const val MAX_WORD_MS = 1_000L
    /** The last word without a reported duration. */
    const val LAST_WORD_MS = 400L

    fun group(tokens: List<String>, startsSec: FloatArray, durationsSec: FloatArray, text: String, chunkMs: Long): List<TimedWord>? {
        val n = tokens.size
        if (n == 0 || n > MAX_TOKENS || startsSec.size != n || chunkMs <= 0) return null
        val durations = durationsSec.takeIf { it.size == n }
        var previous = -1f
        for (i in 0 until n) {
            val s = startsSec[i]
            if (!s.isFinite() || s < 0f || s < previous) return null            // times that run backwards are not times
            previous = s
            if (durations != null && (!durations[i].isFinite() || durations[i] < 0f)) return null
        }
        // Group the tokens into words: [first, last] token indexes.
        val firsts = ArrayList<Int>(); val lasts = ArrayList<Int>(); val words = ArrayList<StringBuilder>()
        var forceNew = false   // a bare marker only opens the word that follows it
        for (i in 0 until n) {
            val token = tokens[i]
            val piece = token.removePrefix(MARK.toString())
            val startsWord = token.startsWith(MARK) || words.isEmpty() || forceNew
            if (piece.isEmpty()) { if (token.startsWith(MARK)) forceNew = true; continue }
            forceNew = false
            if (startsWord) { firsts += i; lasts += i; words += StringBuilder(piece) }
            else { lasts[lasts.lastIndex] = i; words[words.lastIndex].append(piece) }
        }
        if (words.isEmpty() || words.size > TimedSpeechParser.MAX_WORDS || words.any { it.length > TimedSpeechParser.MAX_WORD_CHARS }) return null   // the bounds a saved part is read back with
        val spelled = words.joinToString("") { it }
        if (spelled.filterNot { it.isWhitespace() } != text.filterNot { it.isWhitespace() }) return null
        val out = ArrayList<TimedWord>(words.size)
        for (w in words.indices) {
            val start = Math.round(startsSec[firsts[w]] * 1000.0)
            if (start > chunkMs) return null                                      // a token past the end of its chunk: the times are not trusted, none of them
            val nextStart = if (w + 1 < words.size) Math.round(startsSec[firsts[w + 1]] * 1000.0) else null
            val lastToken = lasts[w]
            var end = when {
                durations != null -> Math.round((startsSec[lastToken] + durations[lastToken]) * 1000.0)
                nextStart != null -> minOf(nextStart, start + MAX_WORD_MS)
                else -> start + LAST_WORD_MS
            }
            if (nextStart != null) end = minOf(end, nextStart)
            end = end.coerceIn(start, chunkMs)
            out += TimedWord(words[w].toString(), start, end)
        }
        return out.takeIf { it.isNotEmpty() }
    }
}
