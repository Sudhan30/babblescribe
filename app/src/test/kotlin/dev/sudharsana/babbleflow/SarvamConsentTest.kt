package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Runs in both flavors: the consent sheet and the presets, which need no network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SarvamConsentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val sarvam = Connection("sarvam1", "Sarvam", ConnectionKind.SARVAM, SarvamSpeechEngine.DEFAULT_URL, preset = "Sarvam")

    @Test fun `the consent sheet names Sarvam, its address and its retention terms before the first use`() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent { AddToFlowDialog(c, sarvam, "saaras:v4") {} }
        compose.onNodeWithText("Sarvam joins your flow as step", substring = true).assertExists()
        compose.onNodeWithText("When the steps above can't take a dictation, your audio goes to Sarvam (api.sarvam.ai). Their terms apply.").assertExists()
        compose.onNodeWithText("May use your audio to improve its models unless you opt out in your Sarvam account").assertExists()
        compose.onNodeWithText("Add to flow").assertExists()
    }

    @Test fun `Sarvam is offered over HTTPS in this build and never for polishing`() {
        assertTrue(offeredPresets.any { it.title == "Sarvam" && it.baseUrl.startsWith("https://") })
        assertFalse(offeredPresets.filter { it.kind.text }.any { it.title == "Sarvam" })
        assertTrue(offeredPresets.filter { it.kind.speech }.any { it.title == "Sarvam" })
    }
}
