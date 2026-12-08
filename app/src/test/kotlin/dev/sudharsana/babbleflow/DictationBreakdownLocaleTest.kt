package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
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

    @Test fun `while the calls load the total cost shows the Spanish loading word`() {
        compose.setContent { DictationBreakdownSheet(c, entry, {}, {}, loadCalls = { kotlinx.coroutines.awaitCancellation() }) }
        compose.waitForIdle()
        compose.onNodeWithText(c.getString(R.string.l10n_set_usage_loading)).assertExists()
        compose.onAllNodesWithText("Loading").assertCountEquals(0)
    }
}
