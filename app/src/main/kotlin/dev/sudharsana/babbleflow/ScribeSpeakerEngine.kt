package dev.sudharsana.babbleflow

import android.util.JsonReader
import android.util.JsonToken
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * ElevenLabs Scribe as an all in one speaker step (ADR-011 section 3, Path A): the whole meeting goes up once, and the answer holds words, times
 * and speakers. Always cloud, so the executor skips it under "Phone and my server only" and "On this phone only".
 *
 * Rules that must not loosen:
 * * The key travels in the `xi-api-key` header and nowhere else. The client never follows a redirect and never resends ([SpeechHttp.SHARED_CLIENT]),
 *   so neither the key nor the recording can reach a second address.
 * * A failure after the whole body left the phone is [Delivery.MAYBE_PROCESSED] and is never retried here; the flow moves on to the next step.
 * * Every note is a sentence the app wrote. Nothing the provider says is shown.
 * * The answer is untrusted: read as a stream, at most [RESPONSE_CAP] bytes, with every count and length bounded ([ScribeAnswer]).
 */
internal class ScribeSpeakerEngine(
    private val server: ServerConfig,
    private val apiKey: String,
    private val client: OkHttpClient = SpeechHttp.SHARED_CLIENT,
    private val encoder: MeetingAudioEncoder = MeetingAudioEncoder(),
    private val maxUpload: Long = MeetingAudioEncoder.MAX_BYTES,
    /** How long the answer may take after the upload. Only a test changes it. */
    private val waitMs: Long = WAIT_MS,
) : SpeakerEngine {
    override val caps = SpeakerCaps(network = EngineNetwork.CLOUD, maxSeconds = MAX_SECONDS, maxBytes = maxUpload, allInOne = true)

    override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
        if (audio.totalMs < MIN_MS) return failed(FailureKind.EMPTY, NOTE_EMPTY)
        if (audio.totalMs > MAX_SECONDS * 1000L) return failed(FailureKind.TOO_LONG, NOTE_TOO_LONG)
        // Checked before any audio is encoded: a bad key never reaches a header, and nothing is sent.
        if (!apiKey.all { it in '!'..'~' }) return failed(FailureKind.KEY_REJECTED, NOTE_KEY)
        val endpoint = try { ElevenLabsSpeechEngine.endpoint(server.baseUrl, server.allowHttp) } catch (_: Exception) { return failed(FailureKind.BAD_REQUEST, NOTE_ADDRESS) }
        // Off the caller's thread, and stopped between stored segments when the pass is cancelled.
        val encoded = when (val r = withContext(Dispatchers.Default) { val ctx = coroutineContext; encoder.encode(audio, maxUpload) { ctx.ensureActive() } }) {
            is MeetingAudioEncoder.Result.Done -> r
            MeetingAudioEncoder.Result.TooBig -> return failed(FailureKind.TOO_LONG, NOTE_TOO_LONG)
            MeetingAudioEncoder.Result.Failed -> return failed(FailureKind.BAD_REQUEST, NOTE_ENCODE)
        }
        val http = request(endpoint, encoded.bytes, encoded.size, apiKey, server, speakers)
        // Connect 10 s. The whole call is the upload at the slowest speed the app plans for, plus the 15 minutes Scribe may take; the read wait is those 15 minutes.
        // The passed deadline is the dictation limit (190 s) and is too short for a meeting, so it is not used.
        val uploadMs = encoded.size * 1000L / MIN_UPLOAD_BYTES_PER_S
        val limits = StepDeadline(connectMs = CONNECT_MS, callMs = uploadMs + waitMs)
        // [SpeechHttp.execute] answers in speech outcomes. A good answer rides out in [good] and the marker below only says "look there".
        var good: SpeakerOutcome? = null
        val outcome = try {
            SpeechHttp.execute(client, http, limits, readMs = waitMs) { response ->
                when (val r = read(response, audio.totalMs)) {
                    is SpeakerOutcome.Failed -> SpeechOutcome.Failed(r.kind, r.delivery, r.retryAfterMs, null, r.note, addressRefused = false)
                    else -> { good = r; SpeechOutcome.Text(NO_MESSAGE, null) }
                }
            }
        } finally {
            encoded.bytes.fill(0)
        }
        return when (outcome) {
            is SpeechOutcome.Failed -> fixedNote(outcome)
            is SpeechOutcome.Text -> good ?: failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, NOTE_BAD, Delivery.MAYBE_PROCESSED)
        }
    }

    private fun failed(kind: FailureKind, note: String, delivery: Delivery = Delivery.NOT_SENT) = SpeakerOutcome.Failed(kind, delivery, note)

    /** One response. Only the body of a 200 is parsed; everything else is classified from the status and the start of the body, which is never kept. */
    private fun read(response: Response, totalMs: Long): SpeakerOutcome {
        val code = response.code
        if (code != 200) {
            // 3xx is never followed. The recording is already at the provider, so a redirect is a maybe billed failure, not a setup mistake.
            if (code in 300..399 || code == 202 || response.isSuccessful) {
                return failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, NOTE_UNEXPECTED, Delivery.MAYBE_PROCESSED)
            }
            val f = ElevenLabsSpeechEngine.classify(code, response.headers, SpeechHttp.errorSnippet(response))
            // No Retry After is passed on: the executor would ask this step a second time, and a meeting goes to ElevenLabs once.
            return SpeakerOutcome.Failed(f.kind, f.delivery, noteFor(f.kind), retryAfterMs = null)
        }
        val body = response.body ?: return failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, NOTE_BAD, Delivery.MAYBE_PROCESSED)
        val parsed = try {
            ScribeAnswer.parse(CappedStream(body.byteStream(), RESPONSE_CAP), totalMs)
        } catch (_: AnswerTooLarge) {
            return failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, NOTE_TOO_LARGE, Delivery.MAYBE_PROCESSED)
        }
        // A reply that is not an answer moves on to the next step. A real answer with nobody speaking in it is a final, empty one.
        if (parsed.invalid || parsed.words == null) return failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, NOTE_BAD, Delivery.MAYBE_PROCESSED)
        if (parsed.words.isEmpty()) return failed(FailureKind.EMPTY, NOTE_EMPTY, Delivery.MAYBE_PROCESSED)
        return SpeakerOutcome.Words(parsed.words, parsed.language, parsed.usage)
    }

    /** Failures that came from the transport or from [read] with a note already fixed keep it; the transport's own text is replaced by a sentence of ours. */
    private fun fixedNote(f: SpeechOutcome.Failed): SpeakerOutcome.Failed {
        val note = if (f.addressRefused) f.note else noteFor(f.kind, f.note)
        return SpeakerOutcome.Failed(f.kind, f.delivery, note, retryAfterMs = null)
    }

    /** A sentence for a kind. [known] is a note [read] already wrote: only those are kept (never a raw OkHttp message). */
    private fun noteFor(kind: FailureKind, known: String? = null): String = when {
        known in KNOWN_NOTES -> known!!
        else -> when (kind) {
            FailureKind.OFFLINE -> "ElevenLabs could not be reached."
            FailureKind.KEY_REJECTED -> NOTE_KEY
            FailureKind.QUOTA_EXHAUSTED -> "ElevenLabs says the allowance is used up."
            FailureKind.RATE_LIMITED -> "ElevenLabs is busy. Try again in a moment."
            FailureKind.TOO_LONG -> "ElevenLabs says this recording is too large."
            FailureKind.BAD_REQUEST -> "ElevenLabs did not accept the request. Check the model of this step."
            FailureKind.SERVER_ERROR -> "ElevenLabs had a problem. Try again later."
            FailureKind.DEADLINE_OR_BAD_RESPONSE -> "ElevenLabs did not finish in time, or the connection broke."
            FailureKind.CANCELLED -> "The speaker pass was cancelled."
            FailureKind.EMPTY -> NOTE_EMPTY
            else -> NOTE_BAD
        }
    }

    companion object {
        const val MIN_MS = 1_000L
        const val MAX_SECONDS = 4 * 3600
        /** The answer cap (ADR-011): a diarized answer is about 1.6 MB an hour, so 16 MB is ten times a 4 hour meeting's own size. */
        const val RESPONSE_CAP = 16_000_000L
        const val CONNECT_MS = 10_000L
        const val WAIT_MS = 15 * 60_000L
        /** 1 Mbit a second: the slowest upload the call limit plans for. */
        const val MIN_UPLOAD_BYTES_PER_S = 125_000L
        const val NOTE_EMPTY = "There was no audio to find speakers in."
        const val NOTE_TOO_LONG = "This meeting is too long to send to ElevenLabs."
        const val NOTE_KEY = "ElevenLabs rejected the API key."
        const val NOTE_ADDRESS = "The ElevenLabs address is not valid."
        const val NOTE_ENCODE = "This phone could not prepare the recording for ElevenLabs."
        const val NOTE_BAD = "ElevenLabs sent an answer that could not be used."
        const val NOTE_TOO_LARGE = "ElevenLabs sent an answer that was too large."
        const val NOTE_UNEXPECTED = "ElevenLabs sent an unexpected reply."
        private val KNOWN_NOTES = setOf(NOTE_BAD, NOTE_TOO_LARGE, NOTE_UNEXPECTED, NOTE_EMPTY)

        /** The request. The key is checked here too, so no caller can put a bad one in a header. */
        internal fun request(endpoint: String, audio: ByteArray, audioBytes: Int, apiKey: String, server: ServerConfig, speakers: Int?): Request {
            require(apiKey.all { it in '!'..'~' }) { "Invalid API key characters" }
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model_id", server.model)
                .addFormDataPart("diarize", "true")
                .addFormDataPart("timestamps_granularity", "word")
                .addFormDataPart("tag_audio_events", "false")
            // `diarization_threshold` is only valid when the count is not given, and the app never sends it.
            speakers?.takeIf { it in 1..SpeakerSegments.MAX_SPEAKERS }?.let { multipart.addFormDataPart("num_speakers", it.toString()) }
            server.language.takeIf { it != "auto" && it.isNotBlank() }?.let { multipart.addFormDataPart("language_code", it) }
            multipart.addFormDataPart("file", "meeting.aac", audio.toRequestBody("audio/aac".toMediaType(), 0, audioBytes))
            return Request.Builder()
                .url(endpoint)
                .header("xi-api-key", apiKey)
                .header("User-Agent", USER_AGENT)
                .post(multipart.build())
                .build()
        }
    }
}

/** The answer passed the byte cap. */
internal class AnswerTooLarge : IOException("The answer is too large")

/** The answer nests deeper than [DepthGuardStream] allows. */
internal class AnswerTooDeep : IOException("The answer is nested too deeply")

/**
 * Counts the nesting of the JSON passing through, outside strings, and fails with [AnswerTooDeep] past [maxDepth]. The brackets are ASCII and no
 * multi byte UTF-8 sequence holds an ASCII byte, so counting bytes is exact.
 */
internal class DepthGuardStream(private val upstream: InputStream, private val maxDepth: Int) : InputStream() {
    private var depth = 0
    private var quoted = false
    private var escaped = false

    private fun see(b: Int) {
        if (quoted) {
            if (escaped) escaped = false else if (b == '\\'.code) escaped = true else if (b == '"'.code) quoted = false
            return
        }
        when (b) {
            '"'.code -> quoted = true
            '{'.code, '['.code -> if (++depth > maxDepth) throw AnswerTooDeep()
            '}'.code, ']'.code -> if (depth > 0) depth--
        }
    }

    override fun read(): Int { val b = upstream.read(); if (b >= 0) see(b); return b }
    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        val n = upstream.read(buffer, off, len)
        for (i in off until off + maxOf(n, 0)) see(buffer[i].toInt() and 0xFF)
        return n
    }
    override fun close() = upstream.close()
}

/** Reads at most [cap] bytes of [upstream] and then fails with [AnswerTooLarge], so a streamed answer is bounded whatever its length header said. */
internal class CappedStream(private val upstream: InputStream, private val cap: Long) : InputStream() {
    private var count = 0L
    override fun read(): Int {
        val b = upstream.read()
        if (b >= 0 && ++count > cap) throw AnswerTooLarge()
        return b
    }
    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        val n = upstream.read(buffer, off, len)
        if (n > 0) { count += n; if (count > cap) throw AnswerTooLarge() }
        return n
    }
    override fun close() = upstream.close()
}

/**
 * The Scribe answer, read once as a stream with the platform's strict [JsonReader] (ADR-011): `text` is skipped, and only `language_code`,
 * `audio_duration_secs` and, in `words`, `text`, `start`, `end`, `type` and `speaker_id` are read. A `type` other than `word` is skipped, except
 * `spacing`, whose text decides how the words around it are joined: when an answer has any spacing entries they replace the app's own joining rule
 * ([TimedWord.gapBefore]); an answer with none leaves the rule in charge.
 *
 * Everything is bounded: [MAX_ENTRIES] entries and [MAX_WORDS] words (more is not a real answer, and the whole answer is refused, never half of it),
 * words of at most [MAX_WORD_CHARS] characters, finite times from 0 to [MAX_SECONDS] seconds, and a start more than [SLACK_MS] past the end of the
 * meeting is skipped. The reader sees at most the response cap ([CappedStream]).
 */
internal object ScribeAnswer {
    const val MAX_ENTRIES = 400_000
    const val MAX_WORDS = 100_000
    const val MAX_WORD_CHARS = 100
    const val MAX_SECONDS = 1_000_000.0
    const val SLACK_MS = 1_000L
    /** A real answer is three levels deep (the object, `words`, an entry); [JsonGuard.MAX_DEPTH] is the app's bound for any JSON it reads. */
    const val MAX_DEPTH = JsonGuard.MAX_DEPTH

    class Parsed(val words: List<TimedWord>?, val language: String?, val usage: ReportedUsage?, val invalid: Boolean = false)

    private val INVALID = Parsed(null, null, null, invalid = true)

    /** Throws [AnswerTooLarge] when the stream does; any other unreadable answer is [Parsed.invalid]. */
    fun parse(stream: InputStream, totalMs: Long): Parsed = try {
        read(JsonReader(InputStreamReader(DepthGuardStream(stream, MAX_DEPTH), Charsets.UTF_8)), totalMs + SLACK_MS)
    } catch (e: AnswerTooLarge) {
        throw e
    } catch (_: IOException) { INVALID }          // includes MalformedJsonException
    catch (_: IllegalStateException) { INVALID }
    catch (_: NumberFormatException) { INVALID }

    private fun read(r: JsonReader, limitMs: Long): Parsed {
        r.isLenient = false
        if (r.peek() != JsonToken.BEGIN_OBJECT) return INVALID
        var words: ArrayList<TimedWord>? = null; var language: String? = null; var usage: ReportedUsage? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "language_code" -> language = if (r.peek() == JsonToken.STRING) TimedSpeechParser.appLanguage(r.nextString()) else { r.skipValue(); null }
                "audio_duration_secs" -> usage = seconds(r)?.takeIf { it <= 1e9 }?.let { ReportedUsage(audioMs = Math.round(it * 1000)) }
                "words" -> if (r.peek() == JsonToken.BEGIN_ARRAY) {
                    words = entries(r, limitMs) ?: return INVALID
                } else r.skipValue()
                else -> r.skipValue()
            }
        }
        r.endObject()
        return Parsed(words, language, usage)
    }

    /** The `words` array, or null when it holds more than the bounds allow. */
    private fun entries(r: JsonReader, limitMs: Long): ArrayList<TimedWord>? {
        val list = ArrayList<TimedWord>(); var seen = 0
        var sawSpacing = false
        // Whether any spacing entry since the last word had text. A flag, not the text: joining thousands of entries would be quadratic.
        var gapHasText = false; var haveWord = false
        r.beginArray()
        while (r.hasNext()) {
            if (++seen > MAX_ENTRIES) return null
            val e = entry(r, limitMs)
            when {
                e == null -> {}
                e.type == "spacing" -> { sawSpacing = true; if (!e.text.isNullOrEmpty()) gapHasText = true }
                e.type != null && e.type != "word" -> {}
                else -> {
                    val clean = e.text?.filterNot { isHiddenControl(it) }?.let(::dropHiddenPairs)?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_WORD_CHARS }
                    val s = e.start?.takeIf { it <= MAX_SECONDS }; val en = e.end?.takeIf { it <= MAX_SECONDS }
                    if (clean != null && s != null && en != null) {
                        val startMs = Math.round(s * 1000)
                        if (startMs <= limitMs) {
                            if (list.size >= MAX_WORDS) return null
                            // Whitespace of any kind and length is one space; none at all is no space.
                            val joiner = if (!haveWord) null else if (!gapHasText) "" else " "
                            list += TimedWord(clean, startMs, minOf(limitMs, maxOf(startMs, Math.round(en * 1000))), e.speaker, joiner)
                            haveWord = true
                        }
                    }
                    gapHasText = false
                }
            }
        }
        r.endArray()
        // An answer with no spacing entries at all says nothing about joining: the app's own rule decides for every word.
        val ordered = if (sawSpacing) list else list.map { if (it.gapBefore == null) it else it.copy(gapBefore = null) }
        return ArrayList(if (ordered.zipWithNext().all { (a, b) -> a.startMs <= b.startMs }) ordered else ordered.sortedBy { it.startMs })
    }

    private class Entry(val type: String?, val text: String?, val start: Double?, val end: Double?, val speaker: String?)

    private fun entry(r: JsonReader, limitMs: Long): Entry? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return null }
        var type: String? = null; var text: String? = null; var start: Double? = null; var end: Double? = null; var speaker: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "type" -> type = string(r)
                "text" -> text = string(r)
                "start" -> start = seconds(r)
                "end" -> end = seconds(r)
                "speaker_id" -> speaker = string(r)
                else -> r.skipValue()
            }
        }
        r.endObject()
        return Entry(type, text, start, end, speaker)
    }

    private fun string(r: JsonReader): String? = if (r.peek() == JsonToken.STRING) r.nextString() else { r.skipValue(); null }

    /** Seconds as a finite, non negative number (a number or a numeric string), or null; the value is consumed either way. */
    private fun seconds(r: JsonReader): Double? {
        val v = when (r.peek()) {
            JsonToken.NUMBER -> r.nextDouble()
            JsonToken.STRING -> r.nextString().toDoubleOrNull()
            else -> { r.skipValue(); null }
        }
        return v?.takeIf { it.isFinite() && it >= 0 }
    }
}
