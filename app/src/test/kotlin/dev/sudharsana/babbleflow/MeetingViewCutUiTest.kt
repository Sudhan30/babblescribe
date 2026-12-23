package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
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
import java.io.ByteArrayOutputStream
import java.util.UUID

/** The Meeting view says when the note could not hold the whole meeting, and offers what is kept of an interrupted one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingViewCutUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sent = mutableListOf<String>()
    private val key = MeetingTestSupport.key()
    private val app get() = compose.activity

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mvc-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun epoch() = runBlocking { TranscriptRepository.get(app).policy() }.epoch
    private fun recording(status: String = "saved", at: Long = 1): String {
        val id = "m" + UUID.randomUUID().toString().take(8)
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = status, createdAt = at) } }
        return id
    }
    private fun open(id: String) {
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { sent += it } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun count(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size
    /** Whether the page holds [tag] anywhere: the list composes only what is on screen, so it is scrolled through. */
    private fun onPage(tag: String) = runCatching { compose.onNodeWithTag("meeting-view").performScrollToNode(hasTestTag(tag)) }.isSuccess

    private val words = List(4) { i -> "part$i " + "word ".repeat(6_000).trim() }
    private val full = words.joinToString("\n")

    /** A finished plain pass: the parts on the recording, and the note holding what fits. */
    private fun plain(parts: List<String> = words, original: String = MeetingNoteText.cut(parts.joinToString("\n")), text: String = original, pending: MeetingPending? = null): String {
        val id = recording()
        parts.forEachIndexed { i, p -> VoiceRecordingStore.get(app).text(id, i, StudioText(p)) }
        val repo = TranscriptRepository.get(app)
        runBlocking { repo.save(TranscriptEntry(id = id, text = text, original = original, recordingId = id, source = "meeting", speechMode = "phone"), repo.policy()) }
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5, pending = pending), epoch())
        return id
    }

    @Test fun `a cut plain transcript says so and exports every part`() {
        assertTrue(full.length > MeetingNoteText.MAX)
        val id = plain()
        open(id)
        compose.onNodeWithTag("meeting-view-note-cut").assertTextEquals("Showing the first 20,000 characters. The note holds only the first part of this meeting.")
        assertFalse("the line that says the note has it all is gone", onPage("meeting-view-text-cut"))
        assertTrue(onPage("meeting-view-export"))
        compose.onNodeWithTag("meeting-view-export").performClick()
        val request = shadowOf(app).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)
        val uri = Uri.parse("content://test/full.txt")
        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        shadowOf(app).receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(uri))
        compose.waitUntilIdling { out.size() >= full.length }
        assertEquals(full, out.toString("UTF-8"))
    }

    @Test fun `a plain transcript that fits keeps the preview line and offers no export`() {
        open(plain(listOf("word ".repeat(5_000).trim())))
        assertFalse(onPage("meeting-view-note-cut")); assertFalse(onPage("meeting-view-export")); assertTrue(onPage("meeting-view-text-cut"))
    }

    @Test fun `the cut is still said when an edit made the note short`() {
        open(plain(text = "Short now"))
        assertTrue(onPage("meeting-view-note-cut")); assertTrue(onPage("meeting-view-export"))
        compose.onNodeWithTag("meeting-view").performScrollToNode(hasTestTag("meeting-view-note-cut"))
        compose.onNodeWithTag("meeting-view-note-cut").assertTextEquals("This meeting is too long for one note. The note holds only the first part.")
    }

    @Test fun `a note as long as a note can be is never said to hold everything, even with no parts to export`() {
        open(plain(emptyList(), original = "x".repeat(MeetingNoteText.MAX - 1)))
        assertFalse(onPage("meeting-view-text-cut")); assertFalse(onPage("meeting-view-export")); assertTrue(onPage("meeting-view-note-cut"))
    }

    @Test fun `parts a later pass began to overwrite are not offered as the full transcript`() {
        open(plain(pending = MeetingPending("words", failure = "Stopped before it finished.")))
        assertFalse(onPage("meeting-view-export")); assertTrue(onPage("meeting-view-note-cut"))
    }

    @Test fun `a rerun that stopped before it touched the parts still offers them`() {
        open(plain(pending = MeetingPending("speakers", failure = "Stopped before it finished.")))
        assertTrue(onPage("meeting-view-export"))
    }

    private fun openSheet() {
        compose.onNodeWithTag("meeting-view").performScrollToNode(hasTestTag("meeting-view-again"))
        compose.onNodeWithTag("meeting-view-again").performClick()
        compose.waitUntilIdling { count("find-line") == 1 }
    }

    @Test fun `finding speakers again warns that the full transcript will be replaced`() {
        open(plain())
        openSheet()
        compose.onNodeWithTag("find-replaces-full").assertExists()
    }

    @Test fun `finding speakers again says nothing of it when the note has everything`() {
        open(plain(listOf("short words")))
        openSheet()
        assertEquals(0, count("find-replaces-full"))
    }

    @Test fun `a meeting that is recording again says so and leads back to it`() {
        val id = recording("recording")
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.RECORDING, updatedAt = 5), epoch())
        open(id)
        compose.onNodeWithTag("meeting-view-status").assertTextEquals("Recording a meeting")
        assertEquals("a live meeting is not deleted from here", 0, count("meeting-view-more"))
        compose.onNodeWithTag("meeting-view-open-recording").performClick()
        assertEquals(listOf(Routes.MEETING), sent)
    }

    @Test fun `a filled note whose parts are gone can be asked for the plain transcript again`() {
        open(plain(emptyList(), original = "x".repeat(MeetingNoteText.MAX - 1), pending = MeetingPending("words", failure = "Stopped before it finished.")))
        assertTrue(onPage("meeting-view-plain"))
        compose.onNodeWithTag("meeting-view-plain").performClick()
        compose.waitUntilIdling { count("confirm-line") == 1 }
    }

    @Test fun `no second plain transcript is offered while the parts still export, or when the note has everything`() {
        open(plain())
        assertFalse(onPage("meeting-view-plain"))
    }

    @Test fun `a short plain note offers no second plain transcript`() {
        open(plain(listOf("short words")))
        assertFalse(onPage("meeting-view-plain"))
    }

    /** A meeting with a note whose newest pass did not finish. */
    private fun unfinished(status: String, pending: MeetingPending, text: String = "Kept words", speechMode: String = "phone"): String {
        val id = recording()
        val repo = TranscriptRepository.get(app)
        runBlocking { repo.save(TranscriptEntry(id = id, text = text, original = text, recordingId = id, source = "meeting", speechMode = speechMode), repo.policy()) }
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, status, updatedAt = 5, pending = pending), epoch())
        return id
    }
    private fun showsNote(action: String, text: String = "Kept words") {
        assertTrue(onPage(action))
        assertTrue(onPage("meeting-view-plain-text"))
        compose.onNodeWithTag("meeting-view-plain-text").assertTextEquals(text)
        for (tag in listOf("meeting-view-copy", "meeting-view-share", "meeting-view-open-note")) compose.onNodeWithTag(tag).assertExists()
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertEquals(text, (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).primaryClip!!.getItemAt(0).text.toString())
        compose.onNodeWithTag("meeting-view-open-note").performClick()
        assertEquals(1, sent.size)
    }

    @Test fun `a killed rerun still shows the note beside Finish`() {
        open(unfinished(MeetingStatus.FINDING, MeetingPending("words")))
        showsNote("meeting-view-finish")
    }

    @Test fun `a killed rerun that may have been charged still shows the note beside Retry`() {
        open(unfinished(MeetingStatus.FINDING, MeetingPending("words", maybeBilled = true)))
        showsNote("meeting-view-retry")
    }

    @Test fun `a meeting stored as failed still shows its note`() {
        open(unfinished(MeetingStatus.FAILED, MeetingPending("words", failure = "Stopped before it finished.")))
        showsNote("meeting-view-find")
    }

    @Test fun `a pass written before the kill never stands in for the note`() {
        val id = unfinished(MeetingStatus.FINDING, MeetingPending("words"))
        MeetingRuntime.get(app).putPass(id, SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 5_000)), segments = listOf(SpeakerSegment("A", 0, 5_000, "Unsaved words."))), epoch(), emptySet())
        open(id)
        showsNote("meeting-view-finish")
        assertEquals(0, count("line"))
    }

    @Test fun `a cut speaker note shown after a kill is not said to hold everything`() {
        val segments = List(40) { SpeakerSegment("A", it * 10_000L, it * 10_000L + 5_000, "word ".repeat(600).trim()) }
        val id = unfinished(MeetingStatus.FINDING, MeetingPending("speakers"), MeetingNoteText.build(segments), "meeting_speakers")
        MeetingRuntime.get(app).putPass(id, SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 5_000)), segments = segments), epoch(), emptySet())
        open(id)
        assertFalse(onPage("meeting-view-text-cut")); assertTrue(onPage("meeting-view-note-cut"))
        compose.onNodeWithTag("meeting-view-note-cut").assertTextEquals("Showing the first 20,000 characters. The note holds only the first part of this meeting.")
    }

    @Test fun `parts that are not the note's own are never offered as its full transcript`() {
        open(plain(original = "Other words entirely"))
        assertFalse(onPage("meeting-view-export")); assertFalse(onPage("meeting-view-note-cut"))
    }

    private fun speakers(segments: List<SpeakerSegment>): String {
        val id = recording()
        val repo = TranscriptRepository.get(app)
        runBlocking { repo.save(TranscriptEntry(id = id, text = MeetingNoteText.build(segments), recordingId = id, source = "meeting", speechMode = "meeting_speakers"), repo.policy()) }
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), epoch())
        meetings.putPass(id, SpeakerPass("p1", 1, speakers = listOf(SpeakerInfo("A", "s0", 5_000)), segments = segments), epoch(), emptySet())
        return id
    }

    @Test fun `a cut speaker note says so and offers no export of nameless parts`() {
        val segments = List(40) { SpeakerSegment("A", it * 10_000L, it * 10_000L + 5_000, "word ".repeat(600).trim()) }
        assertTrue(MeetingNoteText.kept(segments) < segments.size)
        open(speakers(segments))
        compose.onNodeWithTag("meeting-view-note-cut").assertTextEquals("This meeting is too long for one note. The note holds only the first part.")
        assertFalse(onPage("meeting-view-export"))
    }

    @Test fun `a speaker note that holds every turn says nothing`() {
        open(speakers(listOf(SpeakerSegment("A", 0, 5_000, "Hello all."))))
        assertFalse(onPage("meeting-view-note-cut"))
    }

    private fun interrupted(at: Long): String {
        val id = recording("interrupted", at)
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, MeetingStatus.INTERRUPTED, updatedAt = 5), epoch())
        return id
    }

    @Test fun `an interrupted meeting says it stopped early and can be finished`() {
        val id = interrupted(1)
        open(id)
        compose.onNodeWithTag("meeting-view-status").assertTextEquals("A meeting stopped early · 1 min kept")
        compose.onNodeWithTag("meeting-view-finish-interrupted").performClick()
        compose.waitUntilIdling { count("meeting-view-find") == 1 }
        assertEquals(MeetingStatus.RECORDED, MeetingRuntime.get(app).getMeeting(id, epoch())!!.status)
    }

    @Test fun `Continue opens the Meeting screen for the meeting that screen offers`() {
        interrupted(1)
        open(interrupted(2))
        compose.onNodeWithTag("meeting-view-continue").performClick()
        assertEquals(listOf(Routes.MEETING), sent)
    }

    @Test fun `an older interrupted meeting can be finished but not continued`() {
        val older = interrupted(1)
        interrupted(2)
        open(older)
        assertEquals(1, count("meeting-view-finish-interrupted")); assertEquals(0, count("meeting-view-continue"))
    }
}
