package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OpenNoteFromHomeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var store: TranscriptStore
    private lateinit var history: TranscriptRepository

    @Before fun setup() {
        val c = compose.activity
        c.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        store = TranscriptStore(TranscriptDatabase(c, "open-note-${UUID.randomUUID()}.db"), AesHistoryCipher { key })
        history = TranscriptRepository(c, store)
        val now = System.currentTimeMillis()
        runBlocking {
            history.save(TranscriptEntry(id = "a", createdAt = now - 20, title = "Alpha plan", text = "alpha body words", languages = setOf("en")), history.policy())
            history.save(TranscriptEntry(id = "b", createdAt = now - 10, title = "Bravo plan", text = "bravo body words", languages = setOf("en")), history.policy())
        }
        compose.setContent { BabbleFlowApp(compose.activity, "home", history) }
        waitText("Alpha plan")
    }

    private fun waitText(text: String, present: Boolean = true) = compose.waitUntilIdling {
        idleMainLooper()
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == present
    }

    private fun idleMainLooper() = shadowOf(android.os.Looper.getMainLooper()).idle()
    private fun back() = compose.onNodeWithContentDescription("Back to notes").performClick()

    /** Home is showing again: the detail and the History list under it are both gone. */
    private fun waitHome() {
        waitText("alpha body words", present = false)
        waitText("Search your notes", present = false)
        compose.onNodeWithText("Alpha plan").assertIsDisplayed()
    }

    @Test fun tappingANoteOpensThatNoteAndBackReturnsHome() {
        compose.onNodeWithText("Alpha plan").performClick()
        waitText("alpha body words")
        assertTrue(compose.onAllNodesWithText("bravo body words").fetchSemanticsNodes().isEmpty())
        back()
        waitHome()

        compose.onNodeWithText("Bravo plan").performClick()
        waitText("bravo body words")
        assertTrue(compose.onAllNodesWithText("alpha body words").fetchSemanticsNodes().isEmpty())
        back()
        waitText("bravo body words", present = false)
        waitText("Search your notes", present = false)
        compose.onNodeWithText("Alpha plan").assertIsDisplayed()
    }

    @Test fun repeatedTapsLeaveOneDestinationSoOneBackReachesHome() {
        val tap = compose.onNodeWithText("Alpha plan").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.runOnUiThread { repeat(3) { tap() } }
        waitText("alpha body words")
        back()
        waitHome()
    }

    @Test fun openingANoteDoesNotEditOrResaveIt() {
        val before = runBlocking { history.entries().first { it.id == "a" } }
        compose.onNodeWithText("Alpha plan").performClick()
        waitText("alpha body words")
        back()
        waitHome()
        assertEquals(before, runBlocking { history.entries().first { it.id == "a" } })
    }

    @Test fun aNoteDeletedUnderAStaleHomeFallsBackToHistoryWithAMessage() {
        // Freeze the clock so Home still lists the row while the delete lands, as it would in the reload gap.
        compose.mainClock.autoAdvance = false
        runBlocking { history.delete("a") }
        // A snackbar can come and go inside one idle on the test clock, so listen to the notice stream instead.
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val listener = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            dev.sudharsana.babbleflow.ui.components.Notices.messages.collect { notices += it }
        }
        compose.onNodeWithText("Alpha plan").performClick()
        compose.mainClock.autoAdvance = true
        waitText("Search your notes")
        waitText("alpha body words", present = false)
        listener.cancel()
        assertEquals(listOf("That note is no longer available."), notices.toList())
        assertTrue(compose.onAllNodesWithText("alpha body words").fetchSemanticsNodes().isEmpty())
    }

    @Test fun noteRouteEncodesIds() {
        assertEquals("history/a%2Fb%20c", Routes.note("a/b c"))
        assertTrue(navSelected(Routes.NOTE, "history"))
    }
}
