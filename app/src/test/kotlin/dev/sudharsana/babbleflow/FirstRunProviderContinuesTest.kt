package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * W-006: after a First Run that chose a cloud key or a GPU server and saved it, setup continues through polishing, the microphone and the
 * floating mic (as the phone path does) instead of landing on Home. The model download and the practice take cannot apply and are skipped.
 * Back works from each step. The notification question follows the microphone grant, as on the phone path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FirstRunProviderContinuesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel

    @Before fun freshInstall() {
        val c = compose.activity
        c.appPrefs().edit().clear().putBoolean(NotificationAsk.KEY, true).commit()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        shadowOf(c.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "provider-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        studio = StudioViewModel(c, history, { error("no recording in this test") }, StudioSpeechProcessor { _, _ -> StudioText("x", language = "en") }, { StudioRoute(true, "m", "This phone") }, { true })
    }

    private fun onStep(n: Int) = compose.waitUntilIdling { compose.onAllNodesWithText("Step $n of ", substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun back() { compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }; compose.waitForIdle() }

    private fun saveCloud() {
        Connections.save(compose.activity, Connection("openai", "OpenAI", ConnectionKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", allowNoKey = true, preset = "OpenAI"), "")
        assertTrue(FirstRun.completeSaved(compose.activity.appPrefs(), FirstRunChoice.CLOUD))
    }

    private fun saveServer() {
        Connections.pairServer(compose.activity, "My GPU server", "https://gpu.example.org/v1", "", false, "whisper-large-v3", "auto", allowNoKey = true)
        assertTrue(FirstRun.completeSaved(compose.activity.appPrefs(), FirstRunChoice.SERVER))
    }

    private fun walk(choiceText: String, save: () -> Unit) {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText(choiceText).performClick()
        // The provider screen is open. Saving and leaving it must continue setup, not show Home.
        save()
        back()
        onStep(2)
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()
        // Microphone, still to be allowed.
        onStep(3)
        compose.onNodeWithText("Step 3 of 4", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Microphone allowed.").assertDoesNotExist()
        // Back goes to polishing and forward again; the phone model step and the practice are never shown.
        back(); onStep(2)
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()
        onStep(3)
        compose.onNodeWithText("Skip for now").performScrollTo().performClick()
        // The floating mic is the next and last step.
        onStep(4)
        compose.onAllNodesWithText("Step 5 of ", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("of 6", substring = true).assertCountEquals(0)
        back(); onStep(3)
        compose.onNodeWithText("Skip for now").performScrollTo().performClick()
        onStep(4)
        compose.onNodeWithText("Not now").performScrollTo().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a cloud key first run continues through polishing, the microphone and the floating mic`() {
        walk("My cloud key", ::saveCloud)
        assertEquals(FirstRunChoice.CLOUD.key, compose.activity.appPrefs().getString(FirstRun.KEY, null))
    }

    @Test fun `a GPU server first run continues through the same steps`() {
        walk("My GPU server", ::saveServer)
        assertEquals(FirstRunChoice.SERVER.key, compose.activity.appPrefs().getString(FirstRun.KEY, null))
    }

    @Test fun `with the microphone allowed the cloud path goes straight on to the floating mic`() {
        val c = compose.activity
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        saveCloud(); back(); onStep(2)
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()
        onStep(3)
        compose.onNodeWithText("Microphone allowed.").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()
        onStep(4)
    }

    @Test fun `back from polishing returns to the chooser and the saved choice does not skip it`() {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        saveCloud(); back(); onStep(2)
        back()
        compose.waitUntilIdling { compose.onAllNodesWithText("How should BabbleScribe hear you?").fetchSemanticsNodes().isNotEmpty() }
    }
}
