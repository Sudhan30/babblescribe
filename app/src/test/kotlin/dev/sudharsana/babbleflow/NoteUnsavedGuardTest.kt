package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/** P0.1: Back, the close arrow and system Back never drop edits that are not saved in an open note (the note page). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteUnsavedGuardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private lateinit var repo: TranscriptRepository

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ung-h-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "ung-v-${UUID.randomUUID()}.db"), cipher))
        val note = TranscriptEntry(id = "n", text = "Original words.", title = "Saved title")
        runBlocking { repo.save(note, repo.policy()) }
        // The note is a page on the real back stack: Notes opens it from the hand off, and closing pops back to the list.
        OpenNote.request(note.id)
        compose.setContent { BabbleFlowApp(app, Routes.HISTORY, repo) }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        // The title line lands from an IO thread and moves everything under it; a tap on Save must not be aimed before it (see notePageSettled).
        compose.awaitNotePageSettled()
    }

    private fun open() = compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty()
    private fun asking() = compose.onAllNodesWithTag("unsaved-save").fetchSemanticsNodes().isNotEmpty()
    private fun back() = compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
    private fun stored() = runBlocking { repo.entry("n")!! }
    private fun editText() = compose.onNodeWithTag("transcript-text").performTextReplacement("Edited words.")

    @Test fun `an untouched note closes at once`() {
        back(); compose.waitUntilIdling { !open() }
        assertFalse(asking())
    }

    @Test fun `Back from a note opened by a hand off returns to the Notes list`() {
        back(); compose.waitUntilIdling { !open() }
        compose.waitUntilIdling { compose.onAllNodesWithText("Search your notes").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `edited text asks first and Keep editing stays in the note`() {
        editText(); back()
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("unsaved-keep").performClick()
        compose.waitUntilIdling { !asking() }
        assertTrue(open()); assertEquals("Original words.", stored().text)
    }

    @Test fun `Discard closes and keeps the saved text`() {
        editText(); back()
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("unsaved-discard").performClick()
        compose.waitUntilIdling { !open() }
        assertEquals("Original words.", stored().text)
    }

    @Test fun `Save and close writes the edit then closes`() {
        editText(); back()
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("unsaved-save").performClick()
        compose.waitUntilIdling { !open() }
        assertEquals("Edited words.", stored().text)
    }

    @Test fun `an edited title alone also asks`() {
        compose.onNodeWithTag("transcript-title").performTextReplacement("New title"); back()
        compose.waitUntilIdling { asking() }
        compose.onNodeWithTag("unsaved-save").performClick()
        compose.waitUntilIdling { !open() }
        assertEquals("New title", stored().title)
    }

    @Test fun `system Back asks too`() {
        editText()
        // The note is a page, so system Back reaches the activity's dispatcher and the page's guard answers it.
        compose.runOnUiThread { app.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilIdling { asking() }
        assertTrue(open())
    }

    @Test fun `after Save changes the note closes without asking`() {
        editText()
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored().text == "Edited words." }
        compose.waitUntilIdling { compose.onAllNodesWithText("Saved on this phone").fetchSemanticsNodes().isNotEmpty() }
        back(); compose.waitUntilIdling { !open() }
        assertFalse(asking())
    }
}
