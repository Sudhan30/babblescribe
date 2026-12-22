package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.util.Locale

/**
 * ADR-010 BW-007: what a dictionary term and its aliases may be, and which pairs collide. Pure: no Android types, no storage, nothing logged, and a
 * problem never repeats the text. The line format is [Dictionary]'s (`term | alias, alias`), so `|`, `,` and line breaks cannot appear in a value.
 * The character rules are [CustomPrompt]'s (no controls, bidi controls, invisible or private use characters; ZWJ and ZWNJ only between letters of
 * scripts that need them, which keeps Tamil intact).
 */
object DictionaryRules {
    const val TERM_MAX = 100
    const val TERM_MAX_WORDS = 6
    /** Sounds-like spellings one term may hold. */
    const val ALIASES_MAX = 10
    /** A saved dictionary may not pass this many characters, because backups refuse a larger one. */
    const val DICTIONARY_MAX = 100_000

    enum class Problem {
        EMPTY, TOO_LONG, TOO_MANY_WORDS, TOO_MANY_ALIASES, SEPARATOR, HIDDEN_CHARACTERS, ONLY_DIGITS_OR_PUNCTUATION,
        ALIAS_HAS_COMMA, ALIAS_IS_TERM, NEGATION, ALIAS_IS_ANOTHER_TERM, ALIAS_ALREADY_USED, ALREADY_THERE, TOO_LARGE,
    }

    /**
     * [problem] is null when the entry can be saved. [other] is the canonical spelling of the entry it collides with, when that is the reason.
     * [replace] is true when the same term exists in a different case: saving replaces that spelling and keeps its aliases (the user is asked first).
     */
    class Check(val problem: Problem? = null, val other: String? = null, val replace: Boolean = false, val replaces: String? = null) {
        val ok get() = problem == null
        override fun toString() = "Check(problem=$problem)"
    }

    /** NFC, with surrounding spaces gone. The stored form. */
    fun stored(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC).trim()

    private fun hidden(text: String): Boolean {
        var i = 0; var previous = -1
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            val next = if (i + len < text.length) text.codePointAt(i + len) else -1
            if (CustomPrompt.refused(cp, previous, next)) return true
            previous = cp; i += len
        }
        return false
    }

    /** Words split on any Unicode space (a no-break or ideographic space counts), not only ASCII whitespace. */
    internal fun wordCount(text: String): Int {
        var count = 0; var inWord = false
        for (c in text) {
            val space = Character.isWhitespace(c) || Character.isSpaceChar(c)
            if (!space && !inWord) count++
            inWord = !space
        }
        return count
    }

    /** What is wrong with one term or alias (already [stored]), or null. */
    fun checkText(text: String): Problem? {
        if (text.isEmpty()) return Problem.EMPTY
        if (text.any { it == '|' || it == '\n' || it == '\r' }) return Problem.SEPARATOR
        if (hidden(text)) return Problem.HIDDEN_CHARACTERS
        if (text.codePointCount(0, text.length) > TERM_MAX) return Problem.TOO_LONG
        if (wordCount(text) > TERM_MAX_WORDS) return Problem.TOO_MANY_WORDS
        // At least one letter: a Tamil letter counts, digits and punctuation alone do not.
        if (text.codePoints().noneMatch { Character.isLetter(it) }) return Problem.ONLY_DIGITS_OR_PUNCTUATION
        return null
    }

    /** Turkish capitals lowercase to a dotted i or a plain one, so both sides drop the difference. */
    private fun plainI(text: String) = text.replace("i\u0307", "i").replace('ı', 'i')

    /**
     * The dictionary's own negation lists, stricter about what counts than the ones that hold back an offered correction, since a hit here refuses a save and
     * names must pass. Indian, Arabic, Thai and Sinhala negations count as whole words or real endings, never as a piece inside a name.
     */
    private val NEGATIVE_WHOLE = ("no nunca jamás tampoco ne pas jamais non não не нет нельзя никогда без değil yok hayır asla hiç " +
        "இல்லை அல்ல வேண்டாம் வேணாம் கூடாது கிடையாது முடியாது இயலாது नहीं नाही না নেই లేదు కాదు ಇಲ್ಲ ഇല്ല അല്ല نہیں නැ එපා " +
        "न ना मत لا لن لم ليس illai illa nahi vendam kidaiyathu mudiyathu iyalathu nahin").split(" ").map(::plainI).toSet()
    private val NEGATIVE_ENDINGS = listOf("மாட்டேன்", "மாட்டோம்", "மாட்டான்", "மாட்டாள்", "மாட்டார்", "மாட்டாய்", "மாட்டீர்கள்", "மாட்டார்கள்",
        "வில்லை", "ாமல்", "ாது", "ாத", "ியல", "matten", "maatten", "mattom", "mattar")
    /** Japanese, Chinese and Thai write without spaces, so these count wherever they stand. */
    private val NEGATIVE_PIECES = listOf("ない", "ません", "なかった", "なく", "ずに", "不", "没", "沒", "ไม่")

    private fun negative(text: String): Boolean {
        val folded = plainI(Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT))
        return NegationRules.mentionsNegation(folded) || NEGATIVE_PIECES.any { it in folded } ||
            SnippetRules.words(folded).any { word -> word in NEGATIVE_WHOLE || NEGATIVE_ENDINGS.any { word.length > it.length && word.endsWith(it) } }
    }

    /** Whether a term and a sounds-like spelling differ by a negation. Replacing one with the other would turn a sentence round, so it is never saved or done. */
    fun changesNegation(term: String, spelling: String): Boolean = negative(term) != negative(spelling)

    /** Why [DictionaryCorrector] would not use a spelling, or a [term]. The word limit is left out: a long phrase costs nothing there. A term may be a number. */
    fun skipReason(text: String, term: Boolean = false): Problem? = checkText(text)?.takeIf {
        it != Problem.TOO_MANY_WORDS && !(term && it == Problem.ONLY_DIGITS_OR_PUNCTUATION)
    }

    /** The first edited line whose sounds-like spellings would do nothing, so the editor refuses it. [Check.other] is its term. Null when all work. */
    fun unusable(entries: List<Dictionary.Entry>): Check? {
        for (entry in entries.filter { it.aliases.isNotEmpty() }) {
            val term = stored(entry.canonical)
            val aliases = entry.aliases.map(::stored)
            val problem = skipReason(term, term = true) ?: aliases.firstNotNullOfOrNull { skipReason(it) }
                ?: Problem.TOO_MANY_ALIASES.takeIf { aliases.size > ALIASES_MAX }
                ?: Problem.NEGATION.takeIf { aliases.any { changesNegation(term, it) } }
            if (problem != null) return Check(problem, term)
        }
        return null
    }

    /** The entry as the dictionary would hold it: values in NFC, an alias the same as the term ignoring case left out. */
    fun normalized(entry: Dictionary.Entry): Dictionary.Entry {
        val term = stored(entry.canonical)
        return Dictionary.Entry(term, entry.aliases.map(::stored).filter { it.isNotEmpty() && !it.equals(term, ignoreCase = true) }.distinctBy(String::lowercase))
    }

    /** The exact line [Dictionary.save] would write for [entry]. */
    fun line(entry: Dictionary.Entry): String = Dictionary.parseEntries(normalized(entry).asLine()).firstOrNull()?.asLine().orEmpty()

    /** [existing] is the dictionary as it is now. */
    fun check(entry: Dictionary.Entry, existing: List<Dictionary.Entry>): Check {
        val term = stored(entry.canonical)
        checkText(term)?.let { return Check(it) }
        if (normalized(entry).aliases.size > ALIASES_MAX) return Check(Problem.TOO_MANY_ALIASES)
        for (raw in entry.aliases) {
            val alias = stored(raw)
            if (alias.contains(',')) return Check(Problem.ALIAS_HAS_COMMA)
            checkText(alias)?.let { return Check(it) }
            if (alias.equals(term, ignoreCase = true)) return Check(Problem.ALIAS_IS_TERM)
            if (changesNegation(term, alias)) return Check(Problem.NEGATION, term)
        }
        val others = existing.filter { !it.canonical.equals(term, ignoreCase = true) }
        // A term that another entry already lists as how it sounds would be heard as two things.
        others.firstOrNull { o -> o.aliases.any { it.equals(term, ignoreCase = true) } }?.let { return Check(Problem.ALIAS_ALREADY_USED, it.canonical) }
        for (raw in entry.aliases) {
            val alias = stored(raw)
            others.firstOrNull { it.canonical.equals(alias, ignoreCase = true) }?.let { return Check(Problem.ALIAS_IS_ANOTHER_TERM, it.canonical) }
            others.firstOrNull { o -> o.aliases.any { it.equals(alias, ignoreCase = true) } }?.let { return Check(Problem.ALIAS_ALREADY_USED, it.canonical) }
        }
        val same = existing.firstOrNull { it.canonical.equals(term, ignoreCase = true) }
        val replace = same != null && same.canonical != term
        if (same != null && !replace && normalized(entry).aliases.all { a -> same.aliases.any { it.equals(a, ignoreCase = true) } }) return Check(Problem.ALREADY_THERE, same.canonical)
        if (apply(entry, existing).any { it.aliases.size > ALIASES_MAX }) return Check(Problem.TOO_MANY_ALIASES)
        if (size(apply(entry, existing)) > DICTIONARY_MAX) return Check(Problem.TOO_LARGE)
        return Check(replace = replace, replaces = same?.canonical?.takeIf { replace })
    }

    /** The dictionary after saving [entry]: a new term is added at the end; the same term (any case) is replaced in place, keeping and merging aliases. */
    fun apply(entry: Dictionary.Entry, existing: List<Dictionary.Entry>): List<Dictionary.Entry> {
        val next = normalized(entry)
        val at = existing.indexOfFirst { it.canonical.equals(next.canonical, ignoreCase = true) }
        if (at < 0) return existing + next
        val merged = Dictionary.Entry(next.canonical, (existing[at].aliases + next.aliases).distinctBy(String::lowercase).filter { !it.equals(next.canonical, ignoreCase = true) })
        return existing.toMutableList().also { it[at] = merged }
    }

    /** The saved size of a dictionary, as [Dictionary.save] writes it. */
    fun size(entries: List<Dictionary.Entry>): Int = entries.joinToString("\n") { it.asLine() }.length
}
