package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** P1.2: the setup flow's polish step, practice step, floating mic step and checklist. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SetupFlowFixesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity
    private val e2b = LocalPolishModels.GEMMA_4_E2B
    private val e4b = LocalPolishModels.GEMMA_4_E4B

    private fun fresh() { c.appPrefs().edit().clear().commit() }

    private fun dialog(model: LocalPolishModel) {
        val device = LocalPolishDevice(listOf("arm64-v8a"), 16L * 1024 * 1024 * 1024, 64L * 1024 * 1024 * 1024)
        compose.setContent { BabbleFlowTheme(false) { AddPhoneStepDialog(c, PhoneModelInfo(device, model, true, 0, true), false, {}, {}) } }
        compose.waitForIdle()
    }

    @Test fun `the add dialog does not claim always light for a model that can polish fully`() {
        dialog(e4b)
        compose.onNodeWithText(c.getString(R.string.phone_dialog_styles)).assertExists()
        compose.onAllNodesWithText(c.getString(R.string.phone_dialog_light)).assertCountEquals(0)
    }

    @Test fun `the add dialog still says light for a light only model`() {
        dialog(e2b)
        compose.onNodeWithText(c.getString(R.string.phone_dialog_light)).assertExists()
        compose.onAllNodesWithText(c.getString(R.string.phone_dialog_styles)).assertCountEquals(0)
    }

    // 2.3 guided setup ------------------------------------------------------------------------------------------
    private fun practice(follows: Boolean) {
        val ready = StudioState(phase = StudioPhase.READY, text = StudioText("Hello."), ephemeral = true)
        compose.setContent { BabbleFlowTheme(false) { PracticeStepContent(ready, true, false, "", {}, {}, {}, {}, {}, {}, floatingFollows = follows) } }
    }

    @Test fun `practice says Continue when the floating mic step follows`() {
        practice(true)
        compose.onNodeWithTag("setup-practice-next").performScrollTo().assertTextEquals("Continue")
        compose.onAllNodesWithText("Finish setup to start using BabbleScribe.", substring = true).assertCountEquals(0)
    }

    @Test fun `practice keeps Done when nothing follows`() {
        practice(false)
        compose.onNodeWithTag("setup-practice-next").performScrollTo().assertTextEquals("Done")
    }

    @Test fun `the last step offers the voice keyboard next to the floating mic`() {
        var tapped = 0
        compose.setContent { BabbleFlowTheme(false) { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}, ImeStatus.OFF, { tapped++ }) } }
        compose.onNodeWithText(c.getString(R.string.setup_kbd_line)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.l10n_su_turn_on_kbd)).performScrollTo().performClick()
        org.junit.Assert.assertEquals(1, tapped)
        compose.onNodeWithText(c.getString(R.string.l10n_su_f_turn_on)).performScrollTo().assertIsDisplayed()
    }

    @Test fun `the model step has one button that toggles the other models, with the language question as text`() {
        val model = MODEL_CATALOG.first { it.languages.size == 1 }
        compose.setContent { BabbleFlowTheme(false) { ModelStepContent(model, ModelPhase.Offer, MODEL_CATALOG, model, {}, {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("setup-other-language-hint").assertExists()
        compose.onAllNodes(hasText("Choose a different model") and hasClickAction()).assertCountEquals(1)
        compose.onNodeWithText("Choose a different model").performScrollTo().performClick()
        compose.onNodeWithText("Hide other models").assertExists()
        compose.onAllNodesWithText("Choose a different model").assertCountEquals(0)
    }

    // 2.4 checklist ---------------------------------------------------------------------------------------------
    @Test fun `the Speech step comes before the optional step and the optional step never takes the filled button`() {
        val p = SetupProgress(true, true, false, false, false, "")
        compose.setContent { BabbleFlowTheme(false) { SetupContent(p) } }
        val speechTop = compose.onNodeWithText("Speech model").fetchSemanticsNode().boundsInRoot.top
        val otherTop = compose.onNodeWithText("Dictate in other apps").fetchSemanticsNode().boundsInRoot.top
        assertTrue(speechTop < otherTop)
        compose.onNodeWithText("Choose a speech model").assertExists()
        compose.onNodeWithText("2 of 2 steps done.", substring = false).assertDoesNotExist()
        compose.onNodeWithText("1 of 2 steps done.").assertExists()
    }

    @Test fun `with every required step done the optional step does not block Everything is set`() {
        compose.setContent { BabbleFlowTheme(false) { SetupContent(SetupProgress(true, true, false, false, true, "Whisper")) } }
        compose.onNodeWithText("Everything is set.").assertExists()
    }

    @Test fun `the Speech step goes to Models for a phone flow and to the Speech screen for Cloud or Server`() {
        val p = SetupProgress(true, true, false, false, false, "")
        assertEquals(Routes.MODELS, setupSpeechRoute(p))
        assertEquals(Routes.SPEECH, setupSpeechRoute(p.copy(localSpeech = false)))
    }

    @Test fun `setup progress reads the floating mic from its own setting, not the live service`() {
        fresh()
        val before = setupProgress(c, c.appPrefs()).accessibility
        assertEquals(FloatingMicSetup.enabled(c), before)
    }
}
