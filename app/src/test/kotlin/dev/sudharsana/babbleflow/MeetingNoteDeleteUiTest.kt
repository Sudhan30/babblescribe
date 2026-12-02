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

/** Deleting from Open as note on a meeting goes to History, not back to the meeting view (Neon E-004). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MeetingNoteDeleteUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val key = MeetingTestSupport.key()

    @Before fun setup() {
        val app = compose.activity
        app.appPrefs().edit().clear().commit()
        TranscriptRepository.createForTest(app, AesHistoryCipher { key })
        MeetingRuntime.createForTest(app, AesHistoryCipher { key })
        VoiceRecordingStore.createForTest(java.io.File(app.noBackupFilesDir, "mnd-${UUID.randomUUID()}/voice-library"), AesHistoryCipher { key })
    }
    @After fun tearDown() { MeetingRuntime.resetForTest(); TranscriptRepository.resetForTest(); VoiceRecordingStore.resetForTest() }

    private fun deleteFrom(openAsNote: Boolean): Pair<List<String>, Int> {
        val app = compose.activity
        val repo = TranscriptRepository.get(app)
        val note = TranscriptEntry(id = "n" + UUID.randomUUID().toString().take(8), text = "words", source = "meeting")
        runBlocking { repo.save(note, repo.policy()) }
        val navigated = mutableListOf<String>(); var closed = 0
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, { navigated += it }, { closed++ }, openAsNote = openAsNote) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-more").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("note-more").performClick()
        compose.onNodeWithTag("menu-delete").performClick()
        compose.waitUntilIdling { compose.onAllNodes(hasText("Delete") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Delete", useUnmergedTree = true).performClick()
        compose.waitUntilIdling { closed > 0 }
        return navigated to closed
    }

    @Test fun `deleting from the meeting note route closes the page and goes to History`() {
        val (navigated, closed) = deleteFrom(openAsNote = true)
        assertEquals(1, closed); assertEquals(listOf(Routes.HISTORY), navigated)
    }

    @Test fun `deleting from an ordinary note only closes the page`() {
        val (navigated, closed) = deleteFrom(openAsNote = false)
        assertEquals(1, closed); assertTrue(navigated.isEmpty())
    }
}
