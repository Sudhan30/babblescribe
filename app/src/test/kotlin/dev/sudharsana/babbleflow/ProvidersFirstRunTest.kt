package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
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

/**
 * G-003 and G-006: a First Run "My cloud key" ends with a saved connection that Home can dictate with, and the Add a connection sheet lists
 * actions (plain rows), not an unselectable radio group.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProvidersFirstRunTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val arm = ArmDeviceRule()
    private val app get() = compose.activity
    private val prefs get() = app.appPrefs()
    private val speechServer = "My GPU / compatible speech server"

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
    }

    @org.junit.After fun restore() { FakeAndroidKeyStore.remove() }

    private fun show() = compose.setContent { BabbleFlowTheme(false) { ProvidersScreen(app, prefs, 0) {} } }

    private fun addKeylessSpeechConnection() {
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText(speechServer).performClick()
        compose.onNodeWithText("Base URL").performTextReplacement("https://models.example/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test fun `the Add a connection sheet has plain rows and no radio buttons`() {
        show()
        compose.onNodeWithText("Add a connection").performScrollTo().performClick()
        compose.onNodeWithText(speechServer).assertExists()
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).assertCountEquals(0)
        compose.onNodeWithText(speechServer).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test fun `saving a speech connection on a first run finishes it and offers the speech flow`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        show()
        addKeylessSpeechConnection()
        assertEquals(FirstRunChoice.CLOUD, FirstRun.saved(prefs))
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
        // The consent sheet path: choose a model first, nothing joins the flow without a tap.
        val saved = Connections.all(app).single { it.supports(Task.SPEECH) }
        compose.onNodeWithText(app.getString(R.string.flowscr_model_choose, saved.name)).assertExists()
        assertTrue(SpeechFlows.load(app).steps.none { it.target == saved.id })
    }

    @Test fun `with the flow joined Home can dictate instead of sending the user to phone Models`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        show()
        addKeylessSpeechConnection()
        val saved = Connections.all(app).single { it.supports(Task.SPEECH) }
        // Declined: the flow still holds only the phone with no model (table row 24), so Home asks for a model and not for the saved connection.
        val declined = homeState(app, prefs, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), microphone = true)
        assertEquals(HomeStep.CHOOSE_MODEL, declined.step)
        // A later flow save rewrites the legacy mirror to use_local = true; the function never reads the mirror, so nothing changes.
        prefs.edit().putBoolean("use_local", true).commit()
        assertEquals(HomeStep.CHOOSE_MODEL, homeState(app, prefs, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), microphone = true).step)
        // Joined: ready.
        SpeechFlows.addToFlow(app, saved.id, "whisper-large-v3", "auto")
        val joined = homeState(app, prefs, WeeklyScorecard(0, 0), StudioState(), "", emptyList(), microphone = true)
        assertNull(joined.step)
    }

    @Test fun `a speech connection saved in the add speech step also finishes a pending cloud first run`() {
        FirstRun.choose(prefs, FirstRunChoice.CLOUD)
        var picked: Connection? = null
        compose.setContent { BabbleFlowTheme(false) { AddSpeechStep(app, { picked = it }, {}) } }
        compose.onNodeWithText(speechServer).performClick()
        compose.onNodeWithText("Base URL").performTextReplacement("https://models.example/v1")
        compose.onNodeWithText("Advanced network settings").performScrollTo().performClick()
        compose.onNodeWithText("Keyless server").performScrollTo().performClick()
        compose.onNodeWithText("Save connection").performScrollTo().performClick()
        compose.waitForIdle()
        assertNotNull(picked)
        assertEquals(FirstRunChoice.CLOUD, FirstRun.saved(prefs))
        assertFalse(prefs.contains(FirstRun.PENDING_KEY))
    }
}
