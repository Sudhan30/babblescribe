package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** The per dictation breakdown: the sheet content as a pure function, then the screens that open it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictationBreakdownTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    private val secret = "ZEBRA-QUARTZ spoken secret words"
    private val created = Instant.parse("2026-11-05T02:32:00Z").toEpochMilli()
    private val run = "run-abc-123"

    private fun step(profile: String, outcome: String = SpeechStepRow.OK, failure: String? = null, from: Int = 1, to: Int = 1, ms: Long = 3200, audio: Long = 12_000,
                     maybePaid: Boolean = false, model: String = "scribe_v1") =
        SpeechStepRow(from, to, profile, model, outcome, failure, null, ms, audio, maybePaid)

    private fun entry(
        speech: List<SpeechStepRow> = listOf(step("ElevenLabs")), polish: List<PolishStepRow> = emptyList(), runId: String? = run,
        recognitionMs: Long? = 3200, processingMs: Long? = 1100, duration: Long = 12_000,
    ) = TranscriptEntry(
        id = "note-1", createdAt = created, text = secret, original = secret, title = "Title $secret", durationMs = duration,
        recognitionMs = recognitionMs, textProcessingMs = processingMs, speechSteps = speech, polishSteps = polish, usageRunId = runId,
    )

    private fun call(
        feature: String = "speech", conn: String = "el1", kind: String = "elevenlabs", model: String = "scribe_v1", status: String = "ok", latency: Long = 3000,
        cost: Long? = null, source: String = "none", credits: Long? = null, failure: String? = null, maybePaid: Boolean = false, audio: Long? = 12_000,
    ) = UsageCall(run, feature, conn, kind, "CLOUD", model, status, latency, failure = failure, audioMs = audio, costMicros = cost, credits = credits,
        costSource = source, maybePaid = maybePaid)

    private val names = mapOf("el1" to "ElevenLabs", "or1" to "OpenRouter")
    private fun build(e: TranscriptEntry, calls: List<UsageCall>?, locale: Locale = Locale.US) =
        DictationBreakdown.build(RuntimeEnvironment.getApplication(), e, calls, names, locale, TimeZone.getTimeZone("UTC"))
    private fun everything(x: BreakdownContent) =
        (listOf(x.title) + x.summary.flatMap { listOf(it.label, it.value) } + (x.speech + x.polish + x.costs.orEmpty()).flatMap { listOf(it.title) + it.lines } + listOfNotNull(x.costNote))

    // The pure builder

    @Test fun `header and summary carry the date, recording length, total time and total cost`() {
        val x = build(entry(), listOf(call(cost = 420_000, source = "reported")))
        assertTrue(x.title, x.title.contains("Nov 5, 2026") && x.title.contains("2:32"))
        assertEquals(
            listOf(
                "Recording length" to "12 s", "Total time" to "4.3 s (speech 3.2 s, polishing 1.1 s)",
                "Total cost" to "$0.42, reported by the service",
            ),
            x.summary.map { it.label to it.value },
        )
    }

    @Test fun `a part names its connection, model, audio length, time and result`() {
        val x = build(entry(listOf(step("ElevenLabs", from = 1, to = 3, ms = 5400, audio = 31_000))), emptyList())
        val part = x.speech.single()
        assertEquals("Parts 1 to 3, ElevenLabs", part.title)
        assertEquals(listOf("Model: scribe_v1", "Audio length: 31 s", "Time taken: 5.4 s", "Result: Done"), part.lines)
    }

    @Test fun `a fallback is told in plain words`() {
        val rows = listOf(step("OpenRouter", SpeechStepRow.FAILED, "RATE_LIMITED", ms = 800), step("ElevenLabs"))
        val x = build(entry(rows), emptyList())
        assertTrue(x.speech[0].lines.contains("Result: OpenRouter busy, ElevenLabs took over"))
        assertTrue(x.speech[1].lines.contains("Result: Done"))
    }

    @Test fun `a failure nobody took over says so, and a maybe paid failure says it may have been charged`() {
        val x = build(entry(listOf(step("OpenRouter", SpeechStepRow.FAILED, "KEY_REJECTED", maybePaid = true))), emptyList())
        assertTrue(x.speech.single().lines.contains("Result: OpenRouter key rejected, no other step could take over, may have been charged"))
    }

    @Test fun `a skipped step shows why and no time`() {
        val x = build(entry(listOf(step("OpenRouter", SpeechStepRow.SKIPPED, "cloud_off"), step("ElevenLabs"))), emptyList())
        val lines = x.speech[0].lines
        assertTrue(lines.contains("Result: Skipped, cloud connections are off"))
        assertFalse(lines.any { it.startsWith("Time taken") })
    }

    @Test fun `polishing steps show model, time from their calls and outcome`() {
        val rows = listOf(
            PolishStepRow("OpenRouter", "m-fast", PolishStepRow.FAILED, "RATE_LIMITED", 0, "or1"),
            PolishStepRow("Anthropic", "m-big", PolishStepRow.OK, null, 4, "an1"),
        )
        val calls = listOf(call("polish", "or1", "openai_compatible", "m-fast", "failed", 700, failure = "RATE_LIMITED"), call("polish", "an1", "anthropic", "m-big", latency = 1800), call("polish", "an1", "anthropic", "m-big", latency = 1200))
        val x = build(entry(polish = rows), calls)
        assertEquals(listOf("Model: m-fast", "Time taken: 700 ms", "Result: OpenRouter busy, Anthropic took over"), x.polish[0].lines)
        assertEquals(listOf("Model: m-big", "Time taken: 3.0 s", "Result: Polished 4 sections"), x.polish[1].lines)
    }

    @Test fun `a polishing step with no matching call says its time was not recorded`() {
        val x = build(entry(polish = listOf(PolishStepRow("Anthropic", "m", PolishStepRow.OK, null, 1, ""))), emptyList())
        assertTrue(x.polish.single().lines.contains("Time taken: not recorded"))
    }

    @Test fun `cost sources are told apart and never mixed`() {
        val calls = listOf(
            call(cost = 420_000, source = "reported"),
            call("polish", "or1", "openai_compatible", "m", cost = 100_000, source = "estimated"),
            call("title", "or1", "openai_compatible", "m", cost = null, source = "none"),
        )
        val x = build(entry(), calls)
        assertEquals("$0.42 reported plus about $0.10 estimated", x.summary.last().value)
        val lines = x.costs!!.flatMap { it.lines }
        assertTrue(lines.contains("Cost: $0.42, reported by the service"))
        assertTrue(lines.contains("Cost: about $0.10, estimated"))
        assertTrue(lines.contains("Cost: not known"))
    }

    @Test fun `no cost at all is not known and an invented zero never appears`() {
        val x = build(entry(), listOf(call(source = "none")))
        assertEquals("Not known", x.summary.last().value)
        assertFalse(everything(x).any { it.contains("$0") })
    }

    @Test fun `a free reported call is a real zero`() {
        assertEquals("$0.00, reported by the service", build(entry(), listOf(call(cost = 0, source = "reported"))).summary.last().value)
    }

    @Test fun `credits are shown when that is what was recorded`() {
        val x = build(entry(), listOf(call(credits = 120, source = "none")))
        assertEquals("about 120 credits", x.summary.last().value)
        assertTrue(x.costs!!.single().lines.contains("Credits: about 120"))
    }

    @Test fun `a call that may have been charged is shown on its row and kept out of the total`() {
        val calls = listOf(call(cost = 200_000, source = "reported"), call(status = "failed", failure = "OFFLINE", cost = 50_000, source = "estimated", maybePaid = true))
        val x = build(entry(), calls)
        assertEquals("$0.20, reported by the service", x.summary.last().value)
        assertTrue(x.costs!!.flatMap { it.lines }.contains("Cost: may have been charged, about $0.05"))
    }

    @Test fun `money rounds by size like the Usage screen`() {
        val m = DictationBreakdown.Money(RuntimeEnvironment.getApplication(), Locale.US)
        assertEquals("$0.00", m.usd(0))
        assertEquals("$0.0010", m.usd(999))
        assertEquals("$0.001", m.usd(1_234))
        assertEquals("$0.01", m.usd(12_000))
        assertEquals("$0.01", m.usd(10_500))
        assertEquals("$0.42", m.usd(420_000))
        assertEquals("$12.35", m.usd(12_345_678))
    }

    @Test fun `money follows the locale`() {
        val total = build(entry(), listOf(call(cost = 420_000, source = "reported")), Locale.FRANCE).summary.last().value
        assertTrue(total, total.contains("0,42"))
    }

    @Test fun `calls are grouped by connection, model and result with summed time`() {
        val calls = listOf(call(latency = 1000, cost = 100_000, source = "reported"), call(latency = 2000, cost = 200_000, source = "reported"))
        val x = build(entry(), calls)
        val part = x.costs!!.single()
        assertEquals("Speech, ElevenLabs", part.title)
        assertTrue(part.lines.contains("2 calls"))
        assertTrue(part.lines.contains("Time taken: 3.0 s"))
        assertTrue(part.lines.contains("Cost: $0.30, reported by the service"))
    }

    @Test fun `your own hardware shows no money and a deleted connection shows only its kind`() {
        val calls = listOf(call(conn = "configured-server", kind = "paired", model = "whisper", latency = 900), call(conn = "gone", kind = "elevenlabs", cost = 1_000, source = "reported"))
        val x = build(entry(), calls)
        assertTrue(x.costs!!.any { it.title == "Speech, My GPU server" && it.lines.contains("Cost: runs on your own hardware") })
        assertTrue(x.costs!!.any { it.title == "Speech, Deleted connection (ElevenLabs)" })
    }

    @Test fun `missing data is said plainly`() {
        val old = entry(runId = null, recognitionMs = null, processingMs = null, duration = 0)
        val x = build(old, emptyList())
        val c = RuntimeEnvironment.getApplication()
        assertEquals(listOf("Not recorded", "Not recorded", "Not known"), x.summary.map { it.value })
        assertEquals(listOf(c.getString(R.string.insx_fig_not_recorded), c.getString(R.string.insx_fig_not_recorded), c.getString(R.string.l10n_st_bd_not_known)), x.summary.map { it.value })
        assertEquals(c.getString(R.string.l10n_st_bd_no_link), x.costNote)
        assertEquals(c.getString(R.string.l10n_st_bd_no_rows, c.getString(R.string.notes_delete_all), c.getString(R.string.l10n_set_usage_clear_button)), build(entry(), emptyList()).costNote)
        assertNull(build(entry(), listOf(call())).costNote)
    }

    @Test fun `while the rows load the cost says loading and has no section`() {
        val x = build(entry(), null)
        assertEquals("Loading", x.summary.last().value)
        assertNull(x.costs)
        assertNull(x.costNote)
    }

    @Test fun `no word of the note reaches the sheet`() {
        val x = build(entry(polish = listOf(PolishStepRow("A", "m", PolishStepRow.OK, null, 1, "an1"))), listOf(call(), call("title", "or1", "openai_compatible")))
        assertTrue(everything(x).none { it.contains("ZEBRA") || it.contains("QUARTZ") || it.contains("secret") })
    }

    // The link

    @Test fun `a private take keeps no run id and a normal take keeps its own`() {
        assertNull(DictationBreakdown.runIdToKeep(true, run))
        assertEquals(run, DictationBreakdown.runIdToKeep(false, run))
        assertNull(DictationBreakdown.runIdToKeep(false, null))
        assertNull(DictationBreakdown.runIdToKeep(false, "has spaces and words"))
    }

    @Test fun `the run id is stored in the note, validated on read and never filled from an invalid value`() {
        val json = entry().json()
        assertEquals(run, json.getString("usage_run_id"))
        assertEquals(run, TranscriptEntry.fromJson(json).usageRunId)
        assertNull(TranscriptEntry.fromJson(JSONObject(json.toString()).put("usage_run_id", "not a plain id!")).usageRunId)
        assertNull(TranscriptEntry.fromJson(JSONObject(json.toString()).also { it.remove("usage_run_id") }).usageRunId)
        assertFalse(entry(runId = null).json().has("usage_run_id"))
        assertNull(entry().withoutInsights().usageRunId)
        assertEquals(run, entry(runId = null).withMissingInsights(entry()).usageRunId)
    }

    @Test fun `the usage log returns only the rows of one run, oldest first, and a private call adds none`() {
        val app = RuntimeEnvironment.getApplication()
        val db = UsageDatabase(app, "u-${UUID.randomUUID()}.db")
        var now = 1_000L
        val log = UsageLog(db, { now }, ZoneOffset.UTC)
        log.record(call().copy(runId = "run-a", latencyMs = 1)); now++
        log.record(call().copy(runId = "run-b", latencyMs = 2)); now++
        log.record(call().copy(runId = "run-a", latencyMs = 3))
        log.recordPrivate(PrivateUsage("el1", "speech"))
        assertEquals(listOf(1L, 3L), log.callsForRun("run-a").map { it.call.latencyMs })
        assertEquals(emptyList<RecentCall>(), log.callsForRun("unknown"))
        assertEquals(emptyList<RecentCall>(), log.callsForRun("a' OR '1'='1"))
        assertEquals(1, log.callsForRun("run-a", limit = 1).size)
    }

    // The screens

    private fun speechSeed() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        c.saveConnection(ProviderProfile("el1", "ElevenLabs", "speech", "transcription", "https://el.example.com/v1", "scribe_v1", allowNoKey = true), "")
        SpeechFlows.save(c, SpeechFlow(steps = listOf(FlowStep("el1", addedAt = 1, model = "scribe_v1"))))
    }

    @get:Rule val cleanUsage = CleanUsageSinkRule()

    @Test fun `tapping a recent dictation opens its breakdown and Open note goes to the note`() {
        speechSeed()
        val targets = mutableListOf<String>()
        val e = entry(listOf(step("OpenRouter", SpeechStepRow.FAILED, "RATE_LIMITED"), step("ElevenLabs")))
        UsageSinks.log(c).record(call(cost = 420_000, source = "reported").copy(runId = run))
        compose.setContent { FlowScreen(c, 0, listOf(e), { targets += it }, phoneAvailable = false) }
        compose.onAllNodesWithTag("breakdown-sheet").assertCountEquals(0)
        compose.onNodeWithTag("breakdown-row-0").performScrollTo().assertHasClickAction().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodesWithText("Loading").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("OpenRouter busy, ElevenLabs took over", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("$0.42, reported by the service", substring = true).assertCountEquals(2)
        compose.onAllNodesWithText(secret, substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("ZEBRA", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Open note").performClick()
        assertEquals(listOf(Routes.note("note-1")), targets)
        // The sheet is a dialog window: it leaves the tree when the frame after the tap has recomposed and disposed it, not inside the tap.
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("breakdown-sheet").assertCountEquals(0)
    }

    @Test fun `Close closes the sheet and stays on the screen`() {
        speechSeed()
        val targets = mutableListOf<String>()
        compose.setContent { FlowScreen(c, 0, listOf(entry()), { targets += it }, phoneAvailable = false) }
        compose.onNodeWithTag("breakdown-row-0").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Close").performClick()
        // The sheet is a dialog window: it leaves the tree when the frame after the tap has recomposed and disposed it, not inside the tap.
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("breakdown-sheet").assertCountEquals(0)
        assertTrue(targets.isEmpty())
    }

    @Test fun `a row announces that it opens details`() {
        speechSeed()
        compose.setContent { FlowScreen(c, 0, listOf(entry()), {}, phoneAvailable = false) }
        val node = compose.onNodeWithTag("breakdown-row-0").performScrollTo().fetchSemanticsNode()
        assertEquals("Show time and cost", node.config.getOrNull(SemanticsActions.OnClick)?.label)
    }

    @Test fun `a private take never shows because it keeps no trace`() {
        speechSeed()
        val privateTake = entry(speech = emptyList(), runId = DictationBreakdown.runIdToKeep(true, run))
        compose.setContent { FlowScreen(c, 0, listOf(privateTake), {}, phoneAvailable = false) }
        compose.onAllNodesWithTag("breakdown-row-0").assertCountEquals(0)
        compose.onNodeWithText("Nothing yet. Your next dictation shows up here.").performScrollTo().assertIsDisplayed()
    }

    @Test fun `the Polishing flow rows open the same sheet`() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        c.saveConnection(ProviderProfile("an1", "Anthropic", "text", "chat", "https://an.example.com/v1", "x", allowNoKey = true), "")
        PolishFlows.save(c, PolishFlow(1, true, listOf(FlowStep("an1", addedAt = 1, id = "c-an1", model = "m"))))
        val targets = mutableListOf<String>()
        val e = entry(speech = emptyList(), polish = listOf(PolishStepRow("Anthropic", "m", PolishStepRow.OK, null, 2, "an1")))
        UsageSinks.log(c).record(call("polish", "an1", "anthropic", "m", latency = 1500, cost = 2_000, source = "estimated").copy(runId = run))
        compose.setContent { PolishFlowScreen(c, 0, listOf(e)) { targets += it } }
        compose.onNodeWithTag("breakdown-row-0").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Loading").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithTag("breakdown-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Polished 2 sections", substring = true).assertIsDisplayed()
        compose.onNodeWithText("about $0.002, estimated", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Open note").performClick()
        assertEquals(listOf(Routes.note("note-1")), targets)
    }

    @Test fun `a failed read of the usage rows shows the plain not stored note`() {
        compose.setContent { DictationBreakdownSheet(c, entry(), {}, {}, loadCalls = { error("db gone") }) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-cost-note").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("breakdown-cost-note").assertIsDisplayed()
    }

    @Test fun `the sheet is readable at font scale 1_3 and keeps both buttons reachable`() {
        val long = entry(listOf(step("A connection with a rather long name", SpeechStepRow.FAILED, "SERVER_ERROR", model = "a-model-with-a-long-identifier-v2"), step("ElevenLabs")))
        compose.setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, 1.3f)) {
                DictationBreakdownSheet(c, long, {}, {}, loadCalls = { listOf(call(cost = 420_000, source = "reported")) })
            }
        }
        compose.waitUntilIdling { compose.onAllNodesWithText("Loading").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Open note").assertIsDisplayed()
        compose.onNodeWithText("Close").assertIsDisplayed()
        val line = compose.onNodeWithText("Result: A connection with a rather long name server error, ElevenLabs took over").performScrollTo()
        line.assertIsDisplayed()
        val width = line.fetchSemanticsNode().boundsInRoot.width
        val screen = c.resources.displayMetrics.widthPixels
        assertTrue("line is ${width}px of $screen", width <= screen)
    }
}
