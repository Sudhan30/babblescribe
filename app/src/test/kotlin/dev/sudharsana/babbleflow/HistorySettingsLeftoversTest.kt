package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/** Settings, Your data: the row for audio left by notes deleted in an older version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistorySettingsLeftoversTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var audio: VoiceRecordingStore

    @Before fun setup() {
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().putLong(NoteDeletion.CUTOFF_PREF, System.currentTimeMillis() + 60_000).putLong(NoteDeletion.NEWEST_PREF, System.currentTimeMillis() + 60_000).commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "lo-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        audio = VoiceRecordingStore.createForTest(File(app.cacheDir, "lo-audio-${UUID.randomUUID()}"), AesHistoryCipher { key })
    }
    @After fun cleanup() { VoiceRecordingStore.resetForTest(); audio.root.deleteRecursively() }

    private fun leftover(id: String, status: String = "complete") {
        audio.create(id, 48000); audio.append(id, ByteArray(9600)); audio.modify(id) { it.copy(status = status) }
    }
    private fun confirmDelete() {
        compose.onNodeWithTag("leftover-delete").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("leftover-confirm").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_confirm_body)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.resources.getQuantityString(R.plurals.leftover_confirm_title, 1, 1)).assertIsDisplayed()
        compose.onAllNodesWithText(compose.activity.getString(R.string.leftover_delete)).onLast().performClick()
    }
    private var entries by mutableStateOf(emptyList<TranscriptEntry>())
    private fun show(studio: () -> StudioState? = { null }) = compose.setContent {
        BabbleFlowTheme(false) { Column { HistorySettingsScreen(app, app.appPrefs(), repo, entries, googleBackup = null, studio = studio) } }
    }
    private fun count(n: Int) = compose.activity.resources.getQuantityString(R.plurals.leftover_recordings, n, n)
    private fun rowCount() = compose.onAllNodesWithTag("leftover-row").fetchSemanticsNodes().size

    @Test fun `the row shows the count of leftovers and not saved takes`() {
        leftover("a"); leftover("b"); leftover("never", status = "saved")
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText(count(2)).assertIsDisplayed()
    }

    @Test fun `no row without leftovers`() {
        leftover("never", status = "saved")
        show()
        compose.waitForIdle()
        assertEquals(0, rowCount())
    }

    @Test fun `Delete them removes the leftover folders and hides the row`() {
        leftover("a"); leftover("pending", status = "saved")
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        confirmDelete()
        compose.waitUntilIdling { rowCount() == 0 }
        compose.runOnIdle { assertFalse(audio.exists("a")); assertTrue(audio.exists("pending")) }
        compose.onNodeWithText(compose.activity.resources.getQuantityString(R.plurals.leftover_deleted_count, 1, 1)).assertIsDisplayed()
    }

    @Test fun `Keep hides the row and leaves the audio, and a new leftover shows it again`() {
        leftover("a")
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithTag("leftover-keep").performClick()
        compose.waitUntilIdling { rowCount() == 0 }
        compose.runOnIdle { assertTrue(audio.exists("a")) }
        // The same leftovers stay hidden; one more brings the row back with the full count. (The list changing is what re-reads the leftovers.)
        compose.runOnIdle { leftover("b"); entries = listOf(TranscriptEntry(id = "n", text = "unrelated note")) }
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText(count(2)).assertIsDisplayed()
    }

    @Test fun `Delete them while a take runs deletes nothing and says why`() {
        leftover("a")
        var running = false
        show { if (running) StudioState(phase = StudioPhase.PROCESSING) else null }
        compose.waitUntilIdling { rowCount() == 1 }
        running = true
        confirmDelete()
        val why = compose.activity.getString(R.string.delete_note_busy)
        compose.waitUntilIdling { compose.onAllNodesWithText(why).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertTrue(audio.exists("a")) }
        compose.onNodeWithText(compose.activity.getString(R.string.delete_note_busy)).assertIsDisplayed()
    }

    @Test fun `no row while Save notes in history is off, since finished takes then have no note by design`() {
        leftover("a")
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        show()
        compose.waitForIdle()
        assertEquals(0, rowCount())
    }

    @Test fun `the row says these may be old deletes or history off takes and asks before deleting`() {
        leftover("a")
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_explain)).assertIsDisplayed()
        compose.onNodeWithTag("leftover-delete").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("leftover-confirm").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertTrue("nothing is deleted until the second tap", audio.exists("a")) }
    }

    @Test fun `a recording newer than the cutoff is never listed`() {
        leftover("old")
        app.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, 1L).commit()
        show()
        compose.waitForIdle()
        assertEquals(0, rowCount())
    }

    @Test fun `a take that could not be deleted is offered even with history off`() {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        leftover("stuck", VoiceRecording.DISCARDED)
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText(count(1)).assertExists()
    }

    @Test fun `the row does not send the person to Notes for takes Notes hides`() {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        leftover("stuck", VoiceRecording.DISCARDED)
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_discarded_explain)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_explain)).assertDoesNotExist()
    }

    @Test fun `a mixed row does not say to listen in Notes to what Notes hides`() {
        leftover("old")
        leftover("stuck", VoiceRecording.DISCARDED)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithText(count(2)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_mixed_explain)).assertExists()
    }

    @Test fun `Keep is not offered for takes that were to be deleted`() {
        leftover("stuck", VoiceRecording.DISCARDED)
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithTag("leftover-keep").assertDoesNotExist()
    }

    @Test fun `Keep on a mixed row leaves only the takes that were to be deleted`() {
        leftover("old")
        leftover("stuck", VoiceRecording.DISCARDED)
        show()
        compose.waitUntilIdling { compose.onAllNodesWithText(count(2)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("leftover-keep").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(count(1)).fetchSemanticsNodes().isNotEmpty() }
        confirmDelete()
        compose.waitUntilIdling { !audio.exists("stuck") }
        assertTrue("what was kept is not deleted with the rest", audio.exists("old"))
    }

    @Test fun `a delete that fails says so and never counts nothing`() {
        leftover("stuck", VoiceRecording.DISCARDED)
        val folder = java.io.File(audio.root, "stuck/locked").apply { mkdirs(); java.io.File(this, "x").writeText("x"); setWritable(false) }
        try {
            show()
            compose.waitUntilIdling { rowCount() == 1 }
            confirmDelete()
            shown(compose.activity.getString(R.string.leftover_delete_failed))
        } finally { folder.setWritable(true) }
    }

    private fun deleteStuck(serverUrl: String) {
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        leftover("stuck", VoiceRecording.DISCARDED)
        audio.modify("stuck") { it.copy(serverUrl = serverUrl) }
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        confirmDelete()
    }
    private fun shown(text: String) = compose.waitUntilIdling { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** Nothing is paired, so the server delete cannot be queued: the audio still goes, and the person is told. */
    @Test fun `deleting a take that may have a server copy nothing can reach says so`() {
        deleteStuck("https://old.example")
        shown(compose.activity.getString(R.string.leftover_server_copy_stays))
        assertFalse(audio.exists("stuck"))
    }

    @Test fun `deleting a take that never named a server says nothing about a server`() {
        deleteStuck("")
        shown(compose.activity.resources.getQuantityString(R.plurals.leftover_deleted_count, 1, 1))
        compose.onNodeWithText(compose.activity.getString(R.string.leftover_server_copy_stays)).assertDoesNotExist()
    }

    @Test fun `turning Save notes in history off hides the row and turning it on shows it again`() {
        leftover("a")
        show()
        compose.waitUntilIdling { rowCount() == 1 }
        compose.onNodeWithText("Save notes in history").performClick()
        compose.waitUntilIdling { rowCount() == 0 }
        compose.onNodeWithText("Save notes in history").performClick()
        compose.waitUntilIdling { rowCount() == 1 }
    }

    @Test fun `a load replaced while it was still reading does not hide the newer list`() {
        val release = CountDownLatch(1)
        var calls = 0
        var firstResumed = false
        var count by mutableStateOf(0)
        val load: suspend () -> List<String> = {
            if (calls++ == 0) {
                try { withContext(Dispatchers.IO) { release.await(30, TimeUnit.SECONDS); emptyList() } } finally { firstResumed = true }
            } else listOf("a".repeat(32))
        }
        compose.setContent { BabbleFlowTheme(false) { Column { LeftoverAudioRow(app, count, { null }, false, true, load) { _, _ -> } } } }
        compose.waitForIdle()
        count = 1
        compose.waitUntilIdling { compose.onAllNodesWithTag("leftover-row").fetchSemanticsNodes().isNotEmpty() }
        release.countDown()
        compose.waitUntilIdling { firstResumed }
        compose.waitForIdle()
        compose.onNodeWithTag("leftover-row").assertIsDisplayed()
    }
}
