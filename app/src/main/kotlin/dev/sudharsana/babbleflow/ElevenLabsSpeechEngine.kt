package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * ElevenLabs speech to text: multipart upload with an `xi-api-key` header. Always cloud.
 * The dictionary is never sent, because ElevenLabs charges 20% more for keyterms.
 * Upload plumbing is shared through [SpeechHttp]; errors reuse [OpenAiTranscriptionEngine.classify] with ElevenLabs wording.
 */
class ElevenLabsSpeechEngine(
    private val server: ServerConfig,
    private val apiKey: String,
    private val client: OkHttpClient = SpeechHttp.SHARED_CLIENT,
) : SpeechEngine {
    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = false, forcedLanguage = true,
        languages = null, network = EngineNetwork.CLOUD, wordTimes = true,
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome {
        val http = try {
            request(WavWriter.encode(req.pcm), apiKey, req.languages, server, req.wantTimes)
        } catch (e: IllegalArgumentException) {
            return Failed(FailureKind.KEY_REJECTED, Delivery.NOT_SENT, note = e.message ?: "Invalid API key characters")
        }
        return SpeechHttp.execute(client, http, deadline, read = { read(it, req.wantTimes, req.pcm.size / 32L) })
    }

    private fun read(response: Response, wantTimes: Boolean = false, chunkMs: Long = 0): SpeechOutcome {
        if (response.code != 200) {
            if (!response.isSuccessful) return classify(response.code, response.headers, SpeechHttp.errorSnippet(response))
            // 202 means a webhook run, which this app never asks for.
            return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = "ElevenLabs sent an unexpected reply")
        }
        val body = SpeechHttp.cappedBody(response)
            ?: return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = SpeechHttp.TOO_LARGE)
        if (wantTimes) return readTimed(body, chunkMs)
        val json = try {
            JsonGuard.objectValue(body)
        } catch (_: Exception) {
            return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = 200, note = "Unknown response")
        }
        val text = json.optString("text")
        if (!json.has("text")) return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = 200, note = "Unknown response")
        if (json.isNull("text") || text.isBlank()) return Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = 200, note = "")
        return SpeechOutcome.Text(text, appLanguage(json.optString("language_code")), parseUsage(json))
    }

    /** The answer to a request that asked for word times: one streaming pass ([TimedSpeechParser]). Failures read exactly as they do without times. */
    private fun readTimed(body: String, chunkMs: Long): SpeechOutcome {
        val parsed = TimedSpeechParser.parse(body, chunkMs)
        if (parsed.invalid || parsed.text == null) return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = 200, note = "Unknown response")
        if (parsed.text.isBlank()) return Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = 200, note = "")
        return SpeechOutcome.Text(parsed.text, parsed.language, parsed.usage, parsed.words, null)
    }

    companion object {
        /** `audio_duration_secs` of a Scribe answer. Optional: anything else leaves it null and never fails the call. */
        internal fun parseUsage(json: JSONObject): ReportedUsage? = try {
            (json.opt("audio_duration_secs") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= 1e9 }
                ?.let { ReportedUsage(audioMs = Math.round(it * 1000)) }
        } catch (_: Exception) {
            null
        }

        const val DEFAULT_URL = "https://api.elevenlabs.io/v1"
        const val USER_AGENT = "BabbleScribe/0.1.1 Android"

        /** Speech to text models offered in the picker. `GET /v1/models` lists text to speech models only. */
        val MODELS = listOf("scribe_v2", "scribe_v1")

        /** `<base>/speech-to-text`. HTTPS, no credentials, query or fragment. [allowHttp] only ever admits a private host (tests, never the editor). */
        fun endpoint(baseUrl: String, allowHttp: Boolean = false): String {
            val url = baseUrl.trim().toHttpUrl()
            url.requireTransport(allowHttp, "ElevenLabs needs an HTTPS address")
            require(url.username.isEmpty() && url.password.isEmpty()) { "Keep credentials in the key field" }
            require(url.query == null && url.fragment == null) { "Remove query and fragment from the address" }
            val path = url.encodedPath.trimEnd('/')
            val endpoint = when {
                path.endsWith("/speech-to-text") -> path
                path.endsWith("/v1") -> "$path/speech-to-text"
                else -> "$path/v1/speech-to-text"
            }
            return url.newBuilder().encodedPath(endpoint).build().toString()
        }

        /** The key goes in the header only, never the URL. */
        internal fun request(wavData: ByteArray, apiKey: String, languages: Set<String>, server: ServerConfig, wantTimes: Boolean = false): Request {
            // OkHttp echoes non Authorization header values in its error text, so a bad key never reaches the header.
            require(apiKey.all { it in '!'..'~' }) { "Invalid API key characters" }
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model_id", server.model)
                .addFormDataPart("file", "audio.wav", wavData.toRequestBody("audio/wav".toMediaType()))
            (server.language.takeIf { it != "auto" } ?: languages.singleOrNull())?.let { multipart.addFormDataPart("language_code", it) }
            if (wantTimes) multipart.addFormDataPart("timestamps_granularity", "word")
            return Request.Builder()
                .url(endpoint(server.baseUrl, server.allowHttp))
                .header("xi-api-key", apiKey)
                .header("User-Agent", USER_AGENT)
                .post(multipart.build())
                .build()
        }

        private val THREE_LETTER = mapOf(
            "eng" to "en", "tam" to "ta", "hin" to "hi", "zho" to "zh", "cmn" to "zh", "deu" to "de", "spa" to "es", "rus" to "ru",
            "kor" to "ko", "fra" to "fr", "jpn" to "ja", "por" to "pt", "tur" to "tr", "pol" to "pl", "cat" to "ca", "nld" to "nl",
            "ara" to "ar", "swe" to "sv", "ita" to "it", "ind" to "id", "fin" to "fi", "vie" to "vi", "heb" to "he", "ukr" to "uk",
            "ell" to "el", "msa" to "ms", "ces" to "cs", "ron" to "ro", "dan" to "da", "hun" to "hu", "nor" to "no", "tha" to "th",
            "urd" to "ur", "hrv" to "hr", "bul" to "bg", "lit" to "lt", "mal" to "ml", "cym" to "cy", "slk" to "sk", "tel" to "te",
            "fas" to "fa", "lav" to "lv", "ben" to "bn", "srp" to "sr", "aze" to "az", "slv" to "sl", "kan" to "kn", "est" to "et",
            "mkd" to "mk", "eus" to "eu", "isl" to "is", "hye" to "hy", "nep" to "ne", "mon" to "mn", "bos" to "bs", "kaz" to "kk",
            "sqi" to "sq", "swa" to "sw", "glg" to "gl", "mar" to "mr", "pan" to "pa", "sin" to "si", "khm" to "km", "afr" to "af",
            "kat" to "ka", "bel" to "be", "guj" to "gu", "amh" to "am", "lao" to "lo", "uzb" to "uz", "mya" to "my", "tgl" to "tl",
        )

        /** Maps ElevenLabs' ISO 639-1 or 639-3 code to the app's codes. Unknown becomes null. */
        internal fun appLanguage(code: String?): String? {
            val c = code?.trim()?.lowercase().orEmpty()
            if (c in TranscriptionLanguages.CODES) return c
            return THREE_LETTER[c]
        }

        /** Same kinds as the OpenAI engine, with ElevenLabs wording. Never echoes a raw body. */
        fun classify(status: Int, headers: Headers, bodySnippet: String, nowMs: Long = System.currentTimeMillis()): Failed {
            val base = OpenAiTranscriptionEngine.classify(status, headers, bodySnippet, nowMs)
            val note = when {
                base.kind == FailureKind.QUOTA_EXHAUSTED -> "ElevenLabs free allowance is used up"
                base.kind == FailureKind.KEY_REJECTED -> "ElevenLabs rejected the API key"
                status == 429 -> "ElevenLabs is busy. Try again in a moment"
                status == 413 -> "Recording is too long"
                status == 400 || status == 422 -> detail(bodySnippet) ?: "Check the selected model and language"
                else -> "ElevenLabs returned HTTP $status"
            }
            return base.copy(note = note)
        }

        /** `detail` is a string, an object with `message`, or a list of `{loc,msg,type}`. */
        private fun detail(body: String): String? = try {
            val d = JsonGuard.objectValue(body).opt("detail")
            val text = when (d) {
                is String -> d
                is JSONObject -> d.optString("message")
                is org.json.JSONArray -> d.optJSONObject(0)?.optString("msg")
                else -> null
            }
            text?.takeIf { it.isNotBlank() }?.let(::serverSays)
        } catch (_: Exception) {
            null
        }
    }
}
