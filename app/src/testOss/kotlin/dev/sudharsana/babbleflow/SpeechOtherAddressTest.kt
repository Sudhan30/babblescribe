package dev.sudharsana.babbleflow

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory

/**
 * A server name with two addresses of which one works. The speech client must still reach it after a broken request, and must never send a
 * body twice, and must not spend a whole step on addresses that never answer. The addresses come from a fixed [Dns] and the sockets from
 * [Network], so neither the machine's hosts file nor what it does with other loopback addresses plays a part.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechOtherAddressTest {
    private val live = address(1)
    private val dead = address(2)
    private val otherDead = address(3)
    private val silent = (4..11).map(::address)
    private val server = MockWebServer()
    private val network = Network()

    /**
     * Only 127.0.0.1 really connects. 127.0.0.2 and 127.0.0.3 refuse at once. The addresses from 127.0.0.4 up never answer: they time out after
     * the connect timeout they are given, or never when [timesOut] is false.
     */
    private class Network : SocketFactory() {
        val attempts = AtomicInteger()
        var timesOut = true

        /** How long the first close of a socket takes. */
        @Volatile var slowCloseMs = 0L

        override fun createSocket(): Socket = object : Socket() {
            private val closed = CountDownLatch(1)
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                attempts.incrementAndGet()
                val last = (endpoint as InetSocketAddress).address.address.last().toInt()
                if (last == 1) return super.connect(endpoint, timeout)
                if (last < 4) throw ConnectException("Connection refused")
                if (closed.await(if (timesOut) timeout.toLong() else 60_000L, TimeUnit.MILLISECONDS)) throw SocketException("Socket closed")
                throw SocketTimeoutException("connect timed out")
            }

            override fun close() {
                val wait = slowCloseMs.also { slowCloseMs = 0 }
                if (wait > 0) Thread.sleep(wait)
                closed.countDown()
                super.close()
            }
        }.apply { sendBufferSize = 64 * 1024 }

        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
    }
    private val request = SpeechRequest(ByteArray(32_000) { if (it % 2 == 0) 0 else 8 }, setOf("en"), emptyList())
    private val quick = StepDeadline(connectMs = 2_000, callMs = 10_000)

    private fun address(last: Int) = InetAddress.getByAddress("speech.local", byteArrayOf(127, 0, 0, last.toByte()))

    @Before fun start() = server.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)

    @After fun stop() {
        server.shutdown()
        PhoneOnly.reset()
        bindPhoneOnlyOff()
    }

    private fun client(vararg addresses: InetAddress): OkHttpClient {
        val fixed = object : Dns {
            override fun lookup(hostname: String) = addresses.toList()
        }
        return SpeechHttp.SHARED_CLIENT.newBuilder().dns(fixed).socketFactory(network).build()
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
        val large = SpeechRequest(ByteArray(16_000_000) { if (it % 2 == 0) 0 else 8 }, setOf("en"), emptyList())
        // The body did not all leave the phone, so it counts as not sent: the server cannot act on half an upload.
        assertFailed(receivedOnce(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY, large), FailureKind.OFFLINE, Delivery.NOT_SENT)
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
            client = SpeechHttp.SHARED_CLIENT.newBuilder().socketFactory(network).build(), network = EngineNetwork.PRIVATE, verifyPrivate = true, dns = fixed,
        )
        assertText(runBlocking { strict.transcribe(request.privateOnly(), quick) })
        assertEquals(1, server.requestCount)
    }

    /** The real engine under a short deadline, as one step of a flow. */
    private inner class Quick(private val client: OkHttpClient, private val connectMs: Long) : SpeechEngine {
        override val caps = engine(client).caps
        override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline) =
            engine(client).transcribe(req, StepDeadline(connectMs = connectMs, callMs = 30_000))
    }

    private fun flow(vararg engines: SpeechEngine): SpeechOutcome {
        val steps = engines.mapIndexed { i, e -> RouteStep(FlowStep("$i", addedAt = 1), "$i", "m", e) }
        val route = StudioRoute(false, "m", "p", steps = steps, run = FlowRun(), privateTake = false, cloudAllowed = true, onEmpty = OnEmpty.STOP)
        return runBlocking { FlowExecutor().execute(route, steps, route.run!!, request, 1) }
    }

    /** Eight silent addresses at [CONNECT] each would take eight times that; the limit is twice. */
    private fun assertGaveUpEarly(run: () -> Unit) {
        val start = System.nanoTime()
        run()
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertEquals("took $ms ms after ${network.attempts.get()} attempts", true, network.attempts.get() in 2..3 && ms < 5 * CONNECT)
    }

    @Test fun `many silent addresses with one step stop at twice the connect timeout`() = assertGaveUpEarly {
        val out = flow(Quick(client(*silent.toTypedArray()), CONNECT)) as SpeechOutcome.Failed
        assertFailed(out, FailureKind.OFFLINE, Delivery.NOT_SENT)
        assertEquals("connect timed out", out.note)
    }

    @Test fun `many silent addresses with a later step leave the take to that step`() = assertGaveUpEarly {
        val next = FakeEngine()
        val out = flow(Quick(client(*silent.toTypedArray()), CONNECT), next)
        assertEquals(out.toString(), "ok", (out as? SpeechOutcome.Text)?.text)
        assertEquals(1, next.calls)
    }

    @Test fun `one silent address listed first leaves time for the second`() {
        server.enqueue(answer())
        assertText(runBlocking { engine(client(silent.first(), live)).transcribe(request, StepDeadline(connectMs = CONNECT, callMs = 30_000)) })
    }

    @Test fun `a connection that is never ready ends at the limit as unreachable`() {
        network.timesOut = false
        val start = System.nanoTime()
        val out = runBlocking { engine(client(silent.first())).transcribe(request, StepDeadline(connectMs = 300, callMs = 30_000)) } as SpeechOutcome.Failed
        assertEquals(true, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 10_000)
        assertFailed(out, FailureKind.OFFLINE, Delivery.NOT_SENT)
        assertEquals("Connection failed", out.note)
    }

    @Test fun `an answer slower than the connect limit still arrives, on a new and on a reused connection`() {
        repeat(2) { server.enqueue(answer().setHeadersDelay(1_500, TimeUnit.MILLISECONDS)) }
        val client = client(live)
        repeat(2) { assertText(runBlocking { engine(client).transcribe(request, StepDeadline(connectMs = 300, callMs = 30_000)) }) }
        server.takeRequest()
        assertEquals("the second went out on the pooled connection", 1, server.takeRequest().sequenceNumber)
    }

    /** A server side TLS factory that waits before it takes up the handshake on a connection it has already accepted. */
    private class SlowTls(private val real: SSLSocketFactory, private val delayMs: Long) : SSLSocketFactory() {
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
            Thread.sleep(delayMs)
            return real.createSocket(s, host, port, autoClose)
        }

        override fun getDefaultCipherSuites(): Array<String> = real.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = throw UnsupportedOperationException()
    }

    @Test fun `a TLS handshake slower than the connect limit still succeeds`() {
        val held = HeldCertificate.Builder().addSubjectAlternativeName("speech.local").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        server.useHttps(SlowTls(serverTls.sslSocketFactory(), 1_200), false)
        server.enqueue(answer())
        val client = client(live).newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
        val engine = OpenAiTranscriptionEngine(ServerConfig("https://speech.local:${server.port}/v1", "whisper-large-v3", "auto", true, true, true), "k", client = client)
        assertText(runBlocking { engine.transcribe(request, StepDeadline(connectMs = 300, callMs = 30_000)) })
    }

    @Test fun `On this phone only turned on while connecting keeps its own message when the connect limit passes meanwhile`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        network.timesOut = false
        network.slowCloseMs = 2_000 // the limit of 1.5 s passes while Phone only is still closing the socket
        val out = runBlocking {
            val call = async(Dispatchers.IO) { engine(client(silent.first())).transcribe(request, StepDeadline(connectMs = 750, callMs = 30_000)) }
            while (network.attempts.get() == 0) delay(5)
            PhoneOnly.set(context, true)
            call.await()
        } as SpeechOutcome.Failed
        assertEquals(PhoneOnly.REFUSED, out.note)
        assertFailed(out, FailureKind.OFFLINE, Delivery.NOT_SENT)
    }

    private companion object {
        const val CONNECT = 1_000L
    }
}
