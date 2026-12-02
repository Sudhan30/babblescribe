package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Sarvam speech to text (`POST https://api.sarvam.ai/speech-to-text`): multipart upload with an `api-subscription-key` header. Always cloud.
 *
 * The REST endpoint takes at most 30 seconds of audio per request, so a longer take is cut into windows of at most [SarvamChunks.MAX_SECONDS]
 * seconds, each sent in order, and the texts are joined. A failure in any window fails the whole take, so the flow falls back to its next
 * step with the whole take. This engine only ever asks for `mode=transcribe`: it never translates, and it never calls the translate endpoint.
 * The dictionary is not sent. Upload plumbing is shared through [SpeechHttp].
 */
class SarvamSpeechEngine(
    private val server: ServerConfig,
    private val apiKey: String,
    private val client: OkHttpClient = SpeechHttp.SHARED_CLIENT,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : SpeechEngine {
    /**
     * The window texts of the request that last failed part way, so the executor's one retry of the same chunk sends only the windows that
     * are still missing and never bills a window twice. Held in memory only, for at most [CACHE_MS], and dropped when the request succeeds.
     */
    private class Partial(val key: String, val savedAt: Long, val texts: MutableMap<Int, Pair<String, String?>> = mutableMapOf())
    private var partial: Partial? = null

    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = false, forcedLanguage = true,
        languages = null, network = EngineNetwork.CLOUD,
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome {
        val language = try {
            languageCode(server.language, req.languages)
        } catch (e: IllegalArgumentException) {
            return Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = e.message ?: "Choose a language Sarvam supports")
        }
        if (!validModel(server.model)) return Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = "Choose a Sarvam model such as $DEFAULT_MODEL")
        val windows = SarvamChunks.split(req.pcm)
        val started = elapsedMs()
        val key = requestKey(req.pcm, language)
        val kept = partial?.takeIf { it.key == key && started - it.savedAt <= CACHE_MS && windows.size > 1 } ?: Partial(key, started)
        partial = null
        val texts = mutableListOf<String>()
        var spoken: String? = null
        var reached = kept.texts.isNotEmpty()
        for ((index, window) in windows.withIndex()) {
            currentCoroutineContext().ensureActive()
            val done = kept.texts[index]
            if (done != null) { // answered before the retry: not sent, not billed again
                if (done.first.isNotBlank()) texts += done.first
                spoken = spoken ?: done.second
                continue
            }
            // One budget for the whole take: each window gets what is left of it.
            val left = deadline.callMs - (elapsedMs() - started)
            if (left <= 0) return stopped(kept, started, Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, delivery(reached), note = "Sarvam took too long to answer"))
            val http = try {
                request(WavWriter.encode(window), apiKey, server.model, language, server.baseUrl, server.allowHttp)
            } catch (e: IllegalArgumentException) {
                // The key is checked first and is the only thing that can change between windows; anything else is the address.
                val badKey = e.message == BAD_KEY
                return Failed(if (badKey) FailureKind.KEY_REJECTED else FailureKind.BAD_REQUEST, delivery(reached), note = e.message ?: BAD_KEY)
            }
            when (val outcome = SpeechHttp.execute(client, http, deadline.copy(callMs = left), read = ::read)) {
                is SpeechOutcome.Text -> {
                    texts += outcome.text
                    spoken = spoken ?: outcome.language
                    reached = true
                    kept.texts[index] = outcome.text to outcome.language
                }
                is Failed -> {
                    // A quiet window is normal in a long take; only a take with no words at all is empty.
                    if (outcome.kind == FailureKind.EMPTY) {
                        reached = true
                        kept.texts[index] = "" to null
                    } else return stopped(kept, started, outcome.copy(delivery = if (reached) Delivery.MAYBE_PROCESSED else outcome.delivery))
                }
            }
        }
        if (texts.isEmpty()) return Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = 200, note = "")
        return SpeechOutcome.Text(texts.joinToString(" "), spoken, null)
    }

    /** Keeps what already succeeded for one retry of the same take, then reports [failure]. */
    private fun stopped(kept: Partial, started: Long, failure: Failed): Failed {
        if (kept.texts.isNotEmpty()) partial = Partial(kept.key, elapsedMs(), kept.texts)
        return failure
    }

    private fun requestKey(pcm: ByteArray, language: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(server.model.toByteArray()); digest.update(language.toByteArray()); digest.update(pcm)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun delivery(reached: Boolean) = if (reached) Delivery.MAYBE_PROCESSED else Delivery.NOT_SENT

    private fun read(response: Response): SpeechOutcome {
        if (!response.isSuccessful) return classify(response.code, response.headers, SpeechHttp.errorSnippet(response))
        val body = SpeechHttp.cappedBody(response)
            ?: return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = SpeechHttp.TOO_LARGE)
        val json = try {
            JsonGuard.objectValue(body)
        } catch (_: Exception) {
            return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = "Unknown response")
        }
        if (!json.has("transcript")) return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = "Unknown response")
        val text = if (json.isNull("transcript")) "" else json.optString("transcript")
        if (text.isBlank()) return Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = response.code, note = "")
        return SpeechOutcome.Text(text, appLanguage(if (json.isNull("language_code")) null else json.optString("language_code")), null)
    }

    companion object {
        const val DEFAULT_URL = "https://api.sarvam.ai"
        const val HOST = "api.sarvam.ai"
        const val USER_AGENT = "BabbleScribe/0.1.1 Android"
        const val NAME = "Sarvam"
        private const val CACHE_MS = 60_000L
        private const val BAD_KEY = "Invalid API key characters"

        /** Speech to text models the picker offers. `saaras:v4` is Sarvam's default and recommended one. The REST endpoint has no model list. */
        val MODELS = listOf("saaras:v4", "saaras:v3")
        const val DEFAULT_MODEL = "saaras:v4"

        /** Sarvam's model ids look like `saaras:v4`. Anything else, and anything naming translation, is refused before a request. */
        private val MODEL = Regex("[a-z]+:v[0-9]+(\\.[0-9]+)?")

        /** Languages the endpoint accepts, by the language part of its BCP-47 codes (each is sent as `<code>-IN`). */
        private val SUPPORTED = setOf(
            "hi", "bn", "kn", "ml", "mr", "od", "pa", "ta", "te", "en", "gu", "as", "ur", "ne", "kok", "ks", "sd", "sa", "sat", "mni", "brx", "mai", "doi",
        )

        /** `<base>/speech-to-text`. HTTPS only, and only Sarvam's own host: the key and the audio go nowhere else. [allowHttp] only ever admits a private host (tests, never the editor). */
        fun endpoint(baseUrl: String, allowHttp: Boolean = false): String {
            val url = baseUrl.trim().toHttpUrl()
            url.requireTransport(allowHttp, "Sarvam needs an HTTPS address")
            require(url.username.isEmpty() && url.password.isEmpty()) { "Keep credentials in the key field" }
            require(url.query == null && url.fragment == null) { "Remove query and fragment from the address" }
            // A private test address is let through only when the build allows plain HTTP, so a release build can only ever reach Sarvam.
            require(!url.isHttps || url.port == 443) { "Sarvam connections use the standard HTTPS port" }
            require(url.host == HOST || (!url.isHttps && PrivateNetwork.isPrivateHost(url.host))) { "Sarvam connections use https://$HOST" }
            val path = url.encodedPath.trimEnd('/')
            val endpoint = if (path.endsWith("/speech-to-text")) path else "$path/speech-to-text"
            return url.newBuilder().encodedPath(endpoint).build().toString()
        }

        /** True when [model] can be sent: a plain Sarvam model id that does not name translation. */
        fun validModel(model: String) = model.length <= 64 && MODEL.matches(model) && !model.contains("translate", ignoreCase = true)

        /**
         * The `language_code` to send. A forced [forced] language must be one Sarvam knows, or this throws; with auto, one hinted language is sent
         * when Sarvam knows it, else `unknown` (Sarvam detects the language).
         */
        internal fun languageCode(forced: String, hints: Set<String>): String {
            val wanted = forced.trim().lowercase()
            if (wanted != "auto") {
                return sarvamCode(wanted) ?: throw IllegalArgumentException("Sarvam does not support the language $forced. Choose Auto or an Indian language")
            }
            return hints.singleOrNull()?.let { sarvamCode(it.lowercase()) } ?: "unknown"
        }

        private fun sarvamCode(code: String): String? {
            val base = code.substringBefore('-').let { if (it == "or") "od" else it }
            return if (base in SUPPORTED) "$base-IN" else null
        }

        /** Maps Sarvam's BCP-47 code (`ta-IN`) to the app's two letter code. Unknown or missing becomes null. */
        internal fun appLanguage(code: String?): String? {
            val base = code?.trim()?.lowercase()?.substringBefore('-').orEmpty()
            return base.takeIf { it in TranscriptionLanguages.CODES }
        }

        /** The key goes in the header only, never the URL. Always `mode=transcribe`. */
        internal fun request(wavData: ByteArray, apiKey: String, model: String, language: String, baseUrl: String, allowHttp: Boolean = false): Request {
            // OkHttp echoes non Authorization header values in its error text, so a bad key never reaches the header.
            require(apiKey.all { it in '!'..'~' }) { BAD_KEY }
            require(validModel(model)) { "Choose a Sarvam model such as $DEFAULT_MODEL" }
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("mode", "transcribe")
                .addFormDataPart("language_code", language)
                .addFormDataPart("file", "audio.wav", wavData.toRequestBody("audio/wav".toMediaType()))
            return Request.Builder()
                .url(endpoint(baseUrl, allowHttp))
                .header("api-subscription-key", apiKey)
                .header("User-Agent", USER_AGENT)
                .post(multipart.build())
                .build()
        }

        /**
         * Same kinds as the OpenAI engine, with Sarvam wording. Never echoes a raw body. Sarvam answers a bad key with 403 (not 401), an empty
         * wallet with 402, and keeps a seat budget that only a top up clears behind a 429 with its own code.
         */
        fun classify(status: Int, headers: Headers, bodySnippet: String, nowMs: Long = System.currentTimeMillis()): Failed {
            val base = OpenAiTranscriptionEngine.classify(status, headers, bodySnippet, nowMs)
            val code = errorCode(bodySnippet)
            val message = errorMessage(bodySnippet)
            val tooLong = status == 413 || (status == 400 && message?.contains(Regex("duration|too long|30 seconds", RegexOption.IGNORE_CASE)) == true)
            val kind = when {
                status == 429 && code == "seat_budget_exhausted_error" -> FailureKind.QUOTA_EXHAUSTED
                tooLong -> FailureKind.TOO_LONG
                else -> base.kind
            }
            val note = when {
                kind == FailureKind.QUOTA_EXHAUSTED -> "Sarvam says the account is out of credit"
                kind == FailureKind.KEY_REJECTED -> "Key rejected by $NAME"
                kind == FailureKind.RATE_LIMITED -> "Sarvam is busy. Try again in a moment"
                kind == FailureKind.TOO_LONG -> "Recording is too long for Sarvam"
                status == 400 || status == 422 -> message?.let(::serverSays) ?: "Check the selected model and language"
                else -> "Sarvam returned HTTP $status"
            }
            return base.copy(kind = kind, note = note)
        }

        /** `error.code` of a Sarvam error body, lower case. */
        private fun errorCode(body: String): String? = errorObject(body)?.optString("code")?.lowercase()?.takeIf { it.isNotBlank() }

        /** `error.message` of a Sarvam error body. */
        private fun errorMessage(body: String): String? = errorObject(body)?.optString("message")?.takeIf { it.isNotBlank() }

        private fun errorObject(body: String): JSONObject? = try {
            JsonGuard.objectValue(body).optJSONObject("error")
        } catch (_: Exception) {
            null
        }
    }
}

/** Cuts a take into windows the Sarvam REST endpoint accepts, at the quietest moment near the end of each window. */
internal object SarvamChunks {
    /**
     * Sarvam's REST limit is 30 seconds ("at most 30 s"). A Studio chunk is 30 seconds, plus one second of overlap with the chunk before it
     * for every chunk but the first, so the first chunk is one request and the others are one main window and a short remainder. The app
     * removes that overlap from the text afterwards, so cutting inside it loses nothing; trimming it would not be safe.
     */
    const val MAX_SECONDS = 30
    private const val BYTES_PER_SECOND = 32_000 // 16 kHz, 16 bit, mono
    private const val SEARCH_SECONDS = 3
    private const val FRAME_BYTES = 1_600 // 50 ms
    private const val MIN_TAIL_BYTES = BYTES_PER_SECOND // never leave a last window shorter than a second

    /**
     * [pcm] unchanged when it fits one request. Otherwise consecutive windows with no gap and no overlap, each at most [MAX_SECONDS] long,
     * every cut at the lowest energy 50 ms frame in the last [SEARCH_SECONDS] seconds of its window (the latest one on a tie).
     */
    fun split(pcm: ByteArray): List<ByteArray> {
        val max = MAX_SECONDS * BYTES_PER_SECOND
        if (pcm.size <= max) return listOf(pcm)
        val windows = mutableListOf<ByteArray>()
        var start = 0
        while (pcm.size - start > max) {
            val windowEnd = start + max
            val to = minOf(windowEnd, pcm.size - MIN_TAIL_BYTES)
            val from = minOf(windowEnd - SEARCH_SECONDS * BYTES_PER_SECOND, to - FRAME_BYTES).coerceAtLeast(start + FRAME_BYTES)
            val cut = quietestCut(pcm, from, to)
            windows += pcm.copyOfRange(start, cut)
            start = cut
        }
        windows += pcm.copyOfRange(start, pcm.size)
        return windows
    }

    /** The middle of the lowest energy 50 ms frame that starts in `[from, to - FRAME_BYTES]`, on a whole sample. */
    private fun quietestCut(pcm: ByteArray, from: Int, to: Int): Int {
        var best = from
        var bestEnergy = Long.MAX_VALUE
        var frame = from - from % 2
        while (frame + FRAME_BYTES <= to) {
            var energy = 0L
            var i = frame
            while (i < frame + FRAME_BYTES) {
                val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8) // little endian, sign carried by the high byte
                energy += sample.toLong() * sample
                i += 2
            }
            if (energy <= bestEnergy) {
                bestEnergy = energy
                best = frame
            }
            frame += FRAME_BYTES
        }
        return best + FRAME_BYTES / 2
    }
}
