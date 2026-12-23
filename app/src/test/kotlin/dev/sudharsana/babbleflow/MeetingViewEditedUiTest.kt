package dev.sudharsana.babbleflow

import android.content.ClipboardManager
import android.content.Context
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID

/** The Meeting view follows edits, version switches and deletes made through Open as note (Neon E-004). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingViewEditedUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sent = mutableListOf<String>()
    private val key = MeetingTestSupport.key()

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mve-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    /** A labelled meeting whose pass belongs to the note's first version. */
    private fun seed(): String {
        val app = compose.activity
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        val epoch = runBlocking { repo.policy() }.epoch
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = "complete") } }
        val segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."))
        runBlocking { repo.save(TranscriptEntry(id = id, text = MeetingNoteText.build(segments), recordingId = id, source = "meeting", title = "Planning", activeVersionId = "v-first"), repo.policy()) }
        val versionId = "v-first"
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), epoch)
        meetings.putPass(id, SpeakerPass("p1", 1, versionId = versionId, speakers = listOf(SpeakerInfo("A", "s0", 5_000)),
            segments = segments), epoch, emptySet())
        return id
    }

    private fun open(id: String) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { sent += it } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-title").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun edit(id: String, text: String) {
        val repo = TranscriptRepository.get(compose.activity)
        runBlocking { repo.save(repo.entry(id)!!.copy(text = text), repo.policy(), kind = VersionKind.EDIT) }
    }
    private fun clip() = (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()

    @Test fun `an unedited meeting shows no banner and copies its speaker turns`() {
        open(seed())
        compose.onAllNodesWithTag("meeting-view-edited").assertCountEquals(0)
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertTrue(clip().contains("Hello all."))
    }

    @Test fun `an edit made while the screen is shown raises the banner and Copy uses the edited text`() {
        val id = seed()
        open(id)
        edit(id, "Edited words")
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-edited").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("line").assertCountEquals(1)
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertEquals("Edited words", clip())
        compose.onNodeWithTag("meeting-view-edited-open").performScrollTo().performClick()
        assertEquals(listOf(Routes.meetingNote(id)), sent)
    }

    @Test fun `deleting the note elsewhere leaves the screen for History`() {
        val id = seed()
        open(id)
        runBlocking { TranscriptRepository.get(compose.activity).delete(id) }
        compose.waitUntilIdling { sent.isNotEmpty() }
        assertEquals(listOf(Routes.HISTORY), sent)
    }

    @Test fun `editedSince is false when the active version has a pass and true when it has none`() {
        val pass = SpeakerPass("p", 1, versionId = "v1", segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello.")))
        val own = MeetingNoteText.build(pass.segments)
        assertFalse(MeetingViewModel.editedSince(listOf(pass), "v1", own))
        assertFalse(MeetingViewModel.editedSince(listOf(pass), null, "anything"))
        assertTrue(MeetingViewModel.editedSince(listOf(pass), "v2", own))
        assertTrue("an edit saved into the pass's own version", MeetingViewModel.editedSince(listOf(pass), "v1", "anything"))
    }

    @Test fun `a pass with no version is compared by its text, with stored names or default labels`() {
        val pass = SpeakerPass("q", 1, segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."), SpeakerSegment("B", 6_000, 9_000, "Hi.")))
        val plain = "Speaker A · 00:00:00\nHello all.\n\nSpeaker B · 00:00:06\nHi."
        val record = MeetingRecord("m", MeetingStatus.READY, updatedAt = 1, names = mapOf("q" to mapOf("A" to "Priya")))
        assertTrue(MeetingViewModel.editedSince(listOf(pass), "v2", "Edited words", record))
        assertFalse(MeetingViewModel.editedSince(listOf(pass), "v2", plain, record))
        assertFalse(MeetingViewModel.editedSince(listOf(pass), "v2", plain.replace("Speaker A", "Priya"), record))
        assertFalse(MeetingViewModel.editedSince(listOf(pass), null, "Edited words", record))
        // Moves and merges count.
        val merged = pass.copy(merges = mapOf("B" to "A"))
        assertFalse(MeetingViewModel.editedSince(listOf(merged), "v2", plain.replace("Speaker B", "Speaker A"), record))
    }

    @Test fun `an edit of a first pass note, which never had a version, raises the banner and Copy uses the edited text`() {
        val app = compose.activity
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        val epoch = runBlocking { repo.policy() }.epoch
        VoiceRecordingStore.get(app).let { r -> r.create(id, 16000); r.append(id, ByteArray(9600)); r.modify(id) { it.copy(status = "complete") } }
        val segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."))
        runBlocking { repo.save(TranscriptEntry(id = id, text = MeetingNoteText.build(segments), recordingId = id, source = "meeting"), repo.policy()) }
        assertNull(runBlocking { repo.entry(id) }!!.activeVersionId)
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), epoch)
        meetings.putPass(id, SpeakerPass("p1", 1, versionId = null, speakers = listOf(SpeakerInfo("A", "s0", 5_000)), segments = segments), epoch, emptySet())
        open(id)
        compose.onAllNodesWithTag("meeting-view-edited").assertCountEquals(0)
        edit(id, "Corrected words")
        assertNotNull(runBlocking { repo.entry(id) }!!.activeVersionId)
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-edited").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("meeting-view-copy").performClick()
        assertEquals("Corrected words", clip())
    }
}
