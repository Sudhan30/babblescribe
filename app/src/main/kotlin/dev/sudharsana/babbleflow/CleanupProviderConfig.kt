package dev.sudharsana.babbleflow

import android.content.Context
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject

/** Provider protocol is independent from the speech-recognition provider. */
data class CleanupProviderConfig(
    val provider: Provider = Provider.GROQ,
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = DEFAULT_MODEL,
    val allowHttp: Boolean = false,
    val allowNoKey: Boolean = false,
) {
    enum class Provider(val preferenceValue: String, val title: String) {
        GROQ("groq", "Groq"),
        OPENAI_COMPATIBLE("openai_compatible", "Chat Completions"),
        ANTHROPIC("anthropic", "Anthropic Messages"),
        OPENAI_RESPONSES("openai_responses", "OpenAI Responses"),
        GEMINI("gemini", "Google Gemini");
        val requiresCustomConfiguration get() = this != GROQ
        companion object {
            fun fromPreference(value: String?) = entries.firstOrNull { it.preferenceValue == value } ?: GROQ
        }
    }

    fun chatCompletionsUrl(): HttpUrl = endpoint()
    fun endpoint(): HttpUrl {
        val configured = if (provider == Provider.GROQ) GROQ_CHAT_COMPLETIONS_URL else baseUrl
        val url = configured.trim().toHttpUrlOrNull() ?: throw ConnectionProblem(ConnectionNote.ADDRESS_INVALID, "Enter a valid HTTPS base URL")
        url.requireTransport(allowHttp, "Use HTTPS or explicitly allow private-network HTTP")
        if (!(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)) {
            throw ConnectionProblem(ConnectionNote.ADDRESS_EXTRAS, "Keep credentials in the key field; remove URL queries and fragments")
        }
        val encodedPath = url.encodedPath.trimEnd('/')
        if (provider == Provider.GEMINI || url.host.contains("generativelanguage.googleapis.com")) {
            if (encodedPath.endsWith(":generateContent")) return url
            val targetModel = requestModel()
            val base = if (encodedPath.isBlank()) "/v1beta" else encodedPath
            val fullPath = if (base.contains("/models/")) "$base:generateContent" else "$base/models/$targetModel:generateContent"
            return url.newBuilder().encodedPath(fullPath).build()
        }
        val suffix = when (provider) {
            Provider.ANTHROPIC -> "/messages"
            Provider.OPENAI_RESPONSES -> "/responses"
            else -> "/chat/completions"
        }
        val path = encodedPath.ifBlank { "/v1" }
        return url.newBuilder().encodedPath(if (path.endsWith(suffix)) path else path + suffix).build()
    }
    fun requestModel() = if (provider == Provider.GROQ) GROQ_MODEL else model.trim().ifBlank { DEFAULT_MODEL }

    /**
     * The one place that decides whether a chat completions request carries temperature 0, reasoning effort low and no reasoning in the answer
     * (ADR 0017 section 1). True only for Groq's own host, matched exactly, and a model whose id starts with `openai/gpt-oss-`. The older built in
     * Groq polishing and a connection made from the Groq preset both ask this, so the two cannot drift. Any other host or model is sent
     * exactly what it was sent before, because a model that does not know a setting can refuse the request.
     */
    internal fun sendsGptOssSettings(): Boolean =
        endpoint().host == GROQ_HOST && requestModel().startsWith(GPT_OSS_PREFIX)

    companion object {
        const val GROQ_CHAT_COMPLETIONS_URL = "https://api.groq.com/openai/v1/chat/completions"
        const val GROQ_MODEL = "openai/gpt-oss-120b"
        const val GROQ_HOST = "api.groq.com"
        const val GPT_OSS_PREFIX = "openai/gpt-oss-"
        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        const val DEFAULT_MODEL = "openai/gpt-4o-mini"
        fun fromPreferences(provider: String?, baseUrl: String?, model: String?) = CleanupProviderConfig(
            Provider.fromPreference(provider), baseUrl?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL,
            model?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL)
        /** The writing choice's text model, or an empty config that fails closed when none is chosen. */
        fun load(context: Context): CleanupProviderConfig =
            WritingChoices.profile(context)?.cleanupConfig() ?: CleanupProviderConfig(Provider.OPENAI_COMPATIBLE,"","")
        /** The key of the writing choice, only when [config] is still that choice's config; any other config gets no key. */
        fun key(context: Context, config: CleanupProviderConfig): String =
            WritingChoices.route(context)?.takeIf { it.first.cleanupConfig() == config }?.second.orEmpty()
    }
}

internal fun textModelRequest(system: String, user: String, apiKey: String, config: CleanupProviderConfig, maxOutputTokens:Int=2048): Request {
    if (!(apiKey.isNotBlank() || config.allowNoKey)) throw ConnectionProblem(ConnectionNote.KEY_NEEDED, "An API key is required for this profile")
    require(config.requestModel().isNotBlank()) { "Choose a model" }
    require(maxOutputTokens in 256..8192) {"Invalid text output budget"}
    val body = JSONObject()
    when(config.provider) {
        CleanupProviderConfig.Provider.ANTHROPIC -> {
            body.put("model", config.requestModel())
            body.put("system", system).put("max_tokens", maxOutputTokens)
            body.put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        }
        CleanupProviderConfig.Provider.OPENAI_RESPONSES -> {
            body.put("model", config.requestModel())
            body.put("instructions", system).put("input", user).put("max_output_tokens",maxOutputTokens).put("store",false)
        }
        CleanupProviderConfig.Provider.GEMINI -> {
            body.put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", "$system\n\n$user")))
            }))
            body.put("generationConfig", JSONObject().put("temperature", 0.0).put("maxOutputTokens", maxOutputTokens))
        }
        else -> {
            body.put("model", config.requestModel())
            body.put("max_tokens",maxOutputTokens)
            body.put("messages", JSONArray()
                .put(JSONObject().put("role","system").put("content",system))
                .put(JSONObject().put("role","user").put("content",user)))
            if(config.sendsGptOssSettings()) {
                body.put("temperature",0.0).put("reasoning_effort","low").put("include_reasoning",false)
            }
        }
    }
    val request = Request.Builder().url(config.endpoint()).header("User-Agent",USER_AGENT)
    if(config.provider == CleanupProviderConfig.Provider.ANTHROPIC) {
        if(apiKey.isNotBlank()) request.header("x-api-key",apiKey)
        request.header("anthropic-version","2023-06-01")
    } else if(config.provider == CleanupProviderConfig.Provider.GEMINI) {
        if(apiKey.isNotBlank()) request.header("x-goog-api-key",apiKey)
    } else if(apiKey.isNotBlank()) request.header("Authorization","Bearer $apiKey")
    return request.post(body.toString().toRequestBody("application/json".toMediaType())).build()
}
