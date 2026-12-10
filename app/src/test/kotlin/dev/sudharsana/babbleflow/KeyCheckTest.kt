package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * The key check against a local TLS server per preset (guided connect, PR 1): each status the design names, the key only in the provider's header,
 * no redirect, no request under On this phone only, and no request to a host that is not the provider's. No request leaves the machine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeyCheckTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = "k-SECRET-0123456789abcdef"
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    /** The same trust and timeout with none of the app's gates, so a test can prove the check's own PhoneOnly guard and not the client's interceptor. */
    private lateinit var bareClient: OkHttpClient
    private val seen = mutableListOf<RecordedRequest>()
    @Volatile private var reply: () -> MockResponse = { json(200, "{}") }

    @Before fun setUp() {
        PhoneOnly.install(app)
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit()
        val held = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(held).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(held.certificate).build()
        client = BalanceClient.client().newBuilder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).callTimeout(2, TimeUnit.SECONDS).build()
        bareClient = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).callTimeout(2, TimeUnit.SECONDS).build()
        server = MockWebServer().apply {
            useHttps(serverTls.sslSocketFactory(), false)
            protocols = listOf(okhttp3.Protocol.HTTP_1_1)
            dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse { seen += request; return reply() } }
            start()
        }
    }

    @After fun tearDown() {
        runCatching { server.shutdown() }
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit()
        PhoneOnly.reset()
    }

    private fun preset(title: String) = CONNECTION_PRESETS.first { it.title == title }
    private fun connection(title: String, path: String = "/v1") =
        Connection("c1", title, preset(title).kind, server.url(path).toString().trimEnd('/'), preset = title)
    private fun check(title: String, k: String = key, on: OkHttpClient = client) = runBlocking { KeyCheck.checkKeyAgainst(connection(title), k, on, preset(title).keyCheck!!) }
    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun respond(code: Int, body: String = "{}") { reply = { json(code, body) } }

    private val withCheck = listOf("OpenRouter", "Groq", "OpenAI", "OpenAI Responses", "Together", "Anthropic / Claude", "Google Gemini", "ElevenLabs", "Deepgram")

    @Test fun `200 is Works for every preset that has a check`() {
        for (title in withCheck) { seen.clear(); respond(200); assertEquals(title, KeyCheckResult.Works, check(title)); assertEquals(title, 1, seen.size) }
    }

    @Test fun `401 is Rejected for every preset that has a check`() {
        for (title in withCheck - "Google Gemini") { respond(401, """{"error":{"message":"bad key"}}"""); assertTrue(title, check(title) is KeyCheckResult.Rejected) }
        // The design lists 400 or 403 naming the key for Gemini, not 401.
        respond(401, """{"error":{"message":"API key not valid"}}""")
        assertTrue(check("Google Gemini") is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `a wrong OpenRouter key is Rejected, never Works`() {
        respond(401, """{"error":{"code":401,"message":"No auth credentials found"}}""")
        val result = check("OpenRouter")
        assertEquals(KeyCheckResult.Rejected(ConnectionNote.KEY_CHECK_REJECTED), result)
        assertEquals("/v1/key", seen.single().path)
    }

    @Test fun `OpenRouter is checked with the authenticated key call, not the public model list`() {
        for (title in withCheck) { seen.clear(); respond(200); check(title) }
        assertTrue("every call is a GET", seen.all { it.method == "GET" })
        assertEquals("/key", KeyCheckSpec.OPENROUTER.path)
    }

    @Test fun `403 is Rejected for Deepgram, Could not check for OpenAI`() {
        respond(403)
        assertTrue(check("Deepgram") is KeyCheckResult.Rejected)
        assertTrue("a restricted OpenAI key may still work", check("OpenAI") is KeyCheckResult.CouldNotCheck)
        assertTrue(check("OpenAI Responses") is KeyCheckResult.CouldNotCheck)
        assertTrue(check("Groq") is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `Gemini 400 or 403 is Rejected only when the answer names the key`() {
        respond(400, """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT"}}""")
        assertTrue(check("Google Gemini") is KeyCheckResult.Rejected)
        respond(403, """{"error":{"code":403,"message":"The API key was reported as leaked."}}""")
        assertTrue(check("Google Gemini") is KeyCheckResult.Rejected)
        respond(400, """{"error":{"code":400,"message":"Invalid page size"}}""")
        assertTrue("a 400 about something else says nothing about the key", check("Google Gemini") is KeyCheckResult.CouldNotCheck)
        respond(403, """{"error":{"message":"The caller does not have permission"}}""")
        assertTrue(check("Google Gemini") is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `ElevenLabs 401 with a missing permission means the key is real but limited`() {
        respond(401, """{"detail":{"status":"missing_permissions","message":"The API key you used is missing the permission user_read."}}""")
        assertEquals(KeyCheckResult.Works, check("ElevenLabs"))
        respond(401, """{"detail":{"status":"invalid_api_key","message":"Invalid API key"}}""")
        assertTrue(check("ElevenLabs") is KeyCheckResult.Rejected)
        respond(401)
        assertTrue("an unexplained 401 is a rejected key", check("ElevenLabs") is KeyCheckResult.Rejected)
    }

    @Test fun `429 and 5xx are Could not check with the right kind`() {
        respond(429)
        assertEquals(FailureKind.RATE_LIMITED, (check("Groq") as KeyCheckResult.CouldNotCheck).kind)
        for (code in listOf(500, 502, 503)) { respond(code); assertEquals(FailureKind.SERVER_ERROR, (check("Groq") as KeyCheckResult.CouldNotCheck).kind) }
        respond(402)
        assertEquals(FailureKind.QUOTA_EXHAUSTED, (check("OpenRouter") as KeyCheckResult.CouldNotCheck).kind)
    }

    @Test fun `an answer the table does not cover is Could not check`() {
        respond(404)
        assertTrue(check("Together") is KeyCheckResult.CouldNotCheck)
        respond(204)
        assertTrue(check("Together") is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `a redirect is never followed and is Could not check`() {
        reply = { MockResponse().setResponseCode(302).setHeader("Location", "https://localhost:1/steal") }
        assertTrue(check("Groq") is KeyCheckResult.CouldNotCheck)
        assertEquals("the key went nowhere else", 1, seen.size)
    }

    @Test fun `a timeout is Could not check`() {
        reply = { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val result = check("Groq")
        assertTrue(result is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `each provider gets the key in its own header and nowhere else`() {
        val expected = mapOf(
            "OpenRouter" to ("Authorization" to "Bearer $key"), "Groq" to ("Authorization" to "Bearer $key"), "OpenAI" to ("Authorization" to "Bearer $key"),
            "Together" to ("Authorization" to "Bearer $key"), "Anthropic / Claude" to ("x-api-key" to key), "Google Gemini" to ("x-goog-api-key" to key),
            "ElevenLabs" to ("xi-api-key" to key), "Deepgram" to ("Authorization" to "Token $key"),
        )
        for ((title, header) in expected) {
            seen.clear(); respond(200); check(title)
            val request = seen.single()
            assertEquals(title, header.second, request.getHeader(header.first))
            assertFalse("$title: no key in the address", request.path!!.contains(key))
            assertEquals("$title: no body", 0L, request.bodySize)
        }
        seen.clear(); respond(200); check("Anthropic / Claude")
        assertEquals("2023-06-01", seen.single().getHeader("anthropic-version"))
    }

    @Test fun `no word of the provider's answer is kept in any result`() {
        val marker = "ZEBRAMARKER"
        val bodies = listOf(
            401 to """{"error":{"message":"Incorrect key $key was used $marker"}}""",
            403 to """{"message":"$marker"}""",
            429 to """{"error":{"message":"$marker","code":"insufficient_quota"}}""",
            500 to """{"detail":"$marker"}""",
            404 to "$marker is not a page",
        )
        for ((code, body) in bodies) {
            respond(code, body)
            for (title in listOf("OpenAI", "Groq", "Google Gemini")) {
                val text = check(title).toString()
                assertFalse("$code $title: $text", text.contains(marker) || text.contains(key))
            }
        }
    }

    @Test fun `the result for each answer names the cause by a note, never by the answer's own words`() {
        respond(429, """{"error":{"code":"insufficient_quota"}}""")
        assertEquals(KeyCheckResult.CouldNotCheck(ConnectionNote.OUT_OF_CREDIT, FailureKind.QUOTA_EXHAUSTED), check("OpenRouter"))
        respond(429)
        assertEquals(KeyCheckResult.CouldNotCheck(ConnectionNote.BUSY, FailureKind.RATE_LIMITED), check("Groq"))
        respond(503)
        assertEquals(KeyCheckResult.CouldNotCheck(ConnectionNote.SERVICE_PROBLEM, FailureKind.SERVER_ERROR), check("Groq"))
        respond(403)
        assertEquals(KeyCheckResult.CouldNotCheck(ConnectionNote.KEY_CHECK_INCONCLUSIVE, FailureKind.KEY_REJECTED), check("OpenAI"))
        respond(200, "<html>hello</html>")
        assertEquals(KeyCheckResult.CouldNotCheck(ConnectionNote.UNUSUAL_ANSWER, FailureKind.DEADLINE_OR_BAD_RESPONSE), check("Groq"))
    }

    @Test fun `a key with spaces or line breaks inside is Rejected without a request`() {
        assertEquals(KeyCheckResult.Rejected(ConnectionNote.KEY_CHARACTERS), check("Groq", "gsk bad"))
        assertEquals(KeyCheckResult.Rejected(ConnectionNote.KEY_NEEDED), check("Groq", ""))
        assertEquals(KeyCheckResult.Rejected(ConnectionNote.KEY_CHARACTERS), check("Groq", "gsk_\nabc"))
        assertEquals(0, seen.size)
    }

    @Test fun `no request is made under On this phone only`() {
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        for (title in withCheck) assertEquals(title, KeyCheckResult.NotCheckedPhoneOnly, check(title))
        assertEquals("not one request left the check", 0, seen.size)
        // The check's own guard, with a client that has no interceptor to stop it.
        for (title in withCheck) assertEquals(title, KeyCheckResult.NotCheckedPhoneOnly, check(title, on = bareClient))
        assertEquals("the guard stops the request before any client is asked", 0, seen.size)
    }

    @Test fun `switching On this phone only off allows the check again`() {
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, true).commit()
        assertEquals(KeyCheckResult.NotCheckedPhoneOnly, check("Groq"))
        app.appPrefs().edit().putBoolean(PhoneOnly.KEY, false).commit()
        assertEquals(KeyCheckResult.Works, check("Groq"))
    }

    @Test fun `the public check sends the key only to the preset's own host`() {
        // The fake server is on localhost, not on any provider's host: the key must not be sent.
        for (title in withCheck) {
            val result = runBlocking { KeyCheck.checkKey(connection(title), key, client) }
            assertTrue(title, result is KeyCheckResult.CouldNotCheck)
        }
        assertEquals(0, seen.size)
    }

    @Test fun `the public check refuses plain http and credentials in the address`() {
        val plain = Connection("c1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "http://api.groq.com/openai/v1", preset = "Groq")
        assertTrue(runBlocking { KeyCheck.checkKey(plain, key, client) } is KeyCheckResult.CouldNotCheck)
        val creds = Connection("c1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://user:pw@api.groq.com/openai/v1", preset = "Groq")
        assertTrue(runBlocking { KeyCheck.checkKey(creds, key, client) } is KeyCheckResult.CouldNotCheck)
        val lookalike = Connection("c1", "Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com.evil.example/openai/v1", preset = "Groq")
        assertTrue(runBlocking { KeyCheck.checkKey(lookalike, key, client) } is KeyCheckResult.CouldNotCheck)
        assertEquals(0, seen.size)
    }

    @Test fun `presets without a check say so and make no request`() {
        for (title in listOf("Sarvam", "Ollama / Local Llama", "Local Whisper server", "My GPU / compatible speech server", "Custom OpenAI compatible")) {
            assertNull(title, preset(title).keyCheck)
            val c = Connection("c1", title, preset(title).kind, server.url("/v1").toString(), preset = title)
            assertTrue(title, runBlocking { KeyCheck.checkKey(c, key, client) } is KeyCheckResult.CouldNotCheck)
        }
        assertEquals(0, seen.size)
    }

    @Test fun `the cloud presets that have a check are the ones in the design`() {
        assertEquals(withCheck.toSet(), CONNECTION_PRESETS.filter { it.keyCheck != null }.map { it.title }.toSet())
    }

    @Test fun `a 200 web page is Could not check, never Works`() {
        reply = { MockResponse().setResponseCode(200).setHeader("Content-Type", "text/html").setBody("<html>hello</html>") }
        for (title in withCheck) assertTrue(title, check(title) is KeyCheckResult.CouldNotCheck)
        reply = { MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody("<html>not json</html>") }
        assertTrue("JSON content type with a body that is not JSON", check("Groq") is KeyCheckResult.CouldNotCheck)
        reply = { MockResponse().setResponseCode(200).setBody("{}") }
        assertTrue("no content type", check("Groq") is KeyCheckResult.CouldNotCheck)
    }

    @Test fun `a JSON list answer is Works`() {
        respond(200, """[{"id":"m1"}]""")
        assertEquals(KeyCheckResult.Works, check("Together"))
    }

    @Test fun `ElevenLabs missing_permissions counts only as the status or code, not a word in the message`() {
        respond(401, """{"detail":{"status":"invalid_api_key","message":"missing_permissions"}}""")
        assertTrue(check("ElevenLabs") is KeyCheckResult.Rejected)
        respond(401, """{"detail":{"code":"missing_permissions"}}""")
        assertEquals(KeyCheckResult.Works, check("ElevenLabs"))
        respond(401, "missing_permissions")
        assertTrue(check("ElevenLabs") is KeyCheckResult.Rejected)
    }

    @Test fun `the pinned address keeps the preset's path and takes only the host from the connection`() {
        fun url(title: String, base: String) = KeyCheck.url(Connection("c", title, preset(title).kind, base, preset = title), preset(title).keyCheck!!, preset(title), pinned = true)?.toString()
        assertEquals("https://api.together.ai/v1/models", url("Together", "https://api.together.ai"))
        assertEquals("https://api.together.ai/v1/models", url("Together", "https://api.together.ai/other/path?x=1"))
        assertEquals("https://api.together.ai/v1/models", url("Together", "https://api.together.ai/v1"))
        assertEquals("https://api.eu.deepgram.com/v1/projects", url("Deepgram", "https://api.eu.deepgram.com/v1/listen"))
        assertNull("another port", url("Together", "https://api.together.ai:8443/v1"))
        assertNull("another host", url("Together", "https://api.together.ai.evil.example/v1"))
    }

    @Test fun `a passed client that follows redirects is refused before any request`() {
        val following = client.newBuilder().followRedirects(true).followSslRedirects(true).build()
        assertTrue(check("Groq", on = following) is KeyCheckResult.CouldNotCheck)
        assertEquals(0, seen.size)
    }
}
