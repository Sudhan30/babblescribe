package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import dev.sudharsana.babbleflow.CleanupProviderConfig.Provider as P

/**
 * U3 (ADR-006 section 4): every text request goes through [TextCall]. These tests pin the network rules each caller keeps, the body caps,
 * cancellation, and the usage rows (one per call, one per cleanup section, none for probes, totals only for a private take).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextCallTest {
    private val c get() = RuntimeEnvironment.getApplication()

    private class FakeSink : UsageSink {
        val rows = mutableListOf<UsageCall>()
        val privates = mutableListOf<PrivateUsage>()
        override fun record(call: UsageCall) { rows += call }
        override fun recordPrivate(usage: PrivateUsage) { privates += usage }
    }

    private val sink = FakeSink()
    private val clients = mutableListOf<OkHttpClient>()
    private lateinit var oldSink: (android.content.Context) -> UsageSink
    private lateinit var oldPrices: (android.content.Context) -> (() -> PriceTable?)

    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        oldSink = TextUsage.sinkFor; oldPrices = TextUsage.pricesFor
        TextUsage.sinkFor = { sink }; TextUsage.pricesFor = { { null } }
        TextCall.built = { clients += it }
        // A delayed eviction pass another test class left behind holds the old pools: fresh pools mean it can only reach those.
        TextCall.resetForTest()
        LabelsClient.clearCache()
    }

    @After fun teardown() {
        TextUsage.sinkFor = oldSink; TextUsage.pricesFor = oldPrices; TextCall.built = null
    }

    // Fixtures

    private fun chat(content: String, usage: String = """{"prompt_tokens":100,"completion_tokens":50,"cost":0.0002}""") = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content))))
        .put("usage", JSONObject(usage)).toString()

    private fun redirectTo(other: MockWebServer) = MockResponse().setResponseCode(302).setHeader("Location", other.url("/stolen").toString())

    /** Answers a cleanup request with its own target text, so the guard accepts it. */
    private val echo = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val user = JSONObject(request.body.readUtf8()).getJSONArray("messages").getJSONObject(1).getString("content")
            return MockResponse().setBody(chat(JSONObject(user).getString("target")))
        }
    }

    private fun cleanupProfile(server: MockWebServer) = ProviderProfile("cleanup", "Polishing fixture", "text", "chat", server.url("/v1").toString(), "fixture-model", allowHttp = true, allowNoKey = true)

    private fun route(server: MockWebServer, report: CleanupReport? = CleanupReport("run-1", false), privateTake: Boolean = false): DictationCleanupRoute {
        val p = cleanupProfile(server)
        c.saveConnection(p, "")
        PolishFlows.choose(c, true, p.id, p.model)
        return CleanupRouting.capture(c, privateTake = privateTake)!!.copy(report = report)
    }

    private fun pair(server: MockWebServer) {
        c.saveConnection(ProviderProfile(PAIRED_SERVER_ID, "Paired", "speech", "transcription", server.url("/v1").toString(), "whisper-large-v3", allowHttp = true, allowNoKey = true), "")
        PolishFlows.choose(c, true, PAIRED_SERVER_ID, "")
    }

    private fun clean(route: DictationCleanupRoute, text: String = "hello there") =
        runBlocking { AndroidDictationCleaner(c).clean(CleanupDocument({ sequenceOf(text) }), route, "en", emptyList()) {} }

    private fun commandConfig(server: MockWebServer) = CleanupProviderConfig(P.OPENAI_COMPATIBLE, server.url("/v1").toString(), "m", allowHttp = true, allowNoKey = true)

    private fun runCommand(config: CleanupProviderConfig, usage: TextUsageSpec?): CommandProcessor.Result {
        val latch = CountDownLatch(1)
        var result: CommandProcessor.Result? = null
        CommandProcessor.process("hello", "make this a list", "", config, usage, false) { result = it; latch.countDown() }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return result!!
    }

    private fun writing(server: MockWebServer): ProviderProfile {
        val p = ProviderProfile(name = "Writing fixture", role = "text", protocol = "chat", baseUrl = server.url("/v1").toString(), model = "chosen-model", allowHttp = true, allowNoKey = true)
        c.saveConnection(p, ""); c.activateText(p, false)
        return p
    }

    private fun labelClient(server: MockWebServer, usage: TextUsageSpec? = TextUsage.paired(c, "labels")) =
        LabelsClient(LabelRoute(server.url("/v1").toString().trimEnd('/'), "sekret"), usage = usage)

    private val labelsBody = """{"notes":[{"n":1,"themes":[{"area":"work","topic":"sprint planning"}],"tone":"calm","register":"casual"}],"model":"gemma","prompt_version":"themes-tone-v1"}"""
    private val oneNote = listOf(LabelRequestNote(1, "en", "We planned the sprint today"))

    private fun spec(
        feature: String = "polish", identity: UsageIdentity = UsageIdentity("conn", "openai_compatible", RouteType.CLOUD, "OpenRouter"), model: String = "m",
        protocol: P? = P.OPENAI_COMPATIBLE, private: Boolean = false, prices: () -> PriceTable? = { null }, target: UsageSink = sink,
        trusted: Boolean = identity.preset == "OpenRouter",
    ) = TextUsageSpec(feature, identity, model, "run-x", private, protocol, target, prices, costTrusted = trusted)

    private fun get(server: MockWebServer) = Request.Builder().url(server.url("/x")).build()

    /** What every caller must keep: no redirects, the caller's timeout, own network only when the gate is on, and plain HTTP only to private addresses. */
    private fun assertRules(client: OkHttpClient, seconds: Long, own: Boolean) {
        assertFalse(client.followRedirects); assertFalse(client.followSslRedirects)
        assertEquals(seconds * 1000, client.callTimeoutMillis.toLong())
        assertEquals("own network only", own, client.dns is PrivateOnlyDns)
        if (own) assertEquals(Proxy.NO_PROXY, client.proxy)
        MockWebServer().use { proxy ->
            proxy.start()
            val viaProxy = client.newBuilder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("localhost", proxy.port))).build()
            val e = assertThrows(IOException::class.java) { viaProxy.newCall(Request.Builder().url("http://example.com/").build()).execute() }
            assertEquals(PrivateNetwork.HTTP_REFUSED, e.message)
            assertEquals("nothing is written before the refusal", 0, proxy.requestCount)
        }
    }

    private fun secondsOf(client: OkHttpClient) = client.callTimeoutMillis / 1000L

    // TextCall

    @Test fun `two polishing sections reuse one connection`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody("ok")) }
            // Different timeouts, as the capability check (10) and a section (180) use: still one connection.
            for (seconds in listOf(10L, 180L, 60L)) assertTrue(TextCall.send(TextCall.client(seconds), get(server)) is TextResult.Ok)
            assertEquals(listOf(0, 1, 2), (1..3).map { server.takeRequest().sequenceNumber })
        }
    }

    @Test fun `the own network client lets a private answer through to a mock server`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("private ok")); server.start()
            val saved = TextCall.ownNetworkDns
            try {
                // The name resolves to this machine and the request goes to a mock server: nothing touches a real network.
                TextCall.ownNetworkDns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
                val r = TextCall.send(TextCall.client(10, ownNetworkOnly = true), Request.Builder().url("http://own.local:${server.port}/").build())
                assertEquals("private ok", (r as TextResult.Ok).body)
                assertEquals(1, server.requestCount)
            } finally { TextCall.ownNetworkDns = saved }
        }
    }

    @Test fun `two own network sections reuse one connection and a new connection still refuses a public answer`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setBody("ok")) }
            val saved = TextCall.ownNetworkDns
            try {
                TextCall.ownNetworkDns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1))) }
                val url = "http://pool.local:${server.port}/x"
                suspend fun call(seconds: Long) = TextCall.send(TextCall.client(seconds, ownNetworkOnly = true), Request.Builder().url(url).build())
                for (seconds in listOf(10L, 180L)) assertTrue(call(seconds) is TextResult.Ok)
                assertEquals(listOf(0, 1), (1..2).map { server.takeRequest().sequenceNumber })
                // The same name now resolves publicly. The pooled socket is still the private address it was checked against, so it serves the call.
                TextCall.ownNetworkDns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
                assertTrue(call(10) is TextResult.Ok); assertEquals(2, server.takeRequest().sequenceNumber)
                // With the pool empty a new connection must resolve, and the public answer is refused before anything is sent.
                TextCall.client(10, ownNetworkOnly = true).connectionPool.evictAll()
                val r = call(10) as TextResult.Failed
                assertTrue(generateSequence<Throwable>(r.error) { it.cause }.any { it is PrivateAddressRefused })
                assertEquals(3, server.requestCount)
            } finally { TextCall.ownNetworkDns = saved }
        }
    }

    @Test fun `a short call timeout applies to its own call only`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("slow").setBodyDelay(3, TimeUnit.SECONDS))
            server.enqueue(MockResponse().setBody("fine").setBodyDelay(1500, TimeUnit.MILLISECONDS))
            val short = TextCall.send(TextCall.client(1), get(server))
            assertTrue("a one second call timed out: $short", short is TextResult.Failed)
            // The next call, on the same pool, has its own longer timeout and waits out the delay.
            assertEquals("fine", (TextCall.send(TextCall.client(10), get(server)) as TextResult.Ok).body)
        }
    }

    @Test fun `a body exactly at the cap is read and one byte over is too large`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("a".repeat(1_000_000)))
            server.enqueue(MockResponse().setBody("a".repeat(1_000_001)))
            val client = TextCall.client(10)
            assertEquals(1_000_000, (TextCall.send(client, get(server)) as TextResult.Ok).body.length)
            assertTrue(TextCall.send(client, get(server)) is TextResult.TooLarge)
        }
    }

    @Test fun `an error body is read only when asked for and only within its cap`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(MockResponse().setResponseCode(500).setBody("0123456789")) }
            val client = TextCall.client(10)
            (TextCall.send(client, get(server)) as TextResult.Http).let { assertEquals("", it.body); assertFalse(it.bodyLost) }
            (TextCall.send(client, get(server), maxErrorBody = 5) as TextResult.Http).let { assertEquals("", it.body); assertTrue(it.bodyLost) }
            (TextCall.send(client, get(server), maxErrorBody = 10) as TextResult.Http).let { assertEquals("0123456789", it.body); assertFalse(it.bodyLost) }
        }
    }

    @Test fun `a redirect is returned as a status and never followed`() = runBlocking<Unit> {
        MockWebServer().use { server -> MockWebServer().use { other ->
            server.enqueue(redirectTo(other))
            val r = TextCall.send(TextCall.client(10), get(server))
            assertEquals(302, (r as TextResult.Http).status)
            assertEquals(0, other.requestCount)
        } }
    }

    @Test fun `a name that resolves outside the own network is refused before anything is sent and logged as nothing`() = runBlocking<Unit> {
        val publicDns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
        val client = OkHttpClient.Builder().ownNetworkOnly(publicDns).build()
        val r = TextCall.send(client, Request.Builder().url("https://box.ts.net/v1").build(), spec())
        assertTrue((r as TextResult.Failed).error is PrivateAddressRefused)
        assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
    }

    @Test fun `http failures are classified like speech and a server error may have been charged`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7"))
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"invalid_api_key"}}"""))
            server.enqueue(MockResponse().setResponseCode(402))
            server.enqueue(MockResponse().setResponseCode(503))
            repeat(4) { TextCall.send(TextCall.client(10), get(server), spec(), maxErrorBody = 1000) }
            assertEquals(listOf("RATE_LIMITED", "KEY_REJECTED", "QUOTA_EXHAUSTED", "SERVER_ERROR"), sink.rows.map { it.failure })
            assertEquals(listOf(429, 401, 402, 503), sink.rows.map { it.httpStatus })
            assertEquals(listOf(false, false, false, true), sink.rows.map { it.maybePaid })
            assertTrue(sink.rows.all { it.status == "failed" && it.costSource == "none" && it.latencyMs >= 0 })
        }
    }

    @Test fun `cost is reported, else estimated from token prices, else none`() = runBlocking<Unit> {
        val table = PriceTable.parse("""{"version":"v1","entries":[
            {"preset":"OpenRouter","model":"m","unit":"input_mtok","amount_micros":150000,"min_billed_s":0},
            {"preset":"OpenRouter","model":"m","unit":"output_mtok","amount_micros":600000,"min_billed_s":0}]}""")
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("x", """{"prompt_tokens":10,"completion_tokens":5,"cost":0.000042}""")))
            server.enqueue(MockResponse().setBody(chat("x", """{"prompt_tokens":1000000,"completion_tokens":500000}""")))
            server.enqueue(MockResponse().setBody(chat("x", """{"prompt_tokens":10,"completion_tokens":5}""")))
            server.enqueue(MockResponse().setBody(chat("x", """{"prompt_tokens":10,"completion_tokens":5}""")))
            val client = TextCall.client(10)
            TextCall.send(client, get(server), spec(prices = { table }))
            TextCall.send(client, get(server), spec(prices = { table }))
            TextCall.send(client, get(server), spec(model = "unpriced", prices = { table }))
            TextCall.send(client, get(server), spec(prices = { null }))
            assertEquals(listOf("reported", "estimated", "none", "none"), sink.rows.map { it.costSource })
            assertEquals(42L, sink.rows[0].costMicros); assertNull(sink.rows[0].priceVersion)
            assertEquals(450_000L, sink.rows[1].costMicros); assertEquals("v1", sink.rows[1].priceVersion)
            assertEquals(1_000_000L, sink.rows[1].inputTokens); assertEquals(500_000L, sink.rows[1].outputTokens)
            assertNull(sink.rows[2].costMicros); assertEquals(10L, sink.rows[2].inputTokens)
        }
    }

    @Test fun `the paired server and this phone show time only even if a body carries usage`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val body = chat("x")
            server.enqueue(MockResponse().setBody(body)); server.enqueue(MockResponse().setBody(body))
            for (route in listOf(RouteType.PAIRED_SERVER, RouteType.ON_DEVICE))
                TextCall.send(TextCall.client(10), get(server), spec(identity = UsageIdentity("p", "paired", route, null)))
            assertTrue(sink.rows.all { it.inputTokens == null && it.outputTokens == null && it.costMicros == null && it.costSource == "none" })
            assertEquals(2, sink.rows.size)
        }
    }

    @Test fun `a sink that throws never fails the call`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("ok"))
            val broken = object : UsageSink {
                override fun record(call: UsageCall) = throw IllegalStateException("disk full")
                override fun recordPrivate(usage: PrivateUsage) = throw IllegalStateException("disk full")
            }
            assertEquals("ok", (TextCall.send(TextCall.client(10), get(server), spec(target = broken)) as TextResult.Ok).body)
        }
    }

    @Test fun `a guard that refuses the answer logs rejected with its tokens, any other throw logs failed, and both propagate`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody(chat("x"))) }
            val client = TextCall.client(10)
            assertThrows(IllegalArgumentException::class.java) { runBlocking { TextCall.send(client, get(server), spec()) { require(false) { "no" } } } }
            assertThrows(IllegalStateException::class.java) { runBlocking { TextCall.send(client, get(server), spec()) { error("bad") } } }
            assertEquals(listOf("rejected", "failed"), sink.rows.map { it.status })
            assertEquals(listOf("REJECTED", "DEADLINE_OR_BAD_RESPONSE"), sink.rows.map { it.failure })
            assertEquals(listOf(100L, 100L), sink.rows.map { it.inputTokens })
        }
    }

    @Test fun `our own deadline is a failure and the caller giving up is a cancellation`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
            assertThrows(TimeoutCancellationException::class.java) { runBlocking { withTimeout(300) { TextCall.send(TextCall.client(30), get(server), spec()) } } }
            val job = launch(Dispatchers.Default) { TextCall.send(TextCall.client(30), get(server), spec()) }
            withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS); server.takeRequest(3, TimeUnit.SECONDS) }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertEquals(listOf("failed", "cancelled"), sink.rows.map { it.status })
            assertEquals(listOf("DEADLINE_OR_BAD_RESPONSE", "CANCELLED"), sink.rows.map { it.failure })
        }
    }

    @Test fun `a private call adds counters only and never builds a row`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("x")))
            TextCall.send(TextCall.client(10), get(server), spec(private = true))
            assertTrue("a private call must not reach calls", sink.rows.isEmpty())
            val p = sink.privates.single()
            assertEquals("polish", p.feature); assertEquals("conn", p.connectionId); assertFalse(p.failed)
            assertEquals(100L, p.inputTokens); assertEquals(200L, p.costMicros)
        }
    }

    // AutomaticCleanup

    @Test fun `cleanup writes one row per section and none for the capability probe`() {
        MockWebServer().use { server ->
            server.dispatcher = echo
            val route = route(server)
            val text = "word ".repeat(700).trim()
            val sections = FaithfulCleanup.sections(sequenceOf(text)).count()
            assertTrue(sections >= 3)
            assertEquals("cleaned", clean(route, text).outcome)
            assertEquals(sections, sink.rows.size); assertTrue(sink.privates.isEmpty())
            assertTrue(sink.rows.all { it.feature == "polish" && it.status == "ok" && it.runId == "run-1" && it.connectionId == "cleanup" })
            assertTrue(sink.rows.all { it.model == "fixture-model" && it.route == "OWN_NETWORK" && it.inputTokens == 100L && it.costMicros == null && it.costSource == "none" })
        }
    }

    @Test fun `a section the guard refuses is logged as rejected with the tokens it used`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Completely unrelated words about trains and elephants that nobody said in this dictation at all today")))
            val r = clean(route(server), "hello there")
            assertEquals("raw_fallback", r.outcome)
            val row = sink.rows.single()
            assertEquals("rejected", row.status); assertEquals("REJECTED", row.failure); assertEquals(100L, row.inputTokens)
        }
    }

    @Test fun `a cached section sends nothing and logs nothing`() {
        MockWebServer().use { server ->
            server.dispatcher = echo
            val route = route(server)
            val doc = CleanupDocument({ sequenceOf("hello there") })
            runBlocking { AndroidDictationCleaner(c).clean(doc, route, "en", emptyList()) {} }
            assertEquals(1, sink.rows.size)
        }
    }

    @Test fun `a cleanup with no report logs nothing`() {
        MockWebServer().use { server ->
            server.dispatcher = echo
            assertEquals("cleaned", clean(route(server, report = null)).outcome)
            assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
        }
    }

    @Test fun `a private take's cleanup adds counters per section and writes no row`() {
        MockWebServer().use { server ->
            server.dispatcher = echo
            val route = route(server, report = CleanupReport("run-p", true), privateTake = true)
            val text = "word ".repeat(700).trim()
            val sections = FaithfulCleanup.sections(sequenceOf(text)).count()
            assertEquals("cleaned", clean(route, text).outcome)
            assertTrue("private polishing must not write a calls row", sink.rows.isEmpty())
            assertEquals(sections, sink.privates.size)
            assertTrue(sink.privates.all { it.feature == "polish" && it.connectionId == "cleanup" && !it.failed })
        }
    }

    @Test fun `paired cleanup logs time only per section and not the capability probe`() {
        MockWebServer().use { server ->
            pair(server)
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(MockResponse().setBody("""{"text":"Hello there.","outcome":"cleaned"}"""))
            val route = CleanupRouting.capture(c)!!.copy(report = CleanupReport("run-1", false))
            assertEquals("cleaned", clean(route).outcome)
            assertEquals(2, server.requestCount)
            val row = sink.rows.single()
            assertEquals("PAIRED_SERVER", row.route); assertEquals("configured-server", row.connectionId)
            assertNull(row.inputTokens); assertNull(row.costMicros); assertEquals("none", row.costSource)
        }
    }

    @Test fun `cleanup keeps its network rules for a profile, a gated profile and the paired server`() {
        MockWebServer().use { server ->
            server.dispatcher = echo
            clean(route(server)); assertRules(clients.single(), 10, own = false)
            clients.clear(); sink.rows.clear()
            clean(route(server, privateTake = true)); assertRules(clients.single(), 10, own = true)
        }
        clients.clear()
        MockWebServer().use { server ->
            pair(server)
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(MockResponse().setBody("""{"text":"Hello there.","outcome":"cleaned"}"""))
            clean(CleanupRouting.capture(c)!!)
            assertEquals(listOf(10L, CleanupBudget().callSeconds("hello there".length, true)), clients.map { secondsOf(it) })
            clients.forEach { assertRules(it, secondsOf(it), own = false) }
        }
    }

    @Test fun `cleanup never follows a redirect, on a profile or on the paired server`() {
        MockWebServer().use { server -> MockWebServer().use { other ->
            server.enqueue(redirectTo(other))
            assertEquals("raw_fallback", clean(route(server)).outcome)
            assertEquals(0, other.requestCount)
        } }
        MockWebServer().use { server -> MockWebServer().use { other ->
            pair(server)
            server.enqueue(MockResponse().setBody("""{"cleanup":{"enabled":true}}"""))
            server.enqueue(redirectTo(other))
            assertEquals("raw_fallback", clean(CleanupRouting.capture(c)!!).outcome)
            assertEquals(0, other.requestCount)
        } }
    }

    @Test fun `cleanup stops reading past 1 MB`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("x".repeat(1_000_001)))
            val r = clean(route(server))
            assertEquals("raw_fallback", r.outcome)
            assertEquals("bad response", r.failures.single().reason)
            assertEquals("failed", sink.rows.single().status)
        }
    }

    @Test fun `cancelling a cleanup stops the call and logs a cancellation`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val route = route(server); server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) { AndroidDictationCleaner(c).clean(CleanupDocument({ sequenceOf("hello") }), route, "en", emptyList()) {} }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertEquals("cancelled", sink.rows.single().status)
        }
    }

    // TranscriptRewrite

    @Test fun `rewrite through a text model logs one row, keeps its rules and its messages`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val p = writing(server)
            server.enqueue(MockResponse().setBody(chat("Hello Ravi, can we meet?")))
            assertEquals("Hello Ravi, can we meet?", TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", false, privateTake = false))
            val row = sink.rows.single()
            assertEquals("rewrite", row.feature); assertEquals(p.id, row.connectionId); assertEquals("chosen-model", row.model)
            assertEquals(100L, row.inputTokens); assertEquals("none", row.costSource)       // not an OpenRouter connection: its "cost" is ignored
            assertRules(TranscriptRewrite.client, 180, own = false)

            server.enqueue(MockResponse().setResponseCode(500))
            assertEquals("Text connection returned HTTP 500. Your original is kept.",
                assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = false) } }.message)
            assertEquals("SERVER_ERROR", sink.rows.last().failure)
        }
    }

    @Test fun `rewrite does not follow a redirect and refuses a body past 1 MB`() = runBlocking<Unit> {
        MockWebServer().use { server -> MockWebServer().use { other ->
            writing(server)
            server.enqueue(redirectTo(other))
            assertEquals("Text connection returned HTTP 302. Your original is kept.",
                assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = false) } }.message)
            assertEquals(0, other.requestCount)
            server.enqueue(MockResponse().setBody("x".repeat(1_000_001)))
            assertEquals("Text response too large",
                assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = false) } }.message)
        } }
    }

    @Test fun `a private session's rewrite writes no row`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            writing(server)
            server.enqueue(MockResponse().setBody(chat("Hello Ravi, can we meet?")))
            TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", false, privateTake = true)
            assertTrue(sink.rows.isEmpty()); assertEquals("rewrite", sink.privates.single().feature)
        }
    }

    @Test fun `cancelling a rewrite stops the call`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            writing(server); server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = false) }
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertEquals("cancelled", sink.rows.single().status)
        }
    }

    // VoiceServerClient.rewrite

    @Test fun `paired rewrite logs time only, keeps its rules and its messages`() = runBlocking<Unit> {
        MockWebServer().use { server -> MockWebServer().use { other ->
            pair(server)
            server.enqueue(MockResponse().setBody("""{"text":"Hello Ravi, can we meet?"}"""))
            assertEquals("Hello Ravi, can we meet?", TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", true, privateTake = false))
            assertEquals("/v1/text/rewrites", server.takeRequest().path)
            val row = sink.rows.single()
            assertEquals("rewrite", row.feature); assertEquals("PAIRED_SERVER", row.route); assertNull(row.inputTokens); assertEquals("none", row.costSource)
            assertRules(VoiceServerClient.textClient, 180, own = false)

            server.enqueue(redirectTo(other))
            val redirected = assertThrows(VoiceServerError::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", true, privateTake = false) } }
            assertEquals("My GPU server had a problem. Try again later.", redirected.message); assertEquals(302, redirected.status)
            assertEquals(0, other.requestCount)
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals("Pair with your private server again", assertThrows(VoiceServerError::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", true, privateTake = false) } }.message)
            server.enqueue(MockResponse().setBody("x".repeat(1_000_001)))
            assertEquals("Server response is too large", assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", true, privateTake = false) } }.message)
        } }
    }

    @Test fun `with Phone and my server only the paired rewrite is not held to the own network`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            pair(server)
            assertTrue(SpeechFlows.setCloudAllowed(c, false))
            val saved = TextCall.ownNetworkDns
            // A name that resolves publicly would be refused by the own network client; the paired server is trusted at any address, so it is not used.
            TextCall.ownNetworkDns = object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(8, 8, 8, 8))) }
            try {
                server.enqueue(MockResponse().setBody("""{"text":"Hello Ravi"}"""))
                assertEquals("Hello Ravi", TranscriptRewrite.rewrite(c, "hello ravi", "formal", true, privateTake = false))
                assertEquals(1, server.requestCount)
            } finally { TextCall.ownNetworkDns = saved }
        }
    }

    @Test fun `a private session's paired rewrite writes no row and cancel stops it`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            pair(server)
            server.enqueue(MockResponse().setBody("""{"text":"Hello Ravi, can we meet?"}"""))
            TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", true, privateTake = true)
            assertTrue(sink.rows.isEmpty()); assertEquals(1, sink.privates.size)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) { TranscriptRewrite.rewrite(c, "hello", "formal", true, privateTake = false) }
            withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS); server.takeRequest(3, TimeUnit.SECONDS) }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertEquals("cancelled", sink.rows.single().status)
        }
    }

    // CommandProcessor

    @Test fun `a command logs one row, keeps its rules, and a private command writes none`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Bonjour")))
            val config = commandConfig(server)
            val id = UsageIdentity("conn-1", "openai_compatible", RouteType.CLOUD, "OpenRouter")
            val r = runCommand(config, TextUsageSpec("command", id, "m", "run-c", false, config.provider, sink))
            assertEquals("Bonjour", r.text)
            assertEquals("command", sink.rows.single().feature); assertEquals(100L, sink.rows.single().inputTokens)
            assertRules(CommandProcessor.client, 45, own = false)

            sink.rows.clear()
            server.enqueue(MockResponse().setBody(chat("Bonjour")))
            runCommand(config, TextUsageSpec("command", id, "m", "run-c", true, config.provider, sink))
            assertTrue("a private command must not reach calls", sink.rows.isEmpty())
            assertEquals("command", sink.privates.single().feature)
        }
    }

    @Test fun `a command keeps its messages, ignores a redirect and refuses a body past 1 MB`() {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val config = commandConfig(server)
            server.enqueue(redirectTo(other)); assertEquals("HTTP 302", runCommand(config, null).error); assertEquals(0, other.requestCount)
            server.enqueue(MockResponse().setResponseCode(500)); assertEquals("HTTP 500", runCommand(config, null).error)
            server.enqueue(MockResponse().setBody("x".repeat(1_000_001))); assertEquals("Response was too large", runCommand(config, null).error)
            server.enqueue(MockResponse().setBody("""{"error":{"message":"nope"}}""")); assertEquals("Server says: nope", runCommand(config, null).error)
            assertTrue(sink.rows.isEmpty())
        } }
    }

    @Test fun `a command with no usage spec is not logged and a missing key never sends`() {
        MockWebServer().use { server ->
            val config = CleanupProviderConfig(P.OPENAI_COMPATIBLE, server.url("/v1").toString(), "m", allowHttp = true)
            assertEquals("An API key is required for this profile", runCommand(config, spec()).error)
            assertEquals(0, server.requestCount); assertTrue(sink.rows.isEmpty())
        }
    }

    @Test fun `a translate instruction reaches a prompt with no translation operation and the answer is unsupported`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat(CommandProcessor.UNSUPPORTED)))
            val latch = CountDownLatch(1)
            var result: CommandProcessor.Result? = null
            CommandProcessor.process("hello", "translate to French", "", commandConfig(server), null, false) { result = it; latch.countDown() }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
            val sent = server.takeRequest(3, TimeUnit.SECONDS)!!.body.readUtf8()
            assertTrue("the instruction is passed through", sent.contains("translate to French"))
            val prompt = CommandProcessor.COMMAND_PROMPT
            assertFalse("the prompt must not offer translation", prompt.lines().any { it.contains("translat", ignoreCase = true) && !it.contains("do not translate", ignoreCase = true) })
            assertTrue(prompt.contains("only operations you may perform are these four"))
            assertEquals(CommandProcessor.UNSUPPORTED, result!!.text)
        }
    }

    @Test fun `cancelling a command job stops the call`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            var called = false
            val job = CommandProcessor.process("hello", "summarize", "", commandConfig(server), spec(feature = "command"), false) { called = true }!!
            withContext(Dispatchers.IO) { assertNotNull(server.takeRequest(3, TimeUnit.SECONDS)) }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertFalse(called); assertEquals("cancelled", sink.rows.single().status)
        }
    }

    // LabelsClient

    @Test fun `labels log one row for a label call and none for capability or health`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"labels":{"enabled":true,"prompt_version":"themes-tone-v1"}}"""))
            server.enqueue(MockResponse().setBody("""{"status":"available"}"""))
            server.enqueue(MockResponse().setBody(labelsBody))
            val client = labelClient(server)
            assertNotNull(client.capability()); assertEquals(true, client.available())
            assertTrue(sink.rows.isEmpty())
            assertEquals("gemma", client.label(oneNote, 30).model)
            val row = sink.rows.single()
            assertEquals("labels", row.feature); assertEquals("PAIRED_SERVER", row.route); assertEquals("ok", row.status); assertNull(row.inputTokens)
            assertEquals(listOf(10L, 5L, 30L), clients.map { secondsOf(it) })
            clients.forEach { assertRules(it, secondsOf(it), own = false) }
        }
    }

    @Test fun `labels log a failure with its status and an answer that breaks the contract`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":{"outcome":"unavailable"}}}"""))
            server.enqueue(MockResponse().setBody("not json at all"))
            val client = labelClient(server)
            assertEquals("unavailable", assertThrows(LabelHttpException::class.java) { runBlocking { client.label(oneNote, 30) } }.outcome)
            assertThrows(LabelMalformed::class.java) { runBlocking { client.label(oneNote, 30) } }
            assertEquals(listOf("SERVER_ERROR", "DEADLINE_OR_BAD_RESPONSE"), sink.rows.map { it.failure })
            assertEquals(503, sink.rows[0].httpStatus)
        }
    }

    @Test fun `labels keep their 64 KB cap, ignore a redirect and cancel`() = runBlocking<Unit> {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val client = labelClient(server)
            server.enqueue(redirectTo(other))
            assertEquals(302, assertThrows(LabelHttpException::class.java) { runBlocking { client.label(oneNote, 30) } }.code)
            assertEquals(0, other.requestCount)
            server.enqueue(MockResponse().setBody("x".repeat(LabelsClient.MAX_BODY.toInt() + 1)))
            assertEquals("Response is too large", assertThrows(LabelMalformed::class.java) { runBlocking { client.label(oneNote, 30) } }.message)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) { client.label(oneNote, 30) }
            repeat(3) { withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) } }
            withTimeout(WAIT_MILLIS) { job.cancelAndJoin() }
            assertEquals("cancelled", sink.rows.last().status)
        } }
    }

    @Test fun `a labels client with no usage spec logs nothing`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(labelsBody))
            labelClient(server, usage = null).label(oneNote, 30)
            assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
        }
    }

    // Identity

    @Test fun `identity comes from the saved connection and never from its name or address`() {
        val p = ProviderProfile("conn-9", "My secret name", "text", "chat", "https://api.openrouter.ai/v1", "m", allowNoKey = true)
        c.saveConnection(p, "")
        val id = TextUsage.identity(c, p)
        assertEquals("conn-9", id.connectionId); assertEquals("openai_compatible", id.kind); assertEquals(RouteType.CLOUD, id.route)
        val gone = ProviderProfile("not a valid id!", "x", "text", "chat", "http://192.168.1.5/v1", "m", allowHttp = true)
        assertEquals(UsageIdentity("unknown", "unknown", RouteType.OWN_NETWORK, null), TextUsage.identity(c, gone))
        assertEquals(TextUsage.PAIRED, TextUsage.identity(c, p.copy(id = PAIRED_SERVER_ID)))
    }

    // U3 audit follow-ups

    @Test fun `a History rewrite while Private session is on adds totals only`() = runBlocking<Unit> {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        TranscriptRepository.createForTest(c, AesHistoryCipher { key })
        val studio = RecordingRuntime.get(c)
        studio.privateSession(true)
        try {
            MockWebServer().use { server ->
                writing(server)
                server.enqueue(MockResponse().setBody(chat("Hello Ravi, can we meet?")))
                // The History screen passes privateSession = false; the switch is read inside rewrite.
                TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", false, privateTake = false)
                assertTrue("a private session's rewrite must not reach calls", sink.rows.isEmpty())
                assertEquals("rewrite", sink.privates.single().feature)
            }
        } finally { studio.privateSession(false); TranscriptRepository.resetForTest() }
    }

    @Test fun `only an OpenRouter connection's reported cost is trusted`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody(chat("x"))) }
            TextCall.send(TextCall.client(10), get(server), spec(identity = UsageIdentity("a", "openai_compatible", RouteType.CLOUD, "OpenRouter")))
            TextCall.send(TextCall.client(10), get(server), spec(identity = UsageIdentity("b", "openai_compatible", RouteType.CLOUD, null)))
            server.enqueue(MockResponse().setBody(chat("x")))
            // The preset says OpenRouter but the address is not openrouter.ai: the spec is not trusted.
            TextCall.send(TextCall.client(10), get(server), spec(identity = UsageIdentity("c", "openai_compatible", RouteType.CLOUD, "OpenRouter"), trusted = false))
            assertEquals(listOf("reported", "none", "none"), sink.rows.map { it.costSource })
            assertNull(sink.rows[1].costMicros); assertNull(sink.rows[2].costMicros)
            assertTrue(TextUsage.openRouterHost(ProviderProfile(name = "o", role = "text", protocol = "chat", baseUrl = "https://openrouter.ai/api/v1", model = "m")))
            for (u in listOf("https://openrouter.ai.evil.test/v1", "https://evil.test/openrouter.ai", "http://localhost:1/v1"))
                assertFalse(u, TextUsage.openRouterHost(ProviderProfile(name = "o", role = "text", protocol = "chat", baseUrl = u, model = "m")))
        }
    }

    @Test fun `an address refused by privateHttpOnly sends nothing and logs nothing`() = runBlocking<Unit> {
        MockWebServer().use { proxy ->
            proxy.start()
            val viaProxy = TextCall.client(10).newBuilder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("localhost", proxy.port))).build()
            val r = TextCall.send(viaProxy, Request.Builder().url("http://example.com/").build(), spec())
            assertEquals(PrivateNetwork.HTTP_REFUSED, (r as TextResult.Failed).error.message)
            assertTrue(sink.rows.isEmpty() && sink.privates.isEmpty())
        }
    }

    @Test fun `a cleanup route never prints its key`() {
        val r = DictationCleanupRoute(paired = ServerConfig("http://10.0.0.1:8787"), key = "sekret-token-123")
        assertFalse(r.toString().contains("sekret-token-123"))
    }

    // Phone and my server only / Private session also cover rewrite and voice commands

    private fun gateOff(id: String) {
        val nas = ProviderProfile("nas-speech", "NAS", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true)
        c.saveConnection(nas, "")
        SpeechFlows.save(c, SpeechFlow(2, listOf(FlowStep(nas.id, addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(c, false))
    }

    private fun cloudWriting(): ProviderProfile {
        val p = ProviderProfile(name = "Cloud writing", role = "text", protocol = "chat", baseUrl = "https://api.example-cloud.test/v1", model = "cloud-model")
        c.saveConnection(p.copy(allowNoKey = true), ""); c.activateText(p.copy(allowNoKey = true), false)
        return p
    }

    @Test fun `the gate table is the polishing rule`() {
        val cloud = ProviderProfile(name = "c", role = "text", protocol = "chat", baseUrl = "https://api.example-cloud.test/v1", model = "m")
        val nas = ProviderProfile(name = "n", role = "text", protocol = "chat", baseUrl = "https://nas.local/v1", model = "m")
        assertFalse(TextGate.cloudBlocked(cloud, privateTake = false, cloudAllowed = true))
        assertTrue(TextGate.cloudBlocked(cloud, privateTake = true, cloudAllowed = true))
        assertTrue(TextGate.cloudBlocked(cloud, privateTake = false, cloudAllowed = false))
        for (private in listOf(true, false)) for (allowed in listOf(true, false)) assertFalse(TextGate.cloudBlocked(nas, private, allowed))
        assertFalse(TextGate.ownNetworkOnly(false, true)); assertTrue(TextGate.ownNetworkOnly(true, true)); assertTrue(TextGate.ownNetworkOnly(false, false))
        assertEquals(WritingChoices.CLOUD_COMMAND_REFUSED, WritingChoices.commandRefusal(cloud, false))
        assertEquals(WritingChoices.CLOUD_COMMAND_REFUSED_PRIVATE, WritingChoices.commandRefusal(cloud, true, privateTake = true))
        assertNull(WritingChoices.commandRefusal(cloud, true)); assertNull(WritingChoices.commandRefusal(nas, false, privateTake = true))
    }

    @Test fun `rewrite to a cloud connection is refused when Phone and my server only is on, and sends nothing`() {
        cloudWriting(); gateOff("")
        val e = assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = false) } }
        assertEquals(TextGate.REWRITE_CLOUD_OFF, e.message)
        assertTrue(clients.isEmpty() && sink.rows.isEmpty() && sink.privates.isEmpty())
    }

    @Test fun `rewrite of a private take to a cloud connection is refused`() {
        cloudWriting()
        val e = assertThrows(IllegalStateException::class.java) { runBlocking { TranscriptRewrite.rewrite(c, "hello", "formal", false, privateTake = true) } }
        assertEquals(TextGate.REWRITE_CLOUD_OFF, e.message)
        assertTrue(sink.privates.isEmpty())
    }

    @Test fun `rewrite to an own network connection still works with the gate on and keeps the own network rules`() = runBlocking<Unit> {
        MockWebServer().use { server ->
            writing(server); gateOff("")
            server.enqueue(MockResponse().setBody(chat("Hello Ravi, can we meet?")))
            assertEquals("Hello Ravi, can we meet?", TranscriptRewrite.rewrite(c, "hello ravi can we meet", "formal", false, privateTake = false))
            assertRules(TranscriptRewrite.ownClient, 180, own = true)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `a command to an own network connection works with own network only, and the client keeps its rules`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Bonjour")))
            val r = CommandProcessor.run { runCommandOwn(commandConfig(server)) }
            assertEquals("Bonjour", r.text)
            assertRules(CommandProcessor.ownClient, 45, own = true)
        }
    }

    private fun CommandProcessor.runCommandOwn(config: CleanupProviderConfig): CommandProcessor.Result {
        val latch = CountDownLatch(1)
        var result: CommandProcessor.Result? = null
        process("hello", "make this a list", "", config, null, true) { result = it; latch.countDown() }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        return result!!
    }

    @Test fun `client selection is a pure choice between the own network client and the plain one`() {
        assertSame(TranscriptRewrite.client, TranscriptRewrite.clientFor(privateTake = false, cloudAllowed = true))
        assertSame(TranscriptRewrite.ownClient, TranscriptRewrite.clientFor(privateTake = true, cloudAllowed = true))
        assertSame(TranscriptRewrite.ownClient, TranscriptRewrite.clientFor(privateTake = false, cloudAllowed = false))
        assertSame(TranscriptRewrite.ownClient, TranscriptRewrite.clientFor(privateTake = true, cloudAllowed = false))
        assertSame(CommandProcessor.client, CommandProcessor.clientFor(false))
        assertSame(CommandProcessor.ownClient, CommandProcessor.clientFor(true))
        assertNotSame(TranscriptRewrite.client, TranscriptRewrite.ownClient)
        assertTrue(TranscriptRewrite.ownClient.dns is PrivateOnlyDns); assertFalse(TranscriptRewrite.client.dns is PrivateOnlyDns)
        assertTrue(CommandProcessor.ownClient.dns is PrivateOnlyDns); assertFalse(CommandProcessor.client.dns is PrivateOnlyDns)
    }

    @Test fun `commands refuse added or dropped negation and never expose the rejected response`() {
        for ((original, answer) in listOf("Do not take it" to "Take it", "Take it" to "Do not take it", "No" to "Yes")) {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody(chat(answer)))
                val done = CountDownLatch(1)
                var result: CommandProcessor.Result? = null
                CommandProcessor.process(original, "Make it concise", "", commandConfig(server), null, false) { result = it; done.countDown() }
                assertTrue(done.await(10, TimeUnit.SECONDS))
                assertNull(result!!.text)
                assertEquals(TextMeaning.MESSAGE, result!!.error)
            }
        }
    }

    @Test fun `commands with inline content receive the same negation protection`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Take it")))
            val done = CountDownLatch(1)
            var result: CommandProcessor.Result? = null
            CommandProcessor.process("", "Make a list: do not take it", "", commandConfig(server), null, false) { result = it; done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS)); assertNull(result!!.text)
        }
    }

    @Test fun `commands keep a nonempty source authoritative over inline instruction content`() {
        assertTrue(CommandProcessor.COMMAND_PROMPT.contains("when CURRENT_TEXT is nonempty, it is the sole source"))
        assertFalse(CommandProcessor.COMMAND_PROMPT.contains("use that content instead of CURRENT_TEXT"))
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Do not attend.")))
            val done = CountDownLatch(1)
            var result: CommandProcessor.Result? = null
            CommandProcessor.process("Do not attend", "Make it concise", "", commandConfig(server), null, false) { result = it; done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS)); assertEquals("Do not attend.", result!!.text)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(chat("Do not take it")))
            val done = CountDownLatch(1)
            var result: CommandProcessor.Result? = null
            CommandProcessor.process("Take it", "Summarize: do not take it", "", commandConfig(server), null, false) { result = it; done.countDown() }
            assertTrue(done.await(10, TimeUnit.SECONDS)); assertNull(result!!.text)
        }
    }
}
