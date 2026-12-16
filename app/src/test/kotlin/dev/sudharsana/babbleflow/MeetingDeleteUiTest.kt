package dev.sudharsana.babbleflow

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

/** A meeting can be deleted from the Meeting view, with a note and without one: Notes opens every meeting row there, so it is the only way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingDeleteUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val sent = mutableListOf<String>()
    private val key = MeetingTestSupport.key()

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mdu-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun seed(withNote: Boolean, status: String = MeetingStatus.RECORDED, withAudio: Boolean = true): String {
        val app = compose.activity
        val id = "m" + UUID.randomUUID().toString().take(8)
        val repo = TranscriptRepository.get(app)
        val recordings = VoiceRecordingStore.get(app)
        if (withAudio) { recordings.create(id, 16000); recordings.append(id, ByteArray(9600)); recordings.modify(id) { it.copy(status = if (status == MeetingStatus.INTERRUPTED) "interrupted" else "complete") } }
        if (withNote) runBlocking { repo.save(TranscriptEntry(id = id, text = "meeting words", recordingId = id), repo.policy()) }
        MeetingRuntime.get(app).putMeeting(MeetingRecord(id, status, updatedAt = 5), runBlocking { repo.policy() }.epoch)
        return id
    }

    private fun open(id: String) {
        val app = compose.activity
        compose.setContent { BabbleFlowTheme(false) { MeetingViewScreen(app, id) { sent += it } } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("meeting-view-more").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Delete meeting lives in the top bar's More menu, as Delete does on the note page. */
    private fun tapDelete() {
        compose.onAllNodesWithTag("meeting-view-delete").assertCountEquals(0)
        compose.onNodeWithTag("meeting-view-more").performClick()
        compose.onNodeWithTag("meeting-view-delete").performClick()
    }

    /**
     * Taps the dialog's Delete once it is enabled. The dialog keeps Delete disabled until the recording facts have loaded off the main thread, and a
     * tap on a disabled button does nothing, so a tap straight after the dialog opens is lost on a slow machine.
     */
    private fun confirmDelete() {
        compose.waitUntilIdling { compose.onAllNodes(hasText("Delete") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
    }

    private fun gone(id: String): Boolean {
        val app = compose.activity
        val repo = TranscriptRepository.get(app)
        return !VoiceRecordingStore.get(app).exists(id) && runBlocking { repo.entry(id) } == null &&
            MeetingRuntime.get(app).getMeeting(id, runBlocking { repo.policy() }.epoch) == null
    }

    @Test fun `a meeting with a note is deleted from the Meeting view with the note dialog`() {
        val id = seed(withNote = true)
        open(id)
        tapDelete()
        compose.onNodeWithText("Delete this note?").assertExists()
        confirmDelete()
        compose.waitUntilIdling { gone(id) && sent.isNotEmpty() }
        assertEquals(listOf(Routes.HISTORY), sent)
    }

    @Test fun `a meeting without a note is deleted from the Meeting view too`() {
        val id = seed(withNote = false)
        open(id)
        tapDelete()
        compose.onNodeWithText("Delete this recording?").assertExists()
        confirmDelete()
        compose.waitUntilIdling { gone(id) && sent.isNotEmpty() }
        assertEquals(listOf(Routes.HISTORY), sent)
    }

    @Test fun `keeping leaves the meeting alone`() {
        val id = seed(withNote = true)
        open(id)
        tapDelete()
        compose.onNodeWithText("Keep note").performClick()
        compose.waitForIdle()
        assertFalse(gone(id)); assertTrue(sent.isEmpty())
    }

    @Test fun `an interrupted meeting can be deleted from its view`() {
        val id = seed(withNote = false, status = MeetingStatus.INTERRUPTED)
        open(id)
        tapDelete()
        confirmDelete()
        compose.waitUntilIdling { gone(id) && sent.isNotEmpty() }
    }

    @Test fun `a meeting note whose audio is missing can be deleted from its view`() {
        val id = seed(withNote = true, withAudio = false)
        open(id)
        tapDelete()
        confirmDelete()
        compose.waitUntilIdling { gone(id) && sent.isNotEmpty() }
    }

    @Test fun `the dialog says when a note that could not be read might use the audio, and hides the server box`() {
        val id = seed(withNote = true)
        val other = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val stranger = TranscriptRepository(compose.activity, TranscriptStore(TranscriptDatabase(compose.activity), AesHistoryCipher { other }))
        runBlocking { stranger.save(TranscriptEntry(id = "restore-lost", text = "x", recordingId = id), stranger.policy()) }
        open(id)
        tapDelete()
        compose.waitUntilIdling { compose.onAllNodesWithTag("delete-unchecked-audio").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("delete-also-server").assertCountEquals(0)
    }
}
