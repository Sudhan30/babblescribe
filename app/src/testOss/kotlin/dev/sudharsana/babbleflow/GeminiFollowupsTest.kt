package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Base64

/** Follow ups to the Gemini speech audit: legacy mirror, phone fallback, released held steps, token limit, thinking and the streamed body. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeminiFollowupsTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val p get() = c.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
    private val secure get() = c.getSharedPreferences("babbleflow_secure", Context.MODE_PRIVATE)
    private val google = Connection("gem1", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, allowNoKey = true)
    private val proxy = "https://proxy.example.com/v1beta"
    private fun seed(vararg steps: FlowStep) = p.edit().putString(SpeechFlows.KEY, SpeechFlow(2, steps.toList()).json(2).toString()).commit()
    private fun gem(held: Boolean = false, skip: Boolean = false, model: String = "gemini-2.5-flash") =
        FlowStep("gem1", addedAt = 1, id = "s-gem", model = model, held = held, skipInPrivate = skip)

    @Before fun reset() { p.edit().clear().putBoolean("provider_profiles_migrated", true).commit(); secure.edit().clear().commit(); Connections.save(c, google, "") }
    @After fun off() { GeminiSpeechEngine.loopbackForTests = false; GeminiSpeechEngine.forgetRefusedThinking() }

    // N1
    @Test fun `moving the connection that the legacy selection mirrors clears the mirror and the old key`() {
        seed(gem())
        p.edit().putString("selected_speech_profile", "gem1").putBoolean("use_local", false).putBoolean("server_enabled", true)
            .putString("server_url", GeminiSpeechEngine.DEFAULT_URL).commit()
        secure.edit().putString("server_api_key", "opaque-old-key").commit()
        Connections.save(c, google.copy(baseUrl = proxy), "")
        assertNull(p.getString("selected_speech_profile", null))
        assertTrue(p.getBoolean("use_local", false)); assertFalse(p.getBoolean("server_enabled", true))
        assertNull(p.getString("server_url", null))
        assertFalse(secure.contains("server_api_key"))
    }

    // N2
    @Test fun `phone switched off and Gemini moved off Google leaves an enabled phone step`() {
        seed(FlowStep(PHONE_TARGET, enabled = false, addedAt = 0), gem())
        Connections.save(c, google.copy(baseUrl = proxy), "")
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET), steps.map { it.target }); assertTrue(steps.single().enabled)
    }

    @Test fun `a remaining enabled step is enough and no phone is added`() {
        seed(gem(), FlowStep("gem2", addedAt = 1, id = "s-two", model = "m"))
        Connections.save(c, google.copy(baseUrl = proxy), "")
        assertEquals(listOf("gem2"), SpeechFlows.load(c).steps.map { it.target })
    }

    @Test fun `the tolerant save also switches the phone on when it drops the last enabled step`() {
        Connections.save(c, google.copy(baseUrl = proxy), "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, enabled = false, addedAt = 0), gem())))
        val steps = SpeechFlows.load(c).steps
        assertEquals(listOf(PHONE_TARGET), steps.map { it.target }); assertTrue(steps.single().enabled)
    }

    // N3
    @Test fun `a held Gemini step released through the sheet skips private takes whatever the backup said`() {
        val flow = SpeechFlow(2, listOf(gem(held = true, skip = false)))
        assertTrue(SpeechFlows.addedSkipInPrivate(flow, google, "gem1", "gemini-2.5-flash", "auto"))
        assertTrue(SpeechFlows.addedSkipInPrivate(SpeechFlow(2, emptyList()), google, "gem1", "m", "auto"))
    }

    @Test fun `a Gemini step already in the flow keeps the choice the user made, and other kinds keep their own`() {
        assertFalse(SpeechFlows.addedSkipInPrivate(SpeechFlow(2, listOf(gem(skip = false))), google, "gem1", "gemini-2.5-flash", "auto"))
        val openAi = Connection("o1", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1")
        val held = FlowStep("o1", addedAt = 1, id = "s-o", model = "m", held = true, skipInPrivate = false)
        assertFalse(SpeechFlows.addedSkipInPrivate(SpeechFlow(2, listOf(held)), openAi, "o1", "m", "auto"))
        assertTrue(SpeechFlows.addedSkipInPrivate(SpeechFlow(2, listOf(held.copy(skipInPrivate = true))), openAi, "o1", "m", "auto"))
    }

    // L2
    @Test fun `the token limit is a failure and never a transcript`() {
        val json = JSONObject("""{"candidates":[{"content":{"parts":[{"text":"half a sentence"}]},"finishReason":"MAX_TOKENS"}]}""")
        val out = GeminiSpeechEngine.parse(json) as SpeechOutcome.Failed
        assertEquals(Delivery.MAYBE_PROCESSED, out.delivery); assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind)
        assertFalse(out.note.contains("half a sentence"))
        assertTrue(GeminiSpeechEngine.parse(JSONObject("""{"candidates":[{"content":{"parts":[{"text":"all of it"}]},"finishReason":"STOP"}]}""")) is SpeechOutcome.Text)
    }

    @Test fun `thinking is set to the smallest documented value per model family and omitted otherwise`() {
        assertEquals(0, GeminiSpeechEngine.thinkingConfig("gemini-2.5-flash")!!.getInt("thinkingBudget"))
        assertEquals(0, GeminiSpeechEngine.thinkingConfig("models/gemini-2.5-flash-preview-09-2025")!!.getInt("thinkingBudget"))
        for (m in listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3-flash-preview", "gemini-3.6-flash")) {
            assertEquals(m, "minimal", GeminiSpeechEngine.thinkingConfig(m)!!.getString("thinkingLevel"))
        }
        // 2.5 Pro cannot switch thinking off, 2.5 Flash-Lite does not think by default, 3.x Pro has no minimal level, 3.8 Flash starts at low, unknown names are not guessed.
        for (m in listOf("gemini-2.5-pro", "gemini-2.5-flash-lite", "gemini-3.1-pro-preview", "gemini-3.8-flash", "gemini-4-carbon", "gemini-flash-latest", "custom")) {
            assertNull(m, GeminiSpeechEngine.thinkingConfig(m))
        }
    }

    private fun body(model: String): JSONObject {
        val req = GeminiSpeechEngine.request(ByteArray(10) { 1 }, "AIzaSy-key", model, "auto", emptySet(), GeminiSpeechEngine.DEFAULT_URL)
        return JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
    }

    @Test fun `the request carries the thinking setting only for models that take it`() {
        assertEquals(0, body("gemini-2.5-flash").getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        assertFalse(body("gemini-2.5-pro").getJSONObject("generationConfig").has("thinkingConfig"))
    }

    // L3
    @Test fun `the streamed body is the same JSON as before, has an exact length, and never holds the key`() {
        for (size in listOf(0, 1, 2, 3, 4, 1000, 4097)) {
            val wav = ByteArray(size) { (it * 31 + 7).toByte() }
            val req = GeminiSpeechEngine.request(wav, "AIzaSy-secret-key", "gemini-2.5-flash", "en", setOf("en"), GeminiSpeechEngine.DEFAULT_URL)
            val buffer = Buffer().also { req.body!!.writeTo(it) }
            assertEquals("length for $size", buffer.size, req.body!!.contentLength())
            val raw = buffer.readUtf8()
            assertFalse(raw.contains("AIzaSy-secret-key")); assertFalse(raw.contains("__AUDIO_BASE64__"))
            val json = JSONObject(raw)
            val inline = json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("inline_data")
            assertEquals("audio/wav", inline.getString("mime_type"))
            assertArrayEquals(wav, Base64.getDecoder().decode(inline.getString("data")))
            assertEquals(0, json.getJSONObject("generationConfig").getInt("temperature"))
            assertEquals(8192, json.getJSONObject("generationConfig").getInt("maxOutputTokens"))
            assertEquals(GeminiSpeechEngine.instruction("en", setOf("en")), json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        }
    }

    // I1: a refused thinking setting is retried once without it
    private val model = "gemini-3.5-flash-lite"
    private val key = "AIzaSy-thinking-secret"
    private val ok = """{"candidates":[{"content":{"parts":[{"text":"hello"}]},"finishReason":"STOP"}]}"""
    private fun call(server: MockWebServer): SpeechOutcome {
        GeminiSpeechEngine.loopbackForTests = true
        val engine = GeminiSpeechEngine(ServerConfig(server.url("/v1beta").toString(), model, "auto", true, true), key)
        val pcm = ByteArray(3200) { if (it % 2 == 0) 0 else 8 }
        return runBlocking { engine.transcribe(SpeechRequest(pcm, emptySet(), emptyList()), StepDeadline.SINGLE_STEP) }
    }
    private fun hasThinking(raw: String) = JSONObject(raw).getJSONObject("generationConfig").has("thinkingConfig")

    @Test fun `a 400 that names thinking is sent once more without it and the model is remembered`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":400,"message":"Thinking level minimal is not supported for this model","status":"INVALID_ARGUMENT"}}"""))
            server.enqueue(MockResponse().setBody(ok)); server.enqueue(MockResponse().setBody(ok)); server.start()
            assertEquals("hello", (call(server) as SpeechOutcome.Text).text)
            assertEquals(2, server.requestCount)
            val first = server.takeRequest().body.readUtf8(); val second = server.takeRequest().body.readUtf8()
            assertTrue(hasThinking(first)); assertFalse(hasThinking(second))
            assertFalse(first.contains(key)); assertFalse(second.contains(key))
            // The next call for the same model skips it from the start.
            assertEquals("hello", (call(server) as SpeechOutcome.Text).text)
            assertEquals(3, server.requestCount); assertFalse(hasThinking(server.takeRequest().body.readUtf8()))
        }
    }

    @Test fun `another 400 is never sent twice`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":400,"message":"Unknown model name","status":"INVALID_ARGUMENT"}}"""))
            server.enqueue(MockResponse().setBody(ok)); server.start()
            val out = call(server) as SpeechOutcome.Failed
            assertEquals(400, out.status); assertEquals(1, server.requestCount)
            assertTrue(hasThinking(server.takeRequest().body.readUtf8()))
        }
    }

    @Test fun `a thinking message with another status is never sent twice`() {
        for (code in listOf(429, 500, 403)) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"thinking budget"}}"""))
                server.enqueue(MockResponse().setBody(ok)); server.start()
                assertTrue(call(server) is SpeechOutcome.Failed); assertEquals(code.toString(), 1, server.requestCount)
            }
        }
    }

    @Test fun `a refused retry reports the second answer and does not loop`() {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"thinking config invalid"}}""")) }
            server.enqueue(MockResponse().setBody(ok)); server.start()
            assertTrue(call(server) is SpeechOutcome.Failed); assertEquals(2, server.requestCount)
        }
    }
}
