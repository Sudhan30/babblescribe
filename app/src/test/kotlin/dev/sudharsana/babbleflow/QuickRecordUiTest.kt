package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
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

/** The bar's record button in the real app: a quick tap locks in place, Discard asks first, and TalkBack has named actions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickRecordUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private var starts = 0
    private var cancels = 0
    private var stops = 0

    private inner class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { starts++; complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { stops++; complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() { cancels++ }
    }

    @Before fun setup() {
        val c = compose.activity; c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "bar-mic-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
    }

    private fun button() = compose.onNodeWithTag("quick-record-button")
    private fun actions() = button().fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label }

    @Test fun aQuickTapLocksTheTakeInPlaceAndKeepsRecording() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        button().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.runOnIdle {
            assertEquals(StudioPhase.RECORDING, studio.state.value.phase)
            assertTrue(studio.state.value.locked); assertTrue(studio.state.value.lockedByTap); assertEquals(0, stops)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.bar_mic_panel_locked_silence)).assertIsDisplayed()
        button().assertIsDisplayed()
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun aLongHoldStopsOnRelease() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        button().performTouchInput { down(center); advanceEventTime(1000); up() }
        compose.runOnIdle { assertEquals(1, stops); assertEquals(0, cancels) }
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun touchingALockedTakeStopsIt() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        button().performTouchInput { down(center); advanceEventTime(100); up() }
        button().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.runOnIdle { assertEquals(1, stops); assertEquals(0, cancels) }
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun discardAsksFirstKeepRecordingKeepsTheAudioAndConfirmDeletesIt() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        button().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.onNodeWithTag("bar-discard").performClick()
        compose.onNodeWithText("Discard this recording?").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.l10n_st_discard_body)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, cancels); assertEquals(StudioPhase.RECORDING, studio.state.value.phase) }
        compose.onNodeWithText("Keep recording").performClick()
        compose.onNodeWithText("Discard this recording?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, cancels); assertEquals(StudioPhase.RECORDING, studio.state.value.phase) }
        compose.onNodeWithTag("bar-discard").performClick()
        compose.onNodeWithTag("bar-discard-confirm").performClick()
        compose.runOnIdle { assertEquals(1, cancels); assertEquals(StudioPhase.IDLE, studio.state.value.phase) }
    }

    @Test fun talkBackActionsAreNamedInEveryPhase() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        assertEquals(listOf("Dictate and copy", "Record a meeting"), actions())
        compose.runOnUiThread { studio.start(copyOnReady = true); studio.lock() }
        compose.waitForIdle()
        assertEquals(listOf("Pause", "Stop", "Discard"), actions())
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun talkBackClickStartsAndLocksThenStops() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        button().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(StudioPhase.RECORDING, studio.state.value.phase); assertTrue(studio.state.value.locked); assertFalse(studio.state.value.lockedByTap) }
        button().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Recording locked"))
        button().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(1, stops) }
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun talkBackSaysPausedWhilePaused() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        compose.runOnUiThread { studio.start(copyOnReady = true); studio.lock(); studio.pauseResume() }
        compose.waitForIdle()
        button().assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "Paused"))
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun recordAMeetingActionOpensTheMeetingScreenAndStartsNothing() {
        compose.setContent { BabbleFlowApp(compose.activity, repository = history, studioController = studio) }
        val meeting = button().fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions)!!.first { it.label == "Record a meeting" }
        compose.runOnUiThread { assertTrue(meeting.action()) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(StudioPhase.IDLE, studio.state.value.phase); assertEquals(0, starts) }
    }

    @Test fun theRecorderOffersRecordAMeetingWhenIdle() {
        var opened = 0
        compose.setContent { dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme(false) { RecorderControl(StudioState(), true, {}, {}, {}, {}, {}, {}, onMeeting = { opened++ }) } }
        compose.onNodeWithTag("studio-meeting").assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }
}
