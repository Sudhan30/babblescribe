package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.util.Locale

/**
 * ADR-010 BW-006: what a trigger, an expansion and a cue may be, and which pairs collide. Pure: no Android types, no storage, nothing logged.
 * The character rules are [CustomPrompt]'s (no controls, bidi controls, invisible or private use characters; ZWJ and ZWNJ only between letters of
 * scripts that need them, which keeps Tamil intact).
 */
object SnippetRules {
    const val MAX_SNIPPETS = 200
    const val TRIGGER_MIN = 2
    const val TRIGGER_MAX = 60
    const val TRIGGER_MAX_WORDS = 8
    const val EXPANSION_MAX = 4_000
    const val CUE_MIN = 2
    const val CUE_MAX = 30
    const val CUE_MAX_WORDS = 3
    /** The saved file may not exceed this, so 200 long expansions can be refused with a plain message. */
    const val FILE_MAX_BYTES = 1_000_000
    const val MAX_PER_TAKE = 20
    /** The note limit (ADR-006): an expansion that would push a take past it is left as spoken. */
    const val RESULT_MAX_CHARS = 100_000

    enum class Problem {
        EMPTY, TOO_SHORT, TOO_LONG, TOO_MANY_WORDS, ONLY_DIGITS_OR_PUNCTUATION, HIDDEN_CHARACTERS, LINE_BREAK,
        DUPLICATE, CONTAINS_CUE, CONTAINS_COMMAND, EXPANSION_HAS_COMMAND, TOO_MANY_SNIPPETS, TOO_LARGE, CUE_COLLIDES, CUE_IS_COMMAND,
    }
    enum class Warning { LONGER_WINS, ONE_WORD }

    /** [problem] is null when the value is fine. [other] is the id of the snippet it collides with, when that is the reason. */
    class Check(val problem: Problem? = null, val other: String? = null, val warnings: List<Warning> = emptyList()) { val ok get() = problem == null }

    // --- characters ---

    /** NFC with line endings turned into `\\n`. The stored form. */
    fun stored(text: String) = Normalizer.normalize(text.replace("\r\n", "\n").replace('\r', '\n'), Normalizer.Form.NFC)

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

    // --- matching form (shared with SnippetMatcher) ---

    /** Letters, digits and combining marks. ZWJ and ZWNJ count only inside a word. A plain `isLetterOrDigit` would split a Tamil word at its vowel signs. */
    internal fun wordChar(cp: Int): Boolean =
        cp >= 0 && (Character.isLetterOrDigit(cp) || Character.getType(cp).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() })

    /** One word of a text: its folded form and where it sat in the original. */
    internal class Token(val folded: String, val start: Int, val end: Int)

    internal fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        var start = -1
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            val joiner = cp == 0x200C || cp == 0x200D
            val next = if (i + len < text.length) text.codePointAt(i + len) else -1
            val inWord = wordChar(cp) || (joiner && start >= 0 && wordChar(next))
            if (inWord) { if (start < 0) start = i }
            else if (start >= 0) { out += Token(fold(text.substring(start, i)), start, i); start = -1 }
            i += len
        }
        if (start >= 0) out += Token(fold(text.substring(start)), start, text.length)
        return out
    }
    private fun fold(word: String) = Normalizer.normalize(word, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    /** A text as its folded words only: case, punctuation and spacing do not matter. */
    internal fun words(text: String): List<String> = tokens(text).map { it.folded }

    private fun containsRun(haystack: List<String>, needle: List<String>): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        for (i in 0..haystack.size - needle.size) if (haystack.subList(i, i + needle.size) == needle) return true
        return false
    }

    /**
     * Whether the floating mic's command detector would take [text] as a command ([CommandProcessor.extractCommand] and [CommandProcessor.extractTrailingCommand],
     * which match the phrase without whole word boundaries and fail on Tamil vowel signs). Whole word matching alone would miss what that detector finds.
     */
    internal fun readsAsCommand(text: String, phrase: String?): Boolean {
        if (phrase.isNullOrBlank()) return false
        return CommandProcessor.extractCommand(text, phrase) != null || CommandProcessor.extractTrailingCommand(text, phrase) != null
    }

    /** An expansion that holds the command phrase as whole words, or that the floating mic detector would read as a command. */
    internal fun expansionCarriesCommand(expansion: String, command: String?): Boolean {
        val commandWords = command?.let(::words).orEmpty()
        return containsRun(words(expansion), commandWords) || readsAsCommand(expansion, command)
    }

    // --- fields ---

    fun checkTrigger(raw: String): Problem? {
        val text = stored(raw)
        if (text.isBlank()) return Problem.EMPTY
        if (text.any { it == '\n' || it == '\t' }) return Problem.LINE_BREAK
        if (hidden(text)) return Problem.HIDDEN_CHARACTERS
        val count = text.codePointCount(0, text.length)
        if (count < TRIGGER_MIN) return Problem.TOO_SHORT
        if (count > TRIGGER_MAX) return Problem.TOO_LONG
        val w = words(text)
        if (w.isEmpty() || w.all { word -> word.all { it.isDigit() } }) return Problem.ONLY_DIGITS_OR_PUNCTUATION
        if (w.size > TRIGGER_MAX_WORDS) return Problem.TOO_MANY_WORDS
        return null
    }

    fun checkExpansion(raw: String): Problem? {
        val text = stored(raw)
        if (text.isBlank()) return Problem.EMPTY
        if (text.codePointCount(0, text.length) > EXPANSION_MAX) return Problem.TOO_LONG
        if (hidden(text)) return Problem.HIDDEN_CHARACTERS
        return null
    }

    // --- collisions ---

    /**
     * Whether [candidate] can join [existing] (which does not include it; pass the others when editing). [cue] is the spoken cue and [command] the
     * voice command trigger phrase when voice commands are on, else null or blank.
     */
    fun check(candidate: Snippet, existing: List<Snippet>, cue: String, command: String?): Check {
        checkTrigger(candidate.trigger)?.let { return Check(it) }
        checkExpansion(candidate.expansion)?.let { return Check(it) }
        if (existing.count { it.id != candidate.id } >= MAX_SNIPPETS) return Check(Problem.TOO_MANY_SNIPPETS)
        val trigger = words(candidate.trigger)
        existing.firstOrNull { it.id != candidate.id && words(it.trigger) == trigger }?.let { return Check(Problem.DUPLICATE, it.id) }
        if (containsRun(trigger, words(cue))) return Check(Problem.CONTAINS_CUE)
        val commandWords = command?.let(::words).orEmpty()
        if (commandWords.isNotEmpty()) {
            if (containsRun(trigger, commandWords)) return Check(Problem.CONTAINS_COMMAND)
            if (expansionCarriesCommand(candidate.expansion, command)) return Check(Problem.EXPANSION_HAS_COMMAND)
        }
        val warnings = mutableListOf<Warning>()
        val others = existing.filter { it.id != candidate.id }.map { words(it.trigger) }
        if (others.any { it.size != trigger.size && (it.take(trigger.size) == trigger || trigger.take(it.size) == it) }) warnings += Warning.LONGER_WINS
        if (trigger.size == 1) warnings += Warning.ONE_WORD
        return Check(warnings = warnings)
    }

    /** A cue is the user's choice in any language or script. It may not collide with a trigger or the voice command phrase. */
    fun checkCue(raw: String, items: List<Snippet>, command: String?): Check {
        val text = stored(raw)
        if (text.isBlank()) return Check(Problem.EMPTY)
        if (text.any { it == '\n' || it == '\t' }) return Check(Problem.LINE_BREAK)
        if (hidden(text)) return Check(Problem.HIDDEN_CHARACTERS)
        val count = text.codePointCount(0, text.length)
        if (count < CUE_MIN) return Check(Problem.TOO_SHORT)
        if (count > CUE_MAX) return Check(Problem.TOO_LONG)
        val w = words(text)
        if (w.isEmpty() || w.all { word -> word.all { it.isDigit() } }) return Check(Problem.ONLY_DIGITS_OR_PUNCTUATION)
        if (w.size > CUE_MAX_WORDS) return Check(Problem.TOO_MANY_WORDS)
        val commandWords = command?.let(::words).orEmpty()
        if (commandWords.isNotEmpty() && (containsRun(w, commandWords) || containsRun(commandWords, w))) return Check(Problem.CUE_IS_COMMAND)
        items.firstOrNull { containsRun(words(it.trigger), w) }?.let { return Check(Problem.CUE_COLLIDES, it.id) }
        return Check()
    }

    /**
     * Restored or loaded items, checked again one by one in order against those already accepted. Returns the accepted items and the ids refused,
     * so a hand edited or older file can never bring in a collision or an expansion that carries the voice command phrase.
     */
    fun revalidate(items: List<Snippet>, cue: String, command: String?): Pair<List<Snippet>, List<String>> {
        val accepted = mutableListOf<Snippet>(); val refused = mutableListOf<String>()
        for (item in items) {
            if (accepted.any { it.id == item.id } || !check(item, accepted, cue, command).ok) refused += item.id else accepted += item
        }
        return accepted to refused
    }

    /** The encoded size of a set, exactly as the store measures it. */
    fun encodedSize(set: SnippetSet): Int = SnippetStore.encode(set).size
}
