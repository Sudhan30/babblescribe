package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

/**
 * The save state of the note page, case by case: Save is drawn exactly while something is unsaved, and Back asks exactly then. Each test drives one way the
 * saved state can move (a save that fails or is refused, one that runs, a title written by something else, a version, a kept rewrite, the history read
 * again, a rotation) and checks both at the end. The list of notes the page is given is a state here, so a test can hand it the stored note after a save, as
 * the app does when it reads the history again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteSaveStateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private lateinit var repo: TranscriptRepository
    private lateinit var versions: NoteVersions
    private lateinit var note: TranscriptEntry
    private var closed = 0
    private var entries by mutableStateOf(emptyList<TranscriptEntry>())
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null

    /** Fails version writes on demand: a text edit keeps the old text as a version first, so this makes a save fail. */
    private class Switch(private val inner: HistoryCipher) : HistoryCipher {
        @Volatile var fail = false
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { check(!fail) { "disk full" }; return inner.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray) = inner.decrypt(bytes, aad)
    }
    private lateinit var versionCipher: Switch

    private class Rewriter : DictationCleaner {
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit) =
            DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
    }

    @Before fun setup() {
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        oldCleaner = PolishSample.cleanerFor
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        PolishFlows.choose(app, true, "or", "m")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        versionCipher = Switch(cipher)
        versions = NoteVersions(NoteVersionDatabase(app, "nss-v-${UUID.randomUUID()}.db"), versionCipher)
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nss-h-${UUID.randomUUID()}.db"), cipher), null, versions)
        note = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Plan")
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
        entries = listOf(note)
    }
    @After fun teardown() { oldCleaner?.let { PolishSample.cleanerFor = it } }

    private fun show() {
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, entries, note.id, {}, { closed++ }) } }
        ready()
    }
    private fun ready() {
        compose.waitUntilIdling { compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().isNotEmpty() }
        compose.awaitNotePageSettled()
    }
    private fun stored() = runBlocking { repo.entry("n") }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun saveDrawn() = exists("note-save")
    /** Waits for Save to be drawn: only the title effect (or an edit) moves it, so this cannot pass before the effect has run. */
    private fun waitSaveDrawn() = compose.waitUntilIdling { saveDrawn() }
    private fun waitSaveGone() = compose.waitUntilIdling { !saveDrawn() }
    private fun waitTitleShows(title: String) = compose.waitUntilIdling { runCatching { compose.onNodeWithTag("transcript-title").assertTextEquals(title) }.isSuccess }
    /** Saves a title typed now and waits until the store holds it and Save is gone. */
    private fun saveTitle(title: String) {
        typeTitle(title)
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.title == title.trim() && !saveDrawn() }
    }
    private fun back() = compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
    private fun typeText(text: String) = compose.onNodeWithTag("transcript-text").performTextReplacement(text)
    private fun typeTitle(title: String) = compose.onNodeWithTag("transcript-title").performTextReplacement(title)
    /** The app reads the history again after every write: it hands the page the stored note. */
    private fun readHistoryAgain() { entries = listOf(stored()!!); compose.waitForIdle() }

    /** Back asks, and Keep editing leaves the page as it was. */
    private fun assertBackAsks() {
        val before = closed
        back(); compose.waitUntilIdling { exists("unsaved-save") }
        assertEquals("Back closed the note over an unsaved edit", before, closed)
        compose.onNodeWithTag("unsaved-keep").performClick(); compose.waitUntilIdling { !exists("unsaved-save") }
    }
    /** Back closes at once, asking nothing. */
    private fun assertBackCloses() {
        val before = closed
        back(); compose.waitUntilIdling { closed == before + 1 }
        assertFalse("Back asked over a note with nothing unsaved", exists("unsaved-save"))
    }
    private fun holdVersionStore(): Pair<CountDownLatch, Thread> {
        val held = CountDownLatch(1); val release = CountDownLatch(1)
        val holder = Thread { synchronized(versions) { held.countDown(); release.await(30, TimeUnit.SECONDS) } }.apply { start() }
        assertTrue("the test could not hold the version store", held.await(10, TimeUnit.SECONDS))
        return release to holder
    }
    private fun saving() = compose.onAllNodes(hasTestTag("note-save") and hasText("Saving…")).fetchSemanticsNodes().isNotEmpty()

    // The saved title

    /**
     * The store writes the title trimmed. The list keeps showing the title from before the save until the app reads again, and the field must not be replaced by the
     * trimmed title when it does: the cursor may be in it, and a space typed at the end would vanish. Typing on shows it: the joined text keeps the space.
     */
    @Test fun `a title typed with a space at its end keeps it when the history is read again, and Save is gone`() {
        show()
        typeTitle("New title ")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.title == "New title" }
        waitSaveGone()
        readHistoryAgain()
        compose.onNodeWithTag("transcript-title").performTextInput("x")
        compose.onNodeWithTag("transcript-title").assertTextEquals("New title x")
        // The same title again, as it was saved: nothing is unsaved, after the read has surely been taken in.
        typeTitle("New title ")
        waitSaveGone()
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

    /** After the save and the read, typing on at the end of the title keeps the space the user typed (the field was not overwritten under the cursor). */
    @Test fun `typing on after the history is read again keeps the space between the words`() {
        show()
        typeTitle("New title ")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.title == "New title" && !saveDrawn() }
        readHistoryAgain()
        compose.onNodeWithTag("transcript-title").performTextInput("again")
        compose.onNodeWithTag("transcript-title").assertTextEquals("New title again")
        compose.onNodeWithTag("note-save").assertIsEnabled()
    }

    // A save that fails, is refused, or runs

    @Test fun `a save that fails keeps Save drawn and enabled, says nothing was saved, and Back asks`() {
        show()
        typeText("Hello there.")
        versionCipher.fail = true
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { !saving() && compose.onAllNodesWithText(app.getString(R.string.note_saved)).fetchSemanticsNodes().isEmpty() && messageShown() }
        assertEquals("a failed save wrote the note", "um hello there", stored()?.text)
        compose.onNodeWithTag("note-save").assertIsEnabled()
        compose.onNodeWithTag("note-save").assertTextContains("Save changes")
        compose.onAllNodesWithText(app.getString(R.string.note_saved)).assertCountEquals(0)
        assertBackAsks()
        // The problem goes away: the same edit saves, and then nothing is unsaved.
        versionCipher.fail = false
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." && !saveDrawn() }
        assertBackCloses()
    }
    private fun messageShown() = compose.onAllNodesWithText(app.getString(R.string.note_save_failed), substring = true).fetchSemanticsNodes().isNotEmpty() ||
        compose.onAllNodesWithText(userText(app, VersionKeepException.MESSAGE), substring = true).fetchSemanticsNodes().isNotEmpty()

    /** The history gives nothing back when the note is gone (cleared or deleted while the page was open): that is a refused save, not a saved one. */
    @Test fun `a save the history refuses because the note is gone is not counted as saved`() {
        show()
        typeText("Hello there.")
        runBlocking { repo.delete("n") }
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { messageShown() }
        compose.onAllNodesWithText(app.getString(R.string.note_saved)).assertCountEquals(0)
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    @Test fun `Save and close from the Back question does not close over a refused save`() {
        show()
        typeText("Hello there.")
        runBlocking { repo.delete("n") }
        back(); compose.waitUntilIdling { exists("unsaved-save") }
        compose.onNodeWithTag("unsaved-save").performClick()
        compose.waitUntilIdling { messageShown() }
        assertEquals("the note closed although nothing was written", 0, closed)
        assertTrue(saveDrawn())
    }

    @Test fun `while a save runs the text cannot be edited, the title can, and a second tap on Save or on Save and close reaches nothing`() {
        show()
        typeText("Hello there.")
        compose.awaitNotePageSettled()
        val (release, holder) = holdVersionStore()
        try {
            compose.tapSaveOnNotePage()
            compose.waitUntilIdling { saving() }
            compose.onNodeWithTag("transcript-text").assertIsNotEnabled()
            compose.onNodeWithTag("transcript-title").assertIsEnabled()
            compose.onNodeWithTag("note-save").assertIsNotEnabled()
            // Back still asks while the save runs (the text is not saved yet), and its Save and close is off too.
            back(); compose.waitUntilIdling { exists("unsaved-save") }
            compose.onNodeWithTag("unsaved-save").assertIsNotEnabled()
            assertEquals(0, closed)
            compose.onNodeWithTag("unsaved-keep").performClick(); compose.waitUntilIdling { !exists("unsaved-save") }
        } finally { release.countDown(); holder.join(10_000) }
        compose.waitUntilIdling { stored()?.text == "Hello there." && !saveDrawn() }
        compose.onNodeWithTag("transcript-text").assertIsEnabled()
        val edits = runBlocking { repo.versionsOf("n") }.count { it.kind == VersionKind.EDIT }
        assertEquals("one Save is one edit version", 1, edits)
        assertBackCloses()
    }

    // A title written by something other than typing

    @Test fun `a title written by Use this title while the text is unsaved leaves Save drawn and Back asking`() {
        val saved = TitleSuggester.serviceFor
        try {
            TitleSuggester.serviceFor = { TitleService { _, _, _ -> "Rent and repairs " } }
            val p = ProviderProfile("cleanup", "Cleanup", "text", "chat", "https://cleanup.local/v1", "model", allowNoKey = true)
            app.saveConnection(p, ""); PolishFlows.choose(app, true, p.id, p.model)
            show()
            compose.waitUntilIdling { runCatching { compose.onNodeWithTag("suggest-title").assertIsEnabled() }.isSuccess }
            // A typed title, so the suggestion comes as a chip; the text is edited and not saved.
            runBlocking { repo.setTypedTitle("n", "My own") }
            readHistoryAgain()
            compose.waitUntilIdling { runCatching { compose.onNodeWithTag("transcript-title").assertTextEquals("My own") }.isSuccess }
            compose.onNodeWithTag("suggest-title").performScrollTo().performClick()
            compose.waitUntilIdling { exists("title-chip") }
            // The suggestion needs a saved text, so the edit is typed while its chip waits.
            typeText("um hello there, edited")
            compose.onNodeWithTag("title-chip").performScrollTo().performClick()
            compose.waitUntilIdling { stored()?.title == "Rent and repairs" && !exists("title-chip") }
            compose.onNodeWithTag("transcript-title").assertTextEquals("Rent and repairs")
            assertTrue("the text is still unsaved, so Save must stay", saveDrawn())
            assertBackAsks()
        } finally { TitleSuggester.serviceFor = saved }
    }

    // A version, a kept rewrite

    private fun noteWithAnOlderVersion(): String {
        runBlocking { repo.update("n", "Hello there, second words.", "Plan", false) }
        val older = runBlocking { repo.versionsOf("n") }.first { it.text == "um hello there" }
        note = stored()!!; entries = listOf(note)
        return older.id
    }
    private fun useOlderVersion(id: String) {
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { exists("menu-versions") }
        compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { exists("use-$id") }
        compose.onNodeWithTag("use-$id").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText("Now using", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun `Use this version shows the version as saved, so Save is not drawn and Back closes`() {
        val id = noteWithAnOlderVersion()
        show()
        useOlderVersion(id)
        compose.onNodeWithTag("transcript-text").assertTextEquals("um hello there")
        compose.waitUntilIdling { !saveDrawn() }
        assertBackCloses()
    }

    @Test fun `Use this version leaves a title typed before it unsaved, so Save is drawn and Back asks`() {
        val id = noteWithAnOlderVersion()
        show()
        typeTitle("Typed before")
        useOlderVersion(id)
        compose.onNodeWithTag("transcript-text").assertTextEquals("um hello there")
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed before")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    private fun keepALightRewrite() {
        PolishSample.cleanerFor = { Rewriter() }
        compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { exists("note-tools-sheet") }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitUntilIdling { compose.onAllNodes(hasTestTag("tidy-light") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-light").performClick()
        compose.waitUntilIdling { exists("tidy-keep") }
        compose.onNodeWithTag("tidy-keep").performClick()
        compose.waitUntilIdling { stored()?.text == "Hello there." }
        compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitUntilIdling { !exists("note-tools-sheet") }
        compose.waitUntilIdling { runCatching { compose.onNodeWithTag("transcript-text").assertTextEquals("Hello there.") }.isSuccess }
    }

    @Test fun `a rewrite kept from Tools is saved, so Save is not drawn and Back closes`() {
        show()
        keepALightRewrite()
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

    @Test fun `a rewrite kept from Tools leaves a title typed before it unsaved, so Save is drawn and Back asks`() {
        show()
        typeTitle("Typed before")
        keepALightRewrite()
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed before")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    // The history read again, and a rotation

    /**
     * A list read before the page's newest title save arrives after it. The page cannot tell it from a title written elsewhere, so it does what it does for any
     * title that arrives over a typed field: it leaves the field alone, and because the list does not show the title the field holds, it asks (Save is drawn, Back
     * asks) until the next read brings the stored title. Deliberate: it asks rather than guesses, and nothing is lost either way.
     */
    @Test fun `a list read before the newest title save arrives later and does not replace the field`() {
        show()
        saveTitle("Title A")
        val stale = listOf(stored()!!)
        saveTitle("Title B")
        entries = stale
        waitSaveDrawn()
        compose.onNodeWithTag("transcript-title").assertTextEquals("Title B")
        assertBackAsks()
        // Typing on lands after what was typed, not after the older title.
        compose.onNodeWithTag("transcript-title").performTextInput(" more")
        compose.onNodeWithTag("transcript-title").assertTextEquals("Title B more")
    }

    /** The other half: the next read brings the stored title, and Save goes again with the field as it was. */
    @Test fun `after a list read before the newest title save the next read brings the stored title and Save goes`() {
        show()
        saveTitle("Title A")
        val stale = listOf(stored()!!)
        saveTitle("Title B")
        entries = stale
        waitSaveDrawn()
        readHistoryAgain()
        waitSaveGone()
        compose.onNodeWithTag("transcript-title").assertTextEquals("Title B")
        assertBackCloses()
    }

    /** A title written elsewhere after this page's save, shown before the list ever showed the page's own title: the field holds a title the store does not, so Save is drawn and Back asks. */
    @Test fun `a title written elsewhere after a title save is shown by the next read, and the typed title stays unsaved`() {
        show()
        saveTitle("Typed")
        runBlocking { assertTrue(repo.setTypedTitle("n", "Written elsewhere")) }
        readHistoryAgain()
        waitSaveDrawn()
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed")
        assertBackAsks()
    }

    /** The list has not shown the saved title yet: typing the previous title back is an edit, not a return to the saved state. */
    @Test fun `after a title save the list has not shown yet, typing the previous title back is unsaved`() {
        show()
        saveTitle("Typed")
        typeTitle("Plan")
        waitSaveDrawn()
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    /**
     * The list catches up with the page's own save after the user typed the previous title back: the field equals the title the list showed before, but it
     * differs from what the page wrote, so the list's title must not replace it. Typing on shows it: a replaced field would read "TypeXd" instead of "PlanX".
     */
    @Test fun `a list that brings the page's own saved title does not replace the previous title typed back`() {
        show()
        saveTitle("Typed")
        typeTitle("Plan")
        waitSaveDrawn()
        readHistoryAgain()
        compose.onNodeWithTag("transcript-title").performTextInput("X")
        compose.onNodeWithTag("transcript-title").assertTextEquals("PlanX")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    /**
     * The list moves to another title while a save runs: the page cannot tell which of the two titles the store holds, so the save does not count its own.
     * The untouched field took the list's title while the save wrote the title from before. Until the next read the field shows the list's title and counts as
     * saved while the store holds the other one; no typed title is involved. The read that follows every write brings the stored title back to the field.
     * The guard matters because, if the save counted its own title, the field would differ from it, the next read would leave the field alone, and Save would
     * stay drawn over a title nobody typed.
     */
    @Test fun `a list that moves while a save runs is put right by the next read, and the save does not count its own title`() {
        show()
        typeText("Hello there.")
        compose.awaitNotePageSettled()
        val (release, holder) = holdVersionStore()
        try {
            compose.tapSaveOnNotePage()
            compose.waitUntilIdling { saving() }
            // Not read from the store: the running save holds the history's lock, and a read would wait for it.
            entries = listOf(note.copy(title = "Elsewhere"))
            // The title effect has run once the untouched field shows the new title; only then is the save let go.
            waitTitleShows("Elsewhere")
        } finally { release.countDown(); holder.join(10_000) }
        compose.waitUntilIdling { stored()?.text == "Hello there." && !saving() }
        // The store holds the title the save took, which is the one the user saw when they tapped Save.
        assertEquals("Plan", stored()?.title)
        readHistoryAgain()
        waitTitleShows("Plan")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

    /** A save of the text alone sets the unchanged title as its own; a title from outside afterwards still fills the field the user never typed in. */
    @Test fun `after a save of the text alone a title from outside still fills the untouched field`() {
        show()
        typeText("Hello there.")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." && !saveDrawn() }
        runBlocking { assertTrue(repo.setTypedTitle("n", "Written elsewhere")) }
        readHistoryAgain()
        waitTitleShows("Written elsewhere")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

    @Test fun `a read of the history that brings the note's own title changes nothing, and an unsaved edit stays unsaved`() {
        show()
        typeTitle("Typed, not saved")
        typeText("um hello there!")
        // The app read the history again (another note changed): this note arrives as it was stored.
        readHistoryAgain()
        compose.onNodeWithTag("transcript-title").performTextInput(" more")
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed, not saved more")
        compose.onNodeWithTag("transcript-text").assertTextEquals("um hello there!")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    /** A title that arrives from outside while the field was never typed in fills the field, and nothing is unsaved. */
    @Test fun `a title that arrives from outside fills an untouched field and leaves nothing unsaved`() {
        show()
        runBlocking { repo.setTypedTitle("n", "Written elsewhere") }
        readHistoryAgain()
        waitTitleShows("Written elsewhere")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

    /** A title that arrives from outside while the field holds a typed edit leaves the field alone (the cursor may be in it) and the edit stays unsaved. */
    @Test fun `a title that arrives from outside never overwrites a typed edit`() {
        show()
        typeTitle("Typed, not saved")
        runBlocking { repo.setTypedTitle("n", "Written elsewhere") }
        readHistoryAgain()
        // Typing on shows whether the field was replaced: the joined text keeps what was typed.
        compose.onNodeWithTag("transcript-title").performTextInput(" more")
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed, not saved more")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    @Test fun `a rotation keeps unsaved edits, Save drawn and Back asking`() {
        val tester = StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { NotePage(app, repo, entries, note.id, {}, { closed++ }) } }
        ready()
        typeText("Hello there.")
        typeTitle("Typed title")
        compose.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        ready()
        compose.onNodeWithTag("transcript-text").assertTextEquals("Hello there.")
        compose.onNodeWithTag("transcript-title").assertTextEquals("Typed title")
        compose.onNodeWithTag("note-save").assertIsEnabled()
        assertBackAsks()
    }

    @Test fun `a rotation after a save and a read of the history leaves nothing unsaved`() {
        val tester = StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { NotePage(app, repo, entries, note.id, {}, { closed++ }) } }
        ready()
        typeText("Hello there.")
        typeTitle("New title ")
        compose.tapSaveOnNotePage()
        compose.waitUntilIdling { stored()?.text == "Hello there." && !saveDrawn() }
        readHistoryAgain()
        tester.emulateSavedInstanceStateRestore()
        ready()
        compose.onNodeWithTag("transcript-text").assertTextEquals("Hello there.")
        compose.onAllNodesWithTag("note-save").assertCountEquals(0)
        assertBackCloses()
    }

}
