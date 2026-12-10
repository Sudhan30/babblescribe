package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

/** Custom speech connection setup: the sample test, its plain words, the model hint and the key wording. Mock servers on plain HTTP (the oss build). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeechConnectionSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private val key = "sk-test-secret-123"

    private class RecordingSink : UsageSink {
        val rows = mutableListOf<UsageCall>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) {}
    }

    @Before fun setup() { app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun connection(server: MockWebServer, name: String = "My Whisper", kind: ConnectionKind = ConnectionKind.OPENAI_COMPATIBLE, id: String = "conn-1") =
        Connection(id, name, kind, server.url("/v1").toString().trimEnd('/'), allowHttp = true, allowNoKey = false)

    private fun sample(server: MockWebServer, model: String = "whisper-test", sink: UsageSink = RecordingSink(), deadline: StepDeadline? = null, name: String = "My Whisper", kind: ConnectionKind = ConnectionKind.OPENAI_COMPATIBLE) =
        runBlocking { SpeechSample.run(app, connection(server, name, kind), model, "auto", key, sink, { null }, deadline) }

    private fun answered(response: MockResponse, name: String = "My Whisper"): SpeechSampleResult = MockWebServer().use { server ->
        server.enqueue(response); server.start(); sample(server, name = name)
    }

    // The messages.

    @Test fun `404 and 405 say the address does not take speech`() {
        for (code in listOf(404, 405)) {
            val r = answered(MockResponse().setResponseCode(code).setBody("<html>Not Found</html>"))
            assertEquals(SpeechSampleResult.Verdict.WRONG_ADDRESS, r.verdict)
            assertEquals("This address does not accept speech in the usual format. The service may need its own setup in BabbleScribe.", r.message)
        }
    }

    @Test fun `401 and 403 name the connection, never a pairing token`() {
        for (code in listOf(401, 403)) {
            val r = answered(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"bad key"}}"""), name = "Together")
            assertEquals(SpeechSampleResult.Verdict.KEY_REJECTED, r.verdict)
            assertEquals("Key rejected by Together", r.message)
            assertFalse(r.message.contains("pairing"))
        }
    }

    @Test fun `a 400, 404 or 422 that names the model says the model was not accepted`() {
        val bodies = listOf(
            400 to """{"error":{"message":"The model `nope` does not exist","type":"invalid_request_error"}}""",
            404 to """{"error":{"message":"model not found","code":"model_not_found"}}""",
            422 to """{"detail":"Model 'nope' is not installed locally"}""",
        )
        for ((code, body) in bodies) {
            val r = answered(MockResponse().setResponseCode(code).setBody(body))
            assertEquals("$code", SpeechSampleResult.Verdict.MODEL_REJECTED, r.verdict)
            assertEquals("That model name was not accepted", r.message)
        }
    }

    @Test fun `a 400 with no model hint does not blame the model, and a 404 page is still a wrong address`() {
        val bad = answered(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unsupported audio"}}"""))
        assertEquals(SpeechSampleResult.Verdict.OTHER, bad.verdict); assertTrue(bad.message.contains("HTTP 400"))
        val page = answered(MockResponse().setResponseCode(404).setBody("<html>no route for /v1/audio/transcriptions, a model of silence</html>"))
        assertEquals(SpeechSampleResult.Verdict.WRONG_ADDRESS, page.verdict)
    }

    @Test fun `an empty transcript on silence is a pass`() {
        val r = answered(MockResponse().setBody("""{"text":""}"""))
        assertTrue(r.ok); assertTrue(r.message.startsWith("Works."))
        assertTrue(answered(MockResponse().setBody("""{"text":"hmm"}""")).ok)
    }

    @Test fun `a 200 that is not a speech answer is not a pass`() {
        val r = answered(MockResponse().setBody("<html>hello</html>"))
        assertFalse(r.ok); assertEquals(SpeechSample.UNUSUAL_ANSWER, r.message)
    }

    @Test fun `a server error and no network and a timeout each get their own words`() {
        assertEquals(SpeechSampleResult.Verdict.SERVICE_PROBLEM, answered(MockResponse().setResponseCode(503)).verdict)
        MockWebServer().use { server ->
            server.start(); val c = connection(server); server.shutdown()
            val r = runBlocking { SpeechSample.run(app, c, "m", "auto", key, RecordingSink(), { null }) }
            assertEquals(SpeechSampleResult.Verdict.OFFLINE, r.verdict); assertEquals(SpeechSample.NO_NETWORK, r.message)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)); server.start()
            val r = sample(server, deadline = StepDeadline(1_000, 700))
            assertEquals(SpeechSampleResult.Verdict.TIMEOUT, r.verdict); assertEquals(SpeechSample.TIMED_OUT, r.message)
        }
    }

    @Test fun `quota wording and rate limit wording`() {
        val q = answered(MockResponse().setResponseCode(429).setBody("""{"error":{"code":"insufficient_quota"}}"""))
        assertEquals(SpeechSampleResult.Verdict.OUT_OF_CREDIT, q.verdict)
        assertEquals(SpeechSampleResult.Verdict.BUSY, answered(MockResponse().setResponseCode(429)).verdict)
    }

    // What goes on the wire, and what is recorded.

    @Test fun `the sample is one second of silent 16 kHz audio with the chosen model and key, and one usage row follows`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}""")); server.start()
            val sink = RecordingSink()
            sample(server, model = "whisper-sample-model", sink = sink)
            val sent = server.takeRequest()
            assertEquals("/v1/audio/transcriptions", sent.path)
            assertEquals("Bearer $key", sent.getHeader("Authorization"))
            val bytes = sent.body.readByteArray()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue(text.contains("whisper-sample-model")); assertTrue(text.contains("RIFF"))
            val riff = text.indexOf("RIFF")
            // 44 byte header, then 1 second of 16 bit mono at 16 kHz, all zero.
            val wav = bytes.copyOfRange(riff, riff + 44 + 32_000)
            assertEquals(16_000, java.nio.ByteBuffer.wrap(wav, 24, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
            assertTrue(wav.drop(44).all { it == 0.toByte() })
            assertEquals(1, sink.rows.size)
            assertEquals("speech", sink.rows.single().feature); assertEquals(1_000L, sink.rows.single().audioMs)
            assertEquals("ok", sink.rows.single().status)
        }
    }

    @Test fun `neither the key nor the audio reaches the log or the usage row`() {
        ShadowLog.clear()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"bad $key"}}""")); server.start()
            val sink = RecordingSink()
            val r = sample(server, sink = sink)
            assertFalse(r.message.contains(key))
            assertFalse(sink.rows.toString().contains(key))
            assertTrue(ShadowLog.getLogs().none { it.msg.contains(key) || it.msg.contains("RIFF") || (it.throwable?.toString()?.contains(key) == true) })
        }
    }

    @Test fun `a sample that needs a model refuses a blank one before any request`() {
        MockWebServer().use { server ->
            server.start()
            val r = sample(server, model = "  ")
            assertEquals(0, server.requestCount); assertFalse(r.ok)
        }
    }

    @Test fun `Phone and my server only blocks a cloud sample before anything is sent`() {
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep(PHONE_TARGET, addedAt = 0)), OnEmpty.STOP)); SpeechFlows.setCloudAllowed(app, false)
        val sink = RecordingSink()
        val cloud = Connection("cloud-1", "Cloudy", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.invalid/v1")
        val r = runBlocking { SpeechSample.run(app, cloud, "m", "auto", key, sink, { null }) }
        assertEquals(SpeechSampleResult.Verdict.BLOCKED, r.verdict); assertTrue(sink.rows.isEmpty())
    }

    // The key wording at the engine, which every dictation uses too.

    @Test fun `a rejected key names the connection, and the paired server keeps its pairing wording`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401)); server.enqueue(MockResponse().setResponseCode(401)); server.start()
            val other = connection(server, "Groq Work")
            val a = SpeechFlows.routeStepWith(FlowStep(other.id, addedAt = 1, model = "m"), other, key)
            val outA = runBlocking { a.engine.transcribe(SpeechRequest(ByteArray(3200), emptySet(), emptyList()), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals("Key rejected by Groq Work", outA.note)
            val paired = connection(server, "My server", ConnectionKind.PAIRED, PAIRED_SERVER_ID)
            val b = SpeechFlows.routeStepWith(FlowStep(paired.id, addedAt = 1, model = "m"), paired, key)
            val outB = runBlocking { b.engine.transcribe(SpeechRequest(ByteArray(3200), emptySet(), emptyList()), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals("Server rejected the pairing token", outB.note)
            assertEquals("Server rejected the pairing token", SpeechSample.explain(outB, paired).message)
        }
    }

    // Agreement before a cloud test.

    @Test fun `a cloud test needs agreement unless a live step of the same address already has it`() {
        // The Keystore is not available under Robolectric, so the saved copy is keyless.
        val cloud = Connection("cloud-1", "Cloudy", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.invalid/v1", allowNoKey = true)
        assertTrue(SpeechSample.needsConsent(app, cloud))
        MockWebServer().use { server -> server.start(); assertFalse(SpeechSample.needsConsent(app, connection(server))) }
        Connections.save(app, cloud, "")
        assertTrue("saved but in no flow", SpeechSample.needsConsent(app, cloud))
        SpeechFlows.addToFlow(app, cloud.id, "m")
        assertFalse(SpeechSample.needsConsent(app, cloud))
        assertTrue("a new address is a new recipient", SpeechSample.needsConsent(app, cloud.copy(baseUrl = "https://other.example.invalid/v1")))
        assertTrue("ElevenLabs is always cloud", SpeechSample.isCloud(Connection("e", "E", ConnectionKind.ELEVENLABS, "http://localhost/v1")))
    }

    @Test fun `tapping the sample button on a cloud connection asks first and sends nothing until agreed`() {
        val cloud = Connection("cloud-2", "Cloudy", ConnectionKind.OPENAI_COMPATIBLE, "https://api.example.invalid/v1")
        compose.setContent { BabbleFlowTheme(false) { SpeechSampleTest(app, { cloud }, { key }, { "m" }, { "auto" }) } }
        compose.onNodeWithText("Test with a short sample").performClick()
        compose.onNodeWithText("Send a short sample to Cloudy?").assertIsDisplayed()
        compose.onNodeWithText("Send sample").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithText("Send a short sample to Cloudy?").assertCountEquals(0)
        compose.onAllNodesWithText("Testing…").assertCountEquals(0)
    }

    @Test fun `a private connection is tested with no agreement sheet and shows the answer`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404)); server.start()
            val local = connection(server)
            compose.setContent { BabbleFlowTheme(false) { SpeechSampleTest(app, { local }, { key }, { "m" }, { "auto" }) } }
            compose.onNodeWithText("Test with a short sample").performClick()
            compose.waitUntilIdling { compose.onAllNodesWithText(SpeechSample.WRONG_ADDRESS).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText("Send sample").assertCountEquals(0)
        }
    }

    // The model list: hint, focus, and honest wording.

    private fun showStep(server: MockWebServer) {
        val local = connection(server).copy(allowNoKey = true)
        Connections.save(app, local, "")
        compose.setContent { BabbleFlowTheme(false) { ModelStepDialog(app, local, Task.SPEECH, "Edit step", "", "auto", "Save", {}, { _, _ -> }) } }
    }

    private fun assertHintAndFocus() {
        compose.onNodeWithText("Choose from latest models").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(MODEL_LIST_HINT).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("This service does not list its models. Type the model name from its website.").assertIsDisplayed()
        compose.waitUntilIdling { runCatching { compose.onNodeWithText("Model ID").assertIsFocused() }.isSuccess }
    }

    private fun assertReasonNoHint(code: Int) {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(code)); server.start(); showStep(server)
            compose.onNodeWithText("Choose from latest models").performClick()
            compose.waitUntilIdling { compose.onAllNodes(hasText("HTTP $code", substring = true)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(MODEL_LIST_HINT).assertCountEquals(0)
        }
    }

    @Test fun `a models request rejected with 401 shows the reason and no hint`() = assertReasonNoHint(401)

    @Test fun `a models request that hits a server error shows the reason and no hint`() = assertReasonNoHint(500)

    @Test fun `a models request answered with not found shows the hint and focuses Model ID`() {
        MockWebServer().use { server -> server.enqueue(MockResponse().setResponseCode(404)); server.start(); showStep(server); assertHintAndFocus() }
    }

    @Test fun `a 2xx answer in another format shows the hint and focuses Model ID`() {
        MockWebServer().use { server -> server.enqueue(MockResponse().setBody("""{"object":"list","items":[{"name":"a"}]}""")); server.start(); showStep(server); assertHintAndFocus() }
    }

    @Test fun `an empty list shows the hint and never opens an empty picker`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":[]}""")); server.start(); showStep(server); assertHintAndFocus()
            compose.onAllNodesWithText("No models match").assertCountEquals(0)
        }
    }

    @Test fun `a real list opens the picker and no hint`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"whisper-a"}]}""")); server.start(); showStep(server)
            compose.onNodeWithText("Choose from latest models").performClick()
            compose.waitUntilIdling { compose.onAllNodesWithText("whisper-a").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(MODEL_LIST_HINT).assertCountEquals(0)
        }
    }

    @Test fun `Test connection says Connected but not the usual format, never 0 models`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"object":"list","items":[]}""")); server.start()
            val local = connection(server).copy(allowNoKey = true)
            Connections.save(app, local, "")
            compose.setContent { BabbleFlowTheme(false) { ConnectionEditor(app, local, null, { _, _ -> }, {}) } }
            compose.onNodeWithText("Test connection").performScrollTo().performClick()
            compose.waitUntilIdling { compose.onAllNodesWithText("Connected, but this service does not list models in the usual format").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText("0 models", substring = true).assertCountEquals(0)
        }
    }

    // The language field a model takes.

    private fun wireBody(model: String, language: String, requestLanguages: Set<String> = emptySet()): String = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody("""{"text":"hi"}""")); server.start()
        val engine = OpenAiTranscriptionEngine(ServerConfig(server.url("/v1").toString(), model, language, true, true, true), key)
        runBlocking { engine.transcribe(SpeechRequest(ByteArray(3200), requestLanguages, emptyList()), StepDeadline.SINGLE_STEP) }
        String(server.takeRequest().body.readByteArray(), Charsets.ISO_8859_1)
    }

    @Test fun `gpt-transcribe gets languages and never language`() {
        val body = wireBody("gpt-transcribe", "ta")
        assertTrue(body.contains("name=\"languages[]\"")); assertFalse(body.contains("name=\"language\""))
        assertTrue(body.substringAfter("name=\"languages[]\"").substringAfter("\r\n\r\n").startsWith("ta"))
        val fromRequest = wireBody("gpt-transcribe", "auto", setOf("en"))
        assertTrue(fromRequest.contains("name=\"languages[]\"")); assertFalse(fromRequest.contains("name=\"language\""))
    }

    @Test fun `every other model keeps language`() {
        for (model in listOf("whisper-1", "whisper-large-v3", "gpt-4o-transcribe", "gpt-live-transcribe")) {
            val body = wireBody(model, "ta")
            assertTrue(model, body.contains("name=\"language\"")); assertFalse(model, body.contains("languages[]"))
        }
    }

    @Test fun `auto with no language hint sends neither field`() {
        for (model in listOf("gpt-transcribe", "whisper-1")) {
            val body = wireBody(model, "auto")
            assertFalse(model, body.contains("name=\"language\"")); assertFalse(model, body.contains("languages[]"))
        }
    }

    // Help line and presets.

    @Test fun `the help line names the address and the compatible services without dashes`() {
        val text = willItWorkHelp(androidx.test.core.app.ApplicationProvider.getApplicationContext(), "https://my.host/v1/")
        assertTrue(text.startsWith("BabbleScribe sends your recording to https://my.host/v1/audio/transcriptions with your key, the way OpenAI, Groq, OpenRouter, Together and self-hosted Whisper servers expect."))
        assertTrue(text.contains("Paste the base address (usually ending in /v1) and your key. You choose the model when you add this connection to a step."))
        // The editor holds no model field of its own, so the help must not ask for one.
        assertFalse(text.contains("model name")); assertFalse(text.contains("short sample"))
        assertFalse(text.contains("—")); assertFalse(text.contains(" - "))
    }

    @Test fun `the new presets and the OpenAI default`() {
        fun p(t: String) = CONNECTION_PRESETS.first { it.title == t }
        assertEquals("https://api.together.ai/v1", p("Together").baseUrl); assertEquals("openai/whisper-large-v3", p("Together").speechModel)
        assertEquals("gpt-transcribe", p("OpenAI").speechModel)
        assertEquals("http://localhost:8000/v1", p("Local Whisper server").baseUrl); assertTrue(p("Local Whisper server").supports(Task.SPEECH))
        assertTrue("the oss build offers the plain HTTP preset", offeredPresets.any { it.title == "Local Whisper server" })
        assertTrue(CONNECTION_PRESETS.none { it.title.contains("Mistral") || it.title.contains("Fireworks") || it.title.contains("NIM") || it.title.contains("whisper.cpp") })
    }
}
