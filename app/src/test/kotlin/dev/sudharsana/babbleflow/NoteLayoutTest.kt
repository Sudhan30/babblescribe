package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.SemanticsActions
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
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private lateinit var repo: TranscriptRepository
    private lateinit var store: TranscriptStore
    private lateinit var versions: NoteVersions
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
        store = TranscriptStore(TranscriptDatabase(app, "nl-${UUID.randomUUID()}.db"), cipher)
        versions = NoteVersions(NoteVersionDatabase(app, "nlv-${UUID.randomUUID()}.db"), cipher)
        repo = TranscriptRepository(app, store, null, versions)
        note = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Plan")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it } }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(note), note.id, {}, { closed++ }) } }
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        // Where a title suggestion would go is read off the main thread. The rule above starts the page with nothing remembered, so it holds the title row's
        // room from the first frame and the read landing moves nothing above Save (see notePageSettled): measure and tap once the page is up.
        compose.awaitNotePageSettled()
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
    /**
     * With the clock paused, advances it one frame at a time (and idles the main looper) until [condition] holds. A window or a recomposition needs
     * frames, but some of what a frame shows also waits for work on an IO thread, so the bound is [WAIT_MILLIS] of wall time, not a count of frames.
     * Not for a wait that must stay inside a frame budget (see the server toggle test): every pass here costs a frame.
     */
    private fun frames(what: String, condition: () -> Boolean) {
        awaitTrue(what, seen = { "frames advanced: $framesAdvanced" }) {
            val done = condition()
            if (!done) { compose.mainClock.advanceTimeByFrame(); framesAdvanced++; shadowOf(Looper.getMainLooper()).idle() }
            done
        }
    }
    private var framesAdvanced = 0
    /** The double tap wait is 300 ms of the paused clock, about 18 frames of 16 ms; the toggle must show well inside it. */
    private val MAX_FRAMES_BEFORE_TAP = 12
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    // The dialog's button, not the menu item of the same name (the menu can still be closing).
    private val confirmDelete get() = hasText(app.getString(R.string.delete)) and !hasTestTag("menu-delete") and hasClickAction()
    private fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
    private fun bottom(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.bottom

    @Test fun `title and text come first and Save sits directly under the text`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        assertTrue("title above text", bottom("transcript-title") <= top("transcript-text"))
        assertTrue("Save under the text", top("note-save") >= bottom("transcript-text"))
    }

    @Test fun `Save is not drawn on an untouched note, shows with the first edit and is gone again once saved`() {
        show()
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        compose.onAllNodesWithText("Save changes").assertCountEquals(0)
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isEmpty() }
    }

    /**
     * What moves when Save appears. Save is a group between the text and the meta line, so the first edit moves the meta line, and everything under it, down by
     * the group (Save's height plus one s24 gap), and nothing above Save moves: not the title, the tabs or the text. That one move happens on a keystroke,
     * when the finger is on the keyboard, not on the page.
     */
    @Test fun `the first edit moves only what is under Save, by the room Save takes, and nothing above it`() {
        show()
        fun y(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        val titleBefore = y("transcript-title"); val textBefore = y("transcript-text"); val metaBefore = y("note-meta");
        compose.onNodeWithTag("transcript-text").performTextReplacement("um hello there!")
        val save = compose.onNodeWithTag("note-save").fetchSemanticsNode()
        assertEquals("the title moved", titleBefore, y("transcript-title"), 0.5f)
        assertEquals("the text moved", textBefore, y("transcript-text"), 0.5f)
        val room = save.size.height + 24 * app.resources.displayMetrics.density
        println("measured: Save is ${save.size.height} px tall, the meta line moved ${y("note-meta") - metaBefore} px (room $room px)")
        assertEquals("the meta line moves by Save and one gap", metaBefore + room, y("note-meta"), 1f)
    }

    /**
     * Holds the save after it has taken its arguments: the page's snapshot read passes (it only takes the history lock), then the write blocks on the version store,
     * which keeps the note's old text as a version first. The block is released by [release].
     */
    private fun holdVersionStore(): Pair<java.util.concurrent.CountDownLatch, Thread> {
        val held = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread { synchronized(versions) { held.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) } }.apply { start() }
        assertTrue("the test could not hold the version store", held.await(10, java.util.concurrent.TimeUnit.SECONDS))
        return release to holder
    }

    @Test fun `Save stays drawn, reading Saving, for as long as a save runs`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.awaitNotePageSettled()
        val (release, holder) = holdVersionStore()
        try {
            compose.tapSaveOnNotePage()
            compose.waitUntilIdling { compose.onAllNodes(hasTestTag("note-save") and hasText("Saving…")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("note-save").assertIsNotEnabled()
            compose.onNodeWithTag("note-save").assertTextContains("Saving…")
        } finally { release.countDown(); holder.join(10_000) }
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isEmpty() }
    }

    /**
     * The title field stays editable while a save runs. What the save wrote is what counts as saved: a title typed after the save took its arguments is an
     * unsaved edit, so Save stays drawn, Back asks, and the field keeps what was typed when the history is read again.
     */
    @Test fun `a title typed while a save runs is still unsaved when the save lands`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("transcript-title").performTextReplacement("Saved title")
        compose.awaitNotePageSettled()
        val (release, holder) = holdVersionStore()
        try {
            compose.tapSaveOnNotePage()
            compose.waitUntilIdling { compose.onAllNodes(hasTestTag("note-save") and hasText("Saving…")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("transcript-title").performTextReplacement("Saved title and more")
        } finally { release.countDown(); holder.join(10_000) }
        compose.waitUntilIdling { stored()?.title == "Saved title" }
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("note-save") and hasText("Save changes")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the stored title is the one the save took", "Saved title", stored()?.title)
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("transcript-title").assertTextContains("Saved title and more")
        compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
        compose.waitUntilIdling { exists("unsaved-save") }
        assertEquals("Back closed the note over an unsaved title", 0, closed)
    }

    /** A title edit is saved with the text, so Save goes the moment the save lands, not when the app has re-read the history (the test's list of notes never changes). */
    @Test fun `Save goes as soon as a title edit is saved`() {
        show()
        compose.onNodeWithTag("transcript-title").performTextReplacement("New title")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.title == "New title" }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isEmpty() }
        // Nothing is left unsaved, so Back closes at once.
        compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
        compose.waitUntilIdling { closed == 1 }
        assertFalse(exists("unsaved-save"))
    }

    /**
     * What moves when Save goes after a save that offers nothing (the common one). The message line takes Save's place and what is under it rises by Save's
     * height plus its gap minus the message line. The test measures that, and checks that nothing a finger can press lies where Save was.
     */
    private fun saveGoesWithNothingTappableUnderItsOldRoom() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.awaitNotePageSettled()
        compose.onNodeWithTag("note-save").performScrollTo()
        val old = compose.onNodeWithTag("note-save").fetchSemanticsNode().touchBoundsInRoot
        val metaBefore = compose.onNodeWithTag("note-meta").fetchSemanticsNode().positionInRoot.y
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isEmpty() }
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.note_saved)).fetchSemanticsNodes().isNotEmpty() }
        // A save that offers dictionary words is the other case (it keeps Save's room, drawn invisible); this one must offer none.
        assertFalse("this save offered a dictionary word", exists("correction-card"))
        val metaAfter = compose.onNodeWithTag("note-meta").fetchSemanticsNode().positionInRoot.y
        println("measured: Save was ${old.height} px tall at ${old.top}; after a save with no offer the meta line moved ${metaAfter - metaBefore} px")
        val overlapping = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            val b = it.touchBoundsInRoot
            b.width > 0f && b.height > 0f && b.left < old.right && b.right > old.left && b.top < old.bottom && b.bottom > old.top
        }
        assertTrue("something tappable now lies where Save was: ${overlapping.map { it.config }}", overlapping.isEmpty())
    }

    @Test fun `when Save goes after a save with no offer nothing tappable lies where it was`() = saveGoesWithNothingTappableUnderItsOldRoom()

    @Config(fontScale = 2.0f)
    @Test fun `at font scale 2 nothing tappable lies where Save was after a save with no offer`() = saveGoesWithNothingTappableUnderItsOldRoom()

    @Test fun `Back asks while Save is drawn and closes at once once Save is gone`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
        compose.waitUntilIdling { exists("unsaved-save") }
        assertEquals(0, closed)
        compose.onNodeWithTag("unsaved-keep").performClick()
        compose.waitUntilIdling { !exists("unsaved-save") }
        compose.onNodeWithTag("transcript-text").performTextReplacement("um hello there")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
        compose.waitUntilIdling { closed == 1 }
        assertFalse(exists("unsaved-save"))
    }

    @Test fun `a title edit alone turns Save on, and putting the text back turns it off`() {
        show()
        compose.onNodeWithTag("transcript-title").performTextReplacement("New title")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("transcript-title").performTextReplacement("Plan")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        compose.onNodeWithTag("transcript-text").performTextReplacement("changed")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("transcript-text").performTextReplacement("um hello there")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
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
        frames("the Delete dialog") { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isNotEmpty() }
        // Let the recording facts load on their thread (wall time), so only the double tap wait can still be holding the button off.
        Thread.sleep(700); shadowOf(Looper.getMainLooper()).idle()
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        compose.onNode(confirmDelete).assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        frames("the Delete confirm button to be enabled") { compose.onAllNodes(confirmDelete and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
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
        compose.tapSaveOnNotePage()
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
        frames("the Tools sheet") { exists("note-tools-sheet") && exists("tidy-light") }
        compose.onAllNodesWithTag("note-tools-guard").assertCountEquals(1)
        // A tap inside the guard window lands on the guard, not on the chip under it.
        compose.onNodeWithTag("tidy-light").performTouchInput { click() }
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        assertEquals("a tap in the guard window started nothing", 0, fake.calls)
        compose.mainClock.advanceTimeBy(1_000)
        frames("the Tools guard to go") { !exists("note-tools-guard") }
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
        val store = VoiceRecordingStore.createForTest(java.io.File(app.cacheDir, "nl-${UUID.randomUUID()}"), AesHistoryCipher { key })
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
            frames("the Delete dialog") { compose.onAllNodesWithText(app.getString(R.string.delete_note_title)).fetchSemanticsNodes().isNotEmpty() }
            // The recording facts load on an IO thread, so wait in wall time (up to WAIT_MILLIS), but spend frames sparingly: the toggle must show in far
            // fewer frames than the 300 ms double tap wait needs, however long the load takes. Every pass idles the main looper (that delivers the
            // result), but a frame is spent only when the gap since the last one is up, and the gap doubles each time, so 20 s of waiting costs about a
            // dozen frames. A result that reaches the looper earns a frame at once. MAX_FRAMES_BEFORE_TAP is the most it may spend in all.
            val looper = shadowOf(Looper.getMainLooper())
            var advanced = 0; var gapMillis = 5L; var nextFrameAt = System.nanoTime()
            awaitTrue("the server delete toggle to be offered", seen = { "frames advanced: $advanced of at most $MAX_FRAMES_BEFORE_TAP, looperIdle=${looper.isIdle}" }) {
                val arrived = !looper.isIdle
                looper.idle()
                if (exists("delete-also-server")) return@awaitTrue true
                if ((arrived || System.nanoTime() >= nextFrameAt) && advanced < MAX_FRAMES_BEFORE_TAP) {
                    compose.mainClock.advanceTimeByFrame(); advanced++; looper.idle()   // the idle drains what the frame itself posted
                    gapMillis *= 2; nextFrameAt = System.nanoTime() + gapMillis * 1_000_000
                }
                false
            }
            compose.onNodeWithTag("delete-also-server").performClick()
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("delete-also-server").assertIsOff()
            compose.mainClock.advanceTimeBy(1_000)
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("delete-also-server").performClick()
            frames("the server delete toggle to be on") { runCatching { compose.onNodeWithTag("delete-also-server").assertIsOn() }.isSuccess }
        } finally { compose.mainClock.autoAdvance = true; VoiceRecordingStore.resetForTest(); store.root.deleteRecursively() }
    }

    @Test fun `the Switch version confirm waits out a double tap`() {
        show()
        compose.onNodeWithTag("transcript-text").performTextReplacement("Hello there.")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." && runBlocking { repo.versionsOf("n") }.isNotEmpty() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("note-save").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("transcript-text").performTextReplacement("An unsaved edit.")
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { exists("menu-versions") }
        compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { exists("versions-sheet") }
        val older = runBlocking { repo.versionsOf("n") }.first { it.text != "Hello there." }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("use-${older.id}").performClick()
        frames("the Switch confirm") { exists("switch-confirm") }
        compose.onNodeWithTag("switch-confirm").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(1_000)
        frames("the Switch confirm to be enabled") { compose.onAllNodes(hasTestTag("switch-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = true
    }
}
