package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One speech step has one time limit. When Google refuses the thinking setting and the engine asks again, the second call gets only what is
 * left of that limit. Time is controlled: a fake clock the first answer moves forward, and the limits OkHttp was given are read off the
 * request, so nothing here sleeps to measure a time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeminiSecondTryTimeTest {
    private val model = "gemini-3.5-flash-lite"
    private val ok = """{"candidates":[{"content":{"parts":[{"text":"hello"}]},"finishReason":"STOP"}]}"""
    private val thinking400 = """{"error":{"code":400,"message":"Thinking level minimal is not supported for this model","status":"INVALID_ARGUMENT"}}"""

    private class Limits(val connectMs: Int, val readMs: Int, val callMs: Int)

    private val clock = AtomicLong(1_000_000)
    private val limits = CopyOnWriteArrayList<Limits>()

    @Before fun on() { GeminiSpeechEngine.loopbackForTests = true; GeminiSpeechEngine.forgetRefusedThinking() }
    @After fun off() { GeminiSpeechEngine.loopbackForTests = false; GeminiSpeechEngine.forgetRefusedThinking() }

    /** Records the limits of each call and moves the fake clock forward by [firstTakesMs] once the first answer is back. */
    private fun call(server: MockWebServer, deadline: StepDeadline, firstTakesMs: Long): SpeechOutcome {
        val seen = AtomicInteger(0)
        val client = SpeechHttp.SHARED_CLIENT.newBuilder().addInterceptor(Interceptor { chain ->
            limits += Limits(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), (chain.call().timeout().timeoutNanos() / 1_000_000).toInt())
            val response = chain.proceed(chain.request())
            if (seen.incrementAndGet() == 1) clock.addAndGet(firstTakesMs)
            response
        }).build()
        val engine = GeminiSpeechEngine(ServerConfig(server.url("/v1beta").toString(), model, "auto", true, true), "AIzaSy-time-secret", client) { clock.get() }
        val pcm = ByteArray(3200) { if (it % 2 == 0) 0 else 8 }
        return runBlocking { engine.transcribe(SpeechRequest(pcm, emptySet(), emptyList()), deadline) }
    }

    @Test fun `the second call gets the original limit minus the time the first one used`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(thinking400)); server.enqueue(MockResponse().setBody(ok)); server.start()
            val out = call(server, StepDeadline(connectMs = 5_000, callMs = 60_000), firstTakesMs = 40_000)
            assertEquals("hello", (out as SpeechOutcome.Text).text)
            assertEquals(2, limits.size)
            assertEquals(60_000, limits[0].callMs); assertEquals(5_000, limits[0].connectMs)
            assertEquals(20_000, limits[1].callMs)
            assertEquals(20_000, limits[1].readMs)
            assertEquals(5_000, limits[1].connectMs)
        }
    }

    @Test fun `a first answer that was quick leaves the second call nearly the whole limit`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(thinking400)); server.enqueue(MockResponse().setBody(ok)); server.start()
            call(server, StepDeadline.SINGLE_STEP, firstTakesMs = 0)
            assertEquals(StepDeadline.SINGLE_STEP.callMs, limits[1].callMs.toLong())
            assertEquals(StepDeadline.SINGLE_STEP.connectMs, limits[1].connectMs.toLong())
        }
    }

    @Test fun `with exactly the connect time left the second call still goes and connects within what is left`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(thinking400)); server.enqueue(MockResponse().setBody(ok)); server.start()
            val out = call(server, StepDeadline(connectMs = 5_000, callMs = 60_000), firstTakesMs = 55_000)
            assertTrue(out is SpeechOutcome.Text)
            assertEquals(5_000, limits[1].callMs); assertEquals(5_000, limits[1].connectMs)
        }
    }

    @Test fun `with less left than the connect time no second call is sent and the first failure stands`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(thinking400)); server.enqueue(MockResponse().setBody(ok)); server.start()
            val out = call(server, StepDeadline(connectMs = 5_000, callMs = 60_000), firstTakesMs = 55_001) as SpeechOutcome.Failed
            assertEquals(1, server.requestCount); assertEquals(1, limits.size)
            assertEquals(400, out.status); assertEquals(FailureKind.BAD_REQUEST, out.kind)
            // The model is still remembered, so the next take skips the setting from the start.
            limits.clear(); server.enqueue(MockResponse().setBody(ok))
            assertTrue(call(server, StepDeadline.SINGLE_STEP, firstTakesMs = 0) is SpeechOutcome.Text)
            assertEquals(1, limits.size); assertEquals(2, server.requestCount)
        }
    }

    @Test fun `a second call that cannot finish in the time left fails as a timeout does`() {
        // 200 ms are left for the second call, and the server answers it after 3 s.
        val short = StepDeadline(connectMs = 100, callMs = 60_000)
        val retried = MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(thinking400))
            server.enqueue(MockResponse().setBody(ok).setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS)); server.start()
            call(server, short, firstTakesMs = 59_800) as SpeechOutcome.Failed
        }
        assertEquals(200, limits[1].callMs)
        // The same step with no thinking refusal and the same 200 ms limit on a slow answer is the failure the person would have had.
        GeminiSpeechEngine.forgetRefusedThinking(); limits.clear()
        val plain = MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(ok).setHeadersDelay(3, java.util.concurrent.TimeUnit.SECONDS)); server.start()
            call(server, StepDeadline(connectMs = 100, callMs = 200), firstTakesMs = 0) as SpeechOutcome.Failed
        }
        assertEquals(FailureKind.DEADLINE_OR_BAD_RESPONSE, retried.kind)
        assertEquals(plain.kind, retried.kind); assertEquals(plain.delivery, retried.delivery); assertEquals(plain.status, retried.status)
    }
}
