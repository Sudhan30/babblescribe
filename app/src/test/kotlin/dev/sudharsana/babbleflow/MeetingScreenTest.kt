package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val calls = mutableListOf<String>()
    private fun show(ui: MeetingUi) {
        compose.setContent {
            BabbleFlowTheme {
                MeetingContent(ui, { calls += "start" }, { calls += "continue" }, { calls += "finish" }, { calls += "pause" }, { calls += "end" }, { calls += "mic" }, { calls += "done" }, { calls += "notes" })
            }
        }
    }
    private fun tag(t: String) = compose.onNodeWithTag(t)

    @Test fun `before a meeting it shows the space left and one Start button`() {
        show(MeetingUi(spaceLine = "About 3 h 40 min of space"))
        tag("meeting-space").assertTextEquals("About 3 h 40 min of space")
        tag("meeting-start").assertIsEnabled().performClick(); assertEquals(listOf("start"), calls)
        tag("meeting-end").assertDoesNotExist(); tag("meeting-timer").assertDoesNotExist()
        tag("meeting-headline").assertTextEquals("Ready to record a meeting.")
    }
    @Test fun `without the microphone the button asks for it`() {
        show(MeetingUi(microphone = false)); tag("meeting-start").assertTextContains("Allow microphone").performClick(); assertEquals(listOf("mic"), calls)
    }
    @Test fun `while recording it shows only the timer, Pause and End`() {
        show(MeetingUi(phase = StudioPhase.RECORDING, elapsedMs = 42 * 60_000 + 10_000, spaceLine = "never shown"))
        tag("meeting-timer").assertTextEquals("42:10"); tag("meeting-headline").assertTextEquals("Recording a meeting")
        tag("meeting-start").assertDoesNotExist(); tag("meeting-space").assertDoesNotExist(); tag("meeting-continue").assertDoesNotExist()
        tag("meeting-pause").performClick(); tag("meeting-end").performClick(); assertEquals(listOf("pause", "end"), calls)
    }
    @Test fun `paused shows Resume and saving disables both buttons`() {
        show(MeetingUi(phase = StudioPhase.RECORDING, paused = true)); tag("meeting-pause").assertTextContains("Resume"); tag("meeting-headline").assertTextEquals("Meeting paused")
    }
    @Test fun `while saving the buttons are disabled and the headline says so`() {
        show(MeetingUi(phase = StudioPhase.RECORDING, saving = true)); tag("meeting-pause").assertIsNotEnabled(); tag("meeting-end").assertIsNotEnabled()
        tag("meeting-headline").assertTextEquals("Saving the meeting…")
    }
    @Test fun `a refusal is shown in plain words and Start stays available`() {
        show(MeetingUi(note = MeetingGate.PRIVATE_SESSION)); tag("meeting-note").assertTextEquals(MeetingGate.PRIVATE_SESSION); tag("meeting-start").assertIsEnabled()
    }
    @Test fun `an interrupted meeting offers Continue recording and Finish`() {
        show(MeetingUi(interrupted = "42 min kept"))
        tag("meeting-interrupted").assertTextContains("42 min kept", substring = true)
        tag("meeting-continue").performClick(); tag("meeting-finish").performClick(); assertEquals(listOf("continue", "finish"), calls)
    }
    @Test fun `a saved meeting shows its result with Open Notes and Done`() {
        show(MeetingUi(finished = MeetingResult("m1", 60_000, MeetingStatus.RECORDED, "Meeting saved on this phone · 1 min"), note = "Meeting saved on this phone · 1 min"))
        tag("meeting-headline").assertTextEquals("Meeting saved"); tag("meeting-notes").performClick(); tag("meeting-done").performClick(); assertEquals(listOf("notes", "done"), calls)
    }
    @Test fun `Home has a quiet Record a meeting button that opens the Meeting screen, and none while setup is unfinished`() {
        compose.setContent { BabbleFlowTheme { HomeContent(HomeUiState(), onMeeting = { calls += "meeting" }) } }
        compose.onNodeWithTag("home-meeting").assertTextEquals("Record a meeting").performClick(); assertEquals(listOf("meeting"), calls)
    }
    @Test fun `Home hides the meeting button while a setup step is showing`() {
        compose.setContent { BabbleFlowTheme { HomeContent(HomeUiState(step = HomeStep.ALLOW_MICROPHONE)) } }
        compose.onNodeWithTag("home-meeting").assertDoesNotExist()
    }
    @Test fun `the Meeting screen is a known route and the state maps to its screen`() {
        assertTrue(Routes.isKnown("meeting")); assertEquals(Routes.MEETING, Routes.resolve("meeting")); assertEquals("Meeting", Routes.title(androidx.test.core.app.ApplicationProvider.getApplicationContext(), Routes.MEETING))
        val other = meetingUi(StudioState(phase = StudioPhase.RECORDING, source = "studio"), true, "", null, "")
        assertEquals("a dictation take is not a meeting", StudioPhase.PROCESSING, other.phase)
        val ours = meetingUi(StudioState(phase = StudioPhase.RECORDING, source = "meeting", durationMs = 5000, paused = true), true, "", null, "")
        assertEquals(StudioPhase.RECORDING, ours.phase); assertTrue(ours.paused); assertEquals(5000L, ours.elapsedMs)
    }
    @Test fun `a finished or failed dictation does not grey out Start`() {
        for (source in listOf("studio", "overlay", "keyboard")) for (phase in listOf(StudioPhase.READY, StudioPhase.ERROR)) {
            val ui = meetingUi(StudioState(phase = phase, source = source), true, "", null, "")
            assertEquals("$source $phase", StudioPhase.IDLE, ui.phase); assertEquals("", ui.waiting)
        }
    }
    @Test fun `dictate, transcript ready, open Meeting leaves Start enabled`() {
        val ready = StudioState(phase = StudioPhase.READY, source = "overlay", text = null, sessionId = "d1")
        show(meetingUi(ready, true, "", null, ""))
        tag("meeting-start").assertIsEnabled(); compose.onNodeWithTag("meeting-waiting").assertDoesNotExist()
    }
    @Test fun `a take still being turned into text greys Start and says why, then Start returns`() {
        var state by mutableStateOf(StudioState(phase = StudioPhase.PROCESSING, source = "studio"))
        compose.setContent { BabbleFlowTheme { MeetingContent(meetingUi(state, true, "", null, "")) } }
        tag("meeting-start").assertIsNotEnabled(); tag("meeting-waiting").assertTextEquals(MEETING_WAIT_FINISHING)
        state = StudioState(phase = StudioPhase.READY, source = "studio"); compose.waitForIdle()
        tag("meeting-start").assertIsEnabled(); compose.onNodeWithTag("meeting-waiting").assertDoesNotExist()
    }
    @Test fun `dictation recording greys Start with a reason`() {
        show(meetingUi(StudioState(phase = StudioPhase.RECORDING, source = "overlay"), true, "", null, ""))
        tag("meeting-start").assertIsNotEnabled(); tag("meeting-waiting").assertTextEquals(MEETING_WAIT_DICTATING)
    }
}
