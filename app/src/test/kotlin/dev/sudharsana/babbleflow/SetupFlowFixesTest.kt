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

    // 2.2 polish step -------------------------------------------------------------------------------------------
    @Test fun `Continue with a ready model and a style adds the This phone step and turns polishing on`() {
        fresh()
        SetupPolish.continueWith(c, SetupStyle.LIGHT, e2b, ready = true)
        val flow = PolishFlows.load(c)
        assertTrue(flow.enabled); assertEquals(e2b.id, flow.steps.single { it.isPhone }.model)
    }

    @Test fun `Continue with Off, or with no model on the phone, changes nothing`() {
        fresh()
        SetupPolish.continueWith(c, SetupStyle.OFF, e2b, ready = true)
        SetupPolish.continueWith(c, SetupStyle.POLISHED, e2b, ready = false)
        SetupPolish.continueWith(c, SetupStyle.LIGHT, null, ready = true)
        assertTrue(PolishFlows.load(c).steps.isEmpty())
    }

    @Test fun `a chosen style with no step and no model says polishing stays off`() {
        assertTrue(SetupPolish.staysOff(SetupStyle.LIGHT, flowHasStep = false, ready = false))
        assertTrue(SetupPolish.staysOff(SetupStyle.POLISHED, flowHasStep = false, ready = false))
        assertFalse(SetupPolish.staysOff(SetupStyle.OFF, false, false))
        assertFalse(SetupPolish.staysOff(SetupStyle.LIGHT, flowHasStep = true, ready = false))
        assertFalse(SetupPolish.staysOff(SetupStyle.LIGHT, flowHasStep = false, ready = true))
    }

    @Test fun `the step shows the stays off line only when asked`() {
        var off by androidx.compose.runtime.mutableStateOf(true)
        compose.setContent { BabbleFlowTheme(false) { SetupPolishStepContent(SetupStyle.LIGHT, {}, null, "", "w", {}, {}, {}, {}, staysOff = off) } }
        compose.onNodeWithTag("setup-polish-stays-off").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(c.getString(R.string.setup_polish_stays_off)).assertExists()
        compose.runOnIdle { off = false }
        compose.onAllNodesWithTag("setup-polish-stays-off").assertCountEquals(0)
    }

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

    @Test fun `the floating mic step mentions the voice keyboard`() {
        compose.setContent { BabbleFlowTheme(false) { FloatingMicStepContent(false, false, false, {}, {}, {}, {}, {}) } }
        compose.onNodeWithTag("setup-floating-keyboard-note").performScrollTo().assertTextEquals(c.getString(R.string.setup_floating_keyboard_note))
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
