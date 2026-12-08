package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The dictation breakdown sheet puts its section titles and summary labels in the phone's language (Spanish here), never in English. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "es-w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DictationBreakdownLocaleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val run = "run-es-1"

    private val entry = TranscriptEntry(
        id = "note-1", createdAt = 1_762_309_920_000L, text = "x", original = "x", durationMs = 12_000, recognitionMs = 3200, textProcessingMs = 1100,
        stopToSpeechMs = 900, stopToPolishedMs = 1500,
        speechSteps = listOf(SpeechStepRow(1, 1, "ElevenLabs", "scribe_v1", SpeechStepRow.OK, null, null, 3200, 12_000, false)),
        polishSteps = listOf(PolishStepRow("Anthropic", "m", PolishStepRow.OK, null, 2, "an1")), usageRunId = run,
    )
    private val call = UsageCall(run, "speech", "el1", "elevenlabs", "CLOUD", "scribe_v1", "ok", 3000, audioMs = 12_000, costMicros = 420_000, costSource = "reported")

    private val english = listOf("Speech", "Polishing", "Calls and cost", "Recording length", "Total time", "Total cost", "Stop to text", "Stop to polished", "Loading")

    // The section headings are drawn in capitals and each summary row is one merged node whose texts are the label and the value.
    private fun heading(id: Int) = c.getString(id).uppercase(java.util.Locale.getDefault())

    @Test fun `section titles and summary labels are the Spanish resources and no English literal is shown`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { listOf(call) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.l10n_set_usage_loading), substring = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("breakdown-costs").assertExists()
        for (id in listOf(R.string.routes_title_speech, R.string.routes_title_polishing, R.string.l10n_st_bd_calls_cost)) {
            compose.onNodeWithText(heading(id)).assertExists()
        }
        for (id in listOf(R.string.l10n_st_bd_length, R.string.l10n_st_bd_total_time, R.string.l10n_st_bd_total_cost, R.string.l10n_st_bd_stop_text, R.string.l10n_st_bd_stop_polished)) {
            compose.onNodeWithText(c.getString(id)).assertExists()
        }
        assertEquals(
            listOf("VOZ", "PULIDO", "LLAMADAS Y COSTO"),
            listOf(R.string.routes_title_speech, R.string.routes_title_polishing, R.string.l10n_st_bd_calls_cost).map { heading(it) },
        )
        for (word in english) {
            compose.onAllNodesWithText(word).assertCountEquals(0)
            compose.onAllNodesWithText(word.uppercase(), substring = true).assertCountEquals(0)
        }
    }

    @Test fun `the total time and total cost values are Spanish`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { listOf(call) }) }
        compose.waitUntilIdling { compose.onAllNodesWithText(c.getString(R.string.l10n_set_usage_loading), substring = true).fetchSemanticsNodes().isEmpty() }
        // The step lines under it stay a plain English record, so look only inside the summary card.
        fun inSummary(text: String) = compose.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("breakdown-summary")))
        inSummary("(voz ").assertCountEquals(1)
        inSummary("pulido ").assertCountEquals(1)
        inSummary("informado por el servicio").assertCountEquals(1)
        for (word in listOf("speech ", "polishing ", "reported by the service")) inSummary(word).assertCountEquals(0)
    }

    @Test fun `a dictation with no recorded numbers and no link shows Spanish values and the Spanish cost note`() {
        val old = entry.copy(durationMs = 0, recognitionMs = null, textProcessingMs = null, usageRunId = null)
        compose.setContent { DictationBreakdownSheet(c, old, {}, {}, loadCalls = { emptyList() }) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-cost-note").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(c.getString(R.string.insx_fig_not_recorded)).assertCountEquals(2)
        compose.onAllNodesWithText(c.getString(R.string.l10n_st_bd_not_known)).assertCountEquals(1)
        compose.onNodeWithTag("breakdown-cost-note").assertTextEquals(c.getString(R.string.l10n_st_bd_no_link))
        assertEquals("Sin registrar", c.getString(R.string.insx_fig_not_recorded))
        assertEquals("No se conoce", c.getString(R.string.l10n_st_bd_not_known))
        for (word in listOf("Not recorded", "Not known")) compose.onAllNodesWithText(word).assertCountEquals(0)
        compose.onAllNodesWithText("This dictation was saved", substring = true).assertCountEquals(0)
    }

    @Test fun `a linked dictation with no stored call rows shows the Spanish no rows note`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { emptyList() }) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("breakdown-cost-note").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("breakdown-cost-note").assertTextEquals(c.getString(R.string.l10n_st_bd_no_rows))
        compose.onAllNodesWithText("No call record is stored", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Not known").assertCountEquals(0)
    }

    @Test fun `while the calls load the total cost shows the Spanish loading word`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { kotlinx.coroutines.awaitCancellation() }) }
        compose.waitForIdle()
        compose.onNodeWithText(c.getString(R.string.l10n_set_usage_loading)).assertExists()
        compose.onAllNodesWithText("Loading").assertCountEquals(0)
    }
}
