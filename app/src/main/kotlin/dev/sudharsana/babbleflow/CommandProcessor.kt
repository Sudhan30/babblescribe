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
    data class Result(val text: String?, val error: String?)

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
        catch(e:IllegalArgumentException) { callback(Result(null,e.message));return null }

        return scope.launch {
            var parsed: PostProcessor.Result? = null
            val result = try {
                when (val r = TextCall.send(clientFor(ownNetworkOnly), request, usage, TextCall.MAX_BODY) { body ->
                    val response = PostProcessor.parseResponse(body)
                    val output = response.text ?: throw IllegalStateException(response.error)
                    if (output != UNSUPPORTED) TextMeaning.requirePreserved(fieldText.ifBlank { instruction }, output)
                    parsed = response
                }) {
                    is TextResult.Ok -> Result(parsed?.text, parsed?.error)
                    is TextResult.Http -> Result(null, "HTTP ${r.status}")
                    is TextResult.TooLarge -> Result(null, "Response was too large")
                    is TextResult.Failed -> Result(null, r.error.message)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result(null, parsed?.error ?: e.message)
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
                    TextMeaning.requirePreserved(fieldText, output)
                    Result(output, null)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result(null, e.message)
            }
            callback(result)
        }
    }
}
