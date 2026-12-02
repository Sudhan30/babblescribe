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
        runBlocking { repo.save(TranscriptEntry(id = id, text = "Original words", recordingId = id, source = "meeting", title = "Planning", activeVersionId = "v-first"), repo.policy()) }
        val versionId = "v-first"
        val meetings = MeetingRuntime.get(app)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), epoch)
        meetings.putPass(id, SpeakerPass("p1", 1, versionId = versionId, speakers = listOf(SpeakerInfo("A", "s0", 5_000)),
            segments = listOf(SpeakerSegment("A", 0, 5_000, "Hello all."))), epoch, emptySet())
        return id
    }

    private fun open(id: String) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { sent += it } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-delete").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun edit(id: String, text: String) {
        val repo = TranscriptRepository.get(compose.activity)
        runBlocking { repo.save(repo.entry(id)!!.copy(text = text), repo.policy(), kind = VersionKind.EDIT) }
    }
    private fun clip() = (compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!.getItemAt(0).text.toString()

    @Test fun `an unedited meeting shows no banner and copies its speaker turns`() {
        open(seed())
        compose.onAllNodesWithTag("meeting-view-edited").assertCountEquals(0)
        compose.onNodeWithTag("meeting-view-copy").performScrollTo().performClick()
        assertTrue(clip().contains("Hello all."))
    }

    @Test fun `an edit made while the screen is shown raises the banner and Copy uses the edited text`() {
        val id = seed()
        open(id)
        edit(id, "Edited words")
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-edited").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("line").assertCountEquals(1)
        compose.onNodeWithTag("meeting-view-copy").performScrollTo().performClick()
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
        val pass = SpeakerPass("p", 1, versionId = "v1")
        assertFalse(MeetingViewModel.editedSince(listOf(pass), "v1"))
        assertFalse(MeetingViewModel.editedSince(listOf(pass), null))
        assertTrue(MeetingViewModel.editedSince(listOf(pass), "v2"))
        assertFalse(MeetingViewModel.editedSince(listOf(SpeakerPass("q", 1)), "v2"))
    }
}
