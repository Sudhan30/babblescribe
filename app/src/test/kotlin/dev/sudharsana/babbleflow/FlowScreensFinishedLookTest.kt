package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The finished look of the three flow screens (docs/designs/finished-look.md, 4e): numbered steps joined by a connector, each with a compact
 * status pill. The marker only exists when the connector is on, so a step row that loses `connector = true` fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FlowScreensFinishedLookTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun seed() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        File(c.filesDir, "models").deleteRecursively()
        val speech = ProviderProfile("groq-speech", "Groq speech", "speech", "transcription", "https://api.groq.com/openai/v1", "whisper-large-v3", "auto", allowNoKey = true)
        val text = ProviderProfile("gemini-text", "Google Gemini", "text", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", allowNoKey = true)
        c.saveConnection(speech, ""); c.saveConnection(text, "")
        c.activateSpeech(speech); c.selectWriting(text); c.activateCleanup(text)
        val f = SpeechFlows.load(c)
        SpeechFlows.save(c, f.copy(steps = f.steps + FlowStep(PHONE_TARGET, addedAt = System.currentTimeMillis(), id = "phone-speech")))
        PolishFlows.addPhone(c, "gemma-4-e2b-it-litertlm-1")
    }

    private fun assertTwoConnectedSteps() {
        compose.waitForIdle()
        listOf(0, 1).forEach { i ->
            compose.onNodeWithTag("flow-marker-$i", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("flow-status-$i", useUnmergedTree = true).assertExists()
        }
        compose.onAllNodesWithTag("flow-marker-2", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun speechFlowStepsAreConnectedWithStatusPills() {
        compose.setContent { BabbleFlowTheme(false) { FlowScreen(compose.activity, 0, emptyList(), {}) } }
        assertTwoConnectedSteps()
    }

    @Test fun polishingFlowStepsAreConnectedWithStatusPills() {
        compose.setContent { BabbleFlowTheme(false) { PolishFlowScreen(compose.activity, 0, emptyList(), {}) } }
        assertTwoConnectedSteps()
    }

    @Test fun speakerFlowStepsAreConnectedWithStatusPills() {
        val c = compose.activity
        SpeakerFlows.addPhone(c)
        val profile = ProviderProfile("eleven", "ElevenLabs", "speech", "elevenlabs", "https://api.elevenlabs.io/v1", "scribe_v1", "auto", allowNoKey = true)
        runCatching { c.saveConnection(profile, "") }
        compose.setContent { BabbleFlowTheme(false) { SpeakerFlowScreen(compose.activity, 0, {}) } }
        compose.waitForIdle()
        compose.onNodeWithTag("flow-marker-0", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("flow-status-0", useUnmergedTree = true).assertExists()
    }
}
