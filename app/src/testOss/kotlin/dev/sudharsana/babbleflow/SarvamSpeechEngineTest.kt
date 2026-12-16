package dev.sudharsana.babbleflow

import android.util.Log
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.coroutineContext
import okhttp3.Headers
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** Sarvam speech to text against MockWebServer: the wire format, the 30 second split, errors, gates and consent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SarvamSpeechEngineTest {
    private val key = "sarvam-secret-key-123"
    private fun loud(seconds: Double) = ByteArray((seconds * 32_000).toInt() / 2 * 2) { if (it % 2 == 0) 0 else 8 }
    private fun request(languages: Set<String> = emptySet(), pcm: ByteArray = loud(0.1)) = SpeechRequest(pcm, languages, listOf("BabbleScribe"))

    private fun engine(server: MockWebServer, language: String = "auto", model: String = "saaras:v4", apiKey: String = key) =
        SarvamSpeechEngine(ServerConfig(server.url("/").toString(), model, language, true, true), apiKey)

    private fun run(server: MockWebServer, language: String = "auto", languages: Set<String> = emptySet(), model: String = "saaras:v4", pcm: ByteArray = loud(0.1)): SpeechOutcome =
        runBlocking { engine(server, language, model).transcribe(request(languages, pcm), StepDeadline.SINGLE_STEP) }

    private fun failed(response: MockResponse): SpeechOutcome.Failed = MockWebServer().use { server ->
        server.enqueue(response); server.start()
        run(server) as SpeechOutcome.Failed
    }

    private fun field(body: String, name: String) =
        Regex("name=\"$name\"\\r\\n(?:Content-[^\\r\\n]*\\r\\n)*\\r\\n([^\\r\\n]*)\\r\\n--").find(body)?.groupValues?.get(1)

    // The wire.
    @Test fun `sends the key in api-subscription-key and the model, mode transcribe, language and wav as multipart`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"request_id":"r","transcript":"hello","language_code":"en-IN"}""")); server.start()
            run(server, language = "ta")
            val sent = server.takeRequest()
            assertEquals("POST", sent.method); assertEquals("/speech-to-text", sent.path)
            assertEquals(key, sent.getHeader("api-subscription-key")); assertNull(sent.getHeader("Authorization"))
            assertTrue(sent.getHeader("Content-Type")!!.startsWith("multipart/form-data"))
            assertFalse(sent.requestUrl.toString().contains(key))
            val body = sent.body.readUtf8()
            assertEquals("saaras:v4", field(body, "model")); assertEquals("transcribe", field(body, "mode")); assertEquals("ta-IN", field(body, "language_code"))
            assertTrue(body.contains("name=\"file\"; filename=\"audio.wav\"")); assertTrue(body.contains("Content-Type: audio/wav")); assertTrue(body.contains("RIFF"))
            assertFalse(body.contains("BabbleScribe")); assertFalse(body.contains("keyterms"))
            assertFalse("never a translate request", body.contains("translate"))
        }
    }

    @Test fun `the path is never a translate endpoint and the mode is always transcribe`() {
        val wav = WavWriter.encode(loud(0.1))
        for (model in listOf("saaras:v4", "saaras:v3")) {
            val req = SarvamSpeechEngine.request(wav, key, model, "unknown", "https://api.sarvam.ai")
            assertEquals("https://api.sarvam.ai/speech-to-text", req.url.toString())
        }
        assertEquals("https://api.sarvam.ai/speech-to-text", SarvamSpeechEngine.endpoint("https://api.sarvam.ai/speech-to-text/"))
    }

    @Test fun `a model that names translation or is not a Sarvam id is refused before anything is sent`() {
        MockWebServer().use { server ->
            server.start()
            for (model in listOf("saaras-translate", "saaras:v2.5-translate", "whisper-1", "")) {
                val outcome = run(server, model = model) as SpeechOutcome.Failed
                assertEquals(Delivery.NOT_SENT, outcome.delivery)
            }
            assertEquals(0, server.requestCount)
        }
        assertTrue(SarvamSpeechEngine.validModel("saaras:v4")); assertTrue(SarvamSpeechEngine.validModel("saaras:v3"))
        assertFalse(SarvamSpeechEngine.validModel("saaras:v4-translate"))
    }

    @Test fun `language mapping covers forced, hinted, auto and unsupported languages`() {
        fun sent(language: String, languages: Set<String>) = MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"x"}""")); server.start()
            run(server, language, languages); field(server.takeRequest().body.readUtf8(), "language_code")
        }
        assertEquals("ta-IN", sent("ta", emptySet())); assertEquals("hi-IN", sent("hi-IN", emptySet())); assertEquals("en-IN", sent("en-US", emptySet()))
        assertEquals("od-IN", sent("or", emptySet())); assertEquals("kok-IN", sent("kok", emptySet()))
        assertEquals("hi-IN", sent("auto", setOf("hi"))); assertEquals("unknown", sent("auto", emptySet()))
        assertEquals("unknown", sent("auto", setOf("hi", "ta"))); assertEquals("unknown", sent("auto", setOf("fr")))
    }

    @Test fun `a forced language Sarvam does not know fails before any request`() {
        MockWebServer().use { server ->
            server.start()
            val outcome = run(server, language = "fr") as SpeechOutcome.Failed
            assertEquals(FailureKind.BAD_REQUEST, outcome.kind); assertEquals(Delivery.NOT_SENT, outcome.delivery)
            assertTrue(outcome.note.contains("does not support")); assertEquals(0, server.requestCount)
        }
    }

    // The answer.
    @Test fun `200 returns the transcript with the language mapped to the app code`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"request_id":"r","transcript":"வணக்கம்","language_code":"ta-IN","language_probability":0.9}""")); server.start()
            val outcome = run(server) as SpeechOutcome.Text
            assertEquals("வணக்கம்", outcome.text); assertEquals("ta", outcome.language); assertNull(outcome.reported)
        }
        assertNull(SarvamSpeechEngine.appLanguage("kok-IN")); assertNull(SarvamSpeechEngine.appLanguage(null)); assertEquals("hi", SarvamSpeechEngine.appLanguage("hi-IN"))
    }

    @Test fun `an empty, blank or null transcript is EMPTY and the word null is never text`() {
        for (body in listOf("""{"transcript":""}""", """{"transcript":"  "}""", """{"transcript":null,"language_code":null}""")) {
            assertEquals(body, FailureKind.EMPTY, failed(MockResponse().setBody(body)).kind)
        }
    }

    @Test fun `a body without transcript or not json is a bad response`() {
        for (body in listOf("""{"nope":1}""", "<html>", "[1]")) {
            val outcome = failed(MockResponse().setBody(body))
            assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
        }
    }

    @Test fun `a response over the cap is a bad response`() {
        val outcome = failed(MockResponse().setBody("""{"transcript":"${"a".repeat(2_100_000)}"}"""))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, outcome.kind); assertEquals("Transcription response is too large", outcome.note)
    }

    // The 30 second limit.
    @Test fun `a short take is one request and the pcm is untouched`() {
        val pcm = loud(30.0)
        assertEquals(1, SarvamChunks.split(pcm).size); assertSame(pcm, SarvamChunks.split(pcm).single())
    }

    @Test fun `windows join back to the take, never pass 30 seconds and cut at the quiet gap`() {
        val pcm = loud(70.0)
        fun silence(atSeconds: Double) { val from = (atSeconds * 32_000).toInt() / 2 * 2; for (i in from until from + 6_400) pcm[i] = 0 } // 200 ms
        silence(28.4); silence(57.0)
        val windows = SarvamChunks.split(pcm)
        assertEquals(3, windows.size)
        assertArrayEquals(pcm, windows.reduce { a, b -> a + b })
        assertTrue(windows.all { it.size <= 30 * 32_000 })
        val firstCut = windows[0].size / 32_000.0
        assertTrue("first cut at $firstCut s should sit in the gap", firstCut in 28.4..28.6)
        val secondCut = (windows[0].size + windows[1].size) / 32_000.0
        assertTrue("second cut at $secondCut s should sit in the gap", secondCut in 57.0..57.2)
    }

    @Test fun `a take just over the limit leaves a tail of at least a second`() {
        val windows = SarvamChunks.split(ByteArray(30 * 32_000 + 2))
        assertEquals(2, windows.size); assertTrue(windows[0].size <= 30 * 32_000); assertTrue(windows[1].size >= 32_000)
        assertEquals(30 * 32_000 + 2, windows.sumOf { it.size })
        for (seconds in listOf(30.5, 31.0, 59.9, 60.0, 60.1, 84.0, 120.0, 301.3)) {
            val w = SarvamChunks.split(loud(seconds))
            assertTrue("$seconds s windows", w.all { it.size in 1..(30 * 32_000) }); assertEquals(loud(seconds).size, w.sumOf { it.size })
            assertEquals("$seconds s needs the fewest windows plus at most one", true, w.size <= Math.ceil(seconds / 30.0).toInt() + 1)
        }
    }

    @Test fun `a 70 second take is three requests in order and the texts are joined`() {
        MockWebServer().use { server ->
            listOf("""{"transcript":"one","language_code":"ta-IN"}""", """{"transcript":"two","language_code":"hi-IN"}""", """{"transcript":"three"}""").forEach { server.enqueue(MockResponse().setBody(it)) }
            server.start()
            val pcm = loud(70.0)
            val outcome = run(server, pcm = pcm) as SpeechOutcome.Text
            assertEquals("one two three", outcome.text); assertEquals("ta", outcome.language)
            assertEquals(3, server.requestCount)
            val windows = SarvamChunks.split(pcm)
            val sizes = (0 until 3).map { server.takeRequest().bodySize }
            sizes.forEachIndexed { i, size -> assertTrue("request ${i + 1} size $size", Math.abs(size - (windows[i].size + 44)) < 1_000) }
            assertTrue(sizes[0] > sizes[2])
        }
    }

    @Test fun `one window failing fails the whole take, stops, and says it may have been billed`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"one"}""")); server.enqueue(MockResponse().setResponseCode(500)); server.start()
            val outcome = run(server, pcm = loud(70.0)) as SpeechOutcome.Failed
            assertEquals(FailureKind.SERVER_ERROR, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
            assertEquals(2, server.requestCount)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403)); server.start()
            val outcome = run(server, pcm = loud(70.0)) as SpeechOutcome.Failed
            assertEquals(FailureKind.KEY_REJECTED, outcome.kind); assertEquals(Delivery.NOT_SENT, outcome.delivery); assertEquals(1, server.requestCount)
        }
    }

    @Test fun `a quiet window does not fail a long take but all quiet is EMPTY`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":""}""")); server.enqueue(MockResponse().setBody("""{"transcript":"two"}""")); server.start()
            assertEquals("two", (run(server, pcm = loud(40.0)) as SpeechOutcome.Text).text)
        }
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody("""{"transcript":""}""")) }; server.start()
            assertEquals(FailureKind.EMPTY, (run(server, pcm = loud(40.0)) as SpeechOutcome.Failed).kind)
        }
    }

    @Test fun `the whole take shares one time budget`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"one"}""")); server.start()
            var now = 0L
            val e = SarvamSpeechEngine(ServerConfig(server.url("/").toString(), "saaras:v4", "auto", true, true), key, elapsedMs = { now.also { now += 6_000 } })
            val outcome = runBlocking { e.transcribe(request(pcm = loud(40.0)), StepDeadline(5_000, 10_000)) } as SpeechOutcome.Failed
            assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `a failed window falls back through the flow with the whole take`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"one"}""")); server.enqueue(MockResponse().setResponseCode(500)); server.start()
            val sarvam = RouteStep(FlowStep("sarvam", addedAt = 1), "Sarvam", "saaras:v4", engine(server))
            val next = FakeEngine(EngineNetwork.CLOUD)
            val steps = listOf(sarvam, RouteStep(FlowStep("next", addedAt = 1), "Next", "m", next))
            val route = StudioRoute(false, "m", "p", steps = steps, run = FlowRun())
            val pcm = loud(70.0)
            val out = runBlocking { FlowExecutor {}.execute(route, steps, route.run!!, SpeechRequest(pcm, emptySet(), emptyList()), 1) }
            assertEquals("ok", (out as SpeechOutcome.Text).text); assertEquals(1, next.calls)
            val row = route.run!!.trace().first()
            assertEquals(SpeechStepRow.FAILED, row.outcome); assertEquals("SERVER_ERROR", row.failure); assertTrue(row.maybePaid)
        }
    }

    @Test fun `a Studio chunk is one request, and the next chunk with its overlap second is a main window plus a short remainder`() {
        val first = loud(30.0)
        assertEquals(1, SarvamChunks.split(first).size)
        val next = loud(31.0) // one second of overlap with the chunk before, then 30 s
        val windows = SarvamChunks.split(next)
        assertEquals(2, windows.size); assertTrue(windows[0].size <= 30 * 32_000); assertTrue(windows[1].size in 32_000..(4 * 32_000))
        assertArrayEquals("no audio is dropped or repeated, so the overlap second still reaches Sarvam", next, windows.reduce { a, b -> a + b })
        // The app removes the overlap from the text, so the joined windows of one chunk must still match the end of the chunk before.
        val previous = "alpha beta gamma delta"
        val current = listOf("gamma delta", "epsilon zeta").joinToString(" ")
        assertEquals("epsilon zeta", removeSpeechOverlap(previous, current))
    }

    @Test fun `a retry of the same take sends only the windows that are still missing`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"one"}""")); server.enqueue(MockResponse().setResponseCode(429)); server.start()
            val e = engine(server); val pcm = loud(70.0); val req = request(pcm = pcm)
            val first = runBlocking { e.transcribe(req, StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(FailureKind.RATE_LIMITED, first.kind); assertEquals(Delivery.MAYBE_PROCESSED, first.delivery); assertEquals(2, server.requestCount)
            server.enqueue(MockResponse().setBody("""{"transcript":"two"}""")); server.enqueue(MockResponse().setBody("""{"transcript":"three"}"""))
            val second = runBlocking { e.transcribe(req, StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertEquals("one two three", second.text); assertEquals(4, server.requestCount) // not 5: window one was not sent again
            server.takeRequest(); server.takeRequest()
            val window2 = SarvamChunks.split(pcm)[1]
            assertTrue(Math.abs(server.takeRequest().bodySize - (window2.size + 44)) < 1_000)
        }
    }

    @Test fun `a different take never reuses the kept windows, and a finished take keeps nothing`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"one"}""")); server.enqueue(MockResponse().setResponseCode(500)); server.start()
            val e = engine(server)
            runBlocking { e.transcribe(request(pcm = loud(40.0)), StepDeadline.SINGLE_STEP) }
            repeat(2) { server.enqueue(MockResponse().setBody("""{"transcript":"x"}""")) }
            val other = loud(40.0).also { it[1000] = 99 }
            assertEquals("x x", (runBlocking { e.transcribe(request(pcm = other), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text).text)
            assertEquals(4, server.requestCount)
            repeat(2) { server.enqueue(MockResponse().setBody("""{"transcript":"y"}""")) }
            runBlocking { e.transcribe(request(pcm = other), StepDeadline.SINGLE_STEP) }
            assertEquals(6, server.requestCount) // the finished take left nothing to reuse
        }
    }

    @Test fun `a cancelled take sends nothing`() {
        MockWebServer().use { server ->
            server.start()
            runBlocking {
                val job = launch { coroutineContext.cancel(); engine(server).transcribe(request(pcm = loud(70.0)), StepDeadline.SINGLE_STEP) }
                job.join(); assertTrue(job.isCancelled)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `only port 443 is accepted for the https address`() {
        for (base in listOf("https://api.sarvam.ai:8443", "https://api.sarvam.ai:80")) assertThrows(base, IllegalArgumentException::class.java) { SarvamSpeechEngine.endpoint(base) }
        assertEquals("https://api.sarvam.ai/speech-to-text", SarvamSpeechEngine.endpoint("https://api.sarvam.ai:443"))
    }

    // Errors.
    @Test fun `403 invalid_api_key_error is KEY_REJECTED and so is 401`() {
        for (code in listOf(403, 401)) {
            val outcome = failed(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"Invalid API key $key","code":"invalid_api_key_error"}}"""))
            assertEquals(FailureKind.KEY_REJECTED, outcome.kind); assertEquals(Delivery.NOT_SENT, outcome.delivery)
            assertEquals("Key rejected by Sarvam", outcome.note); assertFalse(outcome.toString().contains(key))
        }
    }

    @Test fun `402 and the seat budget 429 are QUOTA_EXHAUSTED`() {
        val empty = failed(MockResponse().setResponseCode(402).setBody("""{"error":{"message":"No credits available.","code":"insufficient_quota_error"}}"""))
        assertEquals(FailureKind.QUOTA_EXHAUSTED, empty.kind); assertEquals("Sarvam says the account is out of credit", empty.note)
        val seat = failed(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"x","code":"seat_budget_exhausted_error"}}"""))
        assertEquals(FailureKind.QUOTA_EXHAUSTED, seat.kind)
    }

    @Test fun `429 is RATE_LIMITED with Retry-After for rate limit and model capacity codes`() {
        for (code in listOf("rate_limit_exceeded_error", "model_rate_limit_exceeded_error", "audio_duration_busy_error")) {
            val outcome = failed(MockResponse().setResponseCode(429).setHeader("Retry-After", "3").setBody("""{"error":{"message":"slow down","code":"$code"}}"""))
            assertEquals(code, FailureKind.RATE_LIMITED, outcome.kind); assertEquals(3000L, outcome.retryAfterMs); assertEquals("Sarvam is busy. Try again in a moment", outcome.note)
        }
        assertNull(failed(MockResponse().setResponseCode(429)).retryAfterMs)
    }

    @Test fun `400 with a message shows it cleaned, a duration complaint is TOO_LONG, 413 is TOO_LONG`() {
        val bad = failed(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Unsupported language_code","code":"invalid_request_error"}}"""))
        assertEquals(FailureKind.BAD_REQUEST, bad.kind); assertEquals("Server says: Unsupported language_code", bad.note)
        val long = failed(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Audio duration exceeds 30 seconds","code":"invalid_request_error"}}"""))
        assertEquals(FailureKind.TOO_LONG, long.kind); assertEquals("Recording is too long for Sarvam", long.note)
        assertEquals(FailureKind.TOO_LONG, failed(MockResponse().setResponseCode(413)).kind)
        assertEquals("Check the selected model and language", SarvamSpeechEngine.classify(422, Headers.headersOf(), "not json").note)
    }

    @Test fun `a 404 that names the step's own model is a refused model, and one that names another model is not`() {
        val named = """{"error":{"message":"The model saaras:v4 does not exist"}}"""
        assertTrue(SarvamSpeechEngine.classify(404, Headers.headersOf(), named, model = "saaras:v4").modelHint)
        assertFalse("no model id given: nothing is named", SarvamSpeechEngine.classify(404, Headers.headersOf(), named).modelHint)
        assertFalse(SarvamSpeechEngine.classify(404, Headers.headersOf(), named, model = "saaras:v3").modelHint)
    }

    @Test fun `5xx is SERVER_ERROR and maybe processed, and a raw body is never echoed`() {
        val outcome = failed(MockResponse().setResponseCode(500).setBody("secret internal stack $key"))
        assertEquals(FailureKind.SERVER_ERROR, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
        assertEquals("Sarvam returned HTTP 500", outcome.note)
        assertEquals(FailureKind.SERVER_ERROR, failed(MockResponse().setResponseCode(503)).kind)
    }

    @Test fun `a key with control characters is refused before anything is sent`() {
        MockWebServer().use { server ->
            server.start()
            val outcome = runBlocking { engine(server, apiKey = "bad\nkey").transcribe(request(), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(Delivery.NOT_SENT, outcome.delivery); assertEquals("Invalid API key characters", outcome.note); assertEquals(0, server.requestCount)
        }
    }

    // Connection, profile, routing.
    private val c get() = RuntimeEnvironment.getApplication()
    private val connection = Connection("sarvam1", "Sarvam", ConnectionKind.SARVAM, SarvamSpeechEngine.DEFAULT_URL, preset = "Sarvam")

    @Test fun `the preset is speech only with the fixed address and the saaras default`() {
        val preset = CONNECTION_PRESETS.first { it.title == "Sarvam" }
        assertEquals(ConnectionKind.SARVAM, preset.kind); assertEquals("https://api.sarvam.ai", preset.baseUrl)
        assertEquals("saaras:v4", preset.speechModel); assertEquals("", preset.textModel)
        assertTrue(preset.supports(Task.SPEECH)); assertFalse(preset.supports(Task.POLISH))
        assertTrue(offeredPresets.any { it.title == "Sarvam" })
        assertTrue("never offered for polishing", offeredPresets.filter { it.kind.text }.none { it.title == "Sarvam" })
        assertTrue(preset.note.contains("improve its models unless you opt out"))
    }

    @Test fun `the connection is speech only, never private and survives its store`() {
        assertTrue(connection.supports(Task.SPEECH)); assertFalse(connection.supports(Task.POLISH)); assertFalse(connection.supports(Task.WRITING))
        assertThrows(IllegalArgumentException::class.java) { connection.asProfile(Task.POLISH, "m") }
        assertEquals("Speech", ConnectionKind.SARVAM.servesLabel(c)); assertEquals("sarvam", ConnectionKind.SARVAM.wire)
        assertFalse(connection.copy(baseUrl = "https://192.168.1.10").isPrivate())
        assertEquals(ConnectionKind.SARVAM, Connection.parse(Connection.encode(listOf(connection))).single().kind)
        assertEquals(RouteType.CLOUD, connection.routeType()); assertEquals("Sarvam", connection.usageIdentity().preset)
        connection.validate("key"); assertEquals("Enter a Sarvam API key", assertThrows(IllegalArgumentException::class.java) { connection.validate("") }.message)
        assertThrows(IllegalArgumentException::class.java) { connection.copy(allowNoKey = true).validate("") }
    }

    @Test fun `the profile accepts only Sarvam's own https host`() {
        fun profile(base: String, model: String = "saaras:v4", language: String = "auto") = ProviderProfile("s", "Sarvam", "speech", "sarvam", base, model, language)
        profile("https://api.sarvam.ai").validate("key")
        assertEquals("https://api.sarvam.ai/speech-to-text", profile("https://api.sarvam.ai").endpoint())
        for (base in listOf("https://evil.example.com", "https://api.sarvam.ai.evil.com", "http://api.sarvam.ai", "https://user:pw@api.sarvam.ai", "https://api.sarvam.ai?x=1")) {
            assertThrows(base, IllegalArgumentException::class.java) { profile(base).validate("key") }
        }
        assertThrows(IllegalArgumentException::class.java) { profile("https://api.sarvam.ai", model = "saaras-translate").validate("key") }
        assertThrows(IllegalArgumentException::class.java) { profile("https://api.sarvam.ai").validate("") }
        assertThrows(IllegalArgumentException::class.java) { ProviderProfile("s", "Sarvam", "text", "sarvam", "https://api.sarvam.ai", "saaras:v4").validate("key") }
        assertFalse(profile("https://192.168.1.10").isPrivateStep())
    }

    @Test fun `routeStep dispatches on the sarvam protocol and needs a key`() {
        val e = assertThrows(IllegalArgumentException::class.java) { SpeechFlows.routeStep(c, FlowStep(connection.id, addedAt = 1, model = "saaras:v4"), listOf(connection)) }
        assertEquals("Enter a Sarvam API key", e.message)
    }

    @Test fun `the step is a Sarvam engine on the cloud network with a Sarvam usage identity`() {
        val profile = connection.asProfile(Task.SPEECH, "saaras:v4", "ta")
        val step = SpeechFlows.sarvamStep(FlowStep(connection.id, addedAt = 1, model = "saaras:v4"), profile, key)
        assertTrue(step.engine is SarvamSpeechEngine); assertEquals(EngineNetwork.CLOUD, step.engine.caps.network)
        assertFalse(step.engine.caps.vocabulary); assertEquals(UsageIdentity(connection.id, "sarvam", RouteType.CLOUD, "Sarvam"), step.usage)
        assertEquals("ta", step.server!!.language)
        assertFalse("no key in the retry fingerprint", step.profileJson.contains(key))
    }

    @Test fun `the model picker offers the built in list with no request`() {
        val models = runBlocking { discoverModelsFor(connection, Task.SPEECH, "") }
        assertEquals(listOf("saaras:v4", "saaras:v3"), models.map { it.id })
    }

    // Usage.
    @Test fun `a successful take is priced from the table and recorded as a Sarvam call`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"hi","language_code":"ta-IN"}""")); server.start()
            val step = RouteStep(FlowStep("s", addedAt = 1), "Sarvam", "saaras:v4", engine(server), usage = UsageIdentity("s", "sarvam", RouteType.CLOUD, "Sarvam"))
            val rows = mutableListOf<UsageCall>()
            val sink = object : UsageSink {
                override fun record(call: UsageCall) { rows += call }
                override fun recordPrivate(usage: PrivateUsage) {}
            }
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun())
            val table = PriceTable.load(c)
            runBlocking { FlowExecutor(sink, { table }) {}.execute(route, route.steps, route.run!!, SpeechRequest(loud(36.0).copyOf(32_000 * 3), emptySet(), emptyList()), 1) }
            val row = rows.single()
            assertEquals("sarvam", row.connectionKind); assertEquals("CLOUD", row.route); assertEquals("estimated", row.costSource)
            assertEquals(3_000L, row.audioMs); assertEquals(260L, row.costMicros) // 3 s at 312000 micros per hour
        }
    }

    // Gates.
    @Test fun `Phone and my server only skips Sarvam without a request`() {
        MockWebServer().use { server ->
            server.start()
            val step = RouteStep(FlowStep("s", addedAt = 1), "Sarvam", "saaras:v4", engine(server))
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun(), cloudAllowed = false)
            val out = runBlocking { FlowExecutor {}.execute(route, route.steps, route.run!!, request(), 1) } as SpeechOutcome.Failed
            assertEquals(0, server.requestCount); assertTrue(out.note.contains("Phone and my server only"))
            assertEquals("cloud_off", route.run!!.trace().single().failure)
        }
    }

    @Test fun `a private take skips a Sarvam step that is set to skip in private`() {
        MockWebServer().use { server ->
            server.start()
            val step = RouteStep(FlowStep("s", addedAt = 1, skipInPrivate = true), "Sarvam", "saaras:v4", engine(server))
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun(), privateTake = true)
            runBlocking { FlowExecutor {}.execute(route, route.steps, route.run!!, request(), 1) }
            assertEquals(0, server.requestCount)
        }
    }

    // Consent.
    @Test fun `a held Sarvam step is not routed until the user agrees`() {
        val flow = SpeechFlow(steps = listOf(FlowStep(connection.id, addedAt = 1, model = "saaras:v4", held = true)))
        assertEquals(SpeechFlows.HELD_FLOW, assertThrows(IllegalStateException::class.java) { SpeechFlows.resolve(c, flow) }.message)
    }

    @Test fun `the consent chip names Sarvam's retention terms for audio only`() {
        assertEquals("May use your audio to improve its models unless you opt out in your Sarvam account", DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection))
        assertNull(DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection, words = true))
    }

    // Logs.
    @Test fun `no key or audio reaches the log`() {
        ShadowLog.clear()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"transcript":"hi"}""")); server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":{"message":"$key","code":"invalid_api_key_error"}}""")); server.start()
            run(server); run(server)
        }
        Log.i("probe", "end")
        val log = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString().orEmpty()}" }
        assertFalse(log.contains(key)); assertFalse(log.contains("RIFF"))
    }
}
