package dev.sudharsana.babbleflow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * A server name with two addresses of which one works. The speech client must still reach it after a broken request, and must never send a
 * body twice. The addresses come from a fixed [Dns], so the machine's hosts file plays no part: the server listens on 127.0.0.1 only and
 * nothing listens on 127.0.0.2 or 127.0.0.3.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechOtherAddressTest {
    private val live = address(1)
    private val dead = address(2)
    private val otherDead = address(3)
    private val server = MockWebServer()
    private val request = SpeechRequest(ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }, setOf("en"), emptyList())
    private val quick = StepDeadline(connectMs = 2_000, callMs = 10_000)

    private fun address(last: Int) = InetAddress.getByAddress("speech.local", byteArrayOf(127, 0, 0, last.toByte()))

    @Before fun start() = server.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)

    @After fun stop() = server.shutdown()

    private fun client(vararg addresses: InetAddress): OkHttpClient {
        val fixed = object : Dns {
            override fun lookup(hostname: String) = addresses.toList()
        }
        return SpeechHttp.SHARED_CLIENT.newBuilder().dns(fixed).build()
    }

    private fun engine(client: OkHttpClient) = OpenAiTranscriptionEngine(
        ServerConfig("http://speech.local:${server.port}/v1", "whisper-large-v3", "auto", true, true, true), "k", client = client,
    )

    private fun send(client: OkHttpClient, what: SpeechRequest = request) = runBlocking { engine(client).transcribe(what, quick) }

    private fun answer() = MockResponse().setBody("""{"text":"hello"}""")

    private fun cutOff(policy: SocketPolicy) = MockResponse().setSocketPolicy(policy)

    private fun assertText(out: SpeechOutcome) = assertEquals(out.toString(), "hello", (out as? SpeechOutcome.Text)?.text)

    private fun assertFailed(out: SpeechOutcome, kind: FailureKind, delivery: Delivery) {
        val failed = out as SpeechOutcome.Failed
        assertEquals(failed.note, kind, failed.kind)
        assertEquals(failed.note, delivery, failed.delivery)
    }

    private fun cutOffThenSucceed(client: OkHttpClient) {
        server.enqueue(cutOff(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(answer())
        assertFailed(send(client), FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED)
        assertEquals("the cut off upload arrived once", 1, server.requestCount)
        assertText(send(client))
        assertEquals(2, server.requestCount)
    }

    @Test fun `after a request cut off before the answer the next one works, the working address listed first`() =
        cutOffThenSucceed(client(live, dead))

    @Test fun `after a request cut off before the answer the next one works, the dead address listed first`() =
        cutOffThenSucceed(client(dead, live))

    private fun cancelThenSucceed(client: OkHttpClient) {
        server.enqueue(cutOff(SocketPolicy.NO_RESPONSE))
        server.enqueue(answer())
        runBlocking {
            val first = async(Dispatchers.IO) { engine(client).transcribe(request, quick) }
            assertNotNull("the upload reached the server", server.takeRequest(10, TimeUnit.SECONDS))
            first.cancelAndJoin()
        }
        // OkHttp records the broken address on its own thread; wait until that call is over.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (client.dispatcher.runningCallsCount() > 0 && System.nanoTime() < until) Thread.sleep(5)
        assertText(send(client))
        assertEquals(2, server.requestCount)
    }

    @Test fun `after a cancelled request the next one works, the working address listed first`() = cancelThenSucceed(client(live, dead))

    @Test fun `after a cancelled request the next one works, the dead address listed first`() = cancelThenSucceed(client(dead, live))

    // The working address is listed twice in these two, so OkHttp has another route left and a body that could be sent again would arrive twice.
    private fun receivedOnce(policy: SocketPolicy, what: SpeechRequest): SpeechOutcome {
        server.enqueue(cutOff(policy))
        server.enqueue(answer())
        val out = send(client(live, live), what)
        assertEquals(out.toString(), 1, server.requestCount)
        return out
    }

    @Test fun `an upload cut off while the body arrives is received once`() {
        val large = SpeechRequest(ByteArray(8_000_000) { if (it % 2 == 0) 0 else 8 }, setOf("en"), emptyList())
        val out = receivedOnce(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY, large)
        assertEquals(out.toString(), true, out is SpeechOutcome.Failed)
    }

    @Test fun `an upload cut off after the body is received once and may have been processed`() =
        assertFailed(receivedOnce(SocketPolicy.DISCONNECT_AFTER_REQUEST, request), FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED)

    @Test fun `a reused connection that breaks does not send the upload again`() {
        server.enqueue(answer())
        server.enqueue(cutOff(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(answer())
        val client = client(live, dead)
        assertText(send(client))
        assertFailed(send(client), FailureKind.DEADLINE_OR_BAD_RESPONSE, Delivery.MAYBE_PROCESSED)
        assertEquals(2, server.requestCount)
        server.takeRequest()
        assertEquals("the second upload went out on the pooled connection", 1, server.takeRequest().sequenceNumber)
    }

    private fun notSentAgain(status: Int) {
        server.enqueue(MockResponse().setResponseCode(status).addHeader("Retry-After", "0"))
        server.enqueue(answer())
        val out = send(client(live, dead))
        assertEquals(out.toString(), status, (out as SpeechOutcome.Failed).status)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a 408 with Retry-After 0 is not sent again`() = notSentAgain(408)

    @Test fun `a 503 with Retry-After 0 is not sent again`() = notSentAgain(503)

    @Test fun `two dead addresses are offline and nothing was sent`() {
        assertFailed(send(client(dead, otherDead)), FailureKind.OFFLINE, Delivery.NOT_SENT)
        assertEquals(0, server.requestCount)
    }

    @Test fun `Phone and my server only also reaches the second address`() {
        server.enqueue(answer())
        val fixed = object : Dns {
            override fun lookup(hostname: String) = listOf(dead, live)
        }
        val strict = OpenAiTranscriptionEngine(
            ServerConfig("http://speech.local:${server.port}/v1", "whisper-large-v3", "auto", true, true, true), "k",
            network = EngineNetwork.PRIVATE, verifyPrivate = true, dns = fixed,
        )
        assertText(runBlocking { strict.transcribe(request.privateOnly(), quick) })
        assertEquals(1, server.requestCount)
    }
}
