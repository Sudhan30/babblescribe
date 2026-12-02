package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Word times over HTTP (ADR-011 M3a): what is sent, what is read, the one plain retry, and that dictation is untouched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimedSpeechHttpTest {
    private val pcm = ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }
    private fun request(times: Boolean = false) = SpeechRequest(pcm, setOf("en"), listOf("BabbleScribe"), wantTimes = times)
    private fun config(server: MockWebServer, model: String = "whisper-large-v3") = ServerConfig(server.url("/v1").toString(), model, "auto", true, true, true)
    private fun engine(server: MockWebServer, model: String = "whisper-large-v3") = OpenAiTranscriptionEngine(config(server, model), "secret-key")
    private val verbose = """{"language":"english","text":"Hello there.","words":[{"word":"Hello","start":0.0,"end":0.4},{"word":"there","start":0.5,"end":0.9}],"segments":[{"text":"Hello there.","start":0.0,"end":0.9}]}"""
    private val formatError = """{"error":{"message":"response_format 'verbose_json' is not supported by this model","type":"invalid_request_error"}}"""
    private fun body(r: RecordedRequest) = r.body.readUtf8()
    private fun partNames(text: String) = Regex("(?<![a-z])name=\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()

    // ---- dictation is unchanged ----
    @Test fun `a request that does not ask for times goes out exactly as before`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"hello"}""")); server.start()
            runBlocking { engine(server).transcribe(request(), StepDeadline.SINGLE_STEP) }
            val sent = server.takeRequest(); val text = body(sent)
            assertEquals(listOf("model", "file", "language", "prompt"), partNames(text))
            assertFalse(text.contains("response_format")); assertFalse(text.contains("timestamp_granularities")); assertFalse(text.contains("verbose_json"))
        }
    }
    @Test fun `a plain answer to a dictation request carries no times, even when the body has them`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(verbose)); server.start()
            val out = runBlocking { engine(server).transcribe(request(), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertNull(out.words); assertNull(out.segments); assertEquals("Hello there.", out.text)
        }
    }
    @Test fun `a request for times to a model off the list is the plain request`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}""")); server.start()
            val out = runBlocking { engine(server, "gpt-4o-transcribe").transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertFalse(body(server.takeRequest()).contains("verbose_json")); assertNull(out.words)
        }
    }

    // ---- reading times ----
    @Test fun `an allowlisted model is asked for times and the answer carries them`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(verbose)); server.start()
            val out = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            val text = body(server.takeRequest())
            assertTrue(text.contains("verbose_json")); assertEquals(2, Regex("timestamp_granularities\\[\\]").findAll(text).count())
            assertEquals(listOf(TimedWord("Hello", 0, 400), TimedWord("there", 500, 900)), out.words); assertEquals(listOf(TimedSegment("Hello there.", 0, 900)), out.segments)
            assertEquals("en", out.language)
        }
    }
    @Test fun `Scribe is asked for word timestamps and the words come back`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"language_code":"eng","text":"Hi","words":[{"text":"Hi","start":0.0,"end":0.2,"type":"word"},{"text":" ","start":0.2,"end":0.3,"type":"spacing"}]}"""))
            server.start()
            val e = ElevenLabsSpeechEngine(ServerConfig(server.url("/v1").toString(), "scribe_v2", "auto", true, true, true), "key")
            val out = runBlocking { e.transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertTrue(body(server.takeRequest()).contains("timestamps_granularity")); assertEquals(listOf(TimedWord("Hi", 0, 200)), out.words)
        }
    }
    @Test fun `Scribe dictation sends no timestamp field and reads as before`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"language_code":"eng","text":"Hi","words":[{"text":"Hi","start":0.0,"end":0.2,"type":"word"}]}""")); server.start()
            val e = ElevenLabsSpeechEngine(ServerConfig(server.url("/v1").toString(), "scribe_v2", "auto", true, true, true), "key")
            val out = runBlocking { e.transcribe(request(), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertFalse(body(server.takeRequest()).contains("timestamps_granularity")); assertNull(out.words)
        }
    }
    @Test fun `a timed answer that is not JSON fails like a plain one`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("<html>")); server.start()
            val f = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, f.kind); assertEquals(Delivery.MAYBE_PROCESSED, f.delivery)
        }
    }
    @Test fun `a blank timed text is EMPTY`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":" ","words":[]}""")); server.start()
            assertEquals(FailureKind.EMPTY, (runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed).kind)
        }
    }

    @Test fun `a time far past the chunk is dropped and the other times survive`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"t","words":[{"word":"a","start":0.1,"end":0.4},{"word":"bogus","start":4000,"end":4001}]}""")); server.start()
            val out = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text   // a 1 s chunk
            assertEquals(listOf(TimedWord("a", 100, 400)), out.words)
        }
    }

    // ---- the response cap ----
    @Test fun `an answer over the 2 MB cap is refused, with or without times`() {
        val padding = "x".repeat(SpeechHttp.RESPONSE_CAP.toInt())
        for (times in listOf(false, true)) MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"hi","pad":"$padding"}""")); server.start()
            val f = runBlocking { engine(server).transcribe(request(times), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(SpeechHttp.TOO_LARGE, f.note); assertEquals(Delivery.MAYBE_PROCESSED, f.delivery)
        }
    }
    @Test fun `a dense answer well under the cap is read in full`() {
        val words = (0 until 5_000).joinToString(",") { """{"word":"w$it","start":${it * 0.006},"end":${it * 0.006 + 0.004}}""" }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"dense","words":[$words]}""")); server.start()
            val thirtySeconds = SpeechRequest(ByteArray(960_000) { if (it % 2 == 0) 0 else 8 }, setOf("en"), emptyList(), wantTimes = true)
            val out = runBlocking { engine(server).transcribe(thirtySeconds, StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertEquals(5_000, out.words!!.size)
        }
    }

    // ---- the one plain retry ----
    @Test fun `a 400 that names the format repeats the part once as plain JSON and is not billed`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.enqueue(MockResponse().setBody("""{"text":"plain text"}""")); server.start()
            val out = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertEquals("plain text", out.text); assertNull(out.words); assertEquals(2, server.requestCount)
            assertTrue(body(server.takeRequest()).contains("verbose_json")); assertFalse(body(server.takeRequest()).contains("verbose_json"))
        }
    }
    @Test fun `after that the model is asked for times no more in this pass`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.enqueue(MockResponse().setBody("""{"text":"one"}""")); server.enqueue(MockResponse().setBody("""{"text":"two"}"""))
            server.start()
            val e = engine(server)
            runBlocking { e.transcribe(request(times = true), StepDeadline.SINGLE_STEP); e.transcribe(request(times = true), StepDeadline.SINGLE_STEP) }
            assertEquals(3, server.requestCount); server.takeRequest(); server.takeRequest()
            assertFalse("the second part goes out plain at once", body(server.takeRequest()).contains("verbose_json"))
        }
    }
    @Test fun `the learned flag belongs to the engine and model, so another step still asks`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.enqueue(MockResponse().setBody("""{"text":"a"}""")); server.enqueue(MockResponse().setBody(verbose))
            server.start()
            runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) }
            val out = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text
            assertNotNull("a new engine (a new pass) asks again", out.words)
        }
    }
    @Test fun `a second 400 is the answer, with no third request`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad file"}}"""))
            server.start()
            val f = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(2, server.requestCount); assertEquals(400, f.status); assertFalse(f.formatRefused)
        }
    }
    @Test fun `a 400 about something else is not retried and turns nothing off`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"the file is too short"}}""")); server.enqueue(MockResponse().setBody(verbose))
            server.start()
            val e = engine(server)
            val f = runBlocking { e.transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(1, server.requestCount); assertEquals(Delivery.NOT_SENT, f.delivery); assertFalse(f.formatRefused)
            assertNotNull("still asks next time", (runBlocking { e.transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Text).words)
        }
    }
    @Test fun `only a 400 counts, and only when times were asked for`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody(formatError)); server.start()
            val f = runBlocking { engine(server).transcribe(request(times = true), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals(1, server.requestCount); assertFalse(f.formatRefused)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.start()
            val f = runBlocking { engine(server).transcribe(request(), StepDeadline.SINGLE_STEP) } as SpeechOutcome.Failed
            assertEquals("a dictation request never retries", 1, server.requestCount); assertFalse(f.formatRefused)
        }
    }

    // ---- usage: the retry is one call for the step and chunk ----
    private class Sink : UsageSink {
        val rows = mutableListOf<UsageCall>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) {}
    }
    @Test fun `through the flow the retry is one usage row for the same step and chunk`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(formatError)); server.enqueue(MockResponse().setBody("""{"text":"one"}""")); server.enqueue(MockResponse().setBody(verbose))
            server.start()
            val engine = engine(server)
            val step = RouteStep(FlowStep("conn-1", true, false, null, addedAt = 1), "conn-1", "whisper-large-v3", engine, usage = UsageIdentity("conn-1", "openai_compatible", RouteType.CLOUD, "Groq"))
            val route = StudioRoute(false, "m", "p", steps = listOf(step), run = FlowRun(), cloudAllowed = true, onEmpty = OnEmpty.STOP)
            val sink = Sink(); val executor = FlowExecutor(sink, { null }) {}
            runBlocking {
                executor.execute(route, route.steps, route.run!!, request(times = true), 1)
                executor.execute(route, route.steps, route.run!!, request(times = true), 2)
            }
            assertEquals("two requests for chunk 1, one for chunk 2", 3, server.requestCount)
            assertEquals(2, sink.rows.size); assertEquals(listOf("conn-1", "conn-1"), sink.rows.map { it.connectionId }); assertEquals(listOf("ok", "ok"), sink.rows.map { it.status })
            assertEquals(1, route.run!!.trace().size)   // chunks 1 and 2 merge into one row of the trace: same step, same outcome
            assertEquals(1, route.run!!.trace()[0].chunkFrom); assertEquals(2, route.run!!.trace()[0].chunkTo)
        }
    }
}
