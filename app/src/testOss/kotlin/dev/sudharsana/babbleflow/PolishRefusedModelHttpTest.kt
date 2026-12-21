package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * ADR-0017 section 4, polishing: a connection step whose service refused its model (the strict rule of [ModelRefusal]) gets its own notice and is
 * not asked again this run; a 422 that is not a refusal reads as a setup problem; a service that cannot be reached no longer reads as trouble with
 * My GPU server. The paired server keeps every meaning it had. Real cleaner, real HTTP against mock servers (plain HTTP, so the oss build).
 */
class PolishRefusedModelHttpTest : PolishStylesFixture() {
    private val servers = mutableListOf<MockWebServer>()
    private val bodyMarker = "ZQ-BODY-MARKER-4471"

    @After fun stop() { servers.forEach { runCatching { it.shutdown() } } }

    private class Counting(val code: Int, val body: String) : Dispatcher() {
        var requests = 0
        override fun dispatch(request: RecordedRequest): MockResponse { requests++; return MockResponse().setResponseCode(code).setBody(body) }
    }

    private fun server(dispatcher: Dispatcher): MockWebServer = MockWebServer().also { it.dispatcher = dispatcher; it.start(); servers += it }

    private fun connection(id: String, name: String, server: MockWebServer, protocol: String = "chat") {
        c.saveConnection(ProviderProfile(id, name, "text", protocol, server.url("/v1").toString(), "x", allowHttp = true, allowNoKey = true), "")
    }

    private fun flow(vararg steps: Pair<String, String>) {
        PolishFlows.save(c, PolishFlow(1, true, steps.map { (id, model) -> FlowStep(id, addedAt = 1, id = "c-$id-$model", model = model) }))
    }

    private fun captured() = CleanupRouting.capture(c)!!.copy(report = null)

    /** Several large parts, so "asked again for the next part" can be counted. */
    private val longText get() = "word ".repeat(12_000).trim()

    private fun run(text: String = longText) =
        kotlinx.coroutines.runBlocking { AndroidDictationCleaner(c) { }.clean(CleanupDocument({ sequenceOf(text) }), captured(), "en", listOf("BabbleScribe")) {} }

    private fun oneStep(dispatcher: Counting, model: String = "model-a", protocol: String = "chat") {
        connection("a", "Alpha", server(dispatcher), protocol)
        flow("a" to model)
    }

    @Test fun `every signal that applies to a chat call gives the refused model notice and the step is asked once`() {
        assertTrue("several sections", FaithfulCleanup.sections(sequenceOf(longText)).count() > 1)
        val bodies = listOf(
            // signal 1: a 404 that names the step's model
            404 to """{"error":{"message":"The model `model-a` does not exist or you do not have access to it."}}""",
            // signal 2: error.code model_not_found, at a 404 and at another 4xx
            404 to """{"error":{"code":"model_not_found","message":"$bodyMarker"}}""",
            400 to """{"error":{"code":"model_not_found","message":"$bodyMarker"}}""",
            // signal 3: error.param model
            400 to """{"error":{"message":"$bodyMarker","type":"invalid_request_error","param":"model"}}""",
            422 to """{"error":{"message":"$bodyMarker","param":"model"}}""",
        )
        for ((code, body) in bodies) {
            val d = Counting(code, body)
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            oneStep(d)
            val result = run()
            assertEquals("$code $body", "raw_fallback", result.outcome)
            assertEquals("$code $body", PolishNotices.MODEL_REFUSED, result.warning)
            assertEquals("$code $body: not asked for the next section", 1, d.requests)
        }
    }

    @Test fun `a refused model on a Gemini step is read the same way`() {
        val d = Counting(404, """{"error":{"code":404,"message":"models/gem-x is not found for API version v1beta, or is not supported for generateContent.","status":"NOT_FOUND"}}""")
        oneStep(d, model = "gem-x", protocol = "gemini")
        val result = run()
        assertEquals(PolishNotices.MODEL_REFUSED, result.warning)
        assertEquals(1, d.requests)
    }

    @Test fun `a context length 400 is never a refused model and never ends the step on the first section`() {
        val d = Counting(400, """{"error":{"message":"This model's maximum context length is 8192 tokens. However, you requested 9000 tokens.","type":"invalid_request_error","param":"messages","code":"context_length_exceeded"}}""")
        oneStep(d)
        val result = run()
        assertEquals("raw_fallback", result.outcome)
        assertEquals(PolishNotices.SERVICE_SETUP, result.warning)
        assertTrue("asked again for the second section: ${d.requests}", d.requests >= 2)
        // Even a body that carries a refusal signal is not one when it says "maximum context length".
        val e = Counting(400, """{"error":{"message":"maximum context length exceeded","param":"model","code":"model_not_found"}}""")
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oneStep(e)
        val eResult = run()
        assertEquals(PolishNotices.SERVICE_SETUP, eResult.warning)
        assertNotEquals(PolishNotices.MODEL_REFUSED, eResult.warning)
        assertTrue(e.requests >= 2)
    }

    @Test fun `a rejected key or an empty balance is not a refused model and a busy service keeps its words`() {
        val cases = listOf(
            401 to PolishNotices.SERVICE_SETUP,
            402 to PolishNotices.SERVICE_SETUP,
            403 to PolishNotices.SERVICE_SETUP,
            404 to PolishNotices.SERVICE_SETUP,
            429 to PolishNotices.BUSY,
        )
        for ((code, notice) in cases) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            // 404 uses a body that does not name the model or carry a refusal code/param; 401/402/403 carry refusal signals to prove they are never read as a refused model.
            val body = if (code == 404) """{"error":{"message":"not found"}}""" else """{"error":{"code":"model_not_found","param":"model","message":"x"}}"""
            oneStep(Counting(code, body))
            val result = run()
            assertEquals("code $code", notice, result.warning)
            assertNotEquals("code $code", PolishNotices.MODEL_REFUSED, result.warning)
        }
    }

    @Test fun `a cloud 422 that is not a refusal reads as a setup problem, not as changed too much`() {
        oneStep(Counting(422, """{"error":{"message":"bad"}}"""))
        val result = run()
        assertEquals("raw_fallback", result.outcome)
        assertEquals(PolishNotices.SERVICE_SETUP, result.warning)
        assertNotEquals(PolishNotices.CHANGED_TOO_MUCH, result.warning)
    }

    @Test fun `a cloud 422 under a custom style is a setup problem and shows no edit your style hint`() {
        style(PolishStyles.CUSTOM, secret)
        oneStep(Counting(422, """{"error":{"message":"bad"}}"""))
        val result = run("hello there")
        assertEquals(PolishNotices.SERVICE_SETUP, result.warning)
        assertFalse(result.editStyleHint)
    }

    @Test fun `a cloud 5xx and a cloud step that cannot be reached no longer read as trouble with My GPU server`() {
        oneStep(Counting(500, "{}"))
        assertEquals(PolishNotices.SERVICE_UNAVAILABLE, run("hello there").warning)
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        // A cloud 503 whose body carries outcome "unconfigured" still reads as service unavailable, never My GPU server.
        oneStep(Counting(503, """{"error":{"message":{"outcome":"unconfigured","reason":"x"}}}"""))
        val unconfiguredCloud = run("hello there")
        assertEquals(PolishNotices.SERVICE_UNAVAILABLE, unconfiguredCloud.warning)
        assertNotEquals(PolishNotices.UNCONFIGURED, unconfiguredCloud.warning)
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        val gone = MockWebServer().also { it.start() }
        connection("a", "Alpha", gone)
        gone.shutdown()
        flow("a" to "model-a")
        val result = run("hello there")
        assertEquals("raw_fallback", result.outcome)
        assertEquals(PolishNotices.SERVICE_UNAVAILABLE, result.warning)
    }

    @Test fun `the paired server keeps its meanings, a 422 is its own guard, a 404 is not a refused model and a 500 is My GPU server`() {
        for ((code, notice) in listOf(
            422 to PolishNotices.CHANGED_TOO_MUCH,
            404 to PolishNotices.UNAVAILABLE,
            500 to PolishNotices.UNAVAILABLE,
        )) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            val paired = Paired(oldCaps) {
                MockResponse().setResponseCode(code).setBody(
                    if (code == 422) """{"error":{"message":{"outcome":"rejected","reason":"x"}}}""" else """{"error":{"code":"model_not_found","param":"model"}}""",
                )
            }
            val s = server(paired)
            pair(s)
            val result = run("hello there")
            assertEquals("code $code", notice, result.warning)
        }
    }

    @Test fun `with several steps the notice names the first failed step and its own reason`() {
        val a = Counting(404, """{"error":{"code":"model_not_found"}}""")
        val b = Counting(500, "{}")
        connection("a", "Alpha", server(a)); connection("b", "Beta", server(b))
        flow("a" to "model-a", "b" to "model-b")
        val result = run("hello there")
        assertEquals("raw_fallback", result.outcome)
        assertEquals(PolishNotices.named("Alpha", PolishNotices.MODEL_REFUSED), result.warning)
        // The other way round: the service that did not answer is named, with its own words.
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        connection("a", "Alpha", server(Counting(500, "{}"))); connection("b", "Beta", server(Counting(404, """{"error":{"code":"model_not_found"}}""")))
        flow("a" to "model-a", "b" to "model-b")
        assertEquals(PolishNotices.named("Alpha", PolishNotices.SERVICE_UNAVAILABLE), run("hello there").warning)
    }

    @Test fun `a refused first step is asked for the first section only and the next step polishes the rest`() {
        val a = Counting(404, """{"error":{"code":"model_not_found"}}""")
        val b = Echo { "$it." }
        connection("a", "Alpha", server(a)); connection("b", "Beta", server(b))
        flow("a" to "model-a", "b" to "model-b")
        val result = run()
        assertEquals("cleaned", result.outcome)
        assertEquals(1, a.requests)
        assertTrue(b.bodies.size > 1)
        assertEquals("Beta", result.provider)
    }

    @Test fun `nothing about a refusal is kept beyond the notice key`() {
        val body = """{"error":{"code":"model_not_found","message":{"outcome":"$bodyMarker-o","reason":"$bodyMarker-r","kind":"$bodyMarker-k"},"param":"model"}}"""
        val d = Counting(404, body)
        oneStep(d)
        val before = PolishFlows.load(c)
        val result = run()
        assertEquals(PolishNotices.MODEL_REFUSED, result.warning)
        val kept = listOf(result.warning.orEmpty(), result.text, result.steps.joinToString { it.json().toString() }, result.failures.joinToString { "${it.kind} ${it.status} ${it.reason}" },
            c.appPrefs().all.toString())
        kept.forEach { assertFalse(it, it.contains(bodyMarker)) }
        assertEquals("the step keeps the model it had: nothing switches silently", before, PolishFlows.load(c))
        assertEquals(listOf(404), result.failures.map { it.status })
        // The HTTP exception itself keeps only code, retryAfterMs, quota and modelRefused: outcome, kind, reason and message hold no marker from the body.
        val exception = AndroidDictationCleaner(c) {}.httpFailure(404, okhttp3.Headers.headersOf("Retry-After", "5"), body, "model-a")
        assertTrue(exception.modelRefused)
        assertEquals(404, exception.code)
        assertTrue(exception.retryAfterMs != null)
        assertEquals("", exception.outcome)
        assertEquals("", exception.kind)
        assertEquals("", exception.reason)
        listOf(exception.outcome, exception.kind, exception.reason, exception.message.orEmpty()).forEach {
            assertFalse("leaked body marker: $it", it.contains(bodyMarker))
        }
    }

    @Test @Config(qualifiers = "fr") fun `read in French every case of a connection step is in the phone's language`() {
        val cases = mapOf(
            Counting(404, """{"error":{"code":"model_not_found"}}""") to R.string.tdy_polish_model_refused,
            Counting(422, """{"error":{"message":"bad"}}""") to R.string.tdy_polish_service_setup,
            Counting(500, "{}") to R.string.tdy_polish_service_trouble,
        )
        for ((dispatcher, string) in cases) {
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            oneStep(dispatcher)
            val shown = userText(c, requireNotNull(run("hello there").warning))
            assertEquals(c.getString(string), shown)
            assertFalse(shown, shown.contains("kept")); assertFalse(shown, shown.contains("did not"))
        }
    }
}
