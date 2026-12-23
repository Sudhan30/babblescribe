package dev.sudharsana.babbleflow

/**
 * The pure rules of polishing through a connection (ADR-009, amendment of 2026-12-21): how big one request may be, how many tokens its answer may
 * use and how long it may take. Polishing returns the whole text, so the limit is the OUTPUT, not the input window. The phone model and the paired
 * server have their own limits and never use these.
 */
internal object CloudPolishPlan {
    /** The most output tokens any request asks for: every preset accepts it. */
    const val MAX_OUTPUT_TOKENS = 8_192
    /** Room in the output budget for reasoning tokens, at least. */
    const val MIN_HEADROOM_TOKENS = 1_024
    /** The most text, in estimated tokens, one request carries: the output budget less the headroom. */
    const val PART_TOKENS = MAX_OUTPUT_TOKENS - MIN_HEADROOM_TOKENS
    /** A Custom answer may be twice its text, so a Custom part is half as big. */
    const val CUSTOM_PART_TOKENS = PART_TOKENS / 2
    /** The longest a large request is waited for. */
    const val MAX_SECONDS = 180L
    /** A cached or filed piece of an answer. The store refuses more than 10,000 characters and a server restore reads at most 40,000 bytes. */
    const val STORE_CHARS = 8_000

    /**
     * An estimate of the tokens a cloud model needs to write [text] back, by script, with a margin over what the tokenizers of the presets use.
     * Latin text is near 0.22 tokens per character; Indic scripts and Thai cost far more, so a plain character count would cut far too large.
     */
    fun estimateTokens(text: String): Int {
        var hundredths = 0L; var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); i += Character.charCount(cp)
            hundredths += when {
                cp < 128 -> if (cp in '0'.code..'9'.code) 50 else 27
                cp < 0x370 -> 50 // accented Latin and combining marks
                cp < 0x590 -> 60 // Greek, Cyrillic, Armenian
                cp < 0x900 -> 80 // Hebrew, Arabic
                cp < 0x10A0 -> 150 // Devanagari, Tamil and the other Indic scripts, Thai, Lao, Tibetan, Burmese
                cp < 0x1100 -> 60 // Georgian
                cp < 0x1200 -> 110 // Hangul letters
                cp in 0x1780..0x1CFF -> 150 // Khmer and its neighbours
                cp in 0x2000..0x206F -> 100 // general punctuation
                cp in 0x2E80..0x9FFF || cp in 0xAC00..0xD7FF || cp in 0xF900..0xFAFF || cp in 0xFF00..0xFFEF || cp >= 0x20000 -> 110 // Chinese, Japanese, Korean
                else -> 200 // emoji and everything unusual
            }
        }
        return ((hundredths + 99) / 100).toInt()
    }

    /** The output budget of one request for [text]: the text's own estimate plus room, never above [MAX_OUTPUT_TOKENS]. */
    fun outputTokens(text: String): Int {
        val estimate = estimateTokens(text)
        return (estimate.toLong() + maxOf(MIN_HEADROOM_TOKENS, estimate / 4)).coerceIn(512L, MAX_OUTPUT_TOKENS.toLong()).toInt()
    }

    /** How long a large part may take: 12 s plus the text at 40 tokens per second, at most [MAX_SECONDS]. */
    fun seconds(text: String): Long = minOf(MAX_SECONDS, 12L + estimateTokens(text) / 40)

    /** [text] in pieces of at most [max] characters that join back to it exactly, never splitting a surrogate pair. Always at least one piece. */
    fun pieces(text: String, max: Int = STORE_CHARS): List<String> {
        val out = mutableListOf<String>(); var from = 0
        while (text.length - from > max) {
            var to = from + max
            if (Character.isHighSurrogate(text[to - 1])) to--
            out += text.substring(from, to); from = to
        }
        out += text.substring(from)
        return out
    }

    /**
     * What stands between two polished parts, [left] and [right], whose words were [before] and [after]. Parts are cut at a space wherever it
     * falls, so usually in the middle of a sentence, and that is not a new line. A new line is kept only where the words had one that ends a
     * paragraph: a blank line, or a line break after a sentence. A transcript is also broken where one recorded chunk ends and the next begins,
     * which can be in the middle of a sentence. A list or a heading keeps its new line, so does every [custom] part: its style may make
     * lines of its own that the words never had. [left] is at least the last line of the part before.
     */
    fun join(before: String, after: String, left: String, right: String, custom: Boolean = false): String {
        val lines = custom || LINE_MARKER.containsMatchIn(right) || LINE_MARKER.containsMatchIn(left.substringAfterLast('\n'))
        val gap = before.takeLastWhile { it.isWhitespace() } + after.takeWhile { it.isWhitespace() }
        val breaks = gap.count { it == '\n' }
        if (breaks > 1) return "\n\n"
        if (lines) return "\n"
        if (breaks == 1 && before.trimEnd().trimEnd { it in CLOSERS }.lastOrNull()?.let { it in SENTENCE_ENDS } == true) return "\n"
        // No space in the words: the cut was inside a word. A line break between characters of a script without spaces adds none either.
        if (gap.isEmpty()) return ""
        return if (breaks == 1 && left.isNotEmpty() && right.isNotEmpty() && unspaced(left.codePointBefore(left.length)) && unspaced(right.codePointAt(0))) "" else " "
    }

    /** The start of a list item, a heading, a quote or a table row. */
    private val LINE_MARKER = Regex("^[ \\t]*(?:(?:[-*+•‣◦]|#{1,6}|[0-9]{1,2}[.)]|[A-Za-z]\\))[ \\t]|[0-9]{1,2}[、．）]|[0-9]{1,2}[.)][\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]|[・>|])")
    private const val SENTENCE_ENDS = ".!?…。！？｡؟۔।॥။។"
    /** Sentence ends that no space follows. */
    private const val WIDE_ENDS = "。！？"
    private const val CLOSERS = "\"')]}”’»」』）"

    /** Chinese and Japanese, and their full width punctuation. Thai, Khmer, Lao and Burmese have no spaces inside a phrase, but put one between phrases. */
    private fun unspaced(cp: Int) = cp == 0x30FC || cp in 0x3000..0x303F || cp in 0xFF00..0xFF65 || Character.UnicodeScript.of(cp) in CHINESE_AND_JAPANESE

    private val CHINESE_AND_JAPANESE = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)

    /** Whether [window] can be cut before [at] after a sentence: past the quotes and brackets that close it. */
    private fun endsSentence(window: String, at: Int): Boolean {
        if (window[at] in CLOSERS || window[at] in WIDE_ENDS) return false
        var last = at - 1
        while (last > 0 && window[last] in CLOSERS) last--
        return window[last] in WIDE_ENDS || window[at] == ' ' && window[last] in ".!?"
    }

    /**
     * [text] as the parts a note is filed in, which its readers join with a new line: cut at a new line, else after a sentence, else at a space, and
     * the character cut at becomes that new line. A full width sentence end has no space after it, so there the new line is added. Text with no
     * such place is cut at [max].
     */
    fun lines(text: String, max: Int = STORE_CHARS): List<String> {
        val out = mutableListOf<String>(); var from = 0
        while (text.length - from > max) {
            val window = text.substring(from, from + max + 1)
            var at = window.lastIndexOf('\n').takeIf { it > max / 2 }
            if (at == null) {
                val sentence = window.indices.lastOrNull { it > max / 2 && endsSentence(window, it) }
                if (sentence != null && window[sentence] != ' ') { out += text.substring(from, from + sentence); from += sentence; continue }
                at = sentence
            }
            if (at == null) at = window.lastIndexOf(' ').takeIf { it > max / 2 }
            if (at != null) { out += text.substring(from, from + at); from += at + 1 }
            else {
                var to = from + max
                if (Character.isHighSurrogate(text[to - 1])) to--
                out += text.substring(from, to); from = to
            }
        }
        out += text.substring(from)
        return out
    }

    /**
     * A large Custom part that came back with under half of its letters and digits lost words that no finish reason admitted. Custom reshapes the
     * text, so this is the only check for lost words it can have. Light and Polished parts are checked section by section ([AlignedSectionCheck]).
     */
    fun lostText(raw: String, answer: String): Boolean = 2 * words(answer) < words(raw)

    private fun words(text: String): Int {
        var n = 0; var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) n++
        }
        return n
    }
}

/** A successful reply that holds no usable answer: refused for safety, empty, unreadable or too big. A large part is asked again in sections. */
internal open class UnusableAnswer(message: String = "Incomplete polishing") : IllegalStateException(message)

/** The service cut its answer short (finish reason length or max tokens). */
internal class TruncatedAnswer : UnusableAnswer()

private val TIMEOUT_STATUSES = setOf(408, 504, 524)

/** What a service says when the text or the output budget is too big for the model. Matched in its error body, never shown. */
private val SIZE_WORDS = listOf("context_length", "context length", "context window", "too long", "too large", "too many tokens", "maximum number of tokens",
    "max_tokens", "max_completion_tokens", "max_output_tokens", "maxoutputtokens")

/** Some services answer 429 when one request is bigger than the minute's allowance: smaller requests can still pass. Matched, never shown. */
private val REQUEST_SIZE_WORDS = listOf("request too large", "request_too_large", "reduce your message size", "reduce the length")

/** True when a connection's error answer says the request was too big for it. A refused parameter is not a size. */
internal fun saysTooLarge(code: Int, body: String): Boolean {
    val said = body.take(4096).lowercase()
    return when (code) {
        400, 422 -> "unsupported" !in said && "not supported" !in said && SIZE_WORDS.any { it in said }
        429 -> REQUEST_SIZE_WORDS.any { it in said }
        else -> false
    }
}

/**
 * The failures of a large part that asking for its sections can cure: an unusable or cut off answer, a time out, a refusal for size. A refused
 * answer is marked by the caller. A connection that was never made is not one, and neither is a key, an allowance, a refused model or a busy or
 * broken service.
 */
internal fun splitsPart(e: Throwable): Boolean = when (e) {
    is UnusableAnswer, is kotlinx.coroutines.TimeoutCancellationException -> true
    is java.io.InterruptedIOException -> e.message.orEmpty().let { !it.startsWith("failed to connect", true) && !it.startsWith("connect timed out", true) }
    is CleanupHttpException -> !e.modelRefused && (e.tooLarge || e.code in TIMEOUT_STATUSES)
    else -> false
}

/** Of those, the ones that say the request itself was too much for the step: a cut off answer, a time out, a refusal for size. */
internal fun tooBigForOneRequest(e: Throwable): Boolean = splitsPart(e) && (e !is UnusableAnswer || e is TruncatedAnswer)
