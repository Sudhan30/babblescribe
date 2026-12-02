package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

/** P0.2: the bottom bar's Record never wipes unsaved text on the Recorder without asking, and never leaves a half started take. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickTakeGuardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private var starts = 0

    private inner class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { starts++; complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() {}
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "qtg-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
        compose.setContent { BabbleFlowApp(compose.activity, startScreen = "studio", repository = history, studioController = studio) }
        compose.onNodeWithContentDescription("Start recording").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Stop and transcribe").performScrollTo().performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY && studio.state.value.entryId != null }
        compose.waitUntilIdling { compose.onAllNodesWithTag("result-text").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun bar() = compose.onNodeWithTag("quick-record-button")
    private fun asking() = compose.onAllNodesWithTag("new-recording-start").fetchSemanticsNodes().isNotEmpty()
    private fun edit() = compose.onNodeWithTag("result-text").performTextReplacement("Hello world, edited.")

    @Test fun `a saved unedited result lets the bar start at once`() {
        bar().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.runOnIdle { assertEquals(2, starts); assertEquals(StudioPhase.RECORDING, studio.state.value.phase) }
        assertFalse(asking())
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun `an edited draft makes a bar tap ask and start nothing`() {
        edit()
        compose.waitUntilIdling { true }
        bar().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.waitUntilIdling { asking() }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(StudioPhase.READY, studio.state.value.phase) }
    }

    @Test fun `a hold on the bar asks too and leaves no take behind`() {
        edit()
        compose.waitUntilIdling { true }
        bar().performTouchInput { down(center); advanceEventTime(1000); up() }
        compose.waitUntilIdling { asking() }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(StudioPhase.READY, studio.state.value.phase) }
    }

    @Test fun `Keep current text keeps the edit and the bar works again after`() {
        edit()
        compose.waitUntilIdling { true }
        bar().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("new-recording-keep").performClick()
        compose.waitUntilIdling { !asking() }
        compose.runOnIdle { assertEquals(1, starts); assertEquals(StudioPhase.READY, studio.state.value.phase) }
        compose.onNodeWithTag("result-text").assertTextContains("Hello world, edited.")
        // The gesture is not stuck: a second press asks again rather than doing nothing.
        bar().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.waitUntilIdling { asking() }
    }

    @Test fun `Start new recording starts and locks the take after the question`() {
        edit()
        compose.waitUntilIdling { true }
        bar().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("new-recording-start").performClick()
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        compose.runOnIdle { assertEquals(2, starts); assertTrue(studio.state.value.locked) }
        compose.runOnIdle { studio.cancel() }
    }
}
