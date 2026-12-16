package dev.sudharsana.babbleflow

import dev.sudharsana.babbleflow.SpeechOutcome.Failed
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * Deepgram pre recorded speech to text (`POST https://api.deepgram.com/v1/listen`): the WAV as the raw request body with an
 * `Authorization: Token <key>` header. Always cloud.
 *
 * Every request carries `mip_opt_out=true`. Deepgram keeps the audio and transcript of a request to improve its models unless the request
 * opts out; an opted out request is kept only while it is processed. The dictionary is not sent, because Deepgram bills keyterm prompting
 * as an add on. Upload plumbing is shared through [SpeechHttp]; errors reuse [OpenAiTranscriptionEngine.classify] with Deepgram wording.
 */
class DeepgramSpeechEngine(
    private val server: ServerConfig,
    private val apiKey: String,
    private val client: OkHttpClient = SpeechHttp.SHARED_CLIENT,
) : SpeechEngine {
    override val caps = EngineCaps(
        maxSeconds = null, maxBytes = null, vocabulary = false, forcedLanguage = true,
        languages = null, network = EngineNetwork.CLOUD,
    )

    override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome {
        val http = try {
            request(WavWriter.encode(req.pcm), apiKey, server.model, server.language, server.baseUrl, server.allowHttp)
        } catch (e: IllegalArgumentException) {
            val badKey = e.message == BAD_KEY
            return Failed(if (badKey) FailureKind.KEY_REJECTED else FailureKind.BAD_REQUEST, Delivery.NOT_SENT, note = e.message ?: BAD_KEY)
        }
        return SpeechHttp.execute(client, http, deadline, read = ::read)
    }

    private fun read(response: Response): SpeechOutcome {
        if (!response.isSuccessful) return classify(response.code, response.headers, SpeechHttp.errorSnippet(response), model = server.model)
        val body = SpeechHttp.cappedBody(response)
            ?: return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, note = SpeechHttp.TOO_LARGE)
        val json = try {
            JsonGuard.objectValue(body)
        } catch (_: Exception) {
            return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = "Unknown response")
        }
        // 200 with a request_id and no results is an accepted callback job, which this app never asks for.
        val channel = json.optJSONObject("results")?.optJSONArray("channels")?.optJSONObject(0)
        val alternative = channel?.optJSONArray("alternatives")?.optJSONObject(0)
        if (alternative == null || !alternative.has("transcript")) {
            return Failed(FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED, status = response.code, note = "Unknown response")
        }
        val text = if (alternative.isNull("transcript")) "" else alternative.optString("transcript")
        if (text.isBlank()) return Failed(FailureKind.EMPTY, Delivery.MAYBE_PROCESSED, status = response.code, note = "")
        return SpeechOutcome.Text(text, spokenLanguage(channel, alternative), parseUsage(json))
    }

    companion object {
        const val DEFAULT_URL = "https://api.deepgram.com/v1"
        const val DEFAULT_MODEL = "nova-3"
        const val NAME = "Deepgram"

        /** The price table preset of a step: the multilingual rate when the step asks Nova-3 for `language=multi`, else the monolingual one. */
        fun pricePreset(model: String, language: String) = if (language.trim().equals("auto", ignoreCase = true) && model.startsWith("nova-3")) "Deepgram multilingual" else "Deepgram"
        private const val BAD_KEY = "Invalid API key characters"

        /** Deepgram's global endpoint and its three regional ones (EU, Australia, India). The key and the audio go to no other host. */
        val HOSTS = setOf("api.deepgram.com", "api.eu.deepgram.com", "api.au.deepgram.com", "api.in.deepgram.com")

        private val MODEL = Regex("[A-Za-z0-9._-]{1,100}")

        /** Deepgram's codes that differ from the app's Whisper style codes. */
        private val LANGUAGE_ALIASES = mapOf("yue" to "zh-HK", "nn" to "no")

        /** `<base>/v1/listen`. HTTPS only, and only a Deepgram host. [allowHttp] only ever admits a private host (tests, never the editor). */
        fun endpoint(baseUrl: String, allowHttp: Boolean = false): String = apiUrl(baseUrl, allowHttp, "listen").toString()

        /** `<base>/v1/models`, the list of speech models. */
        fun modelsUrl(baseUrl: String, allowHttp: Boolean = false): String = apiUrl(baseUrl, allowHttp, "models").toString()

        private fun apiUrl(baseUrl: String, allowHttp: Boolean, leaf: String): HttpUrl {
            val url = baseUrl.trim().toHttpUrl()
            require(!url.isHttps || url.port == 443) { "Deepgram connections use the standard HTTPS port" }
            url.requireTransport(allowHttp, "Deepgram needs an HTTPS address")
            require(url.username.isEmpty() && url.password.isEmpty()) { "Keep credentials in the key field" }
            require(url.query == null && url.fragment == null) { "Remove query and fragment from the address" }
            // A private test address is let through only when the build allows plain HTTP, so a release build can only ever reach Deepgram.
            require(url.host in HOSTS || (!url.isHttps && PrivateNetwork.isPrivateHost(url.host))) { "Deepgram connections use https://api.deepgram.com or one of its regional addresses" }
            val path = url.encodedPath.trimEnd('/').removeSuffix("/listen").removeSuffix("/models")
            val v1 = if (path.endsWith("/v1")) path else "$path/v1"
            return url.newBuilder().encodedPath("$v1/$leaf").build()
        }

        /** True when [model] can be sent: a Deepgram model name or id, plain characters only. */
        fun validModel(model: String) = MODEL.matches(model)

        /**
         * The language parameter. A forced [forced] language is sent as typed. With auto, Nova-3 is asked for `language=multi` (55 languages,
         * with code switching, billed at Deepgram's higher multilingual rate) and every other model for `detect_language=true`. The language
         * hints are not used, so the price of a step follows from its own language setting alone.
         */
        internal fun languageParameter(model: String, forced: String): Pair<String, String> {
            val wanted = forced.trim()
            if (!wanted.equals("auto", ignoreCase = true)) return "language" to (LANGUAGE_ALIASES[wanted.lowercase()] ?: wanted)
            return if (model.startsWith("nova-3")) "language" to "multi" else "detect_language" to "true"
        }

        /** The key goes in the header only, never the URL. Every request opts out of model improvement. */
        internal fun request(
            wavData: ByteArray, apiKey: String, model: String, language: String, baseUrl: String, allowHttp: Boolean = false,
        ): Request {
            // OkHttp echoes non Authorization header values in its error text, so a bad key never reaches the header.
            require(apiKey.all { it in '!'..'~' }) { BAD_KEY }
            require(validModel(model)) { "Choose a Deepgram model such as $DEFAULT_MODEL" }
            require(ServerConfig.validLanguage(language)) { "Enter a language code" }
            val (name, value) = languageParameter(model, language)
            val url = apiUrl(baseUrl, allowHttp, "listen").newBuilder()
                .addQueryParameter("model", model)
                .addQueryParameter(name, value)
                .addQueryParameter("smart_format", "true")
                .addQueryParameter("punctuate", "true")
                .addQueryParameter("mip_opt_out", "true")
                .build()
            return Request.Builder()
                .url(url)
                .header("Authorization", "Token $apiKey")
                .header("User-Agent", USER_AGENT)
                .post(wavData.toRequestBody("audio/wav".toMediaType()))
                .build()
        }

        /** `metadata.duration` of an answer, in seconds. Optional: anything else leaves it null and never fails the call. */
        internal fun parseUsage(json: JSONObject): ReportedUsage? = try {
            (json.optJSONObject("metadata")?.opt("duration") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= 1e9 }
                ?.let { ReportedUsage(audioMs = Math.round(it * 1000)) }
        } catch (_: Exception) {
            null
        }

        /** The language Deepgram says it heard: `detected_language` of the channel, else the first of `languages` (set with `language=multi`). */
        private fun spokenLanguage(channel: JSONObject?, alternative: JSONObject): String? {
            val detected = channel?.optString("detected_language").orEmpty().ifBlank { alternative.optJSONArray("languages")?.optString(0).orEmpty() }
            return appLanguage(detected)
        }

        /** Maps a BCP-47 tag (`ta`, `en-US`) to the app's two letter code. Unknown or missing becomes null. */
        internal fun appLanguage(code: String?): String? {
            val c = code?.trim()?.lowercase().orEmpty()
            val base = if (c.startsWith("zh-hk")) "yue" else c.substringBefore('-')
            return base.takeIf { it in TranscriptionLanguages.CODES }
        }

        /** Speech models for the picker from `GET /v1/models`: `stt[].canonical_name` of every model that takes pre recorded audio, sorted, once each. */
        internal fun parseModels(json: String): List<DiscoveredModel> {
            val stt = JsonGuard.objectValue(json).optJSONArray("stt") ?: return emptyList()
            return (0 until stt.length()).mapNotNull { stt.optJSONObject(it) }
                .filter { it.optBoolean("batch", true) }
                .map { it.optString("canonical_name").ifBlank { it.optString("name") } }
                .filter { validModel(it) }
                .distinct().sorted().map { DiscoveredModel(it, it) }
        }

        /**
         * Same kinds as the OpenAI engine, with Deepgram wording. Never echoes a raw body. Deepgram answers a bad key with 401, a key without access
         * to the model with 403, and an empty balance with 402. Its error bodies carry `err_code` and `err_msg`, or `category` and `message`.
         */
        fun classify(status: Int, headers: Headers, bodySnippet: String, nowMs: Long = System.currentTimeMillis(), model: String = ""): Failed {
            val base = OpenAiTranscriptionEngine.classify(status, headers, bodySnippet, nowMs)
            val json = try {
                JsonGuard.objectValue(bodySnippet)
            } catch (_: Exception) {
                null
            }
            val code = (json?.optString("err_code")?.takeIf { it.isNotBlank() } ?: json?.optString("category").orEmpty()).uppercase()
            val message = json?.optString("err_msg")?.takeIf { it.isNotBlank() } ?: json?.optString("message")?.takeIf { it.isNotBlank() }
            val note = when {
                base.kind == FailureKind.QUOTA_EXHAUSTED -> "Deepgram says the project is out of credit"
                status == 403 -> "Your Deepgram key cannot use this model"
                base.kind == FailureKind.KEY_REJECTED -> "Key rejected by $NAME"
                base.kind == FailureKind.RATE_LIMITED -> "Deepgram is busy. Try again in a moment"
                base.kind == FailureKind.TOO_LONG -> "Recording is too long for Deepgram"
                status == 400 || status == 422 -> if (code == "ASR_UNPROCESSABLE_ENTITY") "The upload was cut short. Try again" else message?.let(::serverSays) ?: "Check the selected model and language"
                else -> "Deepgram returned HTTP $status"
            }
            return base.copy(note = note, modelHint = ModelRefusal.strict(status, bodySnippet, model, ModelRefusal.Service.DEEPGRAM))
        }
    }
}
