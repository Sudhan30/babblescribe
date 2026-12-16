package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.After
import org.junit.Assert.*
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
 * S5: End-to-end first-run cloud and server journeys: no Settings route visited, no Back, tap ceilings (cloud <= 9, server <= 7),
 * Back + On my phone dialog naming the service and keeping its step stored/switched off, and rotation on Polishing keeping Step 2 of 4.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FirstRunCloudJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val arm = ArmDeviceRule()
    private val c get() = compose.activity
    private val prefs get() = c.appPrefs()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private var taps = 0

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        c.appPrefs().edit().clear().putBoolean(NotificationAsk.KEY, true).commit()
        MODEL_CATALOG.forEach { ModelDownloader.delete(c, it) }
        shadowOf(c.application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "j-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        studio = StudioViewModel(c, history, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { StudioRoute(true, "m", "This phone") }, { true })
        taps = 0
    }

    @After fun teardown() {
        FakeAndroidKeyStore.remove()
    }

    private fun SemanticsNodeInteraction.tap(): SemanticsNodeInteraction {
        runCatching { performScrollTo() }
        performClick()
        taps++
        compose.waitForIdle()
        return this
    }

    @Test fun `cloud journey reaches Home with no Settings route, no Back, at most 9 taps`() {
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").tap()
        compose.onNodeWithText("Groq").tap()
        compose.onNodeWithText("API key").performTextInput("gsk_journey_1")
        compose.onNodeWithText("Continue").tap()
        compose.onNodeWithText("Use for dictation").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("setup-polish-continue").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 3 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Skip for now").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 4 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Not now").tap()
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Expected <= 9 taps, got $taps", taps <= 9)
        assertEquals(SpeechCard.CLOUD, SpeechFlows.choice(c).card)
    }

    @Test fun `server journey reaches Home in at most 7 taps`() {
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My GPU server").tap()
        val code = """{"version":1,"base_url":"https://gpu.example.org/v1","api_key":"tok-j","model":"whisper-large-v3","language":"auto"}"""
        compose.onNodeWithTag("guided-server-code-field").performTextInput(code)
        compose.onNodeWithText("Import code").tap()
        compose.onNodeWithText("Use for dictation").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("setup-polish-continue").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 3 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Skip for now").tap()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 4 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Not now").tap()
        compose.waitUntilIdling { compose.onAllNodesWithTag("home-cta").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Expected <= 7 taps, got $taps", taps <= 7)
        assertEquals(SpeechCard.SERVER, SpeechFlows.choice(c).card)
    }

    @Test fun `after confirm, Back and On my phone dialog names service and keeps its step switched off`() {
        compose.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_back_1")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        compose.waitUntilIdling { compose.onAllNodesWithText("How should BabbleScribe hear you?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("On my phone").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Use only this phone?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Use only this phone?").assertIsDisplayed()
        compose.onNodeWithText("BabbleScribe will stop using Groq", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Use only this phone").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Get a speech model").fetchSemanticsNodes().isNotEmpty() }
        val steps = SpeechFlows.load(c).steps
        assertTrue(steps.any { it.target != PHONE_TARGET && !it.enabled })
    }

    @Test fun `rotation on Polishing stage keeps Step 2 of 4`() {
        val state = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        state.setContent { BabbleFlowApp(c, "home", history, studio) }
        compose.onNodeWithText("My cloud key").performClick()
        compose.onNodeWithText("Groq").performScrollTo().performClick()
        compose.onNodeWithText("API key").performTextInput("gsk_rot_1")
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Use for dictation").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
        state.emulateSavedInstanceStateRestore()
        compose.waitUntilIdling { compose.onAllNodesWithText("Step 2 of 4", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }
}
