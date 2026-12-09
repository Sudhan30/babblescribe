package dev.sudharsana.babbleflow

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The ElevenLabs speaker step against a local TLS server (ADR-011 M7): the fields, the key only in the header, no redirect, no resend, the answer cap,
 * and what a failure after the upload means. The production client is used, with only its trust changed, so its redirect and resend settings are tested.
 * No request leaves the machine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScribeSpeakerEngineTest {
    private val key = "xi-SECRET-key-0123456789"
    private val servers = mutableListOf<MockWebServer>()
    private lateinit var serverTls: HandshakeCertificates
    private lateinit var client: OkHttpClient

    @Before fun setUp() {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        client = SpeechHttp.SHARED_CLIENT.newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
    }

    @After fun tearDown() { servers.forEach { runCatching { it.shutdown() } } }

    private fun serve(dispatcher: Dispatcher): MockWebServer =
        MockWebServer().apply { useHttps(serverTls.sslSocketFactory(), false); protocols = listOf(okhttp3.Protocol.HTTP_1_1); this.dispatcher = dispatcher; start() }.also { servers += it }

    private fun always(response: () -> MockResponse) = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = response() }
    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun config(server: MockWebServer, model: String = "scribe_v2", language: String = "auto") =
        ServerConfig(baseUrl = "https://localhost:${server.port}/v1", model = model, language = language, enabled = true)

    private val goodAnswer = """{"language_code":"eng","audio_duration_secs":12.5,"text":"Hello there. Hi.","words":[
        {"text":"Hello","start":0.1,"end":0.5,"type":"word","speaker_id":"speaker_0"},{"text":" ","start":0.5,"end":0.6,"type":"spacing","speaker_id":"speaker_0"},
        {"text":"there.","start":0.6,"end":1.0,"type":"word","speaker_id":"speaker_0"},{"text":" ","start":1.0,"end":1.2,"type":"spacing"},
        {"text":"Hi.","start":1.2,"end":1.6,"type":"word","speaker_id":"speaker_1"}]}"""

    private val codec = { MeetingAudioEncoderTest.FakeCodec() }
    private fun engine(server: MockWebServer, apiKey: String = key, model: String = "scribe_v2", language: String = "auto", encoder: MeetingAudioEncoder = MeetingAudioEncoder(codec), maxUpload: Long = MeetingAudioEncoder.MAX_BYTES) =
        ScribeSpeakerEngine(config(server, model, language), apiKey, client, encoder, maxUpload)

    private fun audio(seconds: Int = 12) = MeetingAudio(seconds * 1000L) { out -> fixturePcm(seconds) { 0 }.copyTo(out) }
    private fun label(e: ScribeSpeakerEngine, a: MeetingAudio = audio(), speakers: Int? = null) = runBlocking { e.label(a, speakers, StepDeadline.SINGLE_STEP) }
    private fun failed(o: SpeakerOutcome) = o as SpeakerOutcome.Failed

    private fun fieldOf(text: String, name: String) = Regex("name=\"$name\"(?:\r\n[A-Za-z-]+: [^\r]*)*\r\n\r\n([^\r]*)\r\n").find(text)?.groupValues?.get(1)

    // The request

    @Test fun `one upload carries exactly the fields the design names and a valid ADTS file`() {
        val server = serve(always { json(goodAnswer) })
        val out = label(engine(server), speakers = 3)
        assertTrue(out is SpeakerOutcome.Words)
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("POST", request.method); assertEquals("/v1/speech-to-text", request.path)
        val body = request.body.clone().readByteArray()
        val text = String(body, Charsets.ISO_8859_1)
        fun field(name: String) = fieldOf(text, name)
        assertEquals("scribe_v2", field("model_id")); assertEquals("true", field("diarize")); assertEquals("word", field("timestamps_granularity"))
        assertEquals("false", field("tag_audio_events")); assertEquals("3", field("num_speakers"))
        assertNull("no language when auto", field("language_code")); assertNull("no threshold", field("diarization_threshold"))
        assertTrue(text.contains("name=\"file\"; filename=\"meeting.aac\"")); assertTrue(text.contains("Content-Type: audio/aac"))
        // The file part is a clean ADTS stream: find it between the header block and the closing boundary.
        val partHeaders = text.indexOf("name=\"file\"")
        val length = Regex("Content-Length: (\\d+)").find(text, partHeaders)!!.groupValues[1].toInt()
        val start = text.indexOf("\r\n\r\n", partHeaders) + 4
        val info = Adts.inspect(body.copyOfRange(start, start + length))
        assertNotNull("the uploaded file is valid ADTS", info)
        assertTrue(info!!.audioMs in 11_900L..12_100L)
    }

    @Test fun `no count and no threshold when the user did not say, and a count outside 1 to 32 is dropped`() {
        for (n in listOf<Int?>(null, 0, -1, 33, 500)) {
            val server = serve(always { json(goodAnswer) })
            label(engine(server), speakers = n)
            val text = String(server.takeRequest().body.readByteArray(), Charsets.ISO_8859_1)
            assertFalse("count $n", text.contains("num_speakers"))
        }
        val server = serve(always { json(goodAnswer) }); label(engine(server), speakers = 32)
        assertEquals("32", fieldOf(String(server.takeRequest().body.readByteArray(), Charsets.ISO_8859_1), "num_speakers"))
    }

    @Test fun `a chosen language is sent as language_code`() {
        val server = serve(always { json(goodAnswer) }); label(engine(server, language = "ta"))
        assertEquals("ta", fieldOf(String(server.takeRequest().body.readByteArray(), Charsets.ISO_8859_1), "language_code"))
    }

    @Test fun `the key is in the xi-api-key header and nowhere else`() {
        val server = serve(always { json(goodAnswer) }); label(engine(server))
        val request = server.takeRequest()
        assertEquals(key, request.getHeader("xi-api-key"))
        assertNull(request.getHeader("Authorization"))
        assertFalse("not in the address", request.requestUrl.toString().contains(key) || request.path!!.contains(key))
        assertFalse("not in the body", String(request.body.readByteArray(), Charsets.ISO_8859_1).contains(key))
        val others = request.headers.filter { it.first != "xi-api-key" }
        assertTrue("not in any other header", others.none { it.second.contains(key) })
    }

    @Test fun `a key with odd characters never reaches the network`() {
        val server = serve(always { json(goodAnswer) })
        for (bad in listOf("k\nx", "kéy", "a b")) {
            val out = failed(label(engine(server, apiKey = bad)))
            assertEquals(FailureKind.KEY_REJECTED, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery)
        }
        assertEquals(0, server.requestCount)
    }

    // Redirects and resends

    @Test fun `a redirect is never followed, so the key and the recording stay where they went`() {
        val elsewhere = serve(always { json(goodAnswer) })
        val server = serve(always { MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url("/v1/speech-to-text").toString()) })
        val out = failed(label(engine(server)))
        assertEquals(1, server.requestCount); assertEquals("nothing reached the second address", 0, elsewhere.requestCount)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals("the recording was already sent", Delivery.MAYBE_PROCESSED, out.delivery)
        for (code in listOf(301, 302, 303, 308)) {
            val s = serve(always { MockResponse().setResponseCode(code).setHeader("Location", elsewhere.url("/").toString()) })
            assertEquals(Delivery.MAYBE_PROCESSED, failed(label(engine(s))).delivery); assertEquals(1, s.requestCount)
        }
        assertEquals(0, elsewhere.requestCount)
    }

    @Test fun `a server error is sent once and never again`() {
        for (code in listOf(500, 502, 503, 504)) {
            val server = serve(always { MockResponse().setResponseCode(code).setHeader("Retry-After", "0") })
            val out = failed(label(engine(server)))
            assertEquals("code $code", 1, server.requestCount)
            assertEquals(FailureKind.SERVER_ERROR, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
        }
    }

    @Test fun `a connection that drops after the upload is maybe billed and is not retried`() {
        val server = serve(always { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) })
        val out = failed(label(engine(server)))
        assertEquals(1, server.requestCount)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
    }

    @Test fun `a maybe billed failure moves to the next step and is never asked again by the flow`() {
        val server = serve(always { MockResponse().setResponseCode(502) })
        val next = object : SpeakerEngine {
            var calls = 0
            override val caps = SpeakerCaps(EngineNetwork.NONE, null, null, false)
            override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome {
                calls++; return SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 1000)), 1)
            }
        }
        val scribe = SpeakerRouteStep(FlowStep("el", addedAt = 1, id = "k1", model = "scribe_v2"), "ElevenLabs", "scribe_v2", engine(server), "https://x")
        val phone = SpeakerRouteStep(phoneSpeakerStep(), "This phone", SPEAKER_PACK_MODEL_ID, next)
        val route = SpeakerRoute(cloudAllowed = { true }, packReady = { true }, phoneOnly = { false }, stillActive = { true })
        val result = runBlocking { SpeakerFlowExecutor().execute(route, listOf(scribe, phone), audio(), null) }
        assertTrue(result.outcome is SpeakerOutcome.Turns); assertEquals(1, server.requestCount); assertEquals(1, next.calls)
        assertTrue("the screen can say it may have been charged", result.maybeCharged)
    }

    // Failures say fixed sentences

    @Test fun `a refused key, quota and a busy server are classified and never show provider text`() {
        val secret = "PROVIDER-TEXT-9f3"
        val cases = mapOf(401 to FailureKind.KEY_REJECTED, 403 to FailureKind.KEY_REJECTED, 429 to FailureKind.RATE_LIMITED, 413 to FailureKind.TOO_LONG, 422 to FailureKind.BAD_REQUEST)
        for ((code, kind) in cases) {
            val server = serve(always { json("""{"detail":{"message":"$secret"}}""", code) })
            val out = failed(label(engine(server)))
            assertEquals("code $code", kind, out.kind); assertFalse("code $code", out.note.contains(secret)); assertTrue(out.note.isNotBlank())
            if (code != 429) assertEquals(Delivery.NOT_SENT, out.delivery)
        }
    }

    @Test fun `nothing from a transport error text reaches the note`() {
        val server = serve(always { MockResponse() }); server.shutdown()
        val out = failed(label(engine(server)))
        assertEquals(FailureKind.OFFLINE, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery)
        assertFalse(out.note.contains("localhost")); assertFalse(out.note.contains(key))
    }

    // The answer

    @Test fun `a good answer gives words with speakers, times, language and usage`() {
        val server = serve(always { json(goodAnswer) })
        val out = label(engine(server)) as SpeakerOutcome.Words
        assertEquals(listOf("Hello", "there.", "Hi."), out.words.map { it.text })
        assertEquals(listOf("speaker_0", "speaker_0", "speaker_1"), out.words.map { it.speaker })
        assertEquals(listOf(100L, 600L, 1200L), out.words.map { it.startMs }); assertEquals("en", out.language); assertEquals(12_500L, out.usage?.audioMs)
        val built = SpeakerSegments.build(out.words)
        assertEquals(listOf("Hello there.", "Hi."), built.segments.map { it.text }); assertEquals(listOf("A", "B"), built.segments.map { it.key })
    }

    @Test fun `an answer past the 16 MB cap is refused, read as a stream and not kept`() {
        val big = Buffer().writeUtf8("""{"text":"""").also { b -> val chunk = "a".repeat(1_000_000); repeat(17) { b.writeUtf8(chunk) } }.writeUtf8("""","words":[{"text":"x","start":0,"end":1,"speaker_id":"s"}]}""")
        val server = serve(always { MockResponse().setResponseCode(200).setBody(big) })
        val out = failed(label(engine(server)))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery); assertEquals(ScribeSpeakerEngine.NOTE_TOO_LARGE, out.note)
    }

    @Test fun `an answer just under the cap still works`() {
        val body = Buffer().writeUtf8("""{"text":"""").also { b -> val chunk = "a".repeat(1_000_000); repeat(15) { b.writeUtf8(chunk) } }
            .writeUtf8("""","words":[{"text":"x","start":0,"end":1,"speaker_id":"s"}]}""")
        val server = serve(always { MockResponse().setResponseCode(200).setBody(body) })
        assertEquals(listOf("x"), (label(engine(server)) as SpeakerOutcome.Words).words.map { it.text })
    }

    @Test fun `a reply that is not an answer moves on, and a real answer with no words is a final empty one`() {
        for (junk in listOf("not json", "[]", "{\"text\":\"hi\"}", "{\"words\":{}}", "{\"words\":[", "")) {
            val out = failed(label(engine(serve(always { json(junk) }))))
            assertEquals(junk, FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
        }
        val empty = failed(label(engine(serve(always { json("""{"text":"","words":[]}""") }))))
        assertEquals(FailureKind.EMPTY, empty.kind); assertEquals(Delivery.MAYBE_PROCESSED, empty.delivery)
    }

    // Before anything is sent

    @Test fun `a short or a too long meeting is refused before any upload`() {
        val server = serve(always { json(goodAnswer) })
        val e = engine(server)
        assertEquals(FailureKind.EMPTY, failed(label(e, MeetingAudio(999) { })).kind)
        val long = failed(label(e, MeetingAudio(4 * 3600 * 1000L + 1) { })); assertEquals(FailureKind.TOO_LONG, long.kind); assertEquals(Delivery.NOT_SENT, long.delivery)
        assertEquals(0, server.requestCount)
        assertEquals(14_400, e.caps.maxSeconds); assertEquals(EngineNetwork.CLOUD, e.caps.network); assertTrue(e.caps.allInOne); assertEquals(95_000_000L, e.caps.maxBytes)
    }

    @Test fun `an encoder that is missing or an upload past the byte limit fails without sending`() {
        val server = serve(always { json(goodAnswer) })
        val noEncoder = failed(label(engine(server, encoder = MeetingAudioEncoder { error("none") })))
        assertEquals(FailureKind.BAD_REQUEST, noEncoder.kind); assertEquals(Delivery.NOT_SENT, noEncoder.delivery)
        val huge = failed(label(engine(server, maxUpload = 1_000), audio(30)))
        assertEquals(FailureKind.TOO_LONG, huge.kind); assertEquals(0, server.requestCount); assertEquals(Delivery.NOT_SENT, huge.delivery)
    }

    @Test fun `a bad address is a setup failure and sends nothing`() {
        val out = failed(runBlocking { ScribeSpeakerEngine(ServerConfig(baseUrl = "http://api.elevenlabs.io/v1"), key, client, MeetingAudioEncoder(codec)).label(audio(), null, StepDeadline.SINGLE_STEP) })
        assertEquals(FailureKind.BAD_REQUEST, out.kind); assertEquals(Delivery.NOT_SENT, out.delivery)
    }

    @Test fun `the call limits fit a long meeting and the read wait is fifteen minutes`() {
        assertEquals(900_000L, ScribeSpeakerEngine.WAIT_MS); assertEquals(10_000L, ScribeSpeakerEngine.CONNECT_MS)
        assertEquals(16_000_000L, ScribeSpeakerEngine.RESPONSE_CAP)
    }

    // ---- audit fixes ----

    private fun nextPhoneStep(): Pair<SpeakerRouteStep, () -> Int> {
        val next = object : SpeakerEngine {
            var calls = 0
            override val caps = SpeakerCaps(EngineNetwork.NONE, null, null, false)
            override suspend fun label(audio: MeetingAudio, speakers: Int?, deadline: StepDeadline): SpeakerOutcome { calls++; return SpeakerOutcome.Turns(listOf(SpeakerTurn("s0", 0, 1000)), 1) }
        }
        return SpeakerRouteStep(phoneSpeakerStep(), "This phone", SPEAKER_PACK_MODEL_ID, next) to { next.calls }
    }
    private fun route() = SpeakerRoute(cloudAllowed = { true }, packReady = { true }, phoneOnly = { false }, stillActive = { true })

    @Test fun `a busy answer with Retry After is never asked again, because the meeting goes up once`() {
        val server = serve(always { MockResponse().setResponseCode(429).setHeader("Retry-After", "1").setBody("""{"detail":{"status":"too_many_concurrent_requests"}}""") })
        val waits = mutableListOf<Long>()
        val scribe = SpeakerRouteStep(FlowStep("el", addedAt = 1, id = "k1", model = "scribe_v2"), "ElevenLabs", "scribe_v2", engine(server), "https://x")
        val result = runBlocking { SpeakerFlowExecutor({ waits += it }).execute(route(), listOf(scribe), audio(), null) }
        assertEquals("the only step is asked once", 1, server.requestCount)
        assertTrue(waits.isEmpty())
        val out = result.outcome as SpeakerOutcome.Failed
        assertEquals(FailureKind.RATE_LIMITED, out.kind); assertNull(out.retryAfterMs)
    }

    @Test fun `a 202 is a maybe billed failure and is not read as an answer`() {
        val server = serve(always { json(goodAnswer, 202) })
        val out = failed(label(engine(server)))
        assertEquals(1, server.requestCount)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery); assertEquals(ScribeSpeakerEngine.NOTE_UNEXPECTED, out.note)
        for (code in listOf(201, 204, 206)) {
            val s = serve(always { json(goodAnswer, code) })
            assertEquals("code $code", Delivery.MAYBE_PROCESSED, failed(label(engine(s))).delivery); assertEquals(1, s.requestCount)
        }
    }

    @Test fun `a dropped connection is not sent again even when a second route to the server exists`() {
        var first = true
        val server = serve(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (first) { first = false; MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) } else json(goodAnswer)
        })
        // Two routes to the same server: with automatic recovery on, OkHttp would resend the recording over the second one and bill it twice.
        val twoRoutes = client.newBuilder().dns(object : okhttp3.Dns { override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"), java.net.InetAddress.getByName("127.0.0.1")) }).build()
        val out = label(ScribeSpeakerEngine(config(server), key, twoRoutes, MeetingAudioEncoder(codec)))
        assertEquals("the client did not resend", 1, server.requestCount)
        assertEquals(Delivery.MAYBE_PROCESSED, failed(out).delivery)
    }

    @Test fun `a call that times out after the upload is maybe billed, not a user cancel, and the flow moves on`() {
        // The server reads the upload and never answers, so the call limit is what ends the call. It returns as soon as the client closes the socket, so
        // shutdown is clean (a long headers delay would keep its thread asleep and make shutdown wait).
        val server = serve(always { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) })
        // The call limit is the upload time plus waitMs (about 190 ms plus 3 s for this recording) and starts before the interceptor runs. The pause makes
        // the upload finish later than 190 ms, so the call limit (not the read limit, which is waitMs after the upload) is the one that runs out. waitMs is
        // wide so the body always leaves, over a connection and a handshake, long before that limit even on a starved runner: the order "body sent, then
        // time out" does not depend on how fast the machine is. Only a stall of nearly 3 s after the pause could break it.
        val slow = client.newBuilder().addInterceptor(Interceptor { chain -> Thread.sleep(300); chain.proceed(chain.request()) }).build()
        val scribe = ScribeSpeakerEngine(config(server), key, slow, MeetingAudioEncoder(codec), waitMs = 3_000)
        val (phone, phoneCalls) = nextPhoneStep()
        val step = SpeakerRouteStep(FlowStep("el", addedAt = 1, id = "k1", model = "scribe_v2"), "ElevenLabs", "scribe_v2", scribe, "https://x")
        val result = runBlocking { SpeakerFlowExecutor().execute(route(), listOf(step, phone), audio(), null) }
        // takeRequest waits for the server thread to have read the upload; requestCount alone is a plain read that can run ahead of it.
        assertNotNull("the upload reached the server", server.takeRequest(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        assertEquals(1, server.requestCount)
        assertEquals("the flow went on to the next step", 1, phoneCalls())
        assertTrue(result.outcome is SpeakerOutcome.Turns)
        val row = result.trace.first()
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE.name, row.failure); assertTrue("it may have been charged", row.maybePaid)
    }

    @Test fun `only the caller giving up is a cancel`() {
        val e = java.io.IOException("timeout")
        assertEquals(FailureKind.CANCELLED, OpenAiTranscriptionEngine.classifyFailure(e, bodySent = true, cancelled = true).kind)
        val timedOut = OpenAiTranscriptionEngine.classifyFailure(e, bodySent = true, cancelled = false, phoneOnlyCancel = true)
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, timedOut.kind); assertEquals(Delivery.MAYBE_PROCESSED, timedOut.delivery)
        val early = OpenAiTranscriptionEngine.classifyFailure(e, bodySent = false, cancelled = false, phoneOnlyCancel = true)
        assertEquals(FailureKind.OFFLINE, early.kind); assertEquals(Delivery.NOT_SENT, early.delivery)
    }

    private fun upload(server: MockWebServer, read: (okhttp3.Response) -> SpeechOutcome): SpeechOutcome = runBlocking {
        SpeechHttp.execute(client, Request.Builder().url(server.url("/x")).post("hello".toRequestBody()).build(), StepDeadline(5_000, 10_000), read = read)
    }

    @Test fun `a reader that throws becomes a maybe billed failure instead of crashing OkHttp's thread`() {
        val server = serve(always { json("{}") })
        for (boom in listOf<() -> Nothing>({ throw IllegalStateException("x") }, { throw ArrayIndexOutOfBoundsException() }, { throw OutOfMemoryError() })) {
            val out = upload(server) { boom() } as SpeechOutcome.Failed
            assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
        }
    }

    @Test fun `many spacing entries between two words are joined in linear time`() {
        val entries = StringBuilder("""{"words":[{"text":"a","start":0,"end":0.1,"type":"word"},""")
        repeat(300_000) { entries.append("""{"text":" ","start":0.1,"end":0.1,"type":"spacing"},""") }
        entries.append("""{"text":"b","start":0.2,"end":0.3,"type":"word"}]}""")
        val input = entries.toString()
        val (parsed, ms) = cpuMillisOf { ScribeAnswer.parse(input.byteInputStream(), 10_000) }
        assertTrue("took $ms ms of CPU", ms < 3_000)
        assertEquals(listOf("a", "b"), parsed.words!!.map { it.text }); assertEquals(" ", parsed.words[1].gapBefore)
    }

    @Test fun `spacing text of any length is one space and none is no space`() {
        val answer = """{"words":[{"text":"a","start":0,"end":0.1,"type":"word"},{"text":"   ","start":0.1,"end":0.1,"type":"spacing"},{"text":"b","start":0.2,"end":0.3,"type":"word"},
            {"text":"c","start":0.3,"end":0.4,"type":"word"}]}"""
        assertEquals(listOf(null, " ", ""), ScribeAnswer.parse(answer.byteInputStream(), 10_000).words!!.map { it.gapBefore })
    }

    private fun nested(depth: Int) = """{"extra":""" + "[".repeat(depth) + "]".repeat(depth) + ""","words":[{"text":"x","start":0,"end":1,"speaker_id":"s"}]}"""

    @Test fun `an answer nested deeper than 32 is refused and one inside the limit is read`() {
        assertEquals(listOf("x"), ScribeAnswer.parse(nested(30).byteInputStream(), 10_000).words!!.map { it.text })
        assertTrue(ScribeAnswer.parse(nested(32).byteInputStream(), 10_000).invalid)
        assertTrue(ScribeAnswer.parse(nested(100_000).byteInputStream(), 10_000).invalid)
        val out = failed(label(engine(serve(always { json(nested(5_000)) }))))
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, out.kind); assertEquals(Delivery.MAYBE_PROCESSED, out.delivery)
    }

    @Test fun `brackets and quotes inside strings do not count as nesting`() {
        // An escaped quote inside a string must not end the string: the braces after it are still text.
        val answer = """{"note":"${"[".repeat(5_000)}","x":"\"${"{".repeat(5_000)}","words":[{"text":"[[[[","start":0,"end":1,"speaker_id":"s"}]}"""
        assertFalse(ScribeAnswer.parse(answer.byteInputStream(), 10_000).invalid)
    }

    @Test fun `hidden separators and direction marks are removed from words`() {
        val answer = """{"words":[{"text":"he\u200Bl\u200Elo\u2028","start":0,"end":1,"speaker_id":"a"},{"text":"\uFEFFwor\u061Cld\u2029","start":1,"end":2,"speaker_id":"a"},
            {"text":"\u200B\u200F","start":2,"end":3,"speaker_id":"a"}]}"""
        assertEquals(listOf("hello", "world"), ScribeAnswer.parse(answer.byteInputStream(), 10_000).words!!.map { it.text })
    }

    @Test fun `cancelling the pass stops the encode between segments and sends nothing`() {
        val server = serve(always { json(goodAnswer) })
        var tried = 0
        lateinit var job: Job
        val feed = MeetingAudio(12_000) { out -> repeat(20) { tried++; if (tried == 2) job.cancel(); out.write(ByteArray(20_000)) } }
        runBlocking {
            job = async { runCatching { engine(server).label(feed, null, StepDeadline.SINGLE_STEP) } }
            job.join()
        }
        assertTrue("stopped after the cancelled segment, not after all 20: $tried", tried <= 3)
        assertEquals(0, server.requestCount)
    }
}
