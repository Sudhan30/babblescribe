package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** E-007: the Settings board and the Writing screen say the same thing about the same state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WritingSummariesAgreeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Before fun reset() { c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit() }

    private fun pair() { Connections.pairServer(c, "My GPU", "https://gpu.example.com", "", false, "whisper-large-v3", "auto", allowNoKey = true) }
    private fun choose() {
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(text, ""); c.selectWriting(text)
    }
    /** The board line, and the Writing screen's row, for the state the test set up. Both must be [expected]. */
    private fun bothSay(expected: String) {
        assertEquals("board", expected, settingsSummary(c, c.appPrefs()).writing)
        compose.setContent { BabbleFlowTheme(false) { WritingSettingsScreen(c, c.appPrefs(), 0) } }
        compose.onNodeWithText(expected).assertIsDisplayed()
    }

    @Test fun `nothing chosen and no server paired says Not set up on both`() = bothSay("Not set up")
    @Test fun `nothing chosen and a server paired says My GPU server on both`() { pair(); bothSay("My GPU server") }
    @Test fun `a chosen connection says its name and model on both`() { choose(); bothSay("Google Gemini · gemini-2.5-flash") }
    @Test fun `a chosen connection wins over a paired server`() { pair(); choose(); bothSay("Google Gemini · gemini-2.5-flash") }
}
