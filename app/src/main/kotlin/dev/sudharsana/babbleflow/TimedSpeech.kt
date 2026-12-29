package dev.sudharsana.babbleflow

import android.util.JsonReader
import android.util.JsonToken
import java.io.IOException
import java.io.StringReader
import java.util.Locale

/**
 * The models that return word times when asked (ADR-011 section 3, M3): OpenAI's `whisper-1`, and Groq's and the paired server's Whisper large v3
 * models, with `response_format=verbose_json` and `timestamp_granularities[]`. OpenAI's newer transcribe models do not. A model outside this list is
 * never asked, so its request is the plain one.
 */
internal object WordTimeAllowlist {
    val MODELS: Set<String> = setOf("whisper-1", "whisper-large-v3", "whisper-large-v3-turbo")
    fun allows(model: String?): Boolean = model != null && model in MODELS
}

/**
 * What a step and model were learned to refuse in this pass: after a 400 that names the format, word times are not asked again for that model,
 * so every later part goes out as plain JSON at once. One per engine, and an engine lives for one pass.
 */
internal class WordTimeFlags {
    private val off = HashSet<String>()
    @Synchronized fun isOff(model: String) = model in off
    @Synchronized fun turnOff(model: String) { off += model }
}

/**
 * Reads an answer that carries word times, with the platform's streaming [JsonReader] and strict JSON, so one pass reads only the fields used
 * and skips the rest. Two shapes: OpenAI style `verbose_json` (`text`, `language` as a name, `words[{word,start,end}]`, `segments[{text,start,end}]`)
 * and ElevenLabs Scribe (`text`, `language_code`, `words[{text,start,end,type}]`, only `type` `word` kept). Times are seconds on the wire.
 *
 * Everything is bounded: [MAX_WORDS] words and [MAX_SEGMENTS] segments (a part is 30 s long, so more is not a real answer: the text is kept and the
 * times are dropped, never half of them), words of at most [MAX_WORD_CHARS] characters, finite times in [0, [MAX_SECONDS]] seconds. A broken entry is
 * skipped; a body that is not JSON is [Parsed.invalid]. The caller already holds the body under [SpeechHttp.RESPONSE_CAP].
 *
 * Times are also held to the chunk: a word or segment that starts later than the chunk's length plus [SLACK_MS] is not a time inside this chunk and is
 * skipped (it would land at the end of the meeting and spoil the whole list), and an end is held to that limit.
 */
internal object TimedSpeechParser {
    const val MAX_WORDS = 6_000
    const val MAX_SEGMENTS = 1_500
    const val MAX_WORD_CHARS = 100
    const val MAX_SEGMENT_CHARS = 2_000
    const val MAX_SECONDS = 1_000_000.0
    /** How far past the end of its chunk a time may be before it is refused (rounding, and a provider that pads the last word). */
    const val SLACK_MS = 1_000L
    private const val MAX_USAGE_NUMBER = 1e12
    private const val MAX_USD = 1e6

    class Parsed(
        val text: String?, val language: String?, val usage: ReportedUsage?, val error: String?,
        val words: List<TimedWord>?, val segments: List<TimedSegment>?, val invalid: Boolean = false,
    )

    private val INVALID = Parsed(null, null, null, null, null, null, invalid = true)

    fun parse(body: String, chunkMs: Long): Parsed = try {
        read(JsonReader(StringReader(body)), chunkMs + SLACK_MS)
    } catch (_: IOException) { INVALID }       // includes MalformedJsonException
    catch (_: IllegalStateException) { INVALID }
    catch (_: NumberFormatException) { INVALID }

    private fun read(r: JsonReader, limitMs: Long): Parsed {
        var text: String? = null; var language: String? = null; var languageCode: String? = null; var error: String? = null
        var usage: ReportedUsage? = null; var duration: ReportedUsage? = null
        var words: ArrayList<TimedWord>? = null; var segments: ArrayList<TimedSegment>? = null
        var wordsTooMany = false; var segmentsTooMany = false
        r.isLenient = false
        if (r.peek() != JsonToken.BEGIN_OBJECT) return INVALID
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "text" -> text = string(r)
                "language" -> language = string(r)
                "language_code" -> languageCode = string(r)
                "error" -> error = errorMessage(r)
                "usage" -> usage = usageObject(r)
                "audio_duration_secs" -> duration = number(r)?.takeIf { it <= 1e9 }?.let { ReportedUsage(audioMs = Math.round(it * 1000)) }
                "words" -> if (r.peek() == JsonToken.BEGIN_ARRAY) {
                    val list = ArrayList<TimedWord>(); r.beginArray()
                    while (r.hasNext()) { word(r, limitMs)?.let { if (list.size < MAX_WORDS) list += it else wordsTooMany = true } }
                    r.endArray(); words = list
                } else r.skipValue()
                "segments" -> if (r.peek() == JsonToken.BEGIN_ARRAY) {
                    val list = ArrayList<TimedSegment>(); r.beginArray()
                    while (r.hasNext()) { segment(r, limitMs)?.let { if (list.size < MAX_SEGMENTS) list += it else segmentsTooMany = true } }
                    r.endArray(); segments = list
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        return Parsed(
            text, appLanguage(languageCode ?: language), usage ?: duration, error,
            words?.takeIf { !wordsTooMany && it.isNotEmpty() }, segments?.takeIf { !segmentsTooMany && it.isNotEmpty() },
        )
    }

    private fun string(r: JsonReader): String? = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }

    /** Seconds as a plain finite number in range, or null (the value is consumed either way). */
    private fun number(r: JsonReader): Double? {
        val value = when (r.peek()) {
            JsonToken.NUMBER -> r.nextDouble()
            JsonToken.STRING -> r.nextString().toDoubleOrNull()
            else -> { r.skipValue(); null }
        }
        return value?.takeIf { it.isFinite() && it >= 0 }
    }

    private fun errorMessage(r: JsonReader): String? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return "Unknown response" }
        var message: String? = null
        r.beginObject()
        while (r.hasNext()) if (r.nextName() == "message") message = string(r) else r.skipValue()
        r.endObject()
        return serverSays(message ?: "Unknown response")
    }

    /** The OpenAI style `usage` object, with the same limits as [TranscriberClient.parseUsage]. */
    private fun usageObject(r: JsonReader): ReportedUsage? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var cost: Double? = null; var seconds: Double? = null; var input: Double? = null; var output: Double? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "cost" -> cost = plain(r)?.takeIf { it <= MAX_USD }
                "seconds" -> seconds = plain(r)
                "input_tokens", "prompt_tokens" -> input = input ?: plain(r)
                "output_tokens", "completion_tokens" -> output = output ?: plain(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return ReportedUsage(
            audioMs = seconds?.let { Math.round(it * 1000) }, costMicros = cost?.let { Math.round(it * 1_000_000) },
            inputTokens = input?.let { Math.round(it) }, outputTokens = output?.let { Math.round(it) },
        ).takeIf { it != ReportedUsage() }
    }

    /** Only a JSON number counts for usage (not a string), as in [TranscriberClient.parseUsage]. */
    private fun plain(r: JsonReader): Double? =
        if (r.peek() == JsonToken.NUMBER) r.nextDouble().takeIf { it.isFinite() && it >= 0 && it <= MAX_USAGE_NUMBER } else { r.skipValue(); null }

    private fun word(r: JsonReader, limitMs: Long): TimedWord? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var text: String? = null; var start: Double? = null; var end: Double? = null; var type: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "word", "text" -> text = string(r)
                "start" -> start = number(r)
                "end" -> end = number(r)
                "type" -> type = string(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        if (type != null && type != "word") return null          // Scribe sends spacing and audio_event entries too
        val clean = text?.filterNot { isHiddenControl(it) }?.let(::dropHiddenPairs)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_WORD_CHARS } ?: return null
        val s = start?.takeIf { it <= MAX_SECONDS } ?: return null
        val e = end?.takeIf { it <= MAX_SECONDS } ?: return null
        val startMs = Math.round(s * 1000)
        if (startMs > limitMs) return null
        return TimedWord(clean, startMs, minOf(limitMs, maxOf(startMs, Math.round(e * 1000))))
    }

    private fun segment(r: JsonReader, limitMs: Long): TimedSegment? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var text: String? = null; var start: Double? = null; var end: Double? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "text" -> text = string(r)
                "start" -> start = number(r)
                "end" -> end = number(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        val clean = text?.filterNot { isHiddenControl(it) }?.let(::dropHiddenPairs)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_SEGMENT_CHARS } ?: return null
        val s = start?.takeIf { it <= MAX_SECONDS } ?: return null
        val e = end?.takeIf { it <= MAX_SECONDS } ?: return null
        val startMs = Math.round(s * 1000)
        if (startMs > limitMs) return null
        return TimedSegment(clean, startMs, minOf(limitMs, maxOf(startMs, Math.round(e * 1000))))
    }

    /** A language code from the app's list, from a code (`en`, ElevenLabs may send `eng`) or an English name (`english`, OpenAI). Unknown is null. */
    internal fun appLanguage(value: String?): String? {
        val v = value?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (v.isEmpty()) return null
        if (v in TranscriptionLanguages.CODES) return v
        ElevenLabsSpeechEngine.appLanguage(v)?.let { return it }
        return TranscriptionLanguages.CODES.firstOrNull { TranscriptionLanguages.displayName(it, Locale.ENGLISH).lowercase(Locale.ROOT) == v }
    }
}
