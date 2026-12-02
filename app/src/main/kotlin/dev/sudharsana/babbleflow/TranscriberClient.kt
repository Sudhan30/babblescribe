package dev.sudharsana.babbleflow

import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

object TranscriberClient {
    data class Result(val text: String?, val error: String?, val language: String? = null, val usage: ReportedUsage? = null)

    const val TRANSCRIPTION_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
    const val TRANSCRIPTION_MODEL = "whisper-large-v3"

    fun parseResponse(json: String): Result = try {
        val obj = JsonGuard.objectValue(json)
        when {
            obj.has("text") -> Result(obj.getString("text"), null, obj.optString("language").takeIf { it in TranscriptionLanguages.CODES }, parseUsage(obj))
            obj.has("error") -> Result(null, serverSays(obj.getJSONObject("error").getString("message")))
            else -> Result(null, "Unknown response")
        }
    } catch (e: Exception) {
        Result(null, e.message ?: "Parse error")
    }

    /**
     * The optional `usage` object of an OpenAI style transcription answer. OpenRouter: `cost` in USD, `seconds`, tokens. OpenAI:
     * `{type:"duration", seconds}` or `{type:"tokens", input_tokens, output_tokens}`. Groq sends none. Only plain non negative numbers
     * count; anything else is ignored, and nothing here can throw.
     */
    internal fun parseUsage(root: JSONObject): ReportedUsage? = try {
        val usage = root.optJSONObject("usage")
        if (usage == null) null else {
            fun number(vararg names: String): Double? = names.firstNotNullOfOrNull { n ->
                (usage.opt(n) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 && it <= MAX_USAGE_NUMBER }
            }
            val usd = number("cost")?.takeIf { it <= MAX_USD }
            val seconds = number("seconds")
            val input = number("input_tokens", "prompt_tokens")
            val output = number("output_tokens", "completion_tokens")
            ReportedUsage(
                audioMs = seconds?.let { Math.round(it * 1000) }, costMicros = usd?.let { Math.round(it * 1_000_000) },
                inputTokens = input?.let { Math.round(it) }, outputTokens = output?.let { Math.round(it) },
            ).takeIf { it != ReportedUsage() }
        }
    } catch (_: Exception) {
        null
    }

    private const val MAX_USAGE_NUMBER = 1e12
    /** A single call that cost a million dollars is a lie or a bug; ignoring it keeps daily sums far from overflow. */
    private const val MAX_USD = 1e6
    const val MAX_DICTIONARY_PROMPT_BYTES = 128
    private const val DICTIONARY_PROMPT_PREFIX = "Dictionary hints: "

    fun dictionaryPrompt(vocabulary: List<String>): String {
        val selected = mutableListOf<String>()
        var prompt = DICTIONARY_PROMPT_PREFIX
        for (entry in Dictionary.parseEntries(vocabulary.joinToString("\n"))) {
            val canonical = entry.canonical.trim().split(Regex("\\s+")).joinToString(" ")
            val aliases = entry.aliases.map { it.trim().split(Regex("\\s+")).joinToString(" ") }
            val hint = if (aliases.isEmpty()) canonical else "$canonical (pronounced as ${aliases.joinToString(", ")})"
            if (hint.isEmpty()) continue
            val candidate = DICTIONARY_PROMPT_PREFIX + (selected + hint).joinToString("; ")
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_DICTIONARY_PROMPT_BYTES) {
                selected += hint
                prompt = candidate
            }
        }
        return if (selected.isEmpty()) "" else prompt
    }

    /** Whisper takes one language per request, so one selected language is
     * forced; several are only described in the prompt; none means auto-detect. */
    internal fun languageHint(languages: Set<String>): String? {
        if (languages == setOf("ta")) {
            // language-neutral-ok: decoder prompt sent to the speech model, not shown to the user
            return "Transcribe தமிழ் (Tamil) as spoken without translation. Do not translate. வணக்கம்."
        }
        if ("ta" in languages) {
            // language-neutral-ok: decoder prompt sent to the speech model, not shown to the user
            return "Transcribe English and தமிழ் (Tamil) as spoken without translation. Do not translate. வணக்கம், hello."
        }
        if (languages.size < 2) return null
        val names = TranscriptionLanguages.ordered(languages)
            .filter { it in languages }
            .map { TranscriptionLanguages.displayName(it, java.util.Locale.ENGLISH) }
        return "The speaker uses these languages: ${names.joinToString(", ")}. Do not translate."
    }

    /** Models that take `languages[]` instead of `language` (OpenAI docs, speech to text guide). Every other model keeps `language`. */
    private val LANGUAGES_FIELD_MODELS = setOf("gpt-transcribe")

    internal fun takesLanguagesField(model: String): Boolean = model.trim().let { m -> m in LANGUAGES_FIELD_MODELS || LANGUAGES_FIELD_MODELS.any { m.startsWith("$it-") } }

    internal fun transcriptionRequest(
        wavData: ByteArray,
        apiKey: String,
        vocabulary: List<String>,
        languages: Set<String> = emptySet(),
        server: ServerConfig? = null,
        /** Ask for `verbose_json` with word and segment times. The caller sets it only for an allowlisted model. False adds nothing. */
        wantTimes: Boolean = false,
    ): Request {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", server?.model ?: TRANSCRIPTION_MODEL)
            .addFormDataPart("file", "audio.wav", wavData.toRequestBody("audio/wav".toMediaType()))
        val forcedLanguage = server?.language?.takeIf { it != "auto" }
            ?: languages.singleOrNull()
        forcedLanguage?.let {
            // One table decides the field: gpt-transcribe takes the repeated `languages[]` and refuses `language` beside it.
            if (takesLanguagesField(server?.model ?: TRANSCRIPTION_MODEL)) multipart.addFormDataPart("languages[]", it) else multipart.addFormDataPart("language", it)
        }
        listOfNotNull(languageHint(languages), dictionaryPrompt(vocabulary).takeIf(String::isNotEmpty))
            .takeIf { it.isNotEmpty() }
            ?.let { multipart.addFormDataPart("prompt", it.joinToString(" ")) }
        if (wantTimes) {
            multipart.addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("timestamp_granularities[]", "word").addFormDataPart("timestamp_granularities[]", "segment")
        }
        return Request.Builder()
            .url(server?.endpoint() ?: TRANSCRIPTION_URL)
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .header("User-Agent", "BabbleScribe/0.1.1 Android")
            .post(multipart.build())
            .build()
    }
}
