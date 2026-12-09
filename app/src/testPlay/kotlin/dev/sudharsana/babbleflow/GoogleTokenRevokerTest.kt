package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class GoogleTokenRevokerTest {
    private val server = MockWebServer()
    private val elsewhere = MockWebServer()
    private lateinit var revoker: GoogleTokenRevoker
    private lateinit var tls: Pair<javax.net.ssl.SSLSocketFactory, javax.net.ssl.X509TrustManager>

    @Before fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val certificates = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(cert.certificate).build()
        server.useHttps(certificates.sslSocketFactory(), false); server.start()
        elsewhere.useHttps(certificates.sslSocketFactory(), false); elsewhere.start()
        tls = certificates.sslSocketFactory() to certificates.trustManager
        revoker = GoogleTokenRevoker(server.url("/revoke"), tls, 15_000)
    }
    @After fun stop() { runCatching { server.shutdown() }; runCatching { elsewhere.shutdown() } }

    @Test fun `the token goes in the body of one POST and nothing else`() {
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(runBlocking { revoker.revoke("ya29.secret-token") })
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", request.method); assertEquals("/revoke", request.requestUrl!!.encodedPath)
        assertEquals("token=ya29.secret-token", request.body.readUtf8())
        assertNull("the token is not in the address", request.requestUrl!!.query)
        assertNull(request.getHeader("Authorization")); assertNull(request.getHeader("Cookie"))
        assertEquals("the shared User-Agent, not OkHttp's with its version", USER_AGENT, request.getHeader("User-Agent"))
    }
    @Test fun `200 and 400 mean the grant is gone, anything else means it may not be`() {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_token"}"""))
        assertTrue(runBlocking { revoker.revoke("t") })
        for (code in listOf(401, 403, 429, 500, 503)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertFalse("$code", runBlocking { revoker.revoke("t") })
        }
    }
    @Test fun `a redirect is not followed`() {
        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url("/x").toString()))
        assertFalse(runBlocking { revoker.revoke("t") })
        assertEquals(0, elsewhere.requestCount)
    }
    @Test fun `a dropped connection is a failure not a crash`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFalse(runBlocking { revoker.revoke("t") })
    }
    @Test fun `a server that never answers stops at the limit`() {
        val quick = GoogleTokenRevoker(server.url("/revoke"), tls, 400)
        server.enqueue(MockResponse().setHeadersDelay(10, TimeUnit.SECONDS))
        val started = System.nanoTime()
        assertFalse(runBlocking { quick.revoke("t") })
        // The limit is 400 ms; a call that ignored it would wait out the 10 s delay. A starved runner only needs to stay well under that.
        assertTrue("stopped at the limit, not after 10 s", System.nanoTime() - started < 8_000_000_000L)
    }
    @Test fun `the production limit is 15 seconds`() {
        assertEquals(15_000L, GoogleTokenRevoker.TIMEOUT_MS)
    }
    @Test fun `the production endpoint is the one Google host`() {
        assertEquals("https://oauth2.googleapis.com/revoke", GoogleTokenRevoker.ENDPOINT)
    }
}
