package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Settings, Delete all notes, through the real dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryDeleteAllUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private val recordingId = "da-${UUID.randomUUID()}"
    private lateinit var audio: VoiceRecordingStore

    @Before fun setup() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "da-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        audio = VoiceRecordingStore.createForTest(File(app.cacheDir, "da-audio-${UUID.randomUUID()}"), AesHistoryCipher { key })
        audio.apply { create(recordingId, 48000); append(recordingId, ByteArray(9600)) }
        runBlocking { repo.save(TranscriptEntry(id = "n1", text = "some words here", recordingId = recordingId), repo.policy()) }
    }
    @After fun cleanup() { VoiceRecordingStore.resetForTest(); audio.root.deleteRecursively() }

    private lateinit var current: Job

    private fun show(studio: () -> StudioState?) = compose.setContent {
        BabbleFlowTheme(false) { Column { HistorySettingsScreen(app, app.appPrefs(), repo, runBlocking { repo.entries() }, googleBackup = null, studio = studio) } }
    }
    private fun confirm() {
        compose.onAllNodesWithText("Delete all notes").onLast().performClick()
    }

    @Test fun `delete all removes the notes and their audio`() {
        show { null }
        compose.onNodeWithText("Delete all notes").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.delete_all_includes_audio)).assertIsDisplayed()
        confirm()
        compose.waitUntilIdling { runBlocking { repo.entries().isEmpty() } }
        compose.runOnIdle { assertFalse(VoiceRecordingStore.get(app).exists(recordingId)) }
    }

    @Test fun `the count on the row includes a note that cannot be read`() {
        val other = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val name = "da-count-${UUID.randomUUID()}.db"
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val mixed = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, name), AesHistoryCipher { key }))
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, name), AesHistoryCipher { other }))
        runBlocking { mixed.save(TranscriptEntry(id = "read", text = "readable"), mixed.policy()); stranger.save(TranscriptEntry(id = "lost", text = "unreadable"), stranger.policy()) }
        val readable = listOf(TranscriptEntry(id = "read", text = "readable"))
        compose.setContent { BabbleFlowTheme(false) { Column { HistorySettingsScreen(app, app.appPrefs(), mixed, readable, googleBackup = null, studio = { null }) } } }
        val expected = compose.activity.getString(R.string.notes_delete_all_summary, 2)
        compose.waitUntilIdling { compose.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
    }

    /** The screen is recreated by a rotation, which cancels the work it started. The studio check is inside the wipe, so the cancel lands during it. */
    @Test fun `a delete all whose screen goes away part way still clears the notes`() {
        runBlocking {
            val caller = launch(start = CoroutineStart.LAZY) { NoteDeletion.deleteAll(app, { current.cancel(); null }, repo) }
            current = caller
            caller.start(); caller.join()
        }
        assertFalse(VoiceRecordingStore.get(app).exists(recordingId))
        assertEquals(emptySet<String>(), runBlocking { repo.ids() })
    }

    @Test fun `delete all while a shared file is being worked on says to wait or cancel it`() {
        LiveWork.register("shared-now", LiveKind.SHARE_IMPORT)
        try {
            show { null }
            compose.onNodeWithText("Delete all notes").performClick()
            confirm()
            val said = compose.activity.getString(R.string.delete_all_shared_busy)
            compose.waitUntilIdling { compose.onAllNodesWithText(said).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, runBlocking { repo.entries() }.size)
        } finally { LiveWork.clearForTest() }
    }

    @Test fun `delete all while a take runs closes the dialog and shows why nothing was deleted`() {
        show { StudioState(phase = StudioPhase.PROCESSING) }
        compose.onNodeWithText("Delete all notes").performClick()
        confirm()
        compose.waitUntilIdling { compose.onAllNodesWithText(compose.activity.getString(R.string.delete_note_busy)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(compose.activity.getString(R.string.delete_note_busy)).assertIsDisplayed()
        assertTrue("the dialog stayed open", compose.onAllNodesWithText("Delete all notes?").fetchSemanticsNodes().isEmpty())
        assertEquals(1, runBlocking { repo.entries() }.size)
        assertTrue(VoiceRecordingStore.get(app).exists(recordingId))
    }
}
