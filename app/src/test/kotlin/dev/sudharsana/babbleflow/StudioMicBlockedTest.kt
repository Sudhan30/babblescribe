package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Design review D-003: with the microphone denied, "Allow microphone" is the one primary action and the orb is dimmed, inert and says why. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StudioMicBlockedTest {
    @get:org.junit.Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    private fun show(microphone: Boolean, starts: MutableList<String>) {
        compose.setContent {
            BabbleFlowTheme(false) {
                RecorderControl(StudioState(), microphone, onStart = { starts += "start" }, onStop = {}, onPauseResume = {}, onDiscard = {}, onCancel = {}, onRetry = {})
            }
        }
    }
    private fun stateText() = compose.onNodeWithTag("record-button").fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription).orEmpty()

    @Test fun `without the microphone the orb is disabled, says it needs the microphone and starts nothing`() {
        val starts = mutableListOf<String>()
        show(false, starts)
        compose.onNodeWithTag("record-button").assertIsNotEnabled()
        assertEquals(c.getString(R.string.studio_orb_needs_mic), stateText())
        compose.onNodeWithTag("record-button").performClick()
        assertTrue("a tap on the dimmed orb starts nothing", starts.isEmpty())
        compose.onNodeWithTag("record-hint").assertTextEquals(c.getString(R.string.studio_mic_blocked_line))
        compose.onNodeWithText(c.getString(R.string.l10n_st_tap_to_start)).assertDoesNotExist()
    }

    @Test fun `with the microphone the orb is ready, starts a take and the line says Tap to start`() {
        val starts = mutableListOf<String>()
        show(true, starts)
        compose.onNodeWithTag("record-button").assertIsEnabled()
        assertEquals(c.getString(R.string.l10n_st_orb_ready), stateText())
        compose.onNodeWithTag("record-button").performClick()
        assertEquals(listOf("start"), starts)
        compose.onNodeWithTag("record-hint").assertTextEquals(c.getString(R.string.l10n_st_tap_to_start))
    }

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `the blocked line and state are localised`() {
        show(false, mutableListOf())
        compose.onNodeWithTag("record-hint").assertTextEquals("録音するには、上でマイクを許可してください。")
        assertEquals("マイクが必要です", stateText())
    }
}
