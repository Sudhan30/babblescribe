package dev.sudharsana.babbleflow

import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CleanupProviderConfigTest {
    @Test
    fun `missing and unknown provider settings keep existing installs on Groq`() {
        val existingInstall = CleanupProviderConfig.fromPreferences(null, null, null)
        val unknown = CleanupProviderConfig.fromPreferences("unsupported", null, null)

        assertEquals(CleanupProviderConfig.Provider.GROQ, existingInstall.provider)
        assertEquals(CleanupProviderConfig.Provider.GROQ, unknown.provider)
        assertEquals(CleanupProviderConfig.GROQ_CHAT_COMPLETIONS_URL, existingInstall.chatCompletionsUrl().toString())
        assertEquals(CleanupProviderConfig.GROQ_MODEL, existingInstall.requestModel())
        assertEquals(CleanupProviderConfig.DEFAULT_BASE_URL, existingInstall.baseUrl)
        assertEquals(CleanupProviderConfig.DEFAULT_MODEL, existingInstall.model)
    }

    @Test
    fun `OpenRouter uses configurable model and OpenAI chat completions format`() {
        val config = CleanupProviderConfig.fromPreferences(
            "openai_compatible",
            "https://openrouter.ai/api/v1/",
            "anthropic/claude-3.5-haiku",
        )

        val request = textModelRequest("clean literally", "hello", "secret", config)
        val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())

        assertEquals("https://openrouter.ai/api/v1/chat/completions", request.url.toString())
        assertEquals("Bearer secret", request.header("Authorization"))
        assertEquals("anthropic/claude-3.5-haiku", body.getString("model"))
        assertEquals("system", body.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertEquals("user", body.getJSONArray("messages").getJSONObject(1).getString("role"))
        assertFalse(body.has("reasoning_effort"))
        assertFalse(body.has("include_reasoning"))
    }

    @Test
    fun `DeepSeek base URL ending in v1 builds chat completions endpoint`() {
        val config = CleanupProviderConfig(
            provider = CleanupProviderConfig.Provider.OPENAI_COMPATIBLE,
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
        )

        val request = textModelRequest("prompt", "text", "key", config)

        assertEquals("https://api.deepseek.com/v1/chat/completions", request.url.toString())
        assertEquals("deepseek-chat", JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getString("model"))
    }

    @Test
    fun `Groq retains legacy model and Groq-only request options`() {
        val request = textModelRequest("prompt", "text", "key", CleanupProviderConfig())
        val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())

        assertEquals(CleanupProviderConfig.GROQ_CHAT_COMPLETIONS_URL, request.url.toString())
        assertEquals(CleanupProviderConfig.GROQ_MODEL, body.getString("model"))
        assertEquals("low", body.getString("reasoning_effort"))
        assertFalse(body.getBoolean("include_reasoning"))
    }

    @Test
    fun `OpenAI compatible configuration rejects insecure URLs`() {
        val config = CleanupProviderConfig(
            provider = CleanupProviderConfig.Provider.OPENAI_COMPATIBLE,
            baseUrl = "http://api.example.com/v1",
            model = "model",
        )

        val error = try {
            config.chatCompletionsUrl()
            null
        } catch (e: IllegalArgumentException) {
            e
        }

        assertTrue(error?.message?.contains("HTTPS") == true)
    }

    @Test
    fun `Gemini builds generateContent endpoint and x-goog-api-key header`() {
        val config = CleanupProviderConfig(
            provider = CleanupProviderConfig.Provider.GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            model = "gemini-2.5-flash",
        )

        val request = textModelRequest("clean words", "hello um world", "test-key-123", config)
        val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())

        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            request.url.toString()
        )
        assertEquals("test-key-123", request.header("x-goog-api-key"))
        assertTrue(body.has("contents"))
        assertTrue(body.has("generationConfig"))
    }

    @Test
    fun `transcription stays on Groq Whisper Large V3`() {
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", TranscriberClient.TRANSCRIPTION_URL)
        assertEquals("whisper-large-v3", TranscriberClient.TRANSCRIPTION_MODEL)
    }

    // Groq text default and the three gpt-oss settings (ADR 0017 section 1, amended 2026-12-10).

    private fun bodyOf(request: okhttp3.Request) = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
    private fun rawBody(request: okhttp3.Request) = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
    private val groqConnection = Connection("g", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
    private fun stepProfile(base: String, model: String) = Connection("c", "C", ConnectionKind.OPENAI_COMPATIBLE, base, allowNoKey = true).asProfile(Task.POLISH, model)

    /** Built the way polishing builds its request (AutomaticCleanup) from a step's profile. */
    private fun polishRequest(profile: ProviderProfile) =
        textModelRequest(PolishPrompts.forStyle(PolishStyles.DEFAULT), """{"target":"hello"}""", "key", profile.cleanupConfig(), 512)

    /** Built the way writing builds its request (TranscriptRewrite) from the writing choice's profile. */
    private fun writingRequest(profile: ProviderProfile) =
        textModelRequest("write it", JSONObject.quote("hello"), "key", profile.cleanupConfig(), 8192)

    private val allRequests = listOf<(ProviderProfile) -> okhttp3.Request>(::polishRequest, ::writingRequest)

    private fun assertSettings(body: JSONObject) {
        assertEquals(0.0, body.getDouble("temperature"), 0.0)
        assertEquals("low", body.getString("reasoning_effort"))
        assertFalse(body.getBoolean("include_reasoning"))
    }
    private fun assertNoSettings(body: JSONObject) {
        assertFalse(body.has("temperature"))
        assertFalse(body.has("reasoning_effort"))
        assertFalse(body.has("include_reasoning"))
    }

    @Test
    fun `the Groq preset starts a text step on gpt-oss-120b`() {
        val preset = CONNECTION_PRESETS.first { it.title == "Groq" }
        assertEquals("openai/gpt-oss-120b", preset.textModel)
        assertEquals("openai/gpt-oss-120b", preset.modelFor(Task.POLISH))
        assertEquals("openai/gpt-oss-120b", defaultModel(groqConnection, Task.WRITING))
        assertEquals("whisper-large-v3", preset.speechModel)
    }

    @Test
    fun `Groq host with a gpt-oss model carries the three settings for polishing and writing`() {
        for (model in listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b")) for (build in allRequests) {
            val request = build(stepProfile("https://api.groq.com/openai/v1", model))
            assertEquals("https://api.groq.com/openai/v1/chat/completions", request.url.toString())
            val body = bodyOf(request)
            assertEquals(model, body.getString("model"))
            assertSettings(body)
        }
    }

    @Test
    fun `a connection made from the Groq preset sends the settings with its default model`() {
        val profile = groqConnection.asProfile(Task.POLISH, defaultModel(groqConnection, Task.POLISH))
        for (build in allRequests) assertSettings(bodyOf(build(profile)))
    }

    @Test
    fun `Groq host with another model gets no settings`() {
        for (model in listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "gpt-oss-120b", "openai/gpt-oss", "openai/gpt-4o", "OPENAI/GPT-OSS-120B")) for (build in allRequests) {
            val body = bodyOf(build(stepProfile("https://api.groq.com/openai/v1", model)))
            assertEquals(model, body.getString("model"))
            assertNoSettings(body)
        }
    }

    @Test
    fun `another host with a gpt-oss model gets no settings`() {
        for (base in listOf("https://openrouter.ai/api/v1", "https://llm.example.com/v1", "https://api.openai.com/v1", "https://api.together.ai/v1")) for (build in allRequests) {
            assertNoSettings(bodyOf(build(stepProfile(base, "openai/gpt-oss-120b"))))
        }
    }

    @Test
    fun `a host that only contains the Groq name gets no settings`() {
        for (base in listOf("https://api.groq.com.evil.example/openai/v1", "https://evilapi.groq.com/openai/v1", "https://api.groq.com.example/v1", "https://x.api.groq.com/openai/v1", "https://example.com/api.groq.com/v1")) for (build in allRequests) {
            assertNoSettings(bodyOf(build(stepProfile(base, "openai/gpt-oss-120b"))))
        }
    }

    @Test
    fun `a saved step with the retired model is sent as it is stored`() {
        val saved = stepProfile("https://api.groq.com/openai/v1", "llama-3.3-70b-versatile")
        for (build in allRequests) {
            val body = bodyOf(build(saved))
            assertEquals("llama-3.3-70b-versatile", body.getString("model"))
            assertNoSettings(body)
        }
        assertEquals("llama-3.3-70b-versatile", saved.model)
    }

    @Test
    fun `the older built in Groq path sends exactly the same bytes`() {
        // The key order is the one the JVM's org.json gives. The bytes were captured from the code before this change and match it.
        val request = textModelRequest("prompt", "text", "key", CleanupProviderConfig(), 2048)
        assertEquals(
            """{"reasoning_effort":"low","max_tokens":2048,"include_reasoning":false,"temperature":0,""" +
                """"messages":[{"role":"system","content":"prompt"},{"role":"user","content":"text"}],"model":"openai/gpt-oss-120b"}""",
            rawBody(request),
        )
        // A connection on Groq with the same model now sends the same body, so a migrated step and the built in path cannot drift.
        val migrated = textModelRequest("prompt", "text", "key", stepProfile("https://api.groq.com/openai/v1", "openai/gpt-oss-120b").cleanupConfig(), 2048)
        assertEquals(rawBody(request), rawBody(migrated))
    }

    @Test
    fun `a model that is not gpt-oss on another host is sent exactly what it was before`() {
        val request = textModelRequest("prompt", "text", "key", stepProfile("https://openrouter.ai/api/v1", "meta-llama/llama-3.3-70b-instruct").cleanupConfig(), 2048)
        assertEquals(
            """{"max_tokens":2048,"messages":[{"role":"system","content":"prompt"},{"role":"user","content":"text"}],"model":"meta-llama/llama-3.3-70b-instruct"}""",
            rawBody(request),
        )
    }
}
