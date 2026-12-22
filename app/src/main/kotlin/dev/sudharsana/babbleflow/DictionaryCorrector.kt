package dev.sudharsana.babbleflow

import java.text.Normalizer
import java.util.Collections

/**
 * Replaces each saved "sounds like" spelling in recognised text with its saved term. It runs on the phone, once, on the raw words of a speech step,
 * before polishing. Pure and deterministic: no storage, nothing logged. Only spellings the person saved are matched, never anything fuzzy or phonetic.
 *
 *  * **Matching:** case is ignored (a dotted capital İ matches i, a capital I also matches the dotless ı, but i never matches ı). A space in a spelling
 *    matches any run of spaces on one line, and nothing else, so a phrase is never joined across punctuation or lines.
 *  * **Whole words only:** a letter, digit or mark on either side means "inside a word". So does a hyphen, dot, underscore, at sign or slash that leads
 *    on to one, which keeps web and email addresses whole. An apostrophe ends a word (possessives stay), except before the "t" of "don't".
 *  * **Scripts written without spaces** (Chinese, Japanese, Thai, Lao, Khmer, Burmese): a change between scripts also ends a word (a katakana name
 *    before a hiragana particle), for spellings of two characters or more. Inside a run of one script nothing is replaced.
 *  * **One pass:** leftmost first, the longest spelling at that place. A replacement is never read again. A saved term already in the text is left
 *    alone, so a term that contains its own spelling is not doubled.
 *  * **Snippets and voice commands:** a snippet cue, a snippet trigger or the voice command phrase already said is left alone, and a text is returned
 *    unchanged when replacing would still create or break a voice command.
 *  * **Never done:** a spelling that differs from its term by a negation ([DictionaryRules.changesNegation]), one that is too long or holds no
 *    letter, and a term that would call a snippet. These stay saved and do nothing.
 *  * **Bounds:** at most [PATTERNS_PER_KEY] spellings are kept per first two characters, and a result past the note limit returns the text as it was.
 */
class DictionaryCorrector(
    vocabulary: List<String>,
    snippets: SnippetIndex? = null,
    private val commandPhrase: String? = null,
) {
    private class Pattern(val cps: IntArray, val replacement: String?)

    private val spellings = HashMap<Long, MutableList<Pattern>>()
    private val terms = HashMap<Long, MutableList<Pattern>>()
    private val protectedRuns: List<List<String>> =
        snippets?.takeUnless { it.isEmpty }?.let { s -> listOf(s.cueWords) + s.entries.map { it.words } }.orEmpty() +
            listOfNotNull(commandPhrase?.let(SnippetRules::words))

    init {
        val calls = snippets?.takeUnless { it.isEmpty }?.let { s -> s.entries.map { s.cueWords + it.words } }.orEmpty()
        for (entry in Dictionary.parseEntries(vocabulary.joinToString("\n"))) {
            val term = nfc(entry.canonical)
            if (DictionaryRules.skipReason(term, term = true) != null) continue
            add(terms, pattern(term, null))
            val words = SnippetRules.words(term)
            // A term holding a cue and trigger would let an everyday word insert the snippet's text.
            if (calls.any { Collections.indexOfSubList(words, it) >= 0 }) continue
            entry.aliases.map(::nfc)
                .filter { DictionaryRules.skipReason(it) == null && !DictionaryRules.changesNegation(term, it) }
                .take(DictionaryRules.ALIASES_MAX)
                .forEach { add(spellings, pattern(it, term)) }
        }
        // Longest first. The sort is stable, so the entry saved first wins when two share a spelling.
        spellings.values.forEach { list -> list.sortByDescending { it.cps.size } }
        terms.values.forEach { list -> list.sortByDescending { it.cps.size } }
    }

    /** [checkpoint] is called every few characters and may throw to stop a long run. */
    fun correct(text: String, checkpoint: () -> Unit = {}): String {
        if (spellings.isEmpty() || text.isEmpty()) return text
        val source = codePoints(nfc(text))
        val kept = keptSpans(source, checkpoint)
        val shielded = shielded(source)
        val out = StringBuilder()
        var i = 0
        var replaced = false
        var steps = 0
        val limit = maxOf(SnippetRules.RESULT_MAX_CHARS, text.length)
        while (i < source.size) {
            if (steps++ % CHECK_EVERY == 0) checkpoint()
            if (out.length > limit) return text
            val hit = match(source, i, spellings) { pattern, end -> !(i until end).any { shielded[it] } && kept.allows(i, end) }
            if (hit == null) { out.appendCodePoint(source[i]); i++ }
            else { out.append(hit.first.replacement); i = hit.second; replaced = true }
        }
        if (!replaced || out.length > limit) return text
        val result = out.toString()
        return if (changesCommand(text, result)) text else result
    }

    /** Whether [result] reads as a command differently from [text]. Callers that join parts ask again about the joined words. */
    fun changesCommand(text: String, result: String): Boolean =
        SnippetRules.readsAsCommand(text, commandPhrase) != SnippetRules.readsAsCommand(result, commandPhrase) || commandRuns(text) != commandRuns(result)

    /** How often the voice command phrase stands in [text] as whole words. A second one is a command change the yes or no detector cannot see. */
    private fun commandRuns(text: String): Int {
        val phrase = commandPhrase?.let(SnippetRules::words).orEmpty()
        if (phrase.isEmpty()) return 0
        return SnippetRules.words(text).windowed(phrase.size).count { it == phrase }
    }

    /** For each position, the longest saved term covering it. */
    private class Spans(val start: IntArray, val end: IntArray) {
        /** A spelling may cross a term only when it holds the whole term and more. */
        fun allows(from: Int, to: Int): Boolean =
            (from until to).all { start[it] < 0 || (from <= start[it] && end[it] <= to && to - from > end[it] - start[it]) }
    }

    private fun keptSpans(source: IntArray, checkpoint: () -> Unit): Spans {
        val start = IntArray(source.size) { -1 }
        val end = IntArray(source.size) { -1 }
        for (i in source.indices) {
            if (i % CHECK_EVERY == 0) checkpoint()
            val (_, to) = match(source, i, terms) { _, _ -> true } ?: continue
            for (k in i until to) if (start[k] < 0 || to - i > end[k] - start[k]) { start[k] = i; end[k] = to }
        }
        return Spans(start, end)
    }

    private fun shielded(source: IntArray): BooleanArray {
        val out = BooleanArray(source.size)
        if (protectedRuns.isEmpty()) return out
        val text = String(source, 0, source.size)
        val tokens = SnippetRules.tokens(text)
        // Char offset to code point index, built once.
        val at = IntArray(text.length + 1)
        var chars = 0
        for (k in source.indices) { at[chars] = k; chars += Character.charCount(source[k]) }
        at[text.length] = source.size
        for (run in protectedRuns) {
            if (run.isEmpty()) continue
            for (first in 0..tokens.size - run.size) {
                if (run.indices.any { tokens[first + it].folded != run[it] }) continue
                for (k in at[tokens[first].start] until at[tokens[first + run.size - 1].end]) out[k] = true
            }
        }
        return out
    }

    /** The longest pattern of [index] that stands as whole words at [at] and passes [accept], with the position after it. */
    private inline fun match(source: IntArray, at: Int, index: Map<Long, List<Pattern>>, accept: (Pattern, Int) -> Boolean): Pair<Pattern, Int>? {
        val one = index[key(source[at], -1)]
        val two = if (at + 1 < source.size) index[key(source[at], source[at + 1])] else null
        // Two character keys hold every longer pattern, so they are always tried before the one character ones.
        for (list in arrayOf(two, one)) for (pattern in list.orEmpty()) {
            val end = endOf(source, at, pattern.cps)
            if (end >= 0 && startsWord(source, at, pattern.cps.size) && endsWord(source, end, pattern.cps.size) && accept(pattern, end)) return pattern to end
        }
        return null
    }

    private companion object {
        const val PATTERNS_PER_KEY = 1_000
        const val CHECK_EVERY = 64
        const val SPACE = ' '.code
        const val JOINERS = "-_.@/\\‐‑"
        const val APOSTROPHES = "'’ʼ"

        fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

        fun codePoints(text: String): IntArray {
            val out = IntArray(text.codePointCount(0, text.length))
            var i = 0
            for (k in out.indices) { out[k] = text.codePointAt(i); i += Character.charCount(out[k]) }
            return out
        }

        /** A space on the same line. */
        fun isGap(cp: Int) = (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) && cp != '\n'.code && cp != '\r'.code && cp != 0x2028 && cp != 0x2029

        /** A pattern with every run of spaces as one [SPACE]. */
        fun pattern(text: String, replacement: String?): Pattern {
            val out = ArrayList<Int>()
            for (cp in codePoints(text.trim())) {
                if (!isGap(cp)) out += cp else if (out.lastOrNull() != SPACE) out += SPACE
            }
            return Pattern(out.toIntArray(), replacement)
        }

        fun add(index: HashMap<Long, MutableList<Pattern>>, pattern: Pattern) {
            if (pattern.cps.isEmpty()) return
            val list = index.getOrPut(key(pattern.cps[0], pattern.cps.getOrElse(1) { -1 })) { mutableListOf() }
            if (list.size < PATTERNS_PER_KEY) list.add(pattern)
        }

        /** A coarse form for lookup only; [same] decides. */
        fun fold(cp: Int): Int = when {
            cp < 0 -> cp
            isGap(cp) -> SPACE
            isOneOf(cp, APOSTROPHES) -> '\''.code
            else -> Character.toLowerCase(cp).let { if (it == 'ı'.code) 'i'.code else if (it == 'ς'.code) 'σ'.code else it }
        }

        fun key(first: Int, second: Int): Long = (fold(first).toLong() shl 32) or (fold(second).toLong() and 0xffffffffL)

        fun same(a: Int, b: Int): Boolean {
            if (a == b) return true
            if (isOneOf(a, APOSTROPHES) && isOneOf(b, APOSTROPHES)) return true
            val x = Character.toLowerCase(a)
            val y = Character.toLowerCase(b)
            if (x == y) return true
            if ((a == 'I'.code && b == 'ı'.code) || (a == 'ı'.code && b == 'I'.code)) return true
            return (x == 'σ'.code && y == 'ς'.code) || (x == 'ς'.code && y == 'σ'.code)
        }

        fun endOf(source: IntArray, at: Int, pattern: IntArray): Int {
            var i = at
            for (p in pattern) {
                if (i >= source.size) return -1
                if (p == SPACE) {
                    if (!isGap(source[i])) return -1
                    while (i < source.size && isGap(source[i])) i++
                } else {
                    if (!same(p, source[i])) return -1
                    i++
                }
            }
            return i
        }

        fun isOneOf(cp: Int, set: String) = cp <= 0xFFFF && cp.toChar() in set

        fun wordChar(cp: Int) = SnippetRules.wordChar(cp) || cp == 0x200C || cp == 0x200D

        fun mark(cp: Int) = Character.getType(cp).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() }

        /** 0 for a script written with spaces, else one number per script written without them. */
        fun spaceless(cp: Int): Int {
            // The long vowel mark and the repetition mark belong to no one script in Unicode.
            if (cp == 0x30FC || cp == 0xFF70) return 3
            if (cp == 0x3005 || cp == 0x3006) return 1
            return when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN -> 1
                Character.UnicodeScript.HIRAGANA -> 2
                Character.UnicodeScript.KATAKANA -> 3
                Character.UnicodeScript.THAI -> 4
                Character.UnicodeScript.LAO -> 5
                Character.UnicodeScript.KHMER -> 6
                Character.UnicodeScript.MYANMAR -> 7
                else -> 0
            }
        }

        fun scriptChange(outside: Int, edge: Int, length: Int): Boolean {
            val a = spaceless(outside)
            val b = spaceless(edge)
            return length > 1 && a != b && !mark(outside)
        }

        fun startsWord(source: IntArray, at: Int, length: Int): Boolean {
            if (at == 0) return true
            val before = source[at - 1]
            if (wordChar(before)) return wordChar(source[at]) && scriptChange(before, source[at], length)
            return !(isOneOf(before, JOINERS) && at >= 2 && wordChar(source[at - 2]))
        }

        fun endsWord(source: IntArray, end: Int, length: Int): Boolean {
            if (end >= source.size) return true
            val after = source[end]
            if (wordChar(after)) return wordChar(source[end - 1]) && scriptChange(after, source[end - 1], length)
            val next = if (end + 1 < source.size) source[end + 1] else -1
            if (isOneOf(after, JOINERS) && next >= 0 && wordChar(next)) return false
            val contraction = isOneOf(after, APOSTROPHES) && (next == 't'.code || next == 'T'.code) && (end + 2 >= source.size || !wordChar(source[end + 2]))
            return !contraction
        }
    }
}
