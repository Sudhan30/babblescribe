package dev.sudharsana.babbleflow

import android.util.Log
import kotlinx.coroutines.runBlocking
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

/** Deepgram speech to text against MockWebServer: the wire format, the model list, errors, gates and consent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeepgramSpeechEngineTest {
    private val key = "deepgram-secret-key-123"
    private fun loud(seconds: Double) = ByteArray((seconds * 32_000).toInt() / 2 * 2) { if (it % 2 == 0) 0 else 8 }
    private fun request(languages: Set<String> = emptySet(), pcm: ByteArray = loud(0.1)) = SpeechRequest(pcm, languages, listOf("BabbleScribe"))
    private fun answer(text: String, extra: String = "") = """{"metadata":{"request_id":"r","duration":3.0,"channels":1},"results":{"channels":[{$extra"alternatives":[{"transcript":"$text","confidence":0.99}]}]}}"""

    private fun engine(server: MockWebServer, language: String = "auto", model: String = "nova-3", apiKey: String = key) =
        DeepgramSpeechEngine(ServerConfig(server.url("/v1").toString(), model, language, true, true), apiKey)

    private fun run(server: MockWebServer, language: String = "auto", languages: Set<String> = emptySet(), model: String = "nova-3"): SpeechOutcome =
        runBlocking { engine(server, language, model).transcribe(request(languages), StepDeadline.SINGLE_STEP) }

    private fun failed(response: MockResponse): SpeechOutcome.Failed = MockWebServer().use { server ->
        server.enqueue(response); server.start()
        run(server) as SpeechOutcome.Failed
    }

    private fun sentQuery(language: String, languages: Set<String>, model: String = "nova-3") = MockWebServer().use { server ->
        server.enqueue(MockResponse().setBody(answer("x"))); server.start()
        run(server, language, languages, model); server.takeRequest().requestUrl!!
    }

    // The wire.
    @Test fun `posts the raw wav to v1 listen with the Token header and the documented query`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(answer("hello"))); server.start()
            run(server)
            val sent = server.takeRequest()
            assertEquals("POST", sent.method); assertEquals("/v1/listen", sent.requestUrl!!.encodedPath)
            assertEquals("Token $key", sent.getHeader("Authorization")); assertEquals("audio/wav", sent.getHeader("Content-Type"))
            assertEquals("BabbleScribe Android", sent.getHeader("User-Agent"))
            val url = sent.requestUrl!!
            assertEquals("nova-3", url.queryParameter("model")); assertEquals("multi", url.queryParameter("language"))
            assertEquals("true", url.queryParameter("smart_format")); assertEquals("true", url.queryParameter("punctuate")); assertEquals("true", url.queryParameter("mip_opt_out"))
            assertFalse(url.toString().contains(key)); assertNull(url.queryParameter("keyterm"))
            val body = sent.body.readByteArray()
            assertEquals("RIFF", String(body, 0, 4)); assertEquals(44 + loud(0.1).size, body.size)
            assertFalse(String(body, Charsets.ISO_8859_1).contains("BabbleScribe"))
        }
    }

    @Test fun `every request opts out of model improvement`() {
        for (language in listOf("auto", "ta", "hi")) assertEquals(language, "true", sentQuery(language, emptySet()).queryParameter("mip_opt_out"))
        assertEquals("true", sentQuery("auto", emptySet(), "nova-2").queryParameter("mip_opt_out"))
    }

    @Test fun `language parameter covers forced, hinted, auto and other models`() {
        assertEquals("ta", sentQuery("ta", emptySet()).queryParameter("language")); assertEquals("en-US", sentQuery("en-US", setOf("hi")).queryParameter("language"))
        assertEquals("zh-HK", sentQuery("yue", emptySet()).queryParameter("language"));
        assertEquals("hints are not used, so the price follows the step", "multi", sentQuery("auto", setOf("hi")).queryParameter("language")); assertEquals("multi", sentQuery("auto", setOf("hi", "ta")).queryParameter("language"))
        val other = sentQuery("auto", emptySet(), "nova-2")
        assertNull(other.queryParameter("language")); assertEquals("true", other.queryParameter("detect_language"))
        assertNull(sentQuery("ta", emptySet()).queryParameter("detect_language"))
    }

    @Test fun `a language that is not a code fails before any request`() {
        MockWebServer().use { server ->
            server.start()
            val outcome = run(server, language = "english please") as SpeechOutcome.Failed
            assertEquals(FailureKind.BAD_REQUEST, outcome.kind); assertEquals(Delivery.NOT_SENT, outcome.delivery); assertEquals(0, server.requestCount)
        }
    }

    @Test fun `a bad model name is refused before anything is sent`() {
        MockWebServer().use { server ->
            server.start()
            for (model in listOf("", "nova 3", "nova-3&mip_opt_out=false", "../x")) assertEquals(Delivery.NOT_SENT, (run(server, model = model) as SpeechOutcome.Failed).delivery)
            assertEquals(0, server.requestCount)
        }
        assertTrue(DeepgramSpeechEngine.validModel("nova-3")); assertTrue(DeepgramSpeechEngine.validModel("nova-2-meeting"))
    }

    // The answer.
    @Test fun `200 returns the transcript from the first channel and alternative`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(answer("வணக்கம்", """"detected_language":"ta","""))); server.start()
            val outcome = run(server) as SpeechOutcome.Text
            assertEquals("வணக்கம்", outcome.text); assertEquals("ta", outcome.language); assertEquals(3000L, outcome.reported!!.audioMs)
        }
    }

    @Test fun `the heard language comes from languages when language multi was asked`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"metadata":{"duration":2},"results":{"channels":[{"alternatives":[{"transcript":"hi there","languages":["hi","en"]}]}]}}""")); server.start()
            assertEquals("hi", (run(server) as SpeechOutcome.Text).language)
        }
        assertEquals("yue", DeepgramSpeechEngine.appLanguage("zh-HK")); assertEquals("en", DeepgramSpeechEngine.appLanguage("en-US")); assertNull(DeepgramSpeechEngine.appLanguage("xx")); assertNull(DeepgramSpeechEngine.appLanguage(null))
    }

    @Test fun `an empty, blank or null transcript is EMPTY and the word null is never text`() {
        for (text in listOf("", "  ")) assertEquals(FailureKind.EMPTY, failed(MockResponse().setBody(answer(text))).kind)
        assertEquals(FailureKind.EMPTY, failed(MockResponse().setBody("""{"results":{"channels":[{"alternatives":[{"transcript":null}]}]}}""")).kind)
    }

    @Test fun `a body without a transcript, an accepted callback job or not json is a bad response`() {
        for (body in listOf("""{"nope":1}""", """{"request_id":"abc"}""", """{"results":{"channels":[]}}""", """{"results":{"channels":[{"alternatives":[]}]}}""", "<html>")) {
            val outcome = failed(MockResponse().setBody(body))
            assertEquals(body, FailureKind.DEADLINE_OR_BAD_RESPONSE, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery)
        }
    }

    @Test fun `a response over the cap is a bad response`() {
        val outcome = failed(MockResponse().setBody(answer("a".repeat(2_100_000))))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, outcome.kind); assertEquals("Transcription response is too large", outcome.note)
    }

    @Test fun `a provider duration far from sensible is ignored`() {
        assertNull(DeepgramSpeechEngine.parseUsage(org.json.JSONObject("""{"metadata":{"duration":-1}}""")))
        assertNull(DeepgramSpeechEngine.parseUsage(org.json.JSONObject("""{"metadata":{"duration":"x"}}""")))
        assertNull(DeepgramSpeechEngine.parseUsage(org.json.JSONObject("""{}""")))
        assertEquals(1500L, DeepgramSpeechEngine.parseUsage(org.json.JSONObject("""{"metadata":{"duration":1.5}}"""))!!.audioMs)
    }

    // The model list.
    @Test fun `the model list keeps batch capable stt models, once each and sorted`() {
        val json = """{"stt":[
            {"name":"nova-3","canonical_name":"nova-3","batch":true,"streaming":true},
            {"name":"flux-general-en","canonical_name":"flux-general-en","batch":false,"streaming":true},
            {"name":"general","canonical_name":"nova-2-general","batch":true},
            {"name":"nova-3","canonical_name":"nova-3","batch":true},
            {"name":"meeting","canonical_name":"nova-2-meeting"},
            {"name":"odd","canonical_name":"bad name!","batch":true}],
            "tts":[{"name":"x","canonical_name":"aura-2-x-en"}]}"""
        assertEquals(listOf("nova-2-general", "nova-2-meeting", "nova-3"), DeepgramSpeechEngine.parseModels(json).map { it.id })
        assertEquals(emptyList<DiscoveredModel>(), DeepgramSpeechEngine.parseModels("""{"tts":[]}"""))
        assertEquals(listOf("nova-3"), parseModels(json.replace("nova-2-general", "x y").replace("nova-2-meeting", "z z"), "speech", false, deepgram = true).map { it.id })
        assertEquals("only a Deepgram connection reads stt", emptyList<String>(), parseModels(json, "speech", false).map { it.id })
    }

    // A private plain http address is the person's own server, not Deepgram: it may read the key, so the list there still tests the key.
    @Test fun `listing models on a private address sends the Token header and names a rejected key`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"stt":[{"name":"nova-3","canonical_name":"nova-3","batch":true}]}""")); server.enqueue(MockResponse().setResponseCode(401).setBody("""{"err_code":"INVALID_AUTH"}""")); server.start()
            val profile = ProviderProfile("d", "Deepgram", "speech", "deepgram", server.url("/v1").toString(), "nova-3", allowHttp = true)
            assertEquals(listOf("nova-3"), runBlocking { discoverModels(profile, key) }.map { it.id })
            val sent = server.takeRequest()
            assertEquals("/v1/models", sent.path); assertEquals("Token $key", sent.getHeader("Authorization"))
            assertEquals("BabbleScribe Android", sent.getHeader("User-Agent"))
            val e = assertThrows(Exception::class.java) { runBlocking { discoverModels(profile, key) } }
            assertEquals("Key rejected by Deepgram", e.message)
        }
    }

    // Errors.
    @Test fun `401 is KEY_REJECTED for a bad key and for missing permissions`() {
        for (code in listOf("INVALID_AUTH", "INSUFFICIENT_PERMISSIONS")) {
            val outcome = failed(MockResponse().setResponseCode(401).setBody("""{"err_code":"$code","err_msg":"Invalid credentials $key","request_id":"u"}"""))
            assertEquals(FailureKind.KEY_REJECTED, outcome.kind); assertEquals(Delivery.NOT_SENT, outcome.delivery)
            assertEquals("Key rejected by Deepgram", outcome.note); assertFalse(outcome.toString().contains(key))
        }
    }

    @Test fun `403 says the key cannot use the model`() {
        val outcome = failed(MockResponse().setResponseCode(403).setBody("""{"err_code":"INSUFFICIENT_PERMISSIONS","err_msg":"Project does not have access to the requested model."}"""))
        assertEquals(FailureKind.KEY_REJECTED, outcome.kind); assertEquals("Your Deepgram key cannot use this model", outcome.note)
    }

    @Test fun `402 is QUOTA_EXHAUSTED`() {
        val outcome = failed(MockResponse().setResponseCode(402).setBody("""{"err_code":"ASR_PAYMENT_REQUIRED","err_msg":"Project does not have enough credits"}"""))
        assertEquals(FailureKind.QUOTA_EXHAUSTED, outcome.kind); assertEquals("Deepgram says the project is out of credit", outcome.note)
    }

    @Test fun `429 is RATE_LIMITED with Retry-After`() {
        val outcome = failed(MockResponse().setResponseCode(429).setHeader("Retry-After", "4").setBody("""{"err_code":"TOO_MANY_REQUESTS","err_msg":"Too many requests."}"""))
        assertEquals(FailureKind.RATE_LIMITED, outcome.kind); assertEquals(4000L, outcome.retryAfterMs); assertEquals("Deepgram is busy. Try again in a moment", outcome.note)
        assertNull(failed(MockResponse().setResponseCode(429)).retryAfterMs)
    }

    @Test fun `a refused model is a 400 or 404 whose err_msg names the step's model, and nothing looser`() {
        fun hint(status: Int, body: String) = failed(MockResponse().setResponseCode(status).setBody(body)).modelHint
        assertTrue(hint(400, """{"err_code":"INVALID_QUERY_PARAMETER","err_msg":"Invalid model: nova-3","request_id":"u"}"""))
        assertTrue(hint(404, """{"err_code":"NOT_FOUND","err_msg":"The model nova-3 was not found"}"""))
        assertTrue("the shared signals count too", hint(404, """{"err_code":"X","err_msg":"gone","error":{"code":"model_not_found"}}"""))
        assertFalse("another model", hint(400, """{"err_code":"X","err_msg":"Invalid model: nova-2"}"""))
        assertFalse("a longer id that starts with the step's", hint(400, """{"err_code":"X","err_msg":"Invalid model: nova-3-medical"}"""))
        assertFalse("says model, names none", hint(400, """{"err_code":"Bad Request","err_msg":"Bad Request: No such model/language/tier combination found."}"""))
        assertFalse("a language error", hint(400, """{"err_code":"INVALID_QUERY_PARAMETER","err_msg":"Language xx is not supported by model nova-3"}"""))
        assertFalse("a 422", hint(422, """{"err_code":"X","err_msg":"Invalid model: nova-3"}"""))
        assertFalse("a key problem", hint(401, """{"err_code":"INVALID_AUTH","err_msg":"Invalid model: nova-3"}"""))
        assertFalse("a 500", hint(500, """{"err_code":"X","err_msg":"model nova-3 crashed"}"""))
        assertFalse("html", hint(404, "<html>model nova-3</html>"))
        // The words and the kind a refusal reads as are the same as without the flag.
        val refused = failed(MockResponse().setResponseCode(400).setBody("""{"err_code":"INVALID_QUERY_PARAMETER","err_msg":"Invalid model: nova-3"}"""))
        assertEquals(FailureKind.BAD_REQUEST, refused.kind); assertEquals("Server says: Invalid model: nova-3", refused.note)
    }

    @Test fun `400 shows Deepgram's short message in either error shape and 413 is TOO_LONG`() {
        val legacy = failed(MockResponse().setResponseCode(400).setBody("""{"err_code":"Bad Request","err_msg":"Bad Request: No such model/language/tier combination found.","request_id":"u"}"""))
        assertEquals(FailureKind.BAD_REQUEST, legacy.kind); assertEquals("Server says: Bad Request: No such model/language/tier combination found.", legacy.note)
        val modern = failed(MockResponse().setResponseCode(400).setBody("""{"category":"INVALID_QUERY_PARAMETER","message":"Failed to deserialize query parameters","details":"x","request_id":"u"}"""))
        assertEquals("Server says: Failed to deserialize query parameters", modern.note)
        assertEquals("Check the selected model and language", DeepgramSpeechEngine.classify(400, Headers.headersOf(), "not json").note)
        assertEquals(FailureKind.TOO_LONG, failed(MockResponse().setResponseCode(413)).kind)
        assertEquals("The upload was cut short. Try again", failed(MockResponse().setResponseCode(422).setBody("""{"err_code":"ASR_UNPROCESSABLE_ENTITY","err_msg":"Unable to read the entire client request."}""")).note)
    }

    @Test fun `5xx is SERVER_ERROR and maybe processed, and a raw body is never echoed`() {
        val outcome = failed(MockResponse().setResponseCode(500).setBody("internal stack $key"))
        assertEquals(FailureKind.SERVER_ERROR, outcome.kind); assertEquals(Delivery.MAYBE_PROCESSED, outcome.delivery); assertEquals("Deepgram returned HTTP 500", outcome.note)
        assertEquals(FailureKind.SERVER_ERROR, failed(MockResponse().setResponseCode(504)).kind)
    }

    @Test fun `a key with control characters is refused before anything is sent`() {
        MockWebServer().use { server ->
            server.start()
            val outcome = runBlocking { engine(server, apiKey = "bad\nkey").transcribe(request(), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(Delivery.NOT_SENT, outcome.delivery); assertEquals("Invalid API key characters", outcome.note); assertEquals(0, server.requestCount)
        }
    }

    @Test fun `a failed Deepgram step falls back through the flow`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500)); server.start()
            val deepgram = RouteStep(FlowStep("deepgram", addedAt = 1), "Deepgram", "nova-3", engine(server))
            val next = FakeEngine(EngineNetwork.CLOUD)
            val steps = listOf(deepgram, RouteStep(FlowStep("next", addedAt = 1), "Next", "m", next))
            val route = StudioRoute(false, "m", "p", steps = steps, run = FlowRun())
            val out = runBlocking { FlowExecutor {}.execute(route, steps, route.run!!, request(), 1) }
            assertEquals("ok", (out as SpeechOutcome.Text).text); assertEquals(1, next.calls)
            assertEquals("SERVER_ERROR", route.run!!.trace().first().failure)
        }
    }

    // Connection, profile, routing.
    private val c get() = RuntimeEnvironment.getApplication()
    private val connection = Connection("deepgram1", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, preset = "Deepgram")

    @Test fun `the preset is speech only with the Deepgram address and the nova-3 default`() {
        val preset = CONNECTION_PRESETS.first { it.title == "Deepgram" }
        assertEquals(ConnectionKind.DEEPGRAM, preset.kind); assertEquals("https://api.deepgram.com/v1", preset.baseUrl)
        assertEquals("nova-3", preset.speechModel); assertEquals("", preset.textModel)
        assertTrue(preset.supports(Task.SPEECH)); assertFalse(preset.supports(Task.POLISH))
        assertTrue(offeredPresets.filter { it.kind.text }.none { it.title == "Deepgram" })
        assertTrue(preset.note.contains("opts out of Deepgram's model training")); assertTrue(preset.note.contains("price requests that opt out differently"))
    }

    @Test fun `the connection is speech only, never private and survives its store`() {
        assertTrue(connection.supports(Task.SPEECH)); assertFalse(connection.supports(Task.POLISH)); assertFalse(connection.supports(Task.WRITING))
        assertThrows(IllegalArgumentException::class.java) { connection.asProfile(Task.POLISH, "m") }
        assertEquals("deepgram", ConnectionKind.DEEPGRAM.wire); assertFalse(connection.copy(baseUrl = "https://192.168.1.10").isPrivate())
        assertEquals(ConnectionKind.DEEPGRAM, Connection.parse(Connection.encode(listOf(connection))).single().kind)
        assertEquals(RouteType.CLOUD, connection.routeType()); assertEquals("Deepgram", connection.usageIdentity().preset)
        connection.validate("key"); assertEquals("Enter a Deepgram API key", assertThrows(IllegalArgumentException::class.java) { connection.validate("") }.message)
        assertThrows(IllegalArgumentException::class.java) { connection.copy(allowNoKey = true).validate("") }
    }

    @Test fun `the profile accepts only Deepgram's own https hosts`() {
        fun profile(base: String, model: String = "nova-3", language: String = "auto") = ProviderProfile("d", "Deepgram", "speech", "deepgram", base, model, language)
        for (base in listOf("https://api.deepgram.com", "https://api.deepgram.com/v1", "https://api.in.deepgram.com/v1", "https://api.eu.deepgram.com", "https://api.au.deepgram.com/v1/listen")) {
            profile(base).validate("key")
        }
        assertEquals("https://api.deepgram.com/v1/listen", profile("https://api.deepgram.com/v1").endpoint())
        assertEquals("https://api.deepgram.com/v1/listen", profile("https://api.deepgram.com").endpoint())
        assertEquals("https://api.in.deepgram.com/v1/models", DeepgramSpeechEngine.modelsUrl("https://api.in.deepgram.com/v1"))
        for (base in listOf("https://evil.example.com", "https://api.deepgram.com.evil.com", "http://api.deepgram.com", "https://user:pw@api.deepgram.com", "https://api.deepgram.com/v1?x=1", "https://deepgram.com")) {
            assertThrows(base, IllegalArgumentException::class.java) { profile(base).validate("key") }
        }
        assertThrows(IllegalArgumentException::class.java) { profile("https://api.deepgram.com", model = "nova 3").validate("key") }
        assertThrows(IllegalArgumentException::class.java) { profile("https://api.deepgram.com", language = "english please").validate("key") }
        assertThrows(IllegalArgumentException::class.java) { profile("https://api.deepgram.com").validate("") }
        assertThrows(IllegalArgumentException::class.java) { ProviderProfile("d", "Deepgram", "text", "deepgram", "https://api.deepgram.com", "nova-3").validate("key") }
        assertFalse(profile("https://192.168.1.10").isPrivateStep())
    }

    @Test fun `routeStep dispatches on the deepgram protocol and needs a key`() {
        val e = assertThrows(IllegalArgumentException::class.java) { SpeechFlows.routeStep(c, FlowStep(connection.id, addedAt = 1, model = "nova-3"), listOf(connection)) }
        assertEquals("Enter a Deepgram API key", e.message)
    }

    @Test fun `the step is a Deepgram engine on the cloud network with a Deepgram usage identity`() {
        val profile = connection.asProfile(Task.SPEECH, "nova-3", "ta")
        val step = SpeechFlows.deepgramStep(FlowStep(connection.id, addedAt = 1, model = "nova-3"), profile, key)
        assertTrue(step.engine is DeepgramSpeechEngine); assertEquals(EngineNetwork.CLOUD, step.engine.caps.network); assertFalse(step.engine.caps.vocabulary)
        assertEquals(UsageIdentity(connection.id, "deepgram", RouteType.CLOUD, "Deepgram"), step.usage); assertFalse(step.profileJson.contains(key))
    }

    @Test fun `an Auto language step is priced at the multilingual rate and a forced language at the monolingual one`() {
        val auto = SpeechFlows.deepgramStep(FlowStep(connection.id, addedAt = 1), connection.asProfile(Task.SPEECH, "nova-3", "auto"), key)
        val forced = SpeechFlows.deepgramStep(FlowStep(connection.id, addedAt = 1), connection.asProfile(Task.SPEECH, "nova-3", "ta"), key)
        val other = SpeechFlows.deepgramStep(FlowStep(connection.id, addedAt = 1), connection.asProfile(Task.SPEECH, "nova-2", "auto"), key)
        assertEquals("Deepgram multilingual", auto.usage!!.preset); assertEquals("Deepgram", forced.usage!!.preset); assertEquals("Deepgram", other.usage!!.preset)
        val table = PriceTable.load(c)
        assertEquals(5_200L, table.estimateAudio(auto.usage!!.preset, "nova-3", 60_000)!!.micros)
        assertEquals(4_300L, table.estimateAudio(forced.usage!!.preset, "nova-3", 60_000)!!.micros)
        assertNull(table.estimateAudio(other.usage!!.preset, "nova-2", 60_000))
    }

    @Test fun `Deepgram offers a model list and Sarvam and ElevenLabs do not`() {
        assertTrue(ConnectionKind.DEEPGRAM.hasModelList); assertFalse(ConnectionKind.SARVAM.hasModelList); assertFalse(ConnectionKind.ELEVENLABS.hasModelList)
        assertTrue(ConnectionKind.OPENAI_COMPATIBLE.hasModelList)
        assertTrue(ConnectionKind.DEEPGRAM.fixedProvider && ConnectionKind.SARVAM.fixedProvider && ConnectionKind.ELEVENLABS.fixedProvider)
        assertEquals(setOf("elevenlabs", "sarvam", "deepgram", "gemini_speech", "gemini"), ProviderProfile.FIXED_PROVIDER_PROTOCOLS)
        assertEquals(listOf("ElevenLabs", "Sarvam", "Deepgram"), CONNECTION_PRESETS.map { it.title }.filter { it in setOf("ElevenLabs", "Sarvam", "Deepgram") })
    }

    @Test fun `only port 443 is accepted for the https address`() {
        for (base in listOf("https://api.deepgram.com:8443", "https://api.deepgram.com:80/v1")) assertThrows(base, IllegalArgumentException::class.java) { DeepgramSpeechEngine.endpoint(base) }
        assertEquals("https://api.deepgram.com/v1/listen", DeepgramSpeechEngine.endpoint("https://api.deepgram.com:443/v1"))
    }

    // Usage.
    @Test fun `a successful take is priced from the table and recorded as a Deepgram call`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"metadata":{"duration":3.0},"results":{"channels":[{"alternatives":[{"transcript":"hi"}]}]}}""")); server.start()
            val step = RouteStep(FlowStep("d", addedAt = 1), "Deepgram", "nova-3", engine(server), usage = UsageIdentity("d", "deepgram", RouteType.CLOUD, "Deepgram"))
            val rows = mutableListOf<UsageCall>()
            val sink = object : UsageSink {
                override fun record(call: UsageCall) { rows += call }
                override fun recordPrivate(usage: PrivateUsage) {}
            }
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun())
            val table = PriceTable.load(c)
            runBlocking { FlowExecutor(sink, { table }) {}.execute(route, route.steps, route.run!!, SpeechRequest(loud(3.0), emptySet(), emptyList()), 1) }
            val row = rows.single()
            assertEquals("deepgram", row.connectionKind); assertEquals("CLOUD", row.route); assertEquals("estimated", row.costSource)
            assertEquals(3_000L, row.audioMs); assertEquals(215L, row.costMicros) // 3 s at 258000 micros per hour
        }
    }

    // Gates.
    @Test fun `Phone and my server only skips Deepgram without a request`() {
        MockWebServer().use { server ->
            server.start()
            val step = RouteStep(FlowStep("d", addedAt = 1), "Deepgram", "nova-3", engine(server))
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun(), cloudAllowed = false)
            val out = runBlocking { FlowExecutor {}.execute(route, route.steps, route.run!!, request(), 1) } as SpeechOutcome.Failed
            assertEquals(0, server.requestCount); assertTrue(out.note.contains("Phone and my server only")); assertEquals("cloud_off", route.run!!.trace().single().failure)
        }
    }

    @Test fun `a private take skips a Deepgram step that is set to skip in private`() {
        MockWebServer().use { server ->
            server.start()
            val step = RouteStep(FlowStep("d", addedAt = 1, skipInPrivate = true), "Deepgram", "nova-3", engine(server))
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun(), privateTake = true)
            runBlocking { FlowExecutor {}.execute(route, route.steps, route.run!!, request(), 1) }
            assertEquals(0, server.requestCount)
        }
    }

    // Consent.
    @Test fun `a held Deepgram step is not routed until the user agrees`() {
        val flow = SpeechFlow(steps = listOf(FlowStep(connection.id, addedAt = 1, model = "nova-3", held = true)))
        assertEquals(SpeechFlows.HELD_FLOW, assertThrows(IllegalStateException::class.java) { SpeechFlows.resolve(c, flow) }.message)
    }

    @Test fun `the consent chip says every request opts out, for audio only`() {
        val chip = "Opted out of Deepgram's model training and storage on every request. This may change Deepgram's price"
        assertEquals(chip, DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection))
        assertNull(DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection, words = true))
        assertEquals(chip, DataUse.chip(androidx.test.core.app.ApplicationProvider.getApplicationContext(), connection.copy(baseUrl = "https://api.in.deepgram.com/v1")))
    }

    // Logs.
    @Test fun `no key or audio reaches the log`() {
        ShadowLog.clear()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(answer("hi"))); server.enqueue(MockResponse().setResponseCode(401).setBody("""{"err_code":"INVALID_AUTH","err_msg":"$key"}""")); server.start()
            run(server); run(server)
        }
        Log.i("probe", "end")
        val log = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString().orEmpty()}" }
        assertFalse(log.contains(key)); assertFalse(log.contains("RIFF"))
    }
}
