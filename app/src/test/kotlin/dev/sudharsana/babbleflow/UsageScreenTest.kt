package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/** U4 (ADR-006 section 4): the Usage screen's wording and rules, tested on the pure report. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsageScreenTest {
    private val c get() = RuntimeEnvironment.getApplication()
    private val now = Instant.parse("2026-10-30T14:30:00Z").toEpochMilli()
    private val groq = Connection("g1", "My Groq", ConnectionKind.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", preset = "Groq")
    private val router = Connection("or1", "Router", ConnectionKind.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", preset = "OpenRouter")
    private val server = Connection(PAIRED_SERVER_ID, "Home GPU", ConnectionKind.PAIRED, "https://gpu.example", preset = null)

    private fun counters(calls: Long = 3, failures: Long = 0, audioMs: Long = 0, reported: Long = 0, estimated: Long = 0, maybePaid: Long = 0, tokens: Long = 0) =
        UsageCounters(calls = calls, failures = failures, audioMs = audioMs, reportedMicros = reported, estimatedMicros = estimated, maybePaidMicros = maybePaid, inputTokens = tokens)
    private fun total(id: String, c: UsageCounters, feature: String = "speech") = UsageTotal("", id, feature, c)
    private fun call(id: String, kind: String = "openai_compatible", route: String = "CLOUD", cost: Long? = 1_000, source: String = "estimated", at: Long = now - 1_800_000, status: String = "ok", maybePaid: Boolean = false) =
        RecentCall(1, at, UsageCall("run1", "speech", id, kind, route, "whisper-large-v3", status, 1200, audioMs = 30_000, billedMs = 30_000, costMicros = cost, costSource = source, maybePaid = maybePaid))
    private fun report(data: UsageData, vararg connections: Connection) =
        UsageReport.build(c, data, connections.toList(), ZoneOffset.UTC, Locale.US, now)
    private val empty = UsageData.EMPTY

    @Test fun `a card reads the connection's current name and a rename applies at once`() {
        val data = empty.copy(month = listOf(total("g1", counters())))
        assertEquals("My Groq", report(data, groq).cards.single().title)
        assertEquals("Groq main", report(data, groq.copy(name = "Groq main")).cards.single().title)
    }

    @Test fun `a connection that no longer exists shows its kind and names nothing`() {
        val data = empty.copy(month = listOf(total("gone", counters())), kinds = mapOf("gone" to "elevenlabs"), recent = listOf(call("gone", "elevenlabs")))
        val r = report(data, groq)
        assertEquals(listOf("My Groq", "Deleted connection (ElevenLabs)"), r.cards.map { it.title })
        assertTrue(r.recent.single().contains("Deleted connection (ElevenLabs)"))
        assertEquals("Deleted connection", UsageReport.deletedLabel(c, null))
        assertEquals("Deleted connection", UsageReport.deletedLabel(c, "something_new"))
    }

    @Test fun `reported cost is a plain figure, an estimate says about and no price says not reported`() {
        val f = UsageFormat(Locale.US)
        assertEquals("$0.42", f.cost(c, counters(reported = 420_000)))
        assertEquals("about $0.40", f.cost(c, counters(estimated = 400_000)))
        assertEquals("not reported", f.cost(c, counters()))
        assertEquals("$0.42 plus about $0.10", f.cost(c, counters(reported = 420_000, estimated = 100_000)))
        assertEquals("$0.001", f.usd(1_000)); assertEquals("$0.0005", f.usd(500)); assertEquals("$0.01", f.usd(10_000))
    }

    @Test fun `a period line counts calls, audio, tokens and failures and flags what may have been charged`() {
        val f = UsageFormat(Locale.US)
        assertEquals("No calls", f.period(c, UsageCounters(), false))
        assertEquals("3 calls · 12.5 min · about $0.40 · 1 failed · may have been charged · about $0.004",
            f.period(c, counters(failures = 1, audioMs = 750_000, estimated = 400_000, maybePaid = 4_000), false))
        assertEquals("1 call · 1,200 tokens · not reported", f.period(c, counters(calls = 1, tokens = 1200), false))
        assertFalse("nothing charged, nothing said", f.period(c, counters(), false).contains("charged"))
    }

    @Test fun `your server and this phone show calls and time only, never money`() {
        val money = counters(calls = 4, audioMs = 90_000, reported = 5_000_000, estimated = 5_000_000, maybePaid = 9_000, tokens = 500)
        val data = empty.copy(today = listOf(total(PAIRED_SERVER_ID, money), total("phone", money)), month = listOf(total(PAIRED_SERVER_ID, money), total("phone", money)),
            latency = listOf(LatencyStat("phone", "speech", 4, 800, 2500), LatencyStat(PAIRED_SERVER_ID, "polish", 2, 1500, 1500)),
            recent = listOf(call("phone", "unknown", "ON_DEVICE", null, "none"), call(PAIRED_SERVER_ID, "paired", "PAIRED_SERVER", null, "none")))
        val r = report(data, server)
        for (card in listOf(r.server, r.phone)) {
            assertTrue(card.timeOnly); assertNull(card.balanceHost)
            val text = (card.periods.map { it.second } + card.latency).joinToString("\n")
            assertEquals("4 calls", card.periods.first().second)
            for (word in listOf("$", "about", "not reported", "tokens", "min", "charged")) assertFalse("$word in $text", text.contains(word))
        }
        assertEquals(listOf("Speech · median 800 ms · most within 2.5 s · 4 calls"), r.phone.latency)
        assertEquals("My GPU server", r.server.title); assertEquals("This phone", r.phone.title)
        r.recent.forEach { line -> assertFalse(line, line.contains("$") || line.contains("about") || line.contains("not reported")) }
        assertTrue(r.recent[0].startsWith("14:00 · Speech · This phone · whisper-large-v3 · 1.2 s"))
        assertTrue(r.recent[1].contains("Home GPU"))
    }

    @Test fun `a recent call is one line with time, feature, name, model, size, cost and latency`() {
        val data = empty.copy(recent = listOf(call("g1"), call("g1", cost = 420_000, source = "reported", at = now - 86_400_000 * 2), call("g1", cost = null, source = "none", status = "failed")))
        val lines = report(data, groq).recent
        assertEquals("14:00 · Speech · My Groq · whisper-large-v3 · 30 s · about $0.001 · 1.2 s", lines[0])
        assertEquals("Oct 28 14:30 · Speech · My Groq · whisper-large-v3 · 30 s · $0.42 · 1.2 s", lines[1])
        assertEquals("14:00 · Speech · My Groq · whisper-large-v3 · 30 s · not reported · failed · 1.2 s", lines[2])
    }

    @Config(qualifiers = "ja") @Test fun `a recent call's status is in the phone's language`() {
        val data = empty.copy(recent = listOf("failed", "cancelled", "rejected").map { call("g1", cost = null, source = "none", status = it) })
        val lines = report(data, groq).recent
        for ((line, word) in lines.zip(listOf("失敗", "キャンセル", "拒否"))) assertTrue(line, line.contains(" · $word · "))
    }

    @Test fun `only OpenRouter and ElevenLabs cards get a balance button, named after the host`() {
        val eleven = Connection("el1", "Voice", ConnectionKind.ELEVENLABS, "https://api.elevenlabs.io/v1", preset = "ElevenLabs")
        val custom = router.copy(id = "or2", name = "Proxy", baseUrl = "https://proxy.example/api/v1")
        val data = empty.copy(balances = mapOf(
            "or1" to BalanceSnapshot("or1", now, "usd_micros", 4_200_000, 10_000_000, 5_800_000),
            "el1" to BalanceSnapshot("el1", now, "credits", 12_340, 100_000, 87_660, Instant.parse("2026-11-14T00:00:00Z").toEpochMilli()),
            "g1" to BalanceSnapshot("g1", now, "usd_micros", 1, null, null), "or2" to BalanceSnapshot("or2", now, "usd_micros", 1, null, null)))
        val cards = report(data, groq, router, eleven, custom).cards.associateBy { it.id }
        assertNull(cards.getValue("g1").balanceHost); assertNull(cards.getValue("g1").balanceLine)
        assertNull("a custom host gets no button and no line", cards.getValue("or2").balanceHost)
        assertEquals("openrouter.ai", cards.getValue("or1").balanceHost); assertEquals("api.elevenlabs.io", cards.getValue("el1").balanceHost)
        assertEquals("$4.20 used of a $10.00 limit · $5.80 left · checked 14:30", cards.getValue("or1").balanceLine)
        assertEquals("12,340 of 100,000 credits used · resets Nov 14 · checked 14:30", cards.getValue("el1").balanceLine)
    }

    @Test fun `latency lists the median and the time most calls finished within, per feature and the footnotes carry the price version`() {
        val data = empty.copy(latency = listOf(LatencyStat("g1", "speech", 10, 1200, 3400)), priceVersion = "2026-10-30")
        val r = report(data, groq)
        assertEquals(listOf("Speech · median 1.2 s · most within 3.4 s · 10 calls"), r.cards.single().latency)
        assertEquals("Private sessions add to totals only, and private on phone polishing adds nothing.", r.footnotes[0])
        assertEquals("Estimates use list prices from 2026-10-30; free allowances are not subtracted.", r.footnotes[1])
        assertEquals("Calls this phone made to your connections. 'About' marks an estimate.", r.intro)
    }
}
