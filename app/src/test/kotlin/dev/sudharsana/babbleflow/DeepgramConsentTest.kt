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
class DeepgramConsentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val deepgram = Connection("deepgram1", "Deepgram", ConnectionKind.DEEPGRAM, DeepgramSpeechEngine.DEFAULT_URL, preset = "Deepgram")

    @Test fun `the consent sheet names Deepgram, its address and its retention terms before the first use`() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        compose.setContent { AddToFlowDialog(c, deepgram, "nova-3") {} }
        compose.onNodeWithText("Deepgram joins your flow as step", substring = true).assertExists()
        compose.onNodeWithText("When the steps above can't take a dictation, your audio goes to Deepgram (api.deepgram.com). Their terms apply.").assertExists()
        compose.onNodeWithText("Opted out of Deepgram's model training and storage on every request. This may change Deepgram's price").assertExists()
        compose.onNodeWithText("Add to flow").assertExists()
    }

    @Test fun `Deepgram is offered over HTTPS in this build and never for polishing`() {
        assertTrue(offeredPresets.any { it.title == "Deepgram" && it.baseUrl.startsWith("https://") })
        assertFalse(offeredPresets.filter { it.kind.text }.any { it.title == "Deepgram" })
        assertTrue(offeredPresets.filter { it.kind.speech }.any { it.title == "Deepgram" })
    }
}
