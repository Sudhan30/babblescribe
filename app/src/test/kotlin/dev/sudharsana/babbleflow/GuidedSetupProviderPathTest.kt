package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** On the cloud key and GPU server path the model and practice steps are skipped, so the numbering and the skip label must not mention them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GuidedSetupProviderPathTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun `the provider path counts four steps without gaps and the phone path counts six`() {
        assertEquals(listOf(1, 2, 3, 4), SetupStage.PROVIDER_PATH.map { it.position(true) })
        assertEquals(4, SetupStage.total(true))
        assertEquals(SetupStage.entries.map { it.number }, SetupStage.entries.map { it.position(false) })
        assertEquals(6, SetupStage.total(false))
        assertEquals(6, SetupStage.COUNT)
    }

    @Test fun `the microphone step on the provider path says Step 3 of 4 and Skip for now`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                CompositionLocalProvider(LocalSetupViaProvider provides true) { MicStepContent(MicStep.ASK, {}, {}, {}, {}, {}, practiceOnPath = false) }
            }
        }
        compose.onNodeWithText("Step 3 of 4 · Microphone").assertIsDisplayed()
        compose.onNodeWithText("Skip for now").assertIsDisplayed()
        compose.onNodeWithText("Skip practice").assertDoesNotExist()
    }

    @Test fun `the microphone step on the provider path never says the sound stays on this phone`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                CompositionLocalProvider(LocalSetupViaProvider provides true) { MicStepContent(MicStep.ASK, {}, {}, {}, {}, {}, practiceOnPath = false) }
            }
        }
        // On a cloud connection or your own server the audio leaves the phone, so no sentence on this step may place the speech to text work on it.
        compose.onNodeWithText(compose.activity.getString(R.string.l10n_su_g_mic_body)).assertIsDisplayed()
        compose.onNodeWithText("on this phone", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("turned into text", substring = true, ignoreCase = true).assertDoesNotExist()
    }

    @Test fun `the microphone step on the phone path says Step 4 of 6 and Skip practice`() {
        compose.setContent { BabbleFlowTheme(false) { MicStepContent(MicStep.ASK, {}, {}, {}, {}, {}) } }
        compose.onNodeWithText("Step 4 of 6 · Microphone").assertIsDisplayed()
        compose.onNodeWithText("Skip practice").assertIsDisplayed()
        compose.onNodeWithText("Skip for now").assertDoesNotExist()
    }

    @Test fun `the floating mic step on the provider path is the last of four`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                CompositionLocalProvider(LocalSetupViaProvider provides true) { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}) }
            }
        }
        compose.onNodeWithText("Step 4 of 4", substring = true).assertIsDisplayed()
    }
}
