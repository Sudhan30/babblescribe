package dev.sudharsana.babbleflow

/** What expanding a take did. [used] counts the expansions made. Never prints the text: it can hold an address or an account detail. */
data class SnippetExpansion(val text: String, val used: Int) {
    val changed get() = used > 0
    override fun toString() = "SnippetExpansion(used=$used)"
}

/**
 * The snippets of one take, prepared once: the cue and the voice command phrase folded to words, every trigger folded to words and filed by its first word
 * (longest first), and any snippet whose expansion carries the voice command phrase left out. With no cue or no usable snippet it [isEmpty], and
 * nothing matches: [SnippetMatcher.expand] and [SnippetMatcher.isWholeTake] agree on that.
 */
class SnippetIndex private constructor(
    internal val cueWords: List<String>, internal val commandWords: List<String>, internal val entries: List<Entry>,
) {
    internal class Entry(val snippet: Snippet, val words: List<String>)

    internal val byFirstWord: Map<String, List<Entry>> = entries.groupBy { it.words.first() }.mapValues { (_, list) -> list.sortedByDescending { it.words.size } }
    val isEmpty get() = cueWords.isEmpty() || entries.isEmpty()
    override fun toString() = "SnippetIndex(snippets=${entries.size})"

    companion object {
        val EMPTY = SnippetIndex(emptyList(), emptyList(), emptyList())
        /** [command] is the voice command trigger phrase while voice commands are on, else null. */
        fun build(snippets: List<Snippet>, cue: String, command: String? = null): SnippetIndex {
            val cueWords = SnippetRules.words(cue)
            if (cueWords.isEmpty() || snippets.isEmpty()) return EMPTY
            val commandWords = command?.let(SnippetRules::words).orEmpty()
            val entries = snippets.map { Entry(it, SnippetRules.words(it.trigger)) }.filter { it.words.isNotEmpty() }
                // An expansion carrying the command phrase is never inserted, so it can never smuggle in a command.
                .filter { (commandWords.isEmpty() || SnippetMatcher.indexOf(SnippetRules.words(it.snippet.expansion), commandWords, 0) < 0) && !SnippetRules.readsAsCommand(it.snippet.expansion, command) }
            return SnippetIndex(cueWords, commandWords, entries)
        }
        fun build(set: SnippetSet, command: String? = null) = build(set.items, set.cue, command)
    }
}

/**
 * ADR-010 BW-006: replaces a spoken trigger with its expansion, only in two forms, and never anywhere else. Pure and deterministic: no storage,
 * no clipboard, nothing logged, no text kept.
 *
 *  * **Whole take:** the entire take, ignoring spaces and punctuation at both ends, is a trigger, optionally preceded by the cue. The result is the
 *    expansion exactly, with no punctuation added.
 *  * **Cue then trigger inside a take:** the cue, then a trigger, as whole words, anywhere. The replaced span covers exactly the cue, the trigger and the
 *    separators between them, so the punctuation around it stays as polishing wrote it.
 *
 * Text and patterns compare as words after NFKC and `Locale.ROOT` case folding; any run of non-word characters is one separator. A word is letters,
 * digits and combining marks (Tamil vowel signs are combining marks, so a boundary is never found inside a Tamil word). The longest trigger wins,
 * matches never overlap, an expansion is never scanned again, and at most [SnippetRules.MAX_PER_TAKE] are made, with the result held to
 * [SnippetRules.RESULT_MAX_CHARS]; past either the rest stays as spoken.
 *
 * **What was said decides.** When a take was polished, the polished text is what is edited, but an occurrence is replaced only if the same cue and trigger
 * also appear in the raw recognition ([expand]'s `raw`). A polishing model that writes "snippet home address" on its own therefore inserts nothing.
 */
object SnippetMatcher {
    private class Match(val entry: SnippetIndex.Entry, val spanStart: Int, val spanEnd: Int, val next: Int)

    internal fun indexOf(haystack: List<String>, needle: List<String>, from: Int): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (i in from..haystack.size - needle.size) if (startsWith(haystack, i, needle)) return i
        return -1
    }
    private fun startsWith(words: List<String>, at: Int, prefix: List<String>): Boolean {
        if (at + prefix.size > words.size) return false
        for (k in prefix.indices) if (words[at + k] != prefix[k]) return false
        return true
    }

    /** The trigger the whole take is, with or without the cue before it. */
    private fun wholeTake(folded: List<String>, index: SnippetIndex): SnippetIndex.Entry? {
        if (folded.isEmpty()) return null
        val body = if (startsWith(folded, 0, index.cueWords) && folded.size > index.cueWords.size) folded.subList(index.cueWords.size, folded.size) else folded
        val candidates = index.byFirstWord[body.first()].orEmpty()
        candidates.firstOrNull { it.words == body }?.let { return it }
        // A trigger may itself begin with the cue's words only if it were refused at save; a take that is only the cue's words and a trigger is covered above.
        return candidates.firstOrNull { it.words == folded }
    }

    /** Cue then trigger, left to right, longest trigger first, never overlapping. */
    private fun inline(tokens: List<SnippetRules.Token>, folded: List<String>, index: SnippetIndex): List<Match> {
        val out = ArrayList<Match>()
        var i = 0
        while (i < folded.size) {
            if (!startsWith(folded, i, index.cueWords)) { i++; continue }
            val at = i + index.cueWords.size
            val hit = if (at < folded.size) index.byFirstWord[folded[at]]?.firstOrNull { startsWith(folded, at, it.words) } else null
            if (hit == null) { i++; continue }
            val last = at + hit.words.size - 1
            out += Match(hit, tokens[i].start, tokens[last].end, last + 1)
            i = last + 1
        }
        return out
    }

    private fun hasCommand(folded: List<String>, index: SnippetIndex) = index.commandWords.isNotEmpty() && indexOf(folded, index.commandWords, 0) >= 0

    /**
     * [raw] is the raw recognition when [text] is a polished version of it: only what was said can be expanded. Without it, [text] is trusted as spoken.
     * A take that contains the voice command phrase, in [text] or in [raw], is left alone: the command wins.
     */
    fun expand(text: String, index: SnippetIndex, raw: String? = null): SnippetExpansion {
        if (index.isEmpty || text.isBlank()) return SnippetExpansion(text, 0)
        val tokens = SnippetRules.tokens(text)
        if (tokens.isEmpty()) return SnippetExpansion(text, 0)
        val folded = tokens.map { it.folded }
        if (hasCommand(folded, index)) return SnippetExpansion(text, 0)

        // What was said: the budget of each snippet's occurrences in the raw recognition.
        var rawWhole: SnippetIndex.Entry? = null
        val budget = HashMap<String, Int>()
        if (raw != null) {
            val rawTokens = SnippetRules.tokens(raw)
            val rawFolded = rawTokens.map { it.folded }
            if (hasCommand(rawFolded, index)) return SnippetExpansion(text, 0)
            rawWhole = wholeTake(rawFolded, index)
            inline(rawTokens, rawFolded, index).forEach { budget.merge(it.entry.snippet.id, 1, Int::plus) }
        }

        // Whole take: the cue is optional, and the raw recognition must have been that same whole take.
        wholeTake(folded, index)?.let { whole ->
            if (raw == null || rawWhole?.snippet?.id == whole.snippet.id) return SnippetExpansion(whole.snippet.expansion, 1)
        }

        val out = StringBuilder()
        var copied = 0
        var used = 0
        for (m in inline(tokens, folded, index)) {
            if (used >= SnippetRules.MAX_PER_TAKE) break
            if (raw != null) { val left = budget[m.entry.snippet.id] ?: 0; if (left <= 0) continue; budget[m.entry.snippet.id] = left - 1 }
            val expansion = m.entry.snippet.expansion
            if (out.length + (m.spanStart - copied) + expansion.length + (text.length - m.spanEnd) > SnippetRules.RESULT_MAX_CHARS) break
            out.append(text, copied, m.spanStart).append(expansion)
            copied = m.spanEnd
            used++
        }
        if (used == 0) return SnippetExpansion(text, 0)
        out.append(text, copied, text.length)
        return SnippetExpansion(out.toString(), used)
    }

    /** True when the raw recognition alone already is a whole take trigger, so polishing can be skipped. Agrees with [expand] on a blank cue: false. */
    fun isWholeTake(raw: String, index: SnippetIndex): Boolean {
        if (index.isEmpty) return false
        val folded = SnippetRules.words(raw)
        if (folded.isEmpty() || hasCommand(folded, index)) return false
        return wholeTake(folded, index) != null
    }

    // Convenience forms that build the index on the spot.
    fun expand(text: String, snippets: List<Snippet>, cue: String, command: String? = null, raw: String? = null) =
        expand(text, SnippetIndex.build(snippets, cue, command), raw)
    fun isWholeTake(raw: String, snippets: List<Snippet>, cue: String, command: String? = null) =
        isWholeTake(raw, SnippetIndex.build(snippets, cue, command))
}
