package dev.sudharsana.babbleflow

import kotlin.math.ceil
import kotlin.math.max

/**
 * The pure rules of polishing on this phone (design onphone-polishing sections 4, 8 and 9): how big a section is, how long it may take, how many
 * tokens it may produce and when the phone is too hot, too low or too short of memory to start. Nothing here reads the system: the caller passes
 * what it read, so every edge is testable.
 */
object LocalPolishPlan {
    /** Characters per section on the phone (the server's 1,500 is sized for a GPU). It bounds latency and keeps each request small. */
    const val SECTION_CHARS = 600
    /** The engine and its process stay up this long after the last section, then both go and all native memory returns. */
    const val IDLE_MS = 90_000L
    /** After a cancel the running call gets this long to stop; then the process is killed (never a close in the middle of a native call). */
    const val CANCEL_GRACE_MS = 2_000L
    /** The speed assumed before the speed test has run. */
    const val DEFAULT_TOKENS_PER_SECOND = 10.0
    /**
     * Extra time for the first section of a take: the engine starts then. The runtime's docs say up to 10 seconds for a small file; the 3.6 GB E4B file
     * took 14 to 25 seconds to load on the emulator, so the start gets 30 (a timeout here ends the process and the next section starts cold again).
     */
    const val ENGINE_START_MS = 30_000L
    /** The context window the engine is started with, in tokens: the prompt, the section and the answer all have to fit. */
    const val CONTEXT_TOKENS = 4096
    /** The one word the warm-up polishes, and the user message that carries it (the same fields as a real request, with no user text). */
    const val WARMUP_CHARS = 5
    const val WARMUP_USER = """{"target":"Hello","before_context":"","after_context":"","language":"en","dictionary":[]}"""
    /** The warm-up asks for one token: it only has to get the engine loaded. */
    const val WARMUP_MAX_TOKENS = 1
    /** The bounds a request must stay inside (the service refuses anything else with a clear answer). */
    const val MIN_DEADLINE_MS = 1_000L
    const val MAX_DEADLINE_MS = 600_000L
    const val MAX_OUTPUT_TOKENS = 8_192
    /** After a cancel or at idle the engine gets this long to close; then the process exits anyway. */
    const val CLOSE_GRACE_MS = 3_000L
    /** PowerManager.THERMAL_STATUS_SEVERE. */
    const val THERMAL_SEVERE = 3
    const val BATTERY_LOW_PERCENT = 15

    /**
     * About two tokens per character, plus room: Indic and Arabic scripts need far more than the half token per character that Latin text does
     * (a smaller budget cancelled Tamil and Hindi answers on the emulator). It stops a runaway answer; it is not meant to be reached.
     */
    fun maxOutputTokens(chars: Int): Int = chars.coerceAtLeast(0) * 2 + 64

    /**
     * The prompt is read before the first word comes out, and the phone prompt is about 1,700 tokens: a cautious rate for a mid range phone's CPU,
     * far below the flagship figure of the model card (557 tokens per second), so a slower phone is not timed out before it starts to answer.
     * The measured prefill speed replaces it when a speed test exists.
     */
    const val DEFAULT_PREFILL_TOKENS_PER_SECOND = 60.0

    /**
     * `max(20 s, 6 s + 3 x expected decode seconds + the prompt read at [DEFAULT_PREFILL_TOKENS_PER_SECOND])`, plus the engine start for the first
     * section of a take, never above [MAX_DEADLINE_MS]. [promptTokens] is the estimate of the prompt and the section together (0 leaves the term out).
     * The arithmetic is in doubles and clamped, so a tiny speed or a huge section cannot overflow into a negative or absurd deadline.
     */
    fun deadlineMs(chars: Int, tokensPerSecond: Double?, firstSection: Boolean, promptTokens: Int = 0): Long {
        val speed = tokensPerSecond?.takeIf { it.isFinite() && it > 0 } ?: DEFAULT_TOKENS_PER_SECOND
        val expectedDecodeS = ceil(chars.coerceAtLeast(0) / 2.2) / speed
        val prefillMs = promptTokens.coerceAtLeast(0) * 1000.0 / DEFAULT_PREFILL_TOKENS_PER_SECOND
        val ms = max(20_000.0, 6_000.0 + 3 * expectedDecodeS * 1000 + prefillMs) + if (firstSection) ENGINE_START_MS else 0L
        return if (ms.isNaN()) MAX_DEADLINE_MS else ms.coerceAtMost(MAX_DEADLINE_MS.toDouble()).toLong()
    }

    /**
     * An upper bound on the tokens of a prompt or a section, with no tokenizer. Measured with the real Gemma tokenizer (phone lab, 2026-11-09, one
     * natural sentence per script): plain Latin text 0.22 tokens per character, Greek, Cyrillic, Indic, Arabic, Hebrew and Thai 0.26 to 0.48,
     * Georgian and Armenian about 0.5, Japanese and Korean about 0.55, Chinese 0.67, digits, emoji and symbols about 1. The bound keeps a wide margin
     * on top of that: half a token for a plain ASCII character, one token for a letter or mark of any script (CJK, Thai, Hebrew, Armenian and Georgian
     * included), two for a digit, one for punctuation and four for everything else (emoji, symbols, anything unusual). It over counts on purpose:
     * a request that might not fit the context is split or refused before it reaches the engine.
     */
    fun estimateTokens(text: String): Int {
        var halves = 0; var i = 0 // counted in half tokens
        while (i < text.length) {
            val cp = text.codePointAt(i); i += Character.charCount(cp)
            halves += when {
                cp < 128 && !(cp in '0'.code..'9'.code) -> 1
                Character.isLetter(cp) || Character.getType(cp).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() } -> 2
                Character.isDigit(cp) -> 4
                Character.getType(cp).let { it in PUNCTUATION_TYPES } -> 2
                else -> 8
            }
        }
        return (halves + 1) / 2 + 8
    }
    private val PUNCTUATION_TYPES = setOf(
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
        Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION, Character.SPACE_SEPARATOR,
    ).map { it.toInt() }.toSet()

    /** True when the system prompt, this user message and the answer budget for [targetChars] all fit the context window. */
    fun fits(system: String, user: String, targetChars: Int): Boolean =
        estimateTokens(system) + estimateTokens(user) + maxOutputTokens(targetChars) <= CONTEXT_TOKENS

    /**
     * Cuts every section until it fits the context window, with its answer budget, under the same estimate the host refuses by. [SECTION_CHARS] stays
     * the upper cap (apply it first, with [FaithfulCleanup.sections]); this only cuts further, so a script that costs many tokens per character (Chinese,
     * Georgian, Armenian) is polished in smaller pieces instead of being refused. The cut is lossless: the targets of the pieces join to the original.
     * Order of remedies: shorter context first (the neighbours are only hints), then halves, at a space or a sentence mark near the middle when there
     * is one and otherwise at the middle character. A piece of one character that still does not fit is passed on and the host refuses it.
     */
    fun fit(sections: Sequence<CleanupSection>, system: String, render: (CleanupSection) -> String): Sequence<CleanupSection> {
        val systemTokens = estimateTokens(system)
        fun ok(s: CleanupSection) = systemTokens + estimateTokens(render(s)) + maxOutputTokens(s.target.codePointCount(0, s.target.length)) <= CONTEXT_TOKENS
        fun cut(sec: CleanupSection): List<CleanupSection> {
            if (ok(sec)) return listOf(sec)
            for (keep in intArrayOf(200, 100, 0)) {
                val t = sec.copy(before = sec.before.takeLast(keep), after = sec.after.take(keep))
                if (ok(t)) return listOf(t)
            }
            val points = sec.target.codePointCount(0, sec.target.length)
            if (points <= 1) return listOf(sec)
            val at = splitAt(sec.target)
            val left = sec.target.substring(0, at); val right = sec.target.substring(at)
            val l = CleanupSection(left, sec.before, right.take(CONTEXT_CHARS))
            val r = CleanupSection(right, left.takeLast(CONTEXT_CHARS), sec.after)
            return cut(l) + cut(r)
        }
        return sequence { for (sec in sections) yieldAll(cut(sec)) }
    }
    private const val CONTEXT_CHARS = 400

    /** Index (a character boundary) to cut [text] near its middle: the nearest space or sentence mark within a quarter of the middle, else the middle. */
    internal fun splitAt(text: String): Int {
        val mid = text.length / 2
        fun boundary(i: Int) = i in 1 until text.length && !Character.isLowSurrogate(text[i])
        val window = (text.length / 4).coerceAtLeast(1)
        for (d in 0..window) {
            for (i in intArrayOf(mid - d, mid + d)) {
                if (!boundary(i)) continue
                val before = text[i - 1]
                if (before.isWhitespace() || before in SENTENCE_MARKS) return i
            }
        }
        return if (boundary(mid)) mid else (mid + 1).coerceAtMost(text.length - 1)
    }
    private const val SENTENCE_MARKS = ".,;:!?\u3002\uFF0C\uFF1B\uFF1A\uFF01\uFF1F\u3001\u0964\u06D4\u061F\u060C\u0589\u10FB\u0E2F"

    /** What the phone looked like when a section was about to start. */
    data class Conditions(val thermalStatus: Int, val batteryPercent: Int, val charging: Boolean, val batterySaver: Boolean, val lowMemory: Boolean)

    enum class Skip(val note: String) {
        HOT("Not polished on this phone: it is hot"),
        BATTERY_LOW("Not polished on this phone: battery low"),
        BATTERY_SAVER("Not polished on this phone: battery saver is on"),
        LOW_MEMORY("Not polished on this phone: not enough free memory"),
    }

    /** The reason to skip the step for now (the original words are kept and the step cools for five minutes), or null to go ahead. Heat first. */
    fun skip(c: Conditions): Skip? = when {
        c.thermalStatus >= THERMAL_SEVERE -> Skip.HOT
        c.batteryPercent in 0 until BATTERY_LOW_PERCENT && !c.charging -> Skip.BATTERY_LOW
        c.batterySaver -> Skip.BATTERY_SAVER
        c.lowMemory -> Skip.LOW_MEMORY
        else -> null
    }
}
