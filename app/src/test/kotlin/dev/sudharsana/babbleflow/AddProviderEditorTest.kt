package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Picking a preset must open the connection editor, not be undone by the list's own close. The editor has no model: steps choose it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddProviderEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val c get() = compose.activity

    @Before fun reset() {
        c.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
    }

    @Test fun presetFromProvidersOpensTheEditorWithNoModelField() {
        compose.setContent { BabbleFlowApp(c, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertIsDisplayed()
        compose.onNodeWithText("Base URL").assertIsDisplayed()
        compose.onNodeWithText("Model ID").assertDoesNotExist()
        compose.onNodeWithText("Language code").assertDoesNotExist()
    }

    @Test fun elevenLabsPresetOpensTheEditorWithATestButtonAndWithoutNetworkOptions() {
        compose.setContent { BabbleFlowApp(c, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("ElevenLabs").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertIsDisplayed()
        compose.onNodeWithText("Test connection").assertIsDisplayed()
        compose.onNodeWithText("Advanced network settings").assertDoesNotExist()
    }

    @Test fun textPresetFromProvidersOpensTheEditor() {
        compose.setContent { BabbleFlowApp(c, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("Google Gemini").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertIsDisplayed()
        compose.onNodeWithText("Base URL").assertIsDisplayed()
    }

    @Test fun speechPresetFromTheFlowScreenOpensTheEditor() {
        compose.setContent { FlowScreen(c, 0, emptyList(), {}, phoneAvailable = false) }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithText("New connection").assertIsDisplayed()
    }

    @Test fun theFlowScreenListsExistingSpeechConnectionsFirst() {
        c.saveConnection(ProviderProfile("gpu", "Home GPU", "speech", "transcription", "https://gpu.example.com/v1", "m", allowNoKey = true), "")
        compose.setContent { FlowScreen(c, 0, emptyList(), {}, phoneAvailable = false) }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("Add speech connection").assertIsDisplayed()
        compose.onNodeWithText("New connection…").assertIsDisplayed()
        compose.onAllNodesWithText("Home GPU").assertCountEquals(2) // the waiting row behind the list, and the list itself
    }

    @Test fun closingTheListClosesTheAddFlow() {
        compose.setContent { BabbleFlowApp(c, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        // The list is a sheet now: closing it is a tap outside it (the scrim), which is also what a swipe down or Back reach.
        compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.onNodeWithText("My GPU / compatible speech server").assertDoesNotExist()
        compose.onNodeWithText("New connection").assertDoesNotExist()
    }

    @Test fun closingTheEditorClosesTheAddFlow() {
        compose.setContent { BabbleFlowApp(c, "providers") }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back to connections").performClick()
        compose.onNodeWithText("New connection").assertDoesNotExist()
        compose.onNodeWithText("My GPU / compatible speech server").assertDoesNotExist()
    }

    @Test fun savingAConnectionFromTheFlowScreenAsksForAModelThenOffersTheConsentSheet() {
        compose.setContent { FlowScreen(c, 0, emptyList(), {}, phoneAvailable = false) }
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText("My GPU / compatible speech server").performScrollTo().performClick()
        compose.onNodeWithText("Base URL").performTextInput("https://gpu.example.com/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        // The preset's default model is already filled in; the step can change it before it joins.
        compose.onNodeWithText("My GPU / compatible speech server: choose a model").assertIsDisplayed()
        compose.onNodeWithText("whisper-large-v3").assertExists()
        compose.onNodeWithText("Next").performClick()
        compose.onNodeWithText("Add to flow").assertIsDisplayed()
        assertEquals(listOf(PHONE_TARGET), SpeechFlows.load(c).steps.map { it.target }) // nothing joins before the tap
        compose.onNodeWithText("Add to flow").performClick()
        // The phone step has no model installed, so the new step goes first.
        val step = SpeechFlows.load(c).steps.first()
        assertEquals("whisper-large-v3", step.model)
        assertEquals(Connections.all(c).single().id, step.target)
        assertEquals(PHONE_TARGET, SpeechFlows.load(c).steps.last().target)
    }
}
