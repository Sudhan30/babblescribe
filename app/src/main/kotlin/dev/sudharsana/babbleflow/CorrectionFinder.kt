package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.util.Locale

/**
 * ADR-010 BW-007: finds the words a person fixed when they edited a transcript, so the dictionary can offer the corrected spelling. Pure and
 * deterministic: no storage, nothing logged, and nothing here prints text.
 *
 * The edit is the text before and after. Words are runs of letters, digits and combining marks (the matcher's own rule, so a Tamil vowel sign never
 * splits a word). The common start and end are trimmed; if either middle is over [MAX_MIDDLE_WORDS] words the edit is a rewrite and nothing is offered.
 * The middles are aligned by longest common subsequence. A *block* is a stretch of the middles with no match; more than [MAX_BLOCKS] blocks is an edit,
 * not a correction. A *pair* is a block with 1 to [MAX_BLOCK_WORDS] words on each side. A pair is offered only when the new words look like a term.
 */
object CorrectionFinder {
    const val MAX_MIDDLE_WORDS = 400
    const val MAX_BLOCK_WORDS = 4
    const val MAX_BLOCKS = 3
    const val MAX_SUGGESTIONS = 3

    /** [heard] is what the transcript had and [term] what the person made it. */
    class Correction(val heard: String, val term: String) {
        override fun toString() = "Correction()"
    }

    private class Word(val raw: String, val start: Int, val end: Int)

    private fun words(text: String): List<Word> = SnippetRules.tokens(text).map { Word(Normalizer.normalize(text.substring(it.start, it.end), Normalizer.Form.NFC), it.start, it.end) }

    /** Up to [MAX_SUGGESTIONS] corrections, in the order they appear. [existing] is the dictionary, so a spelling already in it is not offered again. */
    fun find(before: String, after: String, existing: List<Dictionary.Entry> = emptyList()): List<Correction> {
        if (before == after) return emptyList()
        val a = words(before); val b = words(after)
        var prefix = 0
        while (prefix < a.size && prefix < b.size && a[prefix].raw == b[prefix].raw) prefix++
        var suffix = 0
        while (suffix < a.size - prefix && suffix < b.size - prefix && a[a.size - 1 - suffix].raw == b[b.size - 1 - suffix].raw) suffix++
        val am = a.subList(prefix, a.size - suffix); val bm = b.subList(prefix, b.size - suffix)
        if (am.size > MAX_MIDDLE_WORDS || bm.size > MAX_MIDDLE_WORDS) return emptyList()
        if (am.isEmpty() && bm.isEmpty()) return emptyList()

        // Longest common subsequence of the middles.
        val n = am.size; val m = bm.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
            lcs[i][j] = if (am[i].raw == bm[j].raw) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
        val matches = ArrayList<Pair<Int, Int>>()
        var i = 0; var j = 0
        while (i < n && j < m) {
            when {
                am[i].raw == bm[j].raw -> { matches += i to j; i++; j++ }
                lcs[i + 1][j] >= lcs[i][j + 1] -> i++
                else -> j++
            }
        }
        // Blocks: the gaps between matches (and before the first, after the last) that hold words on either side.
        class Block(val aFrom: Int, val aTo: Int, val bFrom: Int, val bTo: Int)
        val blocks = ArrayList<Block>()
        var pa = 0; var pb = 0
        for ((ma, mb) in matches + (n to m)) {
            if (ma > pa || mb > pb) blocks += Block(pa, ma, pb, mb)
            pa = ma + 1; pb = mb + 1
        }
        if (blocks.size > MAX_BLOCKS) return emptyList()

        val out = ArrayList<Correction>()
        for (block in blocks) {
            val old = am.subList(block.aFrom, block.aTo); val new = bm.subList(block.bFrom, block.bTo)
            if (old.isEmpty() || new.isEmpty() || old.size > MAX_BLOCK_WORDS || new.size > MAX_BLOCK_WORDS) continue
            val oldText = before.substring(old.first().start, old.last().end)
            val newText = Normalizer.normalize(after.substring(new.first().start, new.last().end), Normalizer.Form.NFC)
            if (changesMeaning(oldText, newText)) continue
            if (looksLikeTerm(newText, oldText, after, new.first().start, new.last().end) && existing.none { it.canonical == newText }) {
                out += Correction(oldText, newText)
                if (out.size == MAX_SUGGESTIONS) break
            }
        }
        return out
    }

    /**
     * Negative endings and words outside English, by script. A fragment held by only one side of a pair means the meaning changed, not the spelling.
     * Broad on purpose: suppressing an offer is the safe direction. [Wholly] entries are one short word that would otherwise sit inside many others.
     */
    private val NEGATION_FRAGMENTS = listOf(
        // Tamil: மாட்டேன் (will not), இல்லை, இயலாது (cannot), கிடையாது, வராமல், வராது, வேண்டாம், கூடாது, அல்ல
        "மாட்ட", "இல்லை", "ில்லை", "இல்லா", "இயலா", "கிடையா", "ாமல்", "ாது", "ாத", "அல்ல", "வேண்டா", "கூடாது", "முடியாத",
        // Colloquial Tamil: தெரியல, முடியல, வேணாம்
        "ியல", "வேணா", "ணாம்",
        // Hindi, Marathi, Bengali, Telugu, Kannada, Malayalam, Urdu
        "नहीं", "नाही", "না", "নেই", "లేదు", "కాదు", "ీదు", "యదు", "ಇಲ್ಲ", "ഇല്ല", "അല്ല", "نہیں",
        // Thai (ไม่), Sinhala (නැ, එපා)
        "ไม่", "නැ", "එපා",
        // Romanised Tamil and Hindi: no capital or symbol tells these from a name, so the common negative endings are listed.
        "matten", "maatten", "mattom", "mattar", "vendam", "kidaiyathu", "mudiyathu", "iyalathu", "nahin",
    )
    /** Short negations that would sit inside many other words, so they count only as a whole word. Arabic لا لن لم ليس. */
    private val NEGATION_WORDS = setOf("न", "ना", "मत", "لا", "لن", "لم", "ليس", "illai", "illa", "nahi")

    internal fun negativeScript(text: String): Boolean {
        if (NEGATION_FRAGMENTS.any { text.contains(it) }) return true
        return words(text).any { it.raw in NEGATION_WORDS }
    }

    /**
     * A pair that adds or removes a negation ("is" to "isn't", "do" to "don't", வருவேன் to வரமாட்டேன்) is a different statement, never a spelling to put in
     * a dictionary. English is judged by the app's own [NegationRules]; other scripts by [NEGATION_FRAGMENTS].
     */
    internal fun changesMeaning(old: String, new: String): Boolean {
        if (NegationRules.hasNegation(old) != NegationRules.hasNegation(new)) return true
        if (negativeScript(old.lowercase(Locale.ROOT)) != negativeScript(new.lowercase(Locale.ROOT))) return true
        // "happy" to "unhappy", "possible" to "impossible": the term is the heard word with a negating prefix, a different statement and not a spelling.
        if (negatingPrefix(old, new) || negatingPrefix(new, old)) return true
        // Outside Latin script there is no capital or symbol to tell a term from any other word, so only a near spelling counts as a fix of the same word:
        // the same first letter and an edit distance of at most a third of the length. A misheard name passes; a different word does not.
        if (nonLatin(old) || nonLatin(new)) return !closeSpelling(old, new)
        return false
    }

    private val NEGATING_PREFIXES = listOf("un", "in", "im", "il", "ir", "non")
    private fun negatingPrefix(base: String, derived: String): Boolean {
        val b = base.trim().lowercase(Locale.ROOT); val d = derived.trim().lowercase(Locale.ROOT)
        return b.isNotEmpty() && NEGATING_PREFIXES.any { d == it + b }
    }

    private fun nonLatin(text: String) = text.codePoints().anyMatch {
        Character.isLetter(it) && Character.UnicodeScript.of(it).let { script -> script != Character.UnicodeScript.LATIN && script != Character.UnicodeScript.COMMON }
    }

    private fun closeSpelling(a: String, b: String): Boolean {
        val x = a.lowercase().codePoints().toArray(); val y = b.lowercase().codePoints().toArray()
        if (x.isEmpty() || y.isEmpty() || x[0] != y[0]) return false
        var previous = IntArray(y.size + 1) { it }
        for (i in 1..x.size) {
            val row = IntArray(y.size + 1); row[0] = i
            for (j in 1..y.size) row[j] = minOf(previous[j] + 1, row[j - 1] + 1, previous[j - 1] + if (x[i - 1] == y[j - 1]) 0 else 1)
            previous = row
        }
        // At most a third of the length: a misheard name is one or two letters off, a different word is not.
        return previous[y.size] <= maxOf(x.size, y.size) / 3
    }

    private val CONTRACTION = Regex("(?i)^([a-z]+?)(n['’]t|['’](s|re|ve|ll|d|m))$")
    private val FUNCTION_WORDS = setOf(
        "do", "does", "did", "is", "are", "was", "were", "has", "have", "had", "wo", "ca", "could", "would", "should", "must", "need", "might", "ai", "sha",
        "it", "that", "there", "here", "he", "she", "we", "they", "you", "i", "what", "who", "where", "how", "when", "let", "y", "wha",
    )
    /** "Don't", "It's", "They're": a capital on a contraction mid sentence is a word that happens to be capitalised, not a term. */
    private fun plainContraction(term: String): Boolean = CONTRACTION.matchEntire(term)?.groupValues?.get(1)?.lowercase() in FUNCTION_WORDS

    private val URL = Regex("(?i)^(https?://\\S+|www\\.\\S+|[a-z0-9-]+(\\.[a-z0-9-]+)*\\.(com|org|net|io|dev|app|edu|gov|co|uk|in|us)(/\\S*)?)$")
    private val EMAIL = Regex("^\\S+@\\S+\\.\\S+$")

    /** The run of non space characters around [start, end), without trailing punctuation: a URL or address is judged whole, not by the words inside it. */
    private fun chunk(text: String, start: Int, end: Int): String {
        var s = start; var e = end
        while (s > 0 && !text[s - 1].isWhitespace()) s--
        while (e < text.length && !text[e].isWhitespace()) e++
        return text.substring(s, e).trim { !it.isLetterOrDigit() }
    }

    private fun sentenceStart(text: String, at: Int): Boolean {
        var k = at - 1
        while (k >= 0 && (text[k].isWhitespace() || text[k] in "\"'“‘([")) { if (text[k] == '\n') return true; k-- }
        return k < 0 || text[k] in ".!?…:"
    }

    private fun looksLikeTerm(term: String, heard: String, text: String, start: Int, end: Int): Boolean {
        val around = chunk(text, start, end)
        if (URL.matches(around) || EMAIL.matches(around)) return false
        if (plainContraction(term)) return false
        val letters = term.codePoints().toArray()
        // Only the case changed: "iphone" to "iPhone" and "nasa" to "NASA" count, "paris" to "Paris" does not.
        if (term != heard && term.equals(heard, ignoreCase = true)) return innerCapital(term) || term.split(Regex("\\s+")).any { w -> w.length >= 2 && w.any(Char::isLetter) && w.none(Char::isLowerCase) }
        if (letters.any { Character.isDigit(it) }) return true
        if (letters.any { it > 0x7F && Character.isLetter(it) }) return true
        if (innerSymbol(term)) return true
        // A capital counts unless it only starts a sentence.
        val firstIndex = term.indexOfFirst(Char::isLetter)
        val skip = if (sentenceStart(text, start)) firstIndex else -1
        return term.withIndex().any { (k, c) -> c.isUpperCase() && k != skip }
    }

    private fun innerCapital(term: String) = term.split(Regex("\\s+")).any { w -> w.drop(1).any(Char::isUpperCase) }
    private fun innerSymbol(term: String): Boolean {
        // An apostrophe alone does not: "its" to "it's" and "dont" to "don't" are grammar, not terms. Hyphens, dots and underscores do ("Wi-Fi", "Node.js").
        for (k in 1 until term.length - 1) if (term[k] in "-._" && term[k - 1].isLetterOrDigit() && term[k + 1].isLetterOrDigit()) return true
        return false
    }
}
