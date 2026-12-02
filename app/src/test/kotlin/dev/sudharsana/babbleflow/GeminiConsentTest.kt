package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Runs in both flavors: the consent sheet for a Gemini speech step and the offered preset, which need no network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GeminiConsentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val gemini = Connection("gemini1", "Google Gemini", ConnectionKind.GEMINI, GeminiSpeechEngine.DEFAULT_URL, preset = "Google Gemini")

    @Test fun `the consent sheet says audio goes to Google with the user's key and names the free tier terms`() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent { AddToFlowDialog(c, gemini, "gemini-2.5-flash") {} }
        compose.onNodeWithText("Google Gemini joins your flow as step", substring = true).assertExists()
        compose.onNodeWithText("When the steps above can't take a dictation, your audio goes to Google Gemini (generativelanguage.googleapis.com) with your own Google key. Their terms apply.").assertExists()
        compose.onNodeWithText("On Google's free tier, Google may use your audio to improve its products, and people may review it").assertExists()
        compose.onNodeWithText("Add to flow").assertExists()
    }

    @Test fun `Gemini is offered for speech and for polishing`() {
        assertTrue(offeredPresets.filter { it.kind.speech }.any { it.title == "Google Gemini" })
        assertTrue(offeredPresets.filter { it.kind.text }.any { it.title == "Google Gemini" })
    }
}
