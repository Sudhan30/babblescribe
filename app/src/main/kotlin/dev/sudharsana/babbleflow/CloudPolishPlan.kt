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
    /** The longest a large request is waited for. */
    const val MAX_SECONDS = 360L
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

    /** How long a large part may take: 20 s plus the text at a slow 25 tokens per second, at most [MAX_SECONDS]. */
    fun seconds(text: String): Long = minOf(MAX_SECONDS, 20L + estimateTokens(text) / 25)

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
     * [text] as the parts a note is filed in, which its readers join with a new line: cut at a new line, else after a sentence, else at a space, and
     * the character cut at becomes that new line. Text with no such place is cut at [max].
     */
    fun lines(text: String, max: Int = STORE_CHARS): List<String> {
        val out = mutableListOf<String>(); var from = 0
        while (text.length - from > max) {
            val window = text.substring(from, from + max + 1)
            var at = window.lastIndexOf('\n').takeIf { it > max / 2 }
            if (at == null) at = window.indices.lastOrNull { it > max / 2 && window[it] == ' ' && window[it - 1] in ".!?" }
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
     * A large part that came back with under half of its letters and digits lost words that no finish reason admitted, for example when a server cut
     * the input to its own window. Light and Polished only remove fillers and corrections, so this is never a good answer.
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

/** The service cut its answer short (finish reason length or max tokens). It reads as any bad answer, and a large part is asked again in sections. */
internal class TruncatedAnswer : IllegalStateException("Incomplete polishing")
