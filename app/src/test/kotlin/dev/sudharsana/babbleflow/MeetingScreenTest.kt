package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.dp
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
            BabbleFlowTheme(false) {
                MeetingContent(ui, { calls += "start" }, { calls += "continue" }, { calls += "finish" }, { calls += "pause" }, { calls += "end" }, { calls += "mic" }, { calls += "done" }, { calls += "notes" }, { calls += "open" })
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
    private val context get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val saved = MeetingResult("m1", 60_000, MeetingStatus.RECORDED, "Meeting saved on this phone · 1 min", true)

    /** True when the button with [tag] is drawn with the filled accent colour. A button is filled when a pixel just inside its left edge is the accent. */
    private fun isFilled(tag: String): Boolean {
        val image = tag(tag).captureToImage(); val map = image.toPixelMap()
        val inset = (6 * context.resources.displayMetrics.density).toInt()
        return map[inset, image.height / 2].toArgb() == dev.sudharsana.babbleflow.ui.theme.LightColorScheme.primary.toArgb()
    }
    private val buttonTags = listOf("meeting-start", "meeting-open", "meeting-notes", "meeting-done", "meeting-continue", "meeting-finish")
    private fun filledButtons() = buttonTags.filter { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() && isFilled(it) }
    private fun top(tag: String) = tag(tag).fetchSemanticsNode().boundsInRoot.top

    @Test fun `a saved meeting has one main button, no Open Notes and no intro`() {
        show(MeetingUi(finished = saved, note = saved.message))
        tag("meeting-headline").assertTextEquals("Meeting saved")
        assertEquals("only Open meeting is filled", listOf("meeting-open"), filledButtons())
        tag("meeting-notes").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.meeting_open_notes)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.meeting_intro)).assertDoesNotExist()
        tag("meeting-open").assertTextEquals("Open meeting").assertHeightIsAtLeast(48.dp).performClick()
        tag("meeting-done").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("open", "done"), calls)
    }
    @Test fun `after a save Start is a secondary button that still starts a meeting`() {
        show(MeetingUi(finished = saved, note = saved.message))
        tag("meeting-start").assertTextEquals("Start").assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf("start"), calls); assertFalse(isFilled("meeting-start"))
    }
    @Test fun `after a save the reading order stays Start, Open meeting, Done`() {
        show(MeetingUi(finished = saved, note = saved.message))
        assertTrue(top("meeting-start") < top("meeting-open")); assertTrue(top("meeting-open") < top("meeting-done"))
    }
    @Test fun `after a save without the microphone the ask is secondary too, so Open meeting stays the only filled button`() {
        show(MeetingUi(microphone = false, finished = saved, note = saved.message))
        tag("meeting-start").assertTextContains("Allow microphone").performClick(); assertEquals(listOf("mic"), calls)
        assertEquals(listOf("meeting-open"), filledButtons())
    }
    @Test fun `the idle screen keeps the intro and one filled Start, with no result buttons`() {
        show(MeetingUi())
        compose.onNodeWithText(context.getString(R.string.meeting_intro)).assertExists()
        assertEquals(listOf("meeting-start"), filledButtons())
        tag("meeting-open").assertDoesNotExist(); tag("meeting-notes").assertDoesNotExist(); tag("meeting-done").assertDoesNotExist()
    }
    @Test fun `a finished meeting with no stored note keeps today's screen`() {
        // This is what a take that captured no audio leaves: a result with no note id and a message.
        val failed = MeetingResult(null, 0L, null, "Nothing was recorded.", false)
        show(MeetingUi(finished = failed, note = failed.message))
        tag("meeting-headline").assertTextEquals("Ready to record a meeting.")
        compose.onNodeWithText(context.getString(R.string.meeting_intro)).assertExists()
        assertEquals(listOf("meeting-start"), filledButtons())
        tag("meeting-open").assertDoesNotExist()
        tag("meeting-notes").assertTextEquals("Open Notes").performClick(); tag("meeting-done").performClick(); assertEquals(listOf("notes", "done"), calls)
    }
    @Test fun `a note whose meeting details could not be saved keeps Open Notes and the intro, and offers no Open meeting`() {
        val unsaved = MeetingResult("m1", 60_000, MeetingStatus.RECORDED, context.getString(R.string.studio_meeting_details_unsaved), false)
        show(MeetingUi(finished = unsaved, note = unsaved.message))
        tag("meeting-headline").assertTextEquals("Meeting saved")
        compose.onNodeWithText(context.getString(R.string.meeting_intro)).assertExists()
        tag("meeting-open").assertDoesNotExist()
        assertEquals(listOf("meeting-start"), filledButtons())
        tag("meeting-notes").assertTextEquals("Open Notes").performClick(); tag("meeting-done").performClick(); assertEquals(listOf("notes", "done"), calls)
    }
    @Test fun `an interrupted or refused meeting says Meeting saved, keeps the intro, Start and Open Notes, and offers no Open meeting`() {
        // A refused start also ends as INTERRUPTED with a note id, so one case covers both.
        val stopped = MeetingResult("m1", 60_000, MeetingStatus.INTERRUPTED, "Microphone interrupted; the captured audio has been kept.", true)
        show(MeetingUi(finished = stopped, note = stopped.message))
        tag("meeting-headline").assertTextEquals("Meeting saved")
        tag("meeting-open").assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.meeting_intro)).assertExists()
        assertEquals(listOf("meeting-start"), filledButtons())
        tag("meeting-notes").assertTextEquals("Open Notes").performClick(); tag("meeting-done").performClick(); assertEquals(listOf("notes", "done"), calls)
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
