package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-004 PR 5: the polishing flow falls back step by step, through the real cleaner and real HTTP against mock servers (plain HTTP, so the oss build). */
class PolishFlowFallbackHttpTest : PolishStylesFixture() {
    private val servers = mutableListOf<MockWebServer>()

    @After fun stop() { servers.forEach { runCatching { it.shutdown() } } }

    private fun server(dispatcher: okhttp3.mockwebserver.Dispatcher): MockWebServer = MockWebServer().also { it.dispatcher = dispatcher; it.start(); servers += it }

    private fun connection(id: String, name: String, server: MockWebServer) {
        c.saveConnection(ProviderProfile(id, name, "text", "chat", server.url("/v1").toString(), "x", allowHttp = true, allowNoKey = true), "")
    }

    private fun flow(vararg steps: Pair<String, String>) {
        PolishFlows.save(c, PolishFlow(1, true, steps.map { (id, model) -> FlowStep(id, addedAt = 1, id = "c-$id-$model", model = model) }))
    }

    private fun failing(code: Int) = object : okhttp3.mockwebserver.Dispatcher() {
        var requests = 0
        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse { requests++; return MockResponse().setResponseCode(code).setBody("{}") }
    }

    private fun captured() = CleanupRouting.capture(c)!!.copy(report = null)

    @Test fun `a failing first step falls back to the second and the note names the step that polished it`() {
        val bad = failing(500)
        val good = Echo { it.replaceFirstChar { ch -> ch.uppercase() } + "." }
        val a = server(bad); val b = server(good)
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val result = clean(captured(), "hello there")
        assertEquals("cleaned", result.outcome)
        assertEquals("Hello there.", result.text)
        assertEquals("model-b", result.model)
        assertEquals("Beta", result.provider)
        assertEquals(listOf("Alpha", "Beta"), result.steps.map { it.profile })
        assertEquals(PolishStepRow.FAILED, result.steps[0].outcome)
        assertEquals(PolishStepRow.OK, result.steps[1].outcome)
        assertEquals(1, bad.requests)
        assertEquals(1, good.bodies.size)
    }

    @Test fun `later sections stay on the step that last worked`() {
        val bad = failing(500)
        val good = Echo { "$it." }
        val a = server(bad); val b = server(good)
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val text = "word ".repeat(2000)
        val result = clean(captured(), text.trim())
        assertTrue("several sections", FaithfulCleanup.sections(sequenceOf(text.trim())).count() > 1)
        assertEquals("cleaned", result.outcome)
        assertEquals("the first step was asked for the first section only", 1, bad.requests)
        assertTrue(good.bodies.size > 1)
    }

    @Test fun `every step failing keeps the original words and names the step the message is about`() {
        val a = server(failing(500)); val b = server(failing(401))
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val result = clean(captured(), "hello there")
        assertEquals("raw_fallback", result.outcome)
        assertEquals("hello there", result.text)
        // The message is about the earliest step that failed (Alpha), not the one that failed last or worst.
        assertTrue(result.warning!!, result.warning!!.startsWith("Alpha: "))
        assertTrue(result.warning!!.endsWith("original words kept"))
        assertNull(result.provider)
        assertEquals(listOf(PolishStepRow.FAILED, PolishStepRow.FAILED), result.steps.map { it.outcome })
    }

    @Test fun `a one step flow keeps today's notices and names no step`() {
        val cases = listOf(
            500 to "BabbleScribe server unavailable · original words kept",
            429 to "Server busy · original words kept",
            422 to "Polishing changed too much, so your original words were kept",
        )
        for ((code, notice) in cases) {
            val dispatcher = failing(code)
            val s = server(dispatcher)
            c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
            c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", s.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
            PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
            val paired = Paired(oldCaps) { MockResponse().setResponseCode(code).setBody(if (code == 422) """{"error":{"message":{"outcome":"rejected","reason":"x"}}}""" else "{}") }
            s.dispatcher = paired
            val result = clean(captured(), "hello there")
            assertEquals("code $code", "raw_fallback", result.outcome)
            assertEquals("code $code", notice, result.warning)
        }
    }

    @Test fun `a one step flow that is not set up says so in today's words`() {
        val s = server(Paired("""{"cleanup":{"enabled":false}}""") { ok("x") })
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", s.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
        val result = clean(captured(), "hello there")
        assertEquals("Polishing isn't set up on your BabbleScribe server · original words kept", result.warning)
    }

    @Test fun `a one step flow sends one request per section and stops after a rate limit like before`() {
        val dispatcher = failing(429)
        val a = server(dispatcher)
        connection("a", "Alpha", a)
        flow("a" to "model-a")
        val text = "word ".repeat(2000).trim()
        val sections = FaithfulCleanup.sections(sequenceOf(text)).count()
        assertTrue(sections > 1)
        clean(captured(), text)
        assertEquals("a cooling step is not asked for the remaining sections", 1, dispatcher.requests)
    }

    @Test fun `the paired server step waits on a Themes job before the cloud step is tried`() {
        val paired = server(Paired(newCaps) { ok("Hello there.", "light") })
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", paired.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
        val other = Echo { "$it." }
        val o = server(other)
        connection("b", "Beta", o)
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "c-p"), FlowStep("b", addedAt = 1, id = "c-b", model = "model-b"))))
        var served = 0
        paired.dispatcher = Paired(newCaps) { if (served++ == 0) MockResponse().setResponseCode(429).setBody("{}") else ok("Hello there.", "light") }
        LabelGate.hold(20_000) { true }
        try {
            val result = clean(captured(), "hello there", wait = { })
            assertEquals("cleaned", result.outcome)
            assertEquals("GPU server", result.provider)
            assertEquals("the cloud step was never asked", 0, other.bodies.size)
        } finally { LabelGate.release() }
    }

    @Test fun `every call of a fallback step writes its own usage row`() {
        val bad = failing(500)
        val good = Echo { "$it." }
        val a = server(bad); val b = server(good)
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val text = "word ".repeat(2000).trim()
        val route = captured().copy(report = CleanupReport("run-1", false))
        assertEquals("cleaned", clean(route, text).outcome)
        val polished = good.bodies.size
        assertTrue(polished > 1)
        val rows = sink.rows.filter { it.feature == "polish" }
        assertEquals("one row per call of the second step", polished, rows.count { it.model == "model-b" })
        assertEquals("and the failed call of the first step", 1, rows.count { it.model == "model-a" })
    }

    @Test fun `a step held while an earlier step is failing never gets the request`() {
        val b = server(Echo { "$it." })
        val a = server(object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                // The user edits Beta's address while Alpha is timing out: Beta is held at once.
                Connections.save(c, Connections.get(c, "b")!!.copy(baseUrl = "http://localhost:1/v1"), "")
                return MockResponse().setResponseCode(500).setBody("{}")
            }
        })
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val result = clean(captured(), "hello there")
        assertEquals("raw_fallback", result.outcome)
        assertEquals("Polishing settings changed or unavailable · original words kept", result.warning)
        assertEquals("Beta was never asked at its old address", 0, b.requestCount)
    }

    private fun clean(route: DictationCleanupRoute, text: String, wait: suspend (Long) -> Unit = { }) =
        kotlinx.coroutines.runBlocking { AndroidDictationCleaner(c, wait).clean(CleanupDocument({ sequenceOf(text) }), route, "en", listOf("BabbleScribe")) {} }

    @Test fun `the notice names the first failed step and its reason, not the later step`() {
        val a = server(Echo { "A completely different and much longer sentence about elephants riding bicycles across a bridge." }); val b = server(failing(401))
        connection("a", "Alpha", a); connection("b", "Beta", b)
        flow("a" to "model-a", "b" to "model-b")
        val result = clean(captured(), "hello there")
        assertEquals("raw_fallback", result.outcome)
        assertEquals("Alpha: Polishing changed too much, so your original words were kept", result.warning)
    }
}
