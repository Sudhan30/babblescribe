package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import android.os.Looper
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * The note page layout (finished look PR 8): title and text first, Save under the text and on only with edits, a bottom dock, the Tools sheet and
 * the More options menu. The safety contracts: Delete still confirms (and its confirm waits out a double tap), and opening or closing the Tools
 * sheet never starts a tool.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity
    private lateinit var repo: TranscriptRepository
    private lateinit var note: TranscriptEntry
    private var closed = 0
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null

    private class Counting : DictationCleaner {
        @Volatile var calls = 0
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++
            return DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
        }
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldCleaner = PolishSample.cleanerFor
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nl-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "nlv-${UUID.randomUUID()}.db"), cipher))
        note = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Plan")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it } }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, { closed++ }) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun stored() = runBlocking { repo.entry("n") }
    private fun openTools() {
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun closeTools() {
        compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-tools-sheet").fetchSemanticsNodes().isEmpty() }
    }
    /** With the clock paused, advances it one frame at a time until [condition] holds (a window or a recomposition needs frames, not wall time). */
    private fun frames(condition: () -> Boolean) {
        repeat(200) { if (condition()) return; compose.mainClock.advanceTimeByFrame(); shadowOf(Looper.getMainLooper()).idle() }
        assertTrue("never appeared within 200 frames", condition())
    }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    // The dialog's button, not the menu item of the same name (the menu can still be closing).
    private val confirmDelete get() = hasText(app.getString(R.string.delete)) and !hasTestTag("menu-delete") and hasClickAction()
    private fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
    private fun bottom(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.bottom

    @Test fun `title and text come first and Save sits directly under the text`() {
        show()
        assertTrue("title above text", bottom("transcript-title") <= top("transcript-text"))
        assertTrue("Save under the text", top("note-save") >= bottom("transcript-text"))
    }

    @Test fun `Save is off until something is edited and off again once saved`() {
        show()
        compose.onNodeWithTag("note-save").assertIsNotEnabled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("note-save").assertIsEnabled().performClick()
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("note-save") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `a title edit alone turns Save on, and putting the text back turns it off`() {
        show()
        compose.onNodeWithTag("transcript-title").performTextReplacement("New title")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("transcript-title").performTextReplacement("Plan")
        compose.onNodeWithTag("note-save").assertIsNotEnabled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("changed")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("um hello there")
        compose.onNodeWithTag("note-save").assertIsNotEnabled()
    }

    @Test fun `the dock holds Copy, Share and Tools, and the top bar holds Pin and More options`() {
        show()
        for (tag in listOf("dock-copy", "dock-share", "dock-tools", "note-more")) compose.onNodeWithTag(tag).assertIsDisplayed()
        compose.onNodeWithContentDescription("Pin note").assertIsDisplayed()
        // The old top bar icons are gone: Delete is no longer one tap.
        compose.onAllNodesWithContentDescription("Delete note").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Copy text").assertCountEquals(0)
        compose.onAllNodesWithTag("transcribe-again").assertCountEquals(0)
    }

    @Test fun `Delete is two taps then a confirmation, and nothing is deleted before the confirmation`() {
        show()
        compose.onNodeWithTag("note-more").performClick()
        compose.onNodeWithTag("menu-delete").assertIsDisplayed().performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isNotEmpty() }
        assertNotNull("opening the dialog deletes nothing", stored())
        assertEquals(0, closed)
        // Keep note leaves everything as it was.
        compose.onNodeWithText(app.getString(R.string.delete_note_keep)).performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isEmpty() }
        assertNotNull(stored()); assertEquals(0, closed)
    }

    @Test fun `the Delete confirmation waits out a double tap and then deletes`() {
        show()
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { exists("menu-delete") }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("menu-delete").performClick()
        frames { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isNotEmpty() }
        // Let the recording facts load on their thread (wall time), so only the double tap wait can still be holding the button off.
        Thread.sleep(700); shadowOf(Looper.getMainLooper()).idle()
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        compose.onNode(confirmDelete).assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        frames { compose.onAllNodes(confirmDelete and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(confirmDelete and isEnabled()).performClick()
        compose.mainClock.autoAdvance = true
        compose.waitUntilIdling { stored() == null && closed == 1 }
    }

    @Test fun `Versions appears in More options only when the note has versions`() {
        show()
        compose.onNodeWithTag("note-more").performClick()
        compose.onNodeWithTag("menu-delete").assertExists()
        compose.onAllNodesWithTag("menu-versions").assertCountEquals(0)
        compose.onNodeWithTag("menu-delete").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText(app.getString(R.string.delete_note_keep)).performClick()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("note-save").performClick()
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.waitUntilIdling { runBlocking { repo.versionsOf("n") }.isNotEmpty() }
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("menu-versions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("versions-sheet").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `opening and closing the Tools sheet starts no tool, and a first double tap cannot reach one`() {
        val fake = Counting()
        PolishSample.cleanerFor = { fake }
        show()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("dock-tools").performClick()
        frames { exists("note-tools-sheet") && exists("tidy-light") }
        compose.onAllNodesWithTag("note-tools-guard").assertCountEquals(1)
        // A tap inside the guard window lands on the guard, not on the chip under it.
        compose.onNodeWithTag("tidy-light").performTouchInput { click() }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        assertEquals("a tap in the guard window started nothing", 0, fake.calls)
        compose.mainClock.advanceTimeBy(1_000)
        frames { !exists("note-tools-guard") }
        compose.mainClock.autoAdvance = true
        closeTools()
        Thread.sleep(300); compose.waitForIdle()
        assertEquals("opening and closing the sheet started nothing", 0, fake.calls)
    }

    @Test fun `a running chip keeps going when the Tools sheet closes and shows its review when reopened`() {
        val slow = object : DictationCleaner {
            @Volatile var calls = 0
            override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
                calls++; kotlinx.coroutines.delay(1500)
                return DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
            }
        }
        PolishSample.cleanerFor = { slow }
        show(); openTools()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { slow.calls == 1 }
        closeTools()
        val holder = androidx.lifecycle.ViewModelProvider(app)[NoteToolsHolder::class.java]
        assertTrue("the run survives the sheet", holder.peek("n")!!.tidy.held)
        compose.waitUntilIdling { holder.peek("n")!!.tidy.preview != null }
        assertEquals("one tap, one call", 1, slow.calls)
        openTools()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tidy-keep").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun assertDockReachable() {
        val width = app.resources.displayMetrics.widthPixels.toFloat()
        val density = app.resources.displayMetrics.density
        for (tag in listOf("dock-copy", "dock-share", "dock-tools", "note-more")) {
            val node = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
            val b = node.boundsInRoot
            assertTrue("$tag is on screen", b.left >= 0f && b.right <= width)
            val touch = node.touchBoundsInRoot
            assertTrue("$tag touch area is at least 48dp (${touch.width} x ${touch.height} px)", touch.width >= 48 * density && touch.height >= 48 * density)
        }
    }

    @Test fun `every dock action and More options is on screen and at least 48dp`() { show(); assertDockReachable() }

    // A real font scale: the four labels cannot share a row at this size, so they take two rows and every word stays whole and reachable.
    @Config(fontScale = 2.0f)
    @Test fun `at font scale 2 the dock still shows every action on screen at 48dp`() { show(); assertDockReachable() }

    @Test fun `with the keyboard up the dock keeps one slim row of icons that are still named and reachable`() {
        show()
        val root = compose.onAllNodes(isRoot())[0].fetchSemanticsNode().root as android.view.View
        compose.runOnIdle {
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, (240 * app.resources.displayMetrics.density).toInt()))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), true).build())
        }
        compose.waitForIdle()
        compose.onNodeWithTag("dock-tools").assertContentDescriptionEquals("Tools")
        compose.onNodeWithTag("dock-copy").assertContentDescriptionEquals("Copy")
        assertDockReachable()
    }

    @Test fun `a tap on the server delete toggle during the double tap wait leaves it unticked`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore(java.io.File(app.cacheDir, "nl-${UUID.randomUUID()}"), AesHistoryCipher { key })
        val field = VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        field.set(null, store)
        try {
            val rid = UUID.randomUUID().toString(); store.create(rid, 16000); store.append(rid, TestPcm.speech1s())
            store.update(store.get(rid).copy(status = "complete", serverUrl = "https://speech.example"))
            note = TranscriptEntry(id = "n2", text = "um hello there", original = "um hello there", title = "Plan", recordingId = rid)
            runBlocking { assertTrue(repo.save(note, repo.policy())) }
            show()
            compose.onNodeWithTag("note-more").performClick()
            compose.waitUntilIdling { exists("menu-delete") }
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("menu-delete").performClick()
            frames { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isNotEmpty() }
            // One frame per real 150 ms until the recording facts arrive: far fewer frames than the 300 ms wait needs.
            var tries = 0
            while (!exists("delete-also-server") && tries++ < 12) { Thread.sleep(150); shadowOf(Looper.getMainLooper()).idle(); compose.mainClock.advanceTimeByFrame() }
            assertTrue("the server toggle was never offered", exists("delete-also-server"))
            compose.onNodeWithTag("delete-also-server").performClick()
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("delete-also-server").assertIsOff()
            compose.mainClock.advanceTimeBy(1_000)
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("delete-also-server").performClick()
            frames { runCatching { compose.onNodeWithTag("delete-also-server").assertIsOn() }.isSuccess }
        } finally { compose.mainClock.autoAdvance = true; field.set(null, null); store.root.deleteRecursively() }
    }

    @Test fun `the Switch version confirm waits out a double tap`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("note-save").performClick()
        compose.waitUntilIdling { stored()?.text == "Hello there." && runBlocking { repo.versionsOf("n") }.isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("note-save") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("transcript-text").performTextReplacement("An unsaved edit.")
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { exists("menu-versions") }
        compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { exists("versions-sheet") }
        val older = runBlocking { repo.versionsOf("n") }.first { it.text != "Hello there." }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("use-${older.id}").performClick()
        frames { exists("switch-confirm") }
        compose.onNodeWithTag("switch-confirm").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        frames { compose.onAllNodes(hasTestTag("switch-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = true
    }
}
