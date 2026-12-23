package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Meeting view's rules (which button, which pass, which name) and the End sheet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingViewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val calls = mutableListOf<String>()
    private fun record(status: String, pending: MeetingPending? = null, names: Map<String, Map<String, String>> = emptyMap()) = MeetingRecord("m1", status, 1, pending = pending, names = names)
    private val recording = VoiceRecording("m1", 1, 16_000, frames = 16_000L * 600)
    private fun pass(id: String = "p1", at: Long = 1, version: String? = null, truncated: Boolean = false) = SpeakerPass(
        id, at, version, PassMode.PHONE_WORDS, speakers = listOf(SpeakerInfo("A", "s0", 300_000), SpeakerInfo("B", "s1", 200_000), SpeakerInfo("C", "s2", 100_000)),
        segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello."), SpeakerSegment("B", 6_000, 9_000, "Hi."), SpeakerSegment("C", 10_000, 12_000, "Hey.")), truncated = truncated,
    )

    // ---- which button ----
    @Test fun `the mode follows the stored status and whether a pass is running`() {
        assertEquals(ViewMode.GONE, viewMode(null, recording, false)); assertEquals(ViewMode.GONE, viewMode(record(MeetingStatus.READY), null, false))
        assertEquals(ViewMode.WORKING, viewMode(record(MeetingStatus.FINDING), recording, true))
        assertEquals(ViewMode.FINISH, viewMode(record(MeetingStatus.FINDING, MeetingPending("words")), recording, false))
        assertEquals("a step that may have been charged waits for the user", ViewMode.CONFIRM, viewMode(record(MeetingStatus.FINDING, MeetingPending("words", maybeBilled = true)), recording, false))
        assertEquals(ViewMode.FIND, viewMode(record(MeetingStatus.RECORDED), recording, false))
        assertEquals(ViewMode.FAILED, viewMode(record(MeetingStatus.FAILED), recording, false))
        assertEquals(ViewMode.READY, viewMode(record(MeetingStatus.READY), recording, false))
        assertEquals("RECORDING", viewMode(record(MeetingStatus.RECORDING), recording, false).name)
        assertEquals(ViewMode.GONE, viewMode(record(MeetingStatus.RECORDING), null, false))
        assertEquals("the audio is still here", ViewMode.INTERRUPTED, viewMode(record(MeetingStatus.INTERRUPTED), recording, false))
        assertEquals(ViewMode.GONE, viewMode(record(MeetingStatus.INTERRUPTED), null, false))
    }

    // ---- what the view shows ----
    @Test fun `talk time is merged, ordered and adds to at most 100`() {
        val rows = MeetingViewModel.speakers(pass().copy(merges = mapOf("C" to "B")))
        assertEquals(listOf("A" to 50, "B" to 50), rows.map { it.key to it.percent })
        assertEquals(listOf(300_000L, 300_000L), rows.map { it.talkMs })
        assertTrue(MeetingViewModel.speakers(pass()).sumOf { it.percent } <= 100)
    }

    @Test fun `a move changes a line and a merge joins two speakers`() {
        val p = pass().copy(moves = listOf(SpeakerMove(1, "C")), merges = mapOf("C" to "A"))
        assertEquals(listOf("A", "A", "A"), MeetingViewModel.lines(p).map { it.key })
        assertEquals(listOf("00:00:00", "00:00:06", "00:00:10"), MeetingViewModel.lines(p).map { it.clock })
        assertEquals(listOf("A", "B", "C"), MeetingViewModel.lines(pass()).map { it.key })
    }

    @Test fun `names come from the record for this pass only`() {
        val r = record(MeetingStatus.READY, names = mapOf("p1" to mapOf("A" to "Priya")))
        assertEquals("Priya", MeetingViewModel.name(r, pass("p1"), "A")); assertNull(MeetingViewModel.name(r, pass("p1"), "B")); assertNull(MeetingViewModel.name(r, pass("p2"), "A"))
        assertNull(MeetingViewModel.name(null, pass(), "A"))
    }

    @Test fun `the pass shown belongs to the active version, else the newest`() {
        val old = pass("p1", at = 1, version = "v1"); val newer = pass("p2", at = 2, version = "v2")
        assertEquals("p1", MeetingViewModel.shown(listOf(old, newer), "v1")?.id)
        assertEquals("p2", MeetingViewModel.shown(listOf(old, newer), null)?.id)
        assertEquals("p2", MeetingViewModel.shown(listOf(old, newer), "gone")?.id)
        assertNull(MeetingViewModel.shown(emptyList(), "v1"))
    }

    @Test fun `a version of a meeting transcript is labelled With speakers`() {
        fun version(mode: String?) = NoteVersion("v", "m1", VersionKind.TRANSCRIPTION, "r", "t", speech = VersionSpeech("Groq", null, "Groq", "whisper-large-v3", mode, null, null, emptyList(), null, null))
        assertEquals("With speakers · Groq whisper-large-v3", versionKindLabel(org.robolectric.RuntimeEnvironment.getApplication(), version("meeting_speakers"), emptyList()))
        assertEquals("Transcribed", versionKindLabel(org.robolectric.RuntimeEnvironment.getApplication(), version(null), emptyList()))
    }

    // ---- the End sheet ----
    private fun sheet(ui: FindSheetUi) {
        compose.setContent {
            BabbleFlowTheme {
                FindSpeakersSheet(ui, { calls += "start:$it" }, { calls += "charging" }, { calls += "pack" }, { calls += "plain" }, { calls += "dismiss" })
            }
        }
    }
    private fun tag(t: String) = compose.onNodeWithTag(t)

    @Test fun `the sheet asks how many people spoke, names where the audio goes and starts on a tap`() {
        sheet(FindSheetUi("Stays on this phone · about 25 min", packReady = true, hasSpeakerStep = true, chargingOffer = false))
        tag("find-line").assertTextEquals("Stays on this phone · about 25 min")
        tag("find-chip-3").performClick(); tag("find-chip-0").performClick(); tag("find-chip-6").performClick()
        assertEquals(listOf("start:3", "start:null", "start:null"), calls)
        tag("find-charging").assertDoesNotExist()
    }

    @Test fun `When charging is offered only when the phone is slow and not charging, and says it queued`() {
        sheet(FindSheetUi("x", packReady = true, hasSpeakerStep = true, chargingOffer = true))
        tag("find-charging").performClick(); assertEquals(listOf("charging"), calls)
    }

    @Test fun `once queued the button gives way to the confirmation`() {
        sheet(FindSheetUi("x", packReady = true, hasSpeakerStep = true, chargingOffer = true, queued = true))
        tag("find-charging").assertDoesNotExist(); tag("find-queued").assertExists()
    }

    @Test fun `without the speaker pack the sheet offers the 30 MB download and the plain transcript, and no chips`() {
        sheet(FindSheetUi("Get the transcript without speakers. Stays on this phone.", packReady = false, hasSpeakerStep = false, chargingOffer = false))
        tag("find-chip-2").assertDoesNotExist()
        tag("find-get-pack").performClick(); tag("find-plain").performClick(); assertEquals(listOf("pack", "plain"), calls)
    }

    @Test fun `Later closes the sheet without starting anything`() {
        sheet(FindSheetUi("x", packReady = true, hasSpeakerStep = true, chargingOffer = true))
        tag("find-later").performClick()
        assertEquals(listOf("dismiss"), calls)
    }

    @Test fun `Later is offered when no speaker step can run too`() {
        sheet(FindSheetUi("x", packReady = false, hasSpeakerStep = false, chargingOffer = false))
        tag("find-later").assertExists()
    }

    private val noPack = FindSheetUi("x", packReady = false, hasSpeakerStep = false, chargingOffer = false)

    @Test fun `a running speaker pack download shows progress in place of the button`() {
        sheet(noPack.copy(pack = DownloadState.Downloading(0.4f)))
        tag("find-pack-progress").assertExists(); tag("find-get-pack").assertDoesNotExist()
        compose.onNodeWithText("Downloading speaker labels · 40%").assertExists()
    }

    @Test fun `an installing or paused pack download also hides the button`() {
        sheet(noPack.copy(pack = DownloadState.Extracting))
        tag("find-pack-progress").assertExists(); tag("find-get-pack").assertDoesNotExist()
    }

    @Test fun `a failed speaker pack download is shown and the button stays for a retry`() {
        sheet(noPack.copy(pack = DownloadState.Error("HTTP 500")))
        tag("find-pack-error").assertExists(); tag("find-get-pack").assertExists(); tag("find-pack-progress").assertDoesNotExist()
    }

    @Test fun `packBusy is true only while the download is under way`() {
        assertTrue(packBusy(DownloadState.Downloading(0f))); assertTrue(packBusy(DownloadState.Extracting)); assertTrue(packBusy(DownloadState.Paused))
        assertFalse(packBusy(null)); assertFalse(packBusy(DownloadState.Done)); assertFalse(packBusy(DownloadState.Error("x")))
    }

    @Test fun `a refusal is shown under the line`() {
        sheet(FindSheetUi("x", packReady = true, hasSpeakerStep = true, chargingOffer = false, note = MeetingPassRuntime.NOT_VISIBLE))
        tag("find-note").assertTextEquals(MeetingPassRuntime.NOT_VISIBLE)
    }
}
