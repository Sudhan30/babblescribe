package dev.sudharsana.babbleflow

import java.text.Normalizer

/**
 * Holds the answer to a large part to the checks each 1,500 character section had on its own (ADR-009, amendment of 2026-12-21). The words of the
 * part and of the answer are matched in order, the answer is cut where each section ends, and [FaithfulCleanup.validate] runs on every section and
 * its slice. Pure, so it is tested on its own.
 *
 * Cost: at most (words in the part) times [2 * BAND + 1] cells of one byte each, so it grows with the length of the part, never with its square.
 */
internal object AlignedSectionCheck {
    /** How far, in words, the matching may stray from the straight line between the two texts. A cut or insertion past it only finds fewer matches. */
    private const val BAND = 400
    /** A section with at least this many words has to keep half of them. */
    private const val MIN_WORDS = 8
    /** What one section may grow by before [PostProcessor.looksGenerated] refuses it. A longer run of new text is never a polish. */
    private const val MAX_NEW_RUN = FaithfulCleanup.SECTION_CHARS * 2 / 5 + 40
    /** The longest stretch of the original that may be mostly missing, so a gap across a section border cannot take half of both its sections. */
    private const val MAX_LOST_RUN = 400
    internal const val CHANGED = "Polishing changed too much"
    /**
     * A section sent on its own is matched only from this many words. A shorter one may rightly lose most of them to a spoken correction ("Don't send
     * it, actually, will send it"), and nothing around it says which happened.
     */
    private const val ALONE_MIN_WORDS = 40
    /** From this many words a section sent on its own has to keep half of them, as inside a large part. */
    private const val ALONE_FULL_WORDS = 150
    /**
     * Between the two, under half is refused only when the end of the take is missing too. A speaker who starts over or stutters loses words early and
     * keeps the end, but a reply that stops part way loses the end. The end is the last [END_MIN_WORDS] words, or one [END_SHARE]th of them if more.
     */
    private const val END_MIN_WORDS = 12
    private const val END_SHARE = 5
    /** The longest phrase that is folded when it repeats at the end of a take. */
    private const val LOOP_WORDS = 4

    internal class Word(val key: String, val start: Int, val end: Int, /** Written with no spaces between words, so one character is one word. */ val solo: Boolean)

    /** The scripts written without spaces between words. [PostProcessor.looksGenerated] measures them by character too. */
    internal val SOLO = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR)

    /** The words of [text]: runs of letters, digits and their marks, one per character in scripts written without spaces. */
    internal fun words(text: String): List<Word> {
        val out = ArrayList<Word>()
        var from = -1; var solo = false; var i = 0
        fun close(end: Int) {
            if (from >= 0) out += Word(key(text.substring(from, end)), from, end, solo)
            from = -1
        }
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val mark = when (Character.getType(cp).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT -> true
                else -> false
            }
            if (Character.isLetterOrDigit(cp)) {
                val alone = Character.UnicodeScript.of(cp) in SOLO
                if (from >= 0 && (alone || solo)) close(i)
                if (from < 0) { from = i; solo = alone }
            } else if (!mark) close(i)
            i += Character.charCount(cp)
        }
        close(text.length)
        return out
    }

    /** A word as compared: case, width, the form of a digit, a Turkish dotted capital and the Russian yo do not make it another word. */
    private fun key(word: String) = FaithfulCleanup.asciiDigits(Normalizer.normalize(word, Normalizer.Form.NFKC))
        .lowercase(java.util.Locale.ROOT).replace("\u0307", "").replace('\u0451', '\u0435')

    /**
     * For each word of [a], the index in [b] it was matched to, or -1: the longest common subsequence inside a band around the diagonal. Of equally
     * long matchings the later words of [a] are taken, or with [dropB] a word of [b] is left out before one of [a] is passed over.
     */
    fun match(a: List<Word>, b: List<Word>, checkpoint: () -> Unit, dropB: Boolean = false): IntArray {
        val found = IntArray(a.size) { -1 }
        val n = a.size; val m = b.size
        if (n == 0 || m == 0) return found
        val ids = HashMap<String, Int>()
        val x = IntArray(n) { ids.getOrPut(a[it].key) { ids.size } }
        val y = IntArray(m) { ids.getOrPut(b[it].key) { ids.size } }
        // The band is never narrower than one step of the diagonal, so every row joins the one above it.
        val band = maxOf(BAND, m / n + 2)
        fun low(i: Int) = maxOf(0L, i.toLong() * m / n - band).toInt()
        fun high(i: Int) = minOf(m.toLong(), i.toLong() * m / n + band).toInt()
        val width = minOf(m, 2 * band) + 1
        val steps = Array(n + 1) { ByteArray(width) }
        var above = IntArray(width); var row = IntArray(width)
        for (i in 1..n) {
            if (i % 64 == 0) checkpoint()
            val lo = low(i); val hi = high(i); val lo0 = low(i - 1); val hi0 = high(i - 1)
            for (j in lo..hi) {
                var best = if (j in lo0..hi0) above[j - lo0] else -1
                var step = UP
                if (j > lo && (row[j - 1 - lo] > best || (dropB && row[j - 1 - lo] == best))) { best = row[j - 1 - lo]; step = LEFT }
                if (j - 1 in lo0..hi0 && x[i - 1] == y[j - 1] && above[j - 1 - lo0] + 1 >= best) { best = above[j - 1 - lo0] + 1; step = MATCH }
                row[j - lo] = maxOf(best, 0)
                steps[i][j - lo] = step
            }
            val swap = above; above = row; row = swap
        }
        var i = n; var j = m
        while (i > 0 && j >= low(i)) {
            when (steps[i][j - low(i)]) {
                MATCH -> { found[i - 1] = j - 1; i--; j-- }
                LEFT -> j--
                else -> i--
            }
        }
        return found
    }

    private const val UP: Byte = 0
    private const val LEFT: Byte = 1
    private const val MATCH: Byte = 2

    /** A match of a single character counts only beside another one: two unrelated Japanese or Thai texts share many characters. */
    private fun counts(words: List<Word>, found: IntArray, i: Int): Boolean {
        val j = found[i]
        if (j < 0) return false
        if (!words[i].solo) return true
        return (maxOf(0, i - 3) until i).any { found[it] == j - 1 } || (i + 1..minOf(words.size - 1, i + 3)).any { found[it] == j + 1 }
    }

    /**
     * Whether a word near the end of the take [words] is in [answered]. The two are matched backwards and as early in the take as they can be: forwards,
     * the last words of a cut reply would land on their later copies at the end of the take. A phrase repeated at the very end (a speech
     * recogniser's loop) counts once, or a polish that rightly drops the repeats would seem to stop early.
     */
    private fun endKept(words: List<Word>, answered: List<Word>, checkpoint: () -> Unit): Boolean {
        var n = words.size
        for (length in 1..LOOP_WORDS) while (n >= 2 * length && (1..length).all { words[n - it].key == words[n - length - it].key }) n -= length
        val backwards = words.subList(0, n).asReversed()
        val found = match(backwards, answered.asReversed(), checkpoint, dropB = true)
        val end = minOf(n, maxOf(END_MIN_WORDS, (n + END_SHARE - 1) / END_SHARE))
        return (0 until end).any { counts(backwards, found, it) }
    }

    /** Whether the end of [said] is still in [answer]. */
    fun endKept(said: String, answer: String): Boolean = endKept(words(said), words(answer)) {}

    /** [require] for a [section] that was sent on its own, so that a reply that lost words is refused there too. */
    fun requireAlone(section: String, answer: String, checkNegation: Boolean, checkpoint: () -> Unit = {}) {
        // An empty answer was already held to filler only text.
        if (answer.isEmpty()) return
        val said = words(section).size
        if (said >= ALONE_MIN_WORDS) require(listOf(section), answer, checkNegation, said < ALONE_FULL_WORDS, checkpoint)
    }

    /**
     * Refuses [answer] as a polish of [sections] (one part, in order) with an [IllegalArgumentException]. [answer] is the checked text, with envelopes
     * and reasoning blocks already taken off. [checkpoint] is called often and may throw to stop the work. [keptEndExcuses] lets a section keep under
     * half of its words when the end of [sections] is still there; it is for [requireAlone].
     */
    fun require(sections: List<String>, answer: String, checkNegation: Boolean, keptEndExcuses: Boolean = false, checkpoint: () -> Unit = {}) {
        val perSection = sections.map { words(it) }
        val original = perSection.flatten()
        val answered = words(answer)
        val found = match(original, answered, checkpoint)

        val used = BooleanArray(answered.size)
        for (i in found.indices) if (counts(original, found, i)) used[found[i]] = true
        // A stretch that is mostly new text, longer than one section was allowed to add. Each new character counts for it and each matched one
        // against it, so a few common words inside an insertion do not break it up.
        var run = 0
        for (j in answered.indices) {
            val length = (if (j + 1 < answered.size) answered[j + 1].start else answer.length) - answered[j].start
            run = if (used[j]) maxOf(0, run - length) else run + length
            require(run <= MAX_NEW_RUN) { CHANGED }
        }

        // The same for the original: a stretch of it that is mostly missing.
        val source = sections.flatMapIndexed { k, _ -> perSection[k].map { it.end - it.start + 1 } }
        var lost = 0
        for (i in original.indices) {
            lost = if (counts(original, found, i)) maxOf(0, lost - source[i]) else lost + source[i]
            require(lost <= MAX_LOST_RUN) { CHANGED }
        }

        // Where each section ends in the answer: after its last matched word, sharing the unmatched words up to the next match by how many of
        // its own and of the following words found none.
        val ends = IntArray(sections.size) { answer.length }
        var until = 0
        var last = -1
        for (k in sections.indices) {
            checkpoint()
            val from = until
            until += perSection[k].size
            val kept = (from until until).count { counts(original, found, it) }
            require(perSection[k].size < MIN_WORDS || 2 * kept >= perSection[k].size || (keptEndExcuses && endKept(original, answered, checkpoint))) { CHANGED }
            for (i in from until until) if (found[i] >= 0) last = found[i]
            if (k == sections.size - 1) break
            var next = until
            while (next < found.size && found[next] < 0) next++
            val gap = (if (next < found.size) found[next] else answered.size) - last - 1
            var tail = 0
            while (tail < perSection[k].size && found[until - 1 - tail] < 0) tail++
            val head = next - until
            val take = if (tail + head == 0) gap else (gap * tail + (tail + head) / 2) / (tail + head)
            val cut = last + 1 + take
            ends[k] = if (cut <= 0) 0 else if (cut >= answered.size) answer.length else answered[cut].start
        }

        var at = 0
        for (k in sections.indices) {
            checkpoint()
            val end = maxOf(at, ends[k])
            val slice = answer.substring(at, end).trim()
            at = end
            if (slice.isEmpty()) require(perSection[k].isEmpty() || FaithfulCleanup.fillerOnly(sections[k])) { CHANGED }
            // The slice is kept as it stands, so it is checked as it stands: cleaning it again could hide text from the check.
            else FaithfulCleanup.checkCleaned(sections[k], slice, checkNegation)
        }
    }
}
