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
        FakeAndroidKeyStore.install()
        val c = compose.activity
        c.appPrefs().edit().clear().putBoolean(NotificationAsk.KEY, true).commit()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        shadowOf(c.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "provider-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        studio = StudioViewModel(c, history, { error("no recording in this test") }, StudioSpeechProcessor { _, _ -> StudioText("x", language = "en") }, { StudioRoute(true, "m", "This phone") }, { true })
    }

    @org.junit.After fun teardown() { FakeAndroidKeyStore.remove() }

    private fun onStep(n: Int) = compose.waitUntilIdling { compose.onAllNodesWithText("Step $n of ", substring = true).fetchSemanticsNodes().isNotEmpty() }

    private fun back() { compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }; compose.waitForIdle() }

    private fun completeCloud() {
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_test_12345")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
    }

    private fun completeServer() {
        val code = """{"version":1,"base_url":"https://gpu.example.org/v1","api_key":"tok-1","model":"whisper-large-v3","language":"auto"}"""
        compose.onNodeWithTag("guided-server-code-field").performTextInput(code)
        compose.onNodeWithText("Import code").performClick()
        compose.onNodeWithText("Use for dictation").performClick()
    }

    private fun walk(choiceText: String, complete: () -> Unit) {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText(choiceText).performClick()
        // The guided path continues directly to Polishing with no manual Back.
        complete()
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
        walk("My cloud key", ::completeCloud)
        assertEquals(FirstRunChoice.CLOUD.key, compose.activity.appPrefs().getString(FirstRun.KEY, null))
    }

    @Test fun `a GPU server first run continues through the same steps`() {
        walk("My GPU server", ::completeServer)
        assertEquals(FirstRunChoice.SERVER.key, compose.activity.appPrefs().getString(FirstRun.KEY, null))
    }

    @Test fun `with the microphone allowed the cloud path goes straight on to the floating mic`() {
        val c = compose.activity
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        completeCloud(); onStep(2)
        compose.onNodeWithTag("setup-polish-continue").performScrollTo().performClick()
        onStep(3)
        compose.onNodeWithText("Microphone allowed.").assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()
        onStep(4)
    }

    /** M3: the phone choice is stored while its model downloads, which must not read as a saved service. */
    @Test fun `leaving for another service without saving returns to the chooser although the phone choice is stored`() {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        c.appPrefs().edit().putString(FirstRun.KEY, FirstRunChoice.PHONE.key).commit()
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Another service or server").performScrollTo().performClick()
        compose.waitForIdle()
        back()
        compose.waitUntilIdling { compose.onAllNodesWithText("How should BabbleScribe hear you?").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Step 2 of ", substring = true).assertCountEquals(0)
    }

    @Test fun `back from polishing returns to the chooser and the saved choice does not skip it`() {
        val c = compose.activity
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        completeCloud(); onStep(2)
        back()
        compose.waitUntilIdling { compose.onAllNodesWithText("How should BabbleScribe hear you?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("first-run-card-cloud", useUnmergedTree = true).onChildren().filterToOne(isSelectable()).assertIsSelected()
    }
}
