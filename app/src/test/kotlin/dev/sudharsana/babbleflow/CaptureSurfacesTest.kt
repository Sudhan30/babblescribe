package dev.sudharsana.babbleflow

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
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

/** W3 capture surfaces: the bar's cues, cancel gesture and banner, the Recorder's private chip and the Meeting screen's timer and meter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureSurfacesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var history: TranscriptRepository
    private lateinit var studio: StudioViewModel
    private var cancels = 0
    private var stops = 0
    private val c get() = compose.activity

    private inner class Mic : StudioAudioSource {
        var complete: ((CapturedAudio) -> Unit)? = null
        override fun start(onLevel: (Float, Long) -> Unit, onComplete: (CapturedAudio) -> Unit, onError: (String) -> Unit) { complete = onComplete; onLevel(.65f, 1000) }
        override fun stop() { stops++; complete!!(CapturedAudio(TestPcm.speech1s())) }
        override fun cancel() { cancels++ }
    }

    @Before fun setup() {
        c.appPrefs().edit().clear().commit()
        shadowOf(c.application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        history = TranscriptRepository(c, TranscriptStore(TranscriptDatabase(c, "w3c-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        val profile = ProviderProfile("fixture", "My GPU", "speech", "transcription", "https://speech.example/v1", "whisper-large-v3", allowNoKey = true)
        c.saveConnection(profile, ""); c.activateSpeech(profile)
        val route = StudioRoute(false, profile.model, profile.name, profile.speechConfig())
        studio = StudioViewModel(c, history, { Mic() }, StudioSpeechProcessor { _, _ -> StudioText("Hello world.", language = "en") }, { route }, { true })
    }

    private fun button() = compose.onNodeWithTag("quick-record-button")
    private fun home() = compose.setContent { BabbleFlowApp(c, repository = history, studioController = studio) }

    // 1 bar ------------------------------------------------------------------------------------------------------
    @Test fun `a take locked by a tap shows the silence cue`() {
        home()
        button().performTouchInput { down(center); advanceEventTime(100); up() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("bar-panel-cue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bar-panel-cue").assertTextEquals(c.getString(R.string.bar_mic_panel_locked_silence))
        compose.runOnIdle { assertTrue(studio.state.value.lockedByTap) }
        assertEquals("Locked · stops after 15 s of silence · tap Stop to finish", c.getString(R.string.bar_mic_panel_locked_silence))
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun `a take locked by a slide shows the plain locked cue, which has no silence stop`() {
        home()
        button().performTouchInput { down(center); advanceEventTime(1200); moveBy(Offset(0f, -400f)); up() }
        compose.waitUntilIdling { studio.state.value.locked }
        compose.runOnIdle { assertFalse(studio.state.value.lockedByTap) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("bar-panel-cue").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bar-panel-cue").assertTextEquals(c.getString(R.string.bar_mic_panel_locked))
        assertEquals("Recording locked · tap Stop to finish", c.getString(R.string.bar_mic_panel_locked))
        compose.runOnIdle { studio.cancel() }
    }

    @Test fun `the hold cue mentions sliding left to cancel`() {
        assertTrue(c.getString(R.string.bar_mic_panel_hold).contains("left"))
    }

    @Test fun `a down-left drag still cancels, as before`() {
        home()
        button().performTouchInput { down(center); advanceEventTime(1200); moveBy(Offset(-60f, 150f)); moveBy(Offset(-150f, 150f)); up() }
        compose.runOnIdle { assertEquals(1, cancels) }
    }

    @Test fun `sideways must win only while the drag drifts upward`() {
        assertTrue(swipeLeftWins(-210f, 300f))      // down-left: cancels
        assertTrue(swipeLeftWins(-210f, 0f))
        assertTrue(swipeLeftWins(-300f, -100f))     // up-left but mostly sideways
        assertFalse(swipeLeftWins(-200f, -250f))    // up-left and mostly vertical
    }

    @Test fun `a horizontal slide left cancels the take`() {
        home()
        button().performTouchInput { down(center); advanceEventTime(1200); moveBy(Offset(-300f, 10f)); up() }
        compose.runOnIdle { assertEquals(1, cancels) }
    }

    @Test fun `the banner shows for a studio take that finished, and Dismiss hides it`() {
        home()
        compose.runOnUiThread { studio.start(); studio.lock() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.RECORDING }
        compose.runOnUiThread { studio.stop() }
        compose.waitUntilIdling { studio.state.value.phase == StudioPhase.READY }
        compose.waitUntilIdling { compose.onAllNodesWithTag("bar-banner").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("bar-banner-dismiss").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("bar-banner").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun `which phases and sources get the banner`() {
        assertTrue(barBanner(StudioState(phase = StudioPhase.PROCESSING, source = "keyboard")))
        assertTrue(barBanner(StudioState(phase = StudioPhase.READY, source = "studio")))
        assertTrue(barBanner(StudioState(phase = StudioPhase.ERROR, source = "studio")))
        assertTrue(barBanner(StudioState(phase = StudioPhase.READY, source = "overlay", quickCapture = true)))
        assertFalse(barBanner(StudioState(phase = StudioPhase.READY, source = "keyboard")))
        assertFalse(barBanner(StudioState(phase = StudioPhase.IDLE)))
        assertFalse(barBanner(StudioState(phase = StudioPhase.RECORDING)))
    }

    // 2 studio ---------------------------------------------------------------------------------------------------
    @Test fun `a retry needs no microphone, recording again does`() {
        val failed = StudioState(phase = StudioPhase.ERROR, retry = true)
        assertTrue(retryEnabled(failed, microphone = false))
        assertFalse(retryEnabled(failed.copy(retry = false), microphone = false))
        assertTrue(retryEnabled(failed.copy(retry = false), microphone = true))
    }

    @Test fun `a finished meeting notice does not show on the Recorder`() {
        val done = StudioState(phase = StudioPhase.IDLE, message = "Meeting saved", meeting = MeetingResult("n", 60_000, MeetingStatus.RECORDED, "Meeting saved", true))
        assertFalse(showsGenericMessage(done))
        assertTrue(showsGenericMessage(done.copy(meeting = null)))
        assertFalse(showsGenericMessage(done.copy(meeting = null, phase = StudioPhase.PROCESSING)))
    }

    @Test fun `the private chip is a read only mark`() {
        compose.setContent { BabbleFlowTheme(false) { PrivateSessionChip() } }
        compose.onNodeWithTag("private-chip").assertExists()
        compose.onNodeWithText(c.getString(R.string.studio_private_chip)).assertExists()
        compose.onNodeWithTag("private-chip").assertHasNoClickAction()
    }

    // 3 meeting --------------------------------------------------------------------------------------------------
    @Test fun `the recording time uses hours past an hour`() {
        assertEquals("59:59", recordingTime(59 * 60_000L + 59_000))
        assertEquals("1:00:00", recordingTime(3_600_000))
        assertEquals("1:15:07", recordingTime(75 * 60_000L + 7_000))
        assertEquals("3:59:59", recordingTime(4 * 3_600_000L - 1_000))
    }

    @Test fun `the Meeting screen shows a live level meter only while recording`() {
        compose.setContent { BabbleFlowTheme(false) { MeetingContent(MeetingUi(phase = StudioPhase.RECORDING, elapsedMs = 75 * 60_000L, level = 0.5f)) } }
        compose.onNodeWithTag("meeting-level").assertExists()
        compose.onNodeWithTag("meeting-timer").assertTextEquals("1:15:00")
    }

    @Test fun `no meter while idle`() {
        compose.setContent { BabbleFlowTheme(false) { MeetingContent(MeetingUi()) } }
        compose.onAllNodesWithTag("meeting-level").assertCountEquals(0)
    }

    @Test fun `the meeting ui carries the level only for our own unpaused take`() {
        val take = StudioState(phase = StudioPhase.RECORDING, source = "meeting", level = 0.4f, durationMs = 5_000)
        assertEquals(0.4f, meetingUi(take, true, "", null, "").level, 0f)
        assertEquals(0f, meetingUi(take.copy(paused = true), true, "", null, "").level, 0f)
        assertEquals(0f, meetingUi(take.copy(source = "studio"), true, "", null, "").level, 0f)
    }

    @Test fun `a short turn says under 1 min and a longer one the minutes`() {
        assertEquals(c.getString(R.string.meeting_view_talk_short, "A", 5), talkLine(c, "A", 20_000, 5))
        assertEquals(c.getString(R.string.meeting_view_talk, "A", 2, 40), talkLine(c, "A", 150_000, 40))
        assertFalse(talkLine(c, "A", 59_999, 1).contains("0 min"))
    }

    @Test fun `the plain transcript says when it was cut`() {
        assertFalse(plainTextCut("x".repeat(PLAIN_TEXT_LIMIT)))
        assertTrue(plainTextCut("x".repeat(PLAIN_TEXT_LIMIT + 1)))
    }

    // 6 language toggle ------------------------------------------------------------------------------------------
    @Test fun `the first flip notice goes away when the user flips back to the start language`() {
        val pair = PairState("en", "ta", "en")
        val base = StudioState(phase = StudioPhase.RECORDING, pair = pair, takeLanguage = "ta", startLanguage = "en", flipNoticeShown = true, source = "studio")
        assertTrue(LanguageToggleRules.toggle(base, false)!!.flipNotice)
        assertFalse(LanguageToggleRules.toggle(base.copy(takeLanguage = "en"), false)!!.flipNotice)
    }

    @Test fun `a tap on a side whose model is missing opens Models for that language when idle`() {
        val marked = mutableListOf<String>(); val picked = mutableListOf<String>()
        val ui = ToggleUi(PairState("en", "ta", "en"), "en", enabled = true, markerTappable = true, flipNotice = false)
        compose.setContent { BabbleFlowTheme(false) { LanguageToggle(ui, setOf("ta"), { picked += it }, { marked += it }) } }
        // Off the small marker, at the side's left edge: the marker itself has its own tap.
        compose.onNodeWithTag("lang-toggle-ta").performTouchInput { click(Offset(width * 0.08f, height / 2f)) }
        assertEquals(listOf("ta"), marked); assertEquals(listOf("ta"), picked)
    }

    @Test fun `a tap on a missing side does not open Models while recording`() {
        val marked = mutableListOf<String>()
        val ui = ToggleUi(PairState("en", "ta", "en"), "en", enabled = true, markerTappable = false, flipNotice = false)
        compose.setContent { BabbleFlowTheme(false) { LanguageToggle(ui, setOf("ta"), {}, { marked += it }) } }
        compose.onNodeWithTag("lang-toggle-ta").performTouchInput { click(Offset(width * 0.08f, height / 2f)) }
        assertTrue(marked.isEmpty())
    }
}
