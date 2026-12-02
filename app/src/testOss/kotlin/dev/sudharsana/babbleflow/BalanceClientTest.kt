package dev.sudharsana.babbleflow

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneOffset
import java.util.UUID

/** U4 (ADR-006 section 4): the tap only balance check keeps to its host, its header, no redirects, a size cap and numbers only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BalanceClientTest {
    private val KEY = "sk-or-v1-SECRETKEY-9f8e7d6c"
    private val server = MockWebServer()
    private val other = MockWebServer()
    /** The mock stands in for the provider's host; production uses [BalanceClient.PROVIDER_HOSTS]. */
    private val hosts get() = mapOf("OpenRouter" to server.url("/").host, "ElevenLabs" to server.url("/").host)

    @Before fun start() { server.start(); other.start() }
    @After fun stop() { server.shutdown(); other.shutdown() }

    private fun openRouter(path: String = "/api/v1") = Connection("or1", "My router", ConnectionKind.OPENAI_COMPATIBLE, server.url(path).toString().trimEnd('/'), allowHttp = true, preset = "OpenRouter")
    private fun eleven(path: String = "/v1") = Connection("el1", "My voice", ConnectionKind.ELEVENLABS, server.url(path).toString().trimEnd('/'), allowHttp = true, preset = "ElevenLabs")
    private val orBody = """{"data":{"label":"x","usage":4.2,"limit":10,"limit_remaining":5.8,"is_free_tier":false}}"""
    private val elBody = """{"tier":"free","character_count":12340,"character_limit":100000,"next_character_count_reset_unix":1792000000,"status":"active"}"""
    private fun fetch(c: Connection, key: String = KEY, now: Long = 1_000L) = BalanceClient.fetchFor(c, key, BalanceClient.client(), { now }, hosts, true)

    @Test fun `a host that is not the provider's is refused and no request is made`() {
        val custom = openRouter().copy(baseUrl = "https://evil.example/api/v1")
        assertTrue(BalanceClient.fetch(custom, KEY) is BalanceResult.Refused)
        // The mock answers on 127.0.0.1, which is not openrouter.ai.
        assertTrue(BalanceClient.fetch(openRouter(), KEY) is BalanceResult.Refused)
        assertTrue(BalanceClient.fetchFor(openRouter().copy(preset = null), KEY, BalanceClient.client(), { 1L }, hosts, true) is BalanceResult.Refused)
        assertTrue(BalanceClient.fetchFor(openRouter().copy(preset = "Groq"), KEY, BalanceClient.client(), { 1L }, hosts, true) is BalanceResult.Refused)
        assertEquals(0, server.requestCount)
        assertNull(BalanceClient.host(custom))
        assertEquals("openrouter.ai", BalanceClient.host(Connection("a", "n", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "OpenRouter")))
        assertEquals("api.elevenlabs.io", BalanceClient.host(Connection("b", "n", ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1", preset = "ElevenLabs")))
    }

    @Test fun `plain http is refused even with the connection's http switch on, and no request is made`() {
        for (allow in listOf(false, true)) {
            val http = Connection("a", "n", ConnectionKind.OPENAI_COMPATIBLE, "http://openrouter.ai/api/v1", allowHttp = allow, preset = "OpenRouter")
            assertNull(BalanceClient.host(http)); assertTrue(BalanceClient.fetch(http, KEY) is BalanceResult.Refused)
        }
        // The mock is plain http on a matching host: only the test only flag lets it through, so the default really refuses it.
        assertTrue(BalanceClient.fetchFor(openRouter(), KEY, BalanceClient.client(), { 1L }, hosts, false) is BalanceResult.Refused)
        assertEquals(0, server.requestCount)
    }

    @Test fun `lookalike hosts are refused and the real host in any case is allowed`() {
        fun or(url: String) = Connection("a", "n", ConnectionKind.OPENAI_COMPATIBLE, url, preset = "OpenRouter")
        fun el(url: String) = Connection("b", "n", ConnectionKind.ELEVENLABS, url, preset = "ElevenLabs")
        for (bad in listOf("https://openrouter.ai.evil.com/api/v1", "https://evilopenrouter.ai/api/v1", "https://openrouter.ai@evil.com/api/v1",
            "https://evil.com#@openrouter.ai/api/v1", "https://evil.com/?h=openrouter.ai", "https://sub.openrouter.ai/api/v1")) {
            assertNull(bad, BalanceClient.host(or(bad))); assertTrue(bad, BalanceClient.fetch(or(bad), KEY) is BalanceResult.Refused)
        }
        for (bad in listOf("https://api.elevenlabs.io.evil.com/v1", "https://evilapi.elevenlabs.io/v1", "https://api.elevenlabs.io@evil.com/v1",
            "https://evil.com#@api.elevenlabs.io/v1", "https://elevenlabs.io/v1", "https://x.api.elevenlabs.io/v1")) {
            assertNull(bad, BalanceClient.host(el(bad))); assertTrue(bad, BalanceClient.fetch(el(bad), KEY) is BalanceResult.Refused)
        }
        assertEquals("openrouter.ai", BalanceClient.host(or("https://OPENROUTER.AI/api/v1")))
        assertEquals("api.elevenlabs.io", BalanceClient.host(el("https://API.ElevenLabs.IO/v1")))
    }

    @Test fun `OpenRouter key goes in the Authorization header only and the path is joined onto the base`() {
        server.enqueue(MockResponse().setBody(orBody))
        val result = fetch(openRouter())
        val request = server.takeRequest()
        assertEquals("Bearer $KEY", request.getHeader("Authorization"))
        assertEquals("/api/v1/key", request.path)
        assertEquals("GET", request.method)
        assertFalse(request.requestUrl.toString().contains(KEY)); assertEquals(0, request.bodySize)
        val s = (result as BalanceResult.Ok).snapshot
        assertEquals(BalanceSnapshot("or1", 1_000L, "usd_micros", 4_200_000, 10_000_000, 5_800_000, null), s)
    }

    @Test fun `ElevenLabs key goes in xi-api-key and the preset's own v1 is not doubled`() {
        server.enqueue(MockResponse().setBody(elBody)); server.enqueue(MockResponse().setBody(elBody))
        val s = (fetch(eleven()) as BalanceResult.Ok).snapshot
        val first = server.takeRequest()
        assertEquals(KEY, first.getHeader("xi-api-key")); assertNull(first.getHeader("Authorization"))
        assertEquals("/v1/user/subscription", first.path); assertFalse(first.path!!.contains(KEY))
        assertEquals(BalanceSnapshot("el1", 1_000L, "credits", 12_340, 100_000, 87_660, 1_792_000_000_000L), s)
        fetch(eleven("/")); assertEquals("/v1/user/subscription", server.takeRequest().path)
    }

    @Test fun `a redirect is a failure and the other host sees nothing`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/stolen").toString()))
        assertTrue(fetch(openRouter()) is BalanceResult.Failed)
        assertEquals(1, server.requestCount); assertEquals(0, other.requestCount)
    }

    @Test fun `401 and 403 say the balance is not available with this key and 500 is a plain failure`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"bad key $KEY"}"""))
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("secret connection text"))
        assertTrue(fetch(openRouter()) is BalanceResult.NotAvailable)
        assertTrue(fetch(openRouter()) is BalanceResult.NotAvailable)
        assertTrue(fetch(openRouter()) is BalanceResult.Failed)
        assertEquals("Balance not available with this key", BALANCE_NOT_AVAILABLE)
    }

    @Test fun `strings in number fields give no snapshot and no crash`() {
        for (body in listOf("""{"data":{"usage":"4.2"}}""", """{"data":{"usage":4.2,"limit":"10"}}""", """{"data":{"usage":4.2,"limit_remaining":"lots"}}""",
            """{"data":{}}""", """{"data":"x"}""", "not json", """{"data":{"usage":-1}}""")) {
            server.enqueue(MockResponse().setBody(body))
            assertTrue(body, fetch(openRouter()) is BalanceResult.Failed)
        }
        for (body in listOf("""{"character_count":"12","character_limit":100,"next_character_count_reset_unix":1}""",
            """{"character_count":12,"character_limit":"100","next_character_count_reset_unix":1}""", """{"character_count":12,"character_limit":100}""",
            """{"character_count":12,"character_limit":100,"next_character_count_reset_unix":"soon"}""")) {
            server.enqueue(MockResponse().setBody(body))
            assertTrue(body, fetch(eleven()) is BalanceResult.Failed)
        }
    }

    @Test fun `a limit of null is no limit`() {
        server.enqueue(MockResponse().setBody("""{"data":{"usage":0.0123,"limit":null,"limit_remaining":null}}"""))
        val s = (fetch(openRouter()) as BalanceResult.Ok).snapshot
        assertEquals(12_300L, s.used); assertNull(s.cap); assertNull(s.remaining)
    }

    @Test fun `a body over 64 KB is refused`() {
        server.enqueue(MockResponse().setBody("""{"data":{"usage":1,"pad":"${"x".repeat(70_000)}"}}"""))
        assertTrue(fetch(openRouter()) is BalanceResult.Failed)
        server.enqueue(MockResponse().setBody("""{"data":{"usage":1,"pad":"${"x".repeat(60_000)}"}}"""))
        assertTrue("under the cap parses", fetch(openRouter()) is BalanceResult.Ok)
    }

    @Test fun `a blank key makes no request`() {
        assertTrue(fetch(openRouter(), key = "") is BalanceResult.NotAvailable)
        assertEquals(0, server.requestCount)
    }

    // Calibration

    private fun snap(at: Long, used: Long, resets: Long = 100) = BalanceSnapshot("el1", at, "credits", used, 100_000, 100_000 - used, resets)
    private fun call(at: Long, billedMs: Long, model: String = "scribe_v2", conn: String = "el1", kind: String = "elevenlabs", feature: String = "speech", status: String = "ok") =
        CalibrationCall(at, conn, kind, feature, model, status, billedMs)
    private val HOUR = 3_600_000L

    @Test fun `a pair with a credit increase and only one ElevenLabs model gives credits per audio hour`() {
        val samples = RateCalibration.samples("el1", listOf(snap(0, 1000), snap(100, 1600)), listOf(call(10, HOUR / 2), call(20, HOUR / 2)))
        assertEquals(listOf("scribe_v2" to 600L), samples)
    }

    @Test fun `mixed models other providers failures other connections and no calls skip the pair`() {
        val pair = listOf(snap(0, 1000), snap(100, 1600))
        fun skipped(vararg calls: CalibrationCall) = RateCalibration.samples("el1", pair, calls.toList()).isEmpty()
        assertTrue("mixed models", skipped(call(10, HOUR), call(20, HOUR, model = "scribe_v1")))
        assertTrue("a Groq call", skipped(call(10, HOUR), call(20, HOUR, conn = "g1", kind = "openai_compatible")))
        assertTrue("a polish call", skipped(call(10, HOUR), call(20, 0, feature = "polish")))
        assertTrue("a failed call", skipped(call(10, HOUR), call(20, HOUR, status = "failed")))
        assertTrue("no calls", skipped())
        assertTrue("a call outside the window", skipped(call(500, HOUR)))
        assertTrue("no billed time", skipped(call(10, 0)))
        assertTrue("credits did not rise", RateCalibration.samples("el1", listOf(snap(0, 1000), snap(100, 1000)), listOf(call(10, HOUR))).isEmpty())
        assertTrue("a reset between", RateCalibration.samples("el1", listOf(snap(0, 1000, resets = 100), snap(100, 1600, resets = 200)), listOf(call(10, HOUR))).isEmpty())
        assertTrue("balance in dollars", RateCalibration.samples("el1", listOf(snap(0, 1000).copy(unit = "usd_micros"), snap(100, 1600).copy(unit = "usd_micros")), listOf(call(10, HOUR))).isEmpty())
    }

    @Test fun `the rate is the median of the last five samples per model`() {
        val samples = listOf(1L, 1000L, 7L, 9L, 5L, 3L, 100L).map { "scribe_v2" to it } + ("scribe_v1" to 40L)
        val rates = RateCalibration.rates(samples)
        assertEquals(Rate(7, 5), rates["scribe_v2"]) // last five: 7, 9, 5, 3, 100 -> sorted 3 5 7 9 100
        assertEquals(Rate(40, 1), rates["scribe_v1"])
        assertEquals(15, RateCalibration.median(listOf(10, 20)))
    }

    // The store

    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun `snapshots keep the newest twenty per connection and recalibrate writes the rate row`() {
        var now = 1_000_000L
        val log = UsageLog(UsageDatabase(app, "u-${UUID.randomUUID()}.db"), { now }, ZoneOffset.UTC)
        repeat(25) { log.saveBalance(snap(it * 10L, it * 100L).copy(connectionId = "other")) }
        assertEquals(20, log.balances("other").size); assertEquals(50L, log.balances("other").first().fetchedAt)
        log.saveBalance(snap(now, 1000)); assertEquals(1, log.balances("el1").size)
        now += 1000
        log.record(UsageCall("r1", "speech", "el1", "elevenlabs", "CLOUD", "scribe_v2", "ok", 900, audioMs = HOUR, billedMs = HOUR, costSource = "none"))
        now += 1000
        log.saveBalance(snap(now, 1600))
        log.recalibrate("el1")
        val rate = log.rates().single()
        assertEquals(RateRow("el1", "scribe_v2", 600, 1, now), rate)
        assertEquals(snap(now, 1600), log.latestBalances()["el1"])
    }

    @Test fun `an ElevenLabs speech row takes credits from the calibrated rate, estimated, and others do not`() {
        val log = UsageLog(UsageDatabase(app, "u-${UUID.randomUUID()}.db"), { 5_000L }, ZoneOffset.UTC)
        log.saveBalance(snap(1, 1000)); log.record(UsageCall("r0", "speech", "el1", "elevenlabs", "CLOUD", "scribe_v2", "ok", 1, audioMs = HOUR, billedMs = HOUR))
        log.saveBalance(snap(10_000, 1600)); log.recalibrate("el1")
        assertEquals(600L, log.rates().single().creditsPerAudioHour)
        val sink = UsageLogSink(log, { it.run() })
        fun speech(kind: String = "elevenlabs", status: String = "ok", model: String = "scribe_v2") =
            UsageCall("r1", "speech", "el1", kind, "CLOUD", model, status, 1, audioMs = HOUR / 2, billedMs = HOUR / 2)
        sink.record(speech()); sink.record(speech(kind = "openai_compatible")); sink.record(speech(status = "failed")); sink.record(speech(model = "scribe_v1"))
        val credits = log.recent().sortedBy { it.id }.drop(1).map { it.call.credits }
        assertEquals(listOf(300L, null, null, null), credits)
    }

    @Test fun `an absurd rate is never stored from a pair, and one already stored cannot drop the row`() {
        val huge = listOf(snap(0, 0), snap(100, Long.MAX_VALUE / 1000))
        assertTrue("overflow", RateCalibration.samples("el1", huge, listOf(call(10, 1))).isEmpty())
        assertTrue("past the cap", RateCalibration.samples("el1", listOf(snap(0, 0), snap(100, 5_000_000)), listOf(call(10, 1))).isEmpty())
        val db = UsageDatabase(app, "u-${UUID.randomUUID()}.db")
        val log = UsageLog(db, { 5_000L }, ZoneOffset.UTC)
        db.writableDatabase.execSQL("INSERT INTO rate VALUES('el1','scribe_v2',${Long.MAX_VALUE / 2},1,1)")
        UsageLogSink(log, { it.run() }).record(UsageCall("r1", "speech", "el1", "elevenlabs", "CLOUD", "scribe_v2", "ok", 1, audioMs = HOUR, billedMs = HOUR))
        val row = log.recent().single().call
        assertNull(row.credits)
        assertEquals(1, log.totals(1).single().counters.calls)
    }

    @Test fun `a balance saved after Clear usage record began belongs to the old file and is dropped`() {
        val log = UsageLog(UsageDatabase(app, "u-${UUID.randomUUID()}.db"), { 5_000L }, ZoneOffset.UTC)
        val queue = mutableListOf<Runnable>()
        val sink = UsageLogSink(log, { queue += it })
        val before = sink.generation()
        sink.saveBalance(snap(1, 1), before)            // queued ahead of the wipe: lands, then the wipe removes it
        sink.wipe()
        sink.saveBalance(snap(2, 2), before)            // queued after the wipe: stale, dropped
        queue.forEach { it.run() }
        assertTrue(log.balances("el1").isEmpty())
        sink.saveBalance(snap(3, 3), sink.generation()) // a check that began after the clear is kept
        queue.drop(3).forEach { it.run() }
        assertEquals(listOf(3L), log.balances("el1").map { it.fetchedAt })
    }
}
