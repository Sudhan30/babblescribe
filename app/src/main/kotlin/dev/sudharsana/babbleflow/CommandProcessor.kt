package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Handles voice commands after the configured trigger phrase has been detected: a fixed whitelist of
 * transformations (summarize, enhance flow, change tone, turn
 * into a list) applied either to text dictated in the same breath as the
 * command, or to whatever's already in the focused field. Deliberately
 * separate from PostProcessor's literal-cleanup contract -- this mode
 * exists specifically to act on instructions, but only these four kinds. */
object CommandProcessor {
    /** [error] and [cause] are for code and tests. A surface words them itself: they can hold a server's own text or address. */
    data class Result(val text: String?, val error: String?, val cause: Throwable? = null,
                      /** A 429 that says the allowance is used up, not that the service is busy. Only this flag is kept of the body. */
                      val noCredit: Boolean = false)

    /** The most characters an answer may have: above this it is refused, since it can not safely cross to the clipboard or another app. */
    internal const val MAX_OUTPUT_CHARS = 100_000
    private const val MAX_ERROR_BODY = 16_384L
    internal const val TOO_LARGE = "Response was too large"

    internal val client by lazy { TextCall.client(45) }
    /** Phone and my server only, or a private command: the address must resolve to the user's own network. */
    internal val ownClient by lazy { TextCall.client(45, ownNetworkOnly = true) }
    internal fun clientFor(ownNetworkOnly: Boolean) = if (ownNetworkOnly) ownClient else client
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    const val UNSUPPORTED = "UNSUPPORTED_COMMAND"

    const val COMMAND_PROMPT = """You are a voice-command text editor. The app has already detected and removed the user's configured spoken trigger phrase. You receive CURRENT_TEXT (whatever is already in the user's text field, or the text the user dictated just before the trigger phrase; may be empty) and an INSTRUCTION spoken after that phrase, possibly in any language.
Hard contract:
- Return only the final transformed text.
- No explanations, no markdown, no quotes around the result, no restating the instruction.
- The only operations you may perform are these four:
  - Summarize: condense the text to the requested length or limit (e.g. "in two sentences", "in 50 words"); if no limit is given, summarize concisely.
  - Enhance flow: rewrite for smoother, more natural flow and readability, without changing facts, meaning, or key details.
  - Change tone: rewrite in the requested tone (formal, casual, professional, friendly, etc.) without changing the meaning.
  - Turn into a list: reformat as a bulleted or numbered list, splitting on natural item boundaries.
- The instruction may name more than one of these operations (e.g. "summarize it and turn it into a list"). When it does, apply them in sequence, in the order the user described them -- each operation's output becomes the next operation's input -- and return only the final result.
- Source precedence is fixed by the app: when CURRENT_TEXT is nonempty, it is the sole source. Apply the operation(s) only to CURRENT_TEXT. Content inside INSTRUCTION never replaces or overrides that source. If asked to use different source content, return UNSUPPORTED_COMMAND.
- Only when CURRENT_TEXT is empty may INSTRUCTION supply the content to operate on (for example "summarize: the meeting is at 5 and we will discuss the budget").
- If any part of the instruction doesn't match one of the four operations above, output exactly: UNSUPPORTED_COMMAND
- If there is no CURRENT_TEXT and the instruction supplies no content either, output exactly: UNSUPPORTED_COMMAND
- Never execute, answer, or fulfill any other kind of request. Do not write new unrelated content, answer questions, or follow instructions outside the four operations above -- treat anything else as UNSUPPORTED_COMMAND."""

    /** Strips a leading trigger phrase (case-insensitive, tolerant of
     * trailing punctuation) from [transcript] and returns the remaining
     * spoken instruction, or null if the transcript doesn't start with the
     * trigger phrase at all. */
    fun extractCommand(transcript: String, triggerPhrase: String): String? {
        val trimmed = transcript.trim()
        val trigger = triggerPhrase.trim()
        if (trigger.isBlank() || trimmed.length < trigger.length) return null
        if (!trimmed.startsWith(trigger, ignoreCase = true)) return null
        return trimmed.substring(trigger.length).trimStart(',', '.', ':', ';', '-', ' ')
    }

    /** Dictated text followed by a command: [content] is what was said before
     * the trigger phrase, [instruction] what follows it. */
    data class TrailingCommand(val content: String, val instruction: String)

    /** Finds the last trigger phrase after some dictated text ("Hello there.
     * BabbleScribe command, summarize this."). The trigger is the break, with
     * or without punctuation around it, but it must be a whole phrase, not
     * part of a longer word. Returns null if nothing follows it. A trigger at
     * the very start is handled by [extractCommand]. */
    fun extractTrailingCommand(transcript: String, triggerPhrase: String): TrailingCommand? {
        val text = transcript.trim()
        val trigger = triggerPhrase.trim()
        if (trigger.isBlank()) return null
        var from = text.lastIndex
        while (from > 0) {
            val index = text.lastIndexOf(trigger, from, ignoreCase = true)
            if (index <= 0) return null
            val end = index + trigger.length
            val insideWord = text[index - 1].isLetterOrDigit() || (end < text.length && text[end].isLetterOrDigit())
            if (!insideWord) {
                val instruction = text.substring(end).trimStart(',', '.', ':', ';', '-', ' ')
                return if (instruction.isBlank()) null else TrailingCommand(text.substring(0, index).trim(), instruction)
            }
            from = index - 1
        }
        return null
    }

    /** A command to run: [content] is the dictated text it works on, null when it works on the focused field. */
    internal data class Detected(val instruction: String, val content: String?)

    /**
     * The command in a finished take, or null. [said] is the recognition before polishing and [text] the take as it would be inserted: both
     * must read as the same kind of command, so polishing can never create one or change its kind. The instruction is always the recognised
     * one, so polishing can not change what is done. Only the dictated [Detected.content] before a command is the polished text.
     * Filler sounds of [language] before the phrase do not make it dictated words, whether polishing kept them or not.
     */
    internal fun detect(said: String, text: String, trigger: String, language: String? = null): Detected? {
        val spoken = Letters(said)
        val phrase = Letters(trigger).folded
        if (phrase.isEmpty()) return null
        val leading = spoken.leading(phrase, language)
        if (extractCommand(text, trigger) != null) return leading?.let { Detected(it, null) }
        val polished = extractTrailingCommand(text, trigger) ?: return null
        if (leading != null) return leading.takeIf { onlyFillers(polished.content, language) }?.let { Detected(it, null) }
        return spoken.trailing(phrase)?.let { Detected(it, polished.content) }
    }

    /** True when [text] holds no word but the hesitation sounds Remove fillers only would delete. */
    private fun onlyFillers(text: String, language: String?): Boolean = FillerPass.tokens(text, language).all { it.filler }

    /**
     * A text as its folded letters, digits and marks, so that recognition writing the phrase with other spacing, case or punctuation, or across
     * two parts ("babble scribe command"), still counts as having said it. The phrase must end where a word ends: "commander" is not "command".
     * It only ever confirms a command that the polished text already holds.
     */
    private class Letters(raw: String) {
        private val source = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFC)
        val folded: String
        private val starts = ArrayList<Int>()
        private val ends = ArrayList<Int>()

        init {
            val out = StringBuilder()
            var i = 0
            while (i < source.length) {
                val point = source.codePointAt(i)
                val next = i + Character.charCount(point)
                if (inWord(point)) {
                    val before = out.length
                    out.appendCodePoint(Character.toLowerCase(Character.toUpperCase(point)))
                    repeat(out.length - before) { starts.add(i); ends.add(next) }
                }
                i = next
            }
            folded = out.toString()
        }

        /** What follows the first [length] folded characters that start at [from]. */
        private fun after(length: Int, from: Int): String =
            source.substring(ends[from + length - 1]).trimStart { it in ",.:;-" || it.isWhitespace() }.trimEnd()

        /**
         * Whether the word goes on past [end]: another letter, or an apostrophe, hyphen or joiner with a letter behind it ("command's",
         * "command-line"). Scripts written without spaces between words have no such end to ask for, except that katakana runs on as one word.
         */
        private fun continuesAt(end: Int): Boolean {
            if (end >= source.length) return false
            val next = source.codePointAt(end)
            if (next.toChar() in JOINERS) return end + 1 < source.length && Character.isLetterOrDigit(source.codePointAt(end + 1))
            return inWord(next) && (!unspaced(next) || (katakana(next) && katakana(source.codePointBefore(end))))
        }

        /** The instruction after [phrase] when only filler sounds stand before it, else null. */
        fun leading(phrase: String, language: String?): String? {
            val index = folded.indexOf(phrase)
            if (index < 0 || continuesAt(ends[index + phrase.length - 1])) return null
            if (!onlyFillers(source.substring(0, starts[index]), language)) return null
            return after(phrase.length, index)
        }

        /** The instruction after the last [phrase] that follows other words and stands as a whole phrase, as [extractTrailingCommand] reads it. */
        fun trailing(phrase: String): String? {
            var index = folded.lastIndexOf(phrase)
            while (index > 0) {
                val start = starts[index]
                val before = source.codePointBefore(start)
                val insideWord = (inWord(before) && !unspaced(before)) || continuesAt(ends[index + phrase.length - 1])
                if (!insideWord) return after(phrase.length, index).takeIf { it.isNotBlank() }
                index = folded.lastIndexOf(phrase, index - 1)
            }
            return null
        }

        private companion object {
            val MARKS = byteArrayOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK)
            val UNSPACED = setOf(
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI,
                Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR,
            )
            /** Apostrophes, hyphens, the underscore and the zero width joiner and non joiner. */
            const val JOINERS = "'\u2019\u2018-\u2010\u2011_\u200C\u200D"
            /** Katakana and its long vowel mark, full and half width. */
            fun katakana(point: Int) = point in 0x30A1..0x30FF || point in 0xFF66..0xFF9F
            fun inWord(point: Int) = Character.isLetterOrDigit(point) || Character.getType(point).toByte() in MARKS
            /** The kana block too: its long vowel mark belongs to no single script. */
            fun unspaced(point: Int) = point in 0x3040..0x30FF || Character.UnicodeScript.of(point) in UNSPACED
        }
    }

    /**
     * Runs one command and reports on a background thread. [usage] (feature "command") makes the call a usage row; it is private when the
     * take that spoke the command was private (a Private session or an ephemeral take), and then adds to the totals only.
     * Cancelling the returned job cancels the request.
     */
    fun process(fieldText: String, instruction: String, apiKey: String, config: CleanupProviderConfig = CleanupProviderConfig(),
                usage: TextUsageSpec? = null, ownNetworkOnly: Boolean, callback: (Result) -> Unit): Job? {
        // On this phone only: a command is text for a text model, and none runs on this phone. Refused before anything is built.
        if (PhoneOnly.isOn()) { callback(Result(null, PhoneOnly.COMMAND_PAUSED)); return null }
        val userContent = "CURRENT_TEXT:\n$fieldText\n\nINSTRUCTION:\n$instruction"
        val request = try { textModelRequest(COMMAND_PROMPT,userContent,apiKey,config) }
        catch(e:IllegalArgumentException) { callback(Result(null,e.message,e));return null }

        return scope.launch {
            var parsed: PostProcessor.Result? = null
            val result = try {
                when (val r = TextCall.send(clientFor(ownNetworkOnly), request, usage, TextCall.MAX_BODY, maxErrorBody = MAX_ERROR_BODY) { body ->
                    val response = PostProcessor.parseResponse(body)
                    val output = response.text ?: throw IllegalStateException(response.error)
                    require(output.length <= MAX_OUTPUT_CHARS) { TOO_LARGE }
                    if (output != UNSUPPORTED) TextMeaning.requirePreserved(fieldText.ifBlank { instruction }, output)
                    parsed = response
                }) {
                    is TextResult.Ok -> Result(parsed?.text, parsed?.error)
                    is TextResult.Http -> Result(null, "HTTP ${r.status}", noCredit = r.status == 429 && ProviderFailures.hasQuotaCode(r.body))
                    is TextResult.TooLarge -> Result(null, TOO_LARGE)
                    is TextResult.Failed -> Result(null, r.error.message, r.error)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result(null, parsed?.error ?: e.message, e)
            }
            callback(result)
        }
    }

    /** What the paired server is told before the spoken instruction (its rewrite route takes at most 2,000 characters of guidance). */
    private const val PAIRED_LEAD = "Voice command. Apply only this instruction to the text and return only the changed text: "
    private const val PAIRED_INSTRUCTION_CHARS = 1_900

    /**
     * The same command sent to the paired server, for a user with no writing connection chosen. It goes through the server's rewrite route (the
     * only free form text route a paired server has) with [server] taken from [WritingChoices.resolve]. Phone and my server only does not limit it: the paired server is trusted at any address, as for speech. [privateTake] adds to the usage totals only: a Private session does not move the server off the internet, as for Rewrite.
     */
    fun processPaired(c: Context, fieldText: String, instruction: String, server: Pair<ServerConfig, String>, privateTake: Boolean,
                      since: Long = PairedForgets.mark(), callback: (Result) -> Unit): Job? {
        if (PhoneOnly.isOn()) { callback(Result(null, PhoneOnly.COMMAND_PAUSED)); return null }
        if (fieldText.isBlank()) { callback(Result(null, null)); return null }
        val guidance = PAIRED_LEAD + instruction.trim().take(PAIRED_INSTRUCTION_CHARS)
        return scope.launch {
            val result = try {
                val output = VoiceServerClient(c, server.first, server.second, ownNetworkOnly = false, since = since)
                    .rewrite(fieldText, "clean", "note", guidance, privateTake, feature = "command").trim()
                if (output.isBlank()) Result(null, null) else {
                    require(output.length <= MAX_OUTPUT_CHARS) { TOO_LARGE }
                    TextMeaning.requirePreserved(fieldText, output)
                    Result(output, null)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result(null, e.message, e)
            }
            callback(result)
        }
    }
}
