package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import javax.crypto.KeyGenerator

/** The language tabs above the note text, on the real note screen. The writing call is a seam; nothing here uses a network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PolishedInTabsScreenTest {
    // The v2 rule runs the screen's coroutines on a StandardTestDispatcher: they resume on the test thread when it idles. The older rule used an
    // UnconfinedTestDispatcher, which resumed a recomposition on whichever thread finished the work (here the IO thread of a repository save), so
    // a frame was measured on that thread while the test thread was laying out too ("DepthSortedSet.add called on an unattached node"), now and then, under load.
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val prefs get() = app.appPrefs()
    private val oldCall = RewriteRun.polishedCall
    private val source = "Treffen um 11 Uhr am Freitag."
    private var calls = 0
    /** When set, a run stays "still running" until the test completes it (a cancel needs no release). No delay, so no clock decides what the screen shows. */
    private var hold: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    private var answer = "Meeting at 11 on Friday."
    private lateinit var repo: TranscriptRepository
    private lateinit var versionStore: NoteVersions
    private lateinit var reads: GatedCipher
    private lateinit var note: TranscriptEntry

    @Before fun setup() {
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        // A person who used the language tabs before the row became on demand has English saved under the stored key, which is read as before.
        // The tests of the fresh start clear it (see `withNoLanguageSaved`).
        prefs.edit().putString("polished_in_tabs", "en").commit()
        app.saveConnection(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), "")
        app.activateText(ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true), true)
        gate(true)
        RewriteRun.polishedCall = { _, text, code, _, _ ->
            calls++; assertEquals("the run reads the original words", source, text); assertEquals("en", code)
            hold?.await()
            answer
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = GatedCipher(AesHistoryCipher { key }).also { reads = it }
        versionStore = NoteVersions(NoteVersionDatabase(app, "pv-${UUID.randomUUID()}.db"), cipher)
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "pt-${UUID.randomUUID()}.db"), cipher), null, versionStore)
        note = TranscriptEntry(id = "n", text = source, original = source, title = "Mine", reportedLanguage = "de", createdAt = anHourAgo())
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }
    @After fun teardown() { reads.open(); hold?.complete(Unit); RewriteRun.polishedCall = oldCall }

    /**
     * Holds every read of the history once armed, on any thread but the test's, so a test decides when the tab row's re-read of the note lands. [holdReadsAfterWrites]
     * arms it on the writer's own thread as the last expected write moves the change counter, so no read that could see that write gets through first.
     */
    private class GatedCipher(private val real: HistoryCipher) : HistoryCipher {
        private val test = Thread.currentThread()
        @Volatile private var gate: java.util.concurrent.CountDownLatch? = null
        /** Fails every write, and every read off the test thread. */
        @Volatile var failWrites = false
        @Volatile var failReads = false
        override fun encrypt(bytes: ByteArray, aad: ByteArray): ByteArray { check(!failWrites) { "disk full" }; return real.encrypt(bytes, aad) }
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            if (Thread.currentThread() !== test) { gate?.await(WAIT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS); check(!failReads) { "unreadable" } }
            return real.decrypt(bytes, aad)
        }
        fun close() { gate = java.util.concurrent.CountDownLatch(1) }
        fun open() { gate?.countDown(); gate = null }
    }
    private fun holdReadsAfterWrites(count: Int) = afterWrites(count) { reads.close() }
    private fun afterWrites(count: Int, then: () -> Unit): kotlinx.coroutines.Job {
        val last = repo.changes.value + count
        return kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            repo.changes.first { it >= last }
            then()
        }
    }

    private fun gate(allowed: Boolean) {
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")))); assertTrue(SpeechFlows.setCloudAllowed(app, allowed))
    }
    private fun open(dark: Boolean = false, fontScale: Float = 1f) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                val d = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density, fontScale)) {
                    NotePage(app, repo, listOf(note), note.id, {}, {})
                }
            }
        }
        compose.waitForIdle()
        // The writing route is read off the main thread. The rule above starts the page with nothing remembered, so it holds the title row's room from the
        // first frame and the tab row stays put when the read lands (see notePageSettled); wait for the page before any tap.
        compose.awaitNotePageSettled()
        awaitLanguageRow()
    }
    /**
     * A note that shows a language version draws where it was sent under the tab row only when that read lands, which moves the text and Save down. A tap
     * worked out before then comes down where Save no longer is, so every tap waits for the page's loads first.
     */
    private fun awaitLanguageRow() = compose.awaitBackgroundWorkDone()
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun text(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    /** Tapping a tab with no version opens the panel; the panel's button is what runs. */
    private fun openPanel() { tap("tab-lang-en"); idle { exists("polish-offer") && !exists("polish-offer-checking") } }
    private fun withNoLanguageSaved() { prefs.edit().remove("polished_in_tabs").commit() }
    /** The Tools sheet waits out the double tap timeout before it takes a touch. */
    private fun openTools() {
        idle { enabled("dock-tools") }; compose.onNodeWithTag("dock-tools").performClick()
        idle { exists("note-tools-sheet") }; compose.mainClock.advanceTimeBy(1_000)
    }
    /** The one way in on a fresh note: the Tools sheet's row opens the language list, and a pick goes to the tab row. */
    private fun pickFromTools(code: String) {
        openTools(); compose.onNodeWithTag("tools-polish-language").performClick()
        idle { exists("polish-sheet") }; compose.onNodeWithTag("polish-lang-$code").performClick()
    }
    private fun runFromPanel() { openPanel(); tap("polish-offer-run") }
    private fun shown() = compose.onNodeWithTag("transcript-text").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun status() = compose.onAllNodesWithTag("polish-status").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    /**
     * Whether the node is on screen and not disabled. The screen turns controls off while a change is running and while the writing route is read
     * again (it is read again after every save), so a tap or an edit must wait for this, never assume it: a click on a disabled control is silently dropped.
     */
    private fun enabled(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
    private fun tap(tag: String) { idle { enabled(tag) }; compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun typeInEditor(value: String) { idle { enabled("transcript-text") }; compose.onNodeWithTag("transcript-text").performTextReplacement(value) }
    /** A change has fully landed: no run in progress, the editor is usable, and with [again] a version is shown and Polish again is ready. */
    private fun settled(again: Boolean = false) = idle { !exists("polish-progress") && enabled("transcript-text") && (!again || enabled("polish-again")) }
    private fun idle(condition: () -> Boolean) = compose.waitUntilIdling(condition = condition)
    private fun versions() = runBlocking { repo.versionsOf(note.id) }
    private fun savedText() = runBlocking { repo.entry(note.id)!!.text }
    private fun generateEnglish() { runFromPanel(); idle { shown() == answer }; idle { selected("tab-lang-en") }; settled(again = true) }
    private fun selected(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) == true

    @Test fun `the tab row sits directly above the note text on one line and the rest of the page keeps its order`() {
        open()
        val title = compose.onNodeWithTag("transcript-title").fetchSemanticsNode().boundsInRoot
        val tabs = compose.onNodeWithTag("polish-tabs").fetchSemanticsNode().boundsInRoot
        val text = compose.onNodeWithTag("transcript-text").fetchSemanticsNode().boundsInRoot
        val below = compose.onNodeWithTag("note-meta").fetchSemanticsNode().boundsInRoot
        assertTrue("below the title", title.bottom <= tabs.top); assertTrue("above the text", tabs.bottom <= text.top + 1); assertTrue(text.bottom <= below.top)
        assertTrue("one compact line", tabs.height <= 56f * 3f)
        val tops = listOf("tab-original", "tab-lang-en").map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals("all tabs share one line", 1, tops.toSet().size)
        compose.onNodeWithTag("tab-original").assertIsSelected(); compose.onNodeWithTag("tab-lang-en").assertTextContains("English ✦")
        assertFalse("the plus tab moved to the Tools sheet", exists("tab-add"))
        assertEquals(source, shown())
    }
    @Test fun `a person who never picked a language sees no tab row and the text sits right under the title group`() {
        withNoLanguageSaved()
        open()
        assertFalse(exists("polish-tabs")); assertFalse(exists("tab-original")); assertFalse(exists("tab-lang-en")); assertFalse(exists("tab-add"))
        assertEquals(source, shown()); assertEquals(0, calls)
    }
    @Test fun `opening a note sends nothing, with a saved language and without`() {
        open()
        compose.waitForIdle(); idle { exists("polish-tabs") }
        assertEquals(0, calls); assertTrue(versions().isEmpty())
        compose.activityRule.scenario.recreate()
        withNoLanguageSaved()
        open()
        assertEquals(0, calls); assertTrue(versions().isEmpty()); assertEquals(source, savedText())
    }
    @Test fun `a language saved before the row became on demand still shows its row, in the stored order`() {
        prefs.edit().putString("polished_in_tabs", "hi,en").commit()
        assertEquals(listOf("hi", "en"), PolishedIn.tabs(prefs))
        open()
        assertTrue(exists("polish-tabs")); assertTrue(exists("tab-lang-hi")); assertTrue(exists("tab-lang-en"))
        assertEquals(0, calls)
    }
    @Test fun `an empty stored value and a missing one both mean no tabs, and a fresh pref file holds none`() {
        withNoLanguageSaved(); assertEquals(emptyList<String>(), PolishedIn.tabs(prefs))
        prefs.edit().putString("polished_in_tabs", "").commit(); assertEquals(emptyList<String>(), PolishedIn.tabs(prefs))
        prefs.edit().putString("polished_in_tabs", "zz,en").commit(); assertEquals("an unknown code is dropped as before", listOf("en"), PolishedIn.tabs(prefs))
    }
    @Test fun `the Tools row opens the language list, a pick saves the tab and opens the panel, and nothing is sent`() {
        withNoLanguageSaved()
        open()
        pickFromTools("en")
        idle { exists("polish-tabs") && exists("tab-lang-en") }
        idle { exists("polish-offer") && !exists("polish-offer-checking") }
        assertEquals(listOf("en"), PolishedIn.tabs(prefs))
        assertEquals("No English version yet.", text("polish-offer-title"))
        compose.onNodeWithTag("tab-lang-en").assertIsSelected()
        compose.waitForIdle()
        assertEquals("picking only saves the tab and opens the panel", 0, calls); assertTrue(versions().isEmpty()); assertEquals(source, savedText())
        // The panel's own button is what sends, and the result is the same one a tab gives.
        tap("polish-offer-run"); idle { shown() == answer }; idle { selected("tab-lang-en") }
        assertEquals(1, calls); assertEquals("polished_in_en", versions().last().style)
    }
    @Test fun `picking a language and dismissing the list changes nothing`() {
        withNoLanguageSaved()
        open()
        openTools(); compose.onNodeWithTag("tools-polish-language").performClick(); idle { exists("polish-sheet") }
        compose.onNodeWithTag("polish-sheet").performTouchInput { swipeDown() }
        idle { !exists("polish-sheet") }
        assertFalse(exists("polish-tabs")); assertEquals(emptyList<String>(), PolishedIn.tabs(prefs)); assertEquals(0, calls)
    }
    @Test fun `with phone and my server only on, the Tools route gives the same refusal and sends nothing`() {
        gate(false)
        withNoLanguageSaved()
        open()
        pickFromTools("en")
        idle { exists("polish-offer-refused") }
        assertTrue(text("polish-offer-refused"), text("polish-offer-refused").startsWith("Cloud writing is off"))
        assertFalse("a refusal has no button", exists("polish-offer-run"))
        assertEquals(0, calls); assertEquals(source, shown()); assertTrue(versions().isEmpty())
    }
    @Test fun `the Tools row is there on every note and is off while a change runs`() {
        hold = kotlinx.coroutines.CompletableDeferred()
        withNoLanguageSaved()
        open()
        openTools()
        compose.onNodeWithTag("tools-polish-language").assertExists().assertIsEnabled()
        compose.onNodeWithTag("note-tools-sheet").performTouchInput { swipeDown() }
        idle { !exists("note-tools-sheet") }
        // A run needs a tab first.
        pickFromTools("en"); idle { exists("polish-offer-run") }; tap("polish-offer-run")
        idle { exists("polish-cancel") }
        openTools()
        compose.onNodeWithTag("tools-polish-language").assertIsNotEnabled().assert(hasNoClickAction())
        compose.onNodeWithTag("tools-polish-language").performClick(); compose.waitForIdle()
        assertFalse("a disabled row opens nothing", exists("polish-sheet"))
    }
    @Test fun `a note that shows a language version has its row on the first frame when no tab is saved, and nothing moves or is saved`() {
        runBlocking { repo.keepRewrite("n", answer, PolishedIn.styleId("en"), "m", NoteLabels.hash(source), NoteLabels.hash(source), prefs.getLong("history_epoch", 0)) }
        val polished = runBlocking { repo.entry("n")!! }
        withNoLanguageSaved()
        // No frame is advanced after the first composition, so nothing the page loads later (the versions, the writing route) has landed yet.
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme { NotePage(app, repo, listOf(polished), polished.id, {}, {}) } }
        assertTrue("the row is drawn on the first frame", exists("polish-tabs") && exists("tab-lang-en"))
        val title = compose.onNodeWithTag("transcript-title").fetchSemanticsNode().boundsInRoot
        val first = compose.onNodeWithTag("polish-tabs").fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = true
        compose.awaitNotePageSettled()
        idle { exists("polish-tabs") && exists("tab-lang-en") }
        compose.onNodeWithTag("tab-lang-en").assertIsSelected(); assertEquals(0, calls)
        // The line under the row that names where Polish again sends the note arrives when the writing route is read, as it always did; the row itself stays.
        val settled = compose.onNodeWithTag("polish-tabs").fetchSemanticsNode().boundsInRoot
        assertEquals("opening the note did not move the row", first, settled)
        assertEquals("nothing moved above the row", title.bottom, compose.onNodeWithTag("transcript-title").fetchSemanticsNode().boundsInRoot.bottom, 0.5f)
        assertEquals("the page never saved a tab it did not need", emptyList<String>(), PolishedIn.tabs(prefs))
    }
    @Test fun `a note on its original has no row on the first frame or after the page settles when no tab is saved`() {
        withNoLanguageSaved()
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme { NotePage(app, repo, listOf(note), note.id, {}, {}) } }
        assertFalse(exists("polish-tabs"))
        val first = compose.onNodeWithTag("transcript-text").fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = true
        compose.awaitNotePageSettled()
        assertFalse(exists("polish-tabs"))
        assertEquals(first, compose.onNodeWithTag("transcript-text").fetchSemanticsNode().boundsInRoot.top, 0.5f)
    }
    @Test fun `a long press on a tab closes its panel, and on the last tab it takes the row away`() {
        prefs.edit().putString("polished_in_tabs", "hi,en").commit()
        open()
        openPanel()
        compose.onNodeWithTag("tab-lang-en").performScrollTo().performTouchInput { longClick() }
        idle { !exists("tab-lang-en") }
        assertFalse("the panel of a removed tab does not stay", exists("polish-offer")); assertTrue("the other tab keeps the row", exists("polish-tabs"))
        assertEquals(listOf("hi"), PolishedIn.tabs(prefs))
        compose.onNodeWithTag("tab-lang-hi").performScrollTo().performTouchInput { longClick() }
        idle { !exists("polish-tabs") }
        assertEquals(emptyList<String>(), PolishedIn.tabs(prefs)); assertEquals(0, calls)
    }
    @Test fun `the first tap makes the version, the second is instant from the cache, Original returns and Polish again makes a new one`() {
        open()
        generateEnglish()
        assertEquals(1, calls); assertEquals(answer, savedText())
        val v1 = versions()
        assertEquals(listOf(VersionKind.TRANSCRIPTION, VersionKind.REWRITE), v1.map { it.kind })
        assertEquals("polished_in_en", v1.last().style); assertEquals(true, v1.first().baseline); assertEquals(source, v1.first().text)
        compose.onNodeWithTag("tab-lang-en").assertIsSelected()
        // Original
        tap("tab-original"); idle { shown() == source }; idle { selected("tab-original") }
        assertEquals(source, savedText())
        // Cached: no second call, no new version
        tap("tab-lang-en"); idle { shown() == answer }; idle { selected("tab-lang-en") }; settled(again = true)
        assertEquals("instant from the cache", 1, calls); assertEquals(2, versions().size)
        // Polish again
        answer = "The meeting is at 11 on Friday."
        tap("polish-again"); idle { shown() == answer }; idle { versions().size == 3 }
        assertEquals(2, calls); assertEquals(3, versions().size); assertEquals("polished_in_en", versions().last().style)
        assertEquals(source, versions().first { it.baseline }.text)
        // The third version is saved before the screen has finished the run. The row unlocks only after it has read that version back.
        settled(again = true)
        compose.onNodeWithTag("tab-lang-en").assertIsSelected()
        tap("tab-original"); idle { shown() == source }
    }
    @Test fun `a tap right after Polish again shows its text never meets the old saved note`() {
        open()
        generateEnglish()
        answer = "The meeting is at 11 on Friday."
        // Polish again writes twice: back to the original, then the new version.
        val armed = holdReadsAfterWrites(2)
        tap("polish-again"); idle { shown() == answer }
        compose.waitForIdle()
        compose.onNodeWithTag("tab-original").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
        assertFalse("the tabs wait until the row has read the new version", enabled("tab-original"))
        assertTrue("the run is not over until then", exists("polish-progress"))
        reads.open(); armed.cancel()
        settled(again = true)
        compose.onNodeWithTag("tab-lang-en").assertIsSelected()
        tap("tab-original"); idle { shown() == source }
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
    }
    @Test fun `the tabs stay locked after a switch until the row has read it`() {
        open()
        generateEnglish()
        val armed = holdReadsAfterWrites(1)
        tap("tab-original"); idle { shown() == source }
        compose.waitForIdle()
        assertFalse("a tab tapped now would act on the version shown before the switch", enabled("tab-lang-en"))
        assertFalse("the switch is not over until then", enabled("transcript-text"))
        reads.open(); armed.cancel()
        idle { enabled("tab-lang-en") && selected("tab-original") }
    }
    @Test fun `a tab tapped right after Save waits for the saved note`() {
        open()
        generateEnglish()
        typeInEditor("$answer Typed.")
        val armed = holdReadsAfterWrites(1)
        tap("note-save"); idle { enabled("transcript-text") && !exists("note-save") }
        assertFalse("the row still holds the note from before the save", enabled("tab-original"))
        compose.onNodeWithTag("tab-original").performScrollTo().performClick(); compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
        assertEquals("$answer Typed.", shown())
        // The route line says the plans are read again, so only the row's own read can be what holds Polish again back.
        idle { exists("polish-line") }
        assertFalse("Polish again would send the words from before the save", enabled("polish-again"))
        reads.open(); armed.cancel()
        idle { enabled("tab-original") }
        assertEquals("the ignored tap stays ignored", "$answer Typed.", shown())
    }
    @Test fun `the panel's button right after Save waits for the saved note`() {
        open()
        openPanel()
        typeInEditor("$source Typed.")
        val armed = holdReadsAfterWrites(1)
        tap("note-save"); idle { enabled("transcript-text") && !exists("note-save") }
        idle { exists("polish-offer-run") && exists("polish-line") }
        assertFalse("the row still holds the note from before the save", enabled("polish-offer-run"))
        reads.open(); armed.cancel()
        idle { enabled("polish-offer-run") }
        assertEquals(0, calls)
    }
    @Test fun `a save while the Send line waits drops the question`() {
        keptOffCloud()
        open()
        runFromPanel(); tap("shared-send-yes"); idle { shown() == answer }; settled(again = true)
        tap("polish-again"); idle { exists("shared-send-yes") }
        typeInEditor("$answer Typed.")
        tap("note-save"); idle { savedText() == "$answer Typed." && !exists("note-save") }
        idle { !exists("shared-send-yes") }
        assertEquals(1, calls); assertEquals("$answer Typed.", shown())
    }
    @Test fun `a version switched somewhere else is not taken for unsaved typing`() {
        open()
        generateEnglish()
        val baseline = versions().first { it.baseline }.id
        runBlocking { repo.useVersion(note.id, baseline) }
        idle { selected("tab-original") && enabled("tab-lang-en") }
        // Nothing is typed, so the editor follows the note even though this list never changes.
        idle { shown() == source }
        tap("tab-lang-en"); compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
        idle { savedText() == answer && selected("tab-lang-en") && shown() == answer }
    }
    @Test fun `a read that fails leaves the tabs on, and the next change reads again`() {
        open()
        generateEnglish()
        val armed = afterWrites(1) { reads.failReads = true }
        tap("tab-original"); idle { shown() == source }
        idle { enabled("tab-lang-en") }
        reads.failReads = false; armed.cancel()
        runBlocking { repo.pin(note.id, true) }
        idle { selected("tab-original") && enabled("tab-lang-en") }
        tap("tab-lang-en"); idle { shown() == answer }
    }
    /** A note whose audio was kept off the cloud, so a send to a cloud connection asks first. */
    private fun keptOffCloud() {
        note = TranscriptEntry(id = "s", text = source, original = source, title = "Shared", reportedLanguage = "de", source = TranscriptSource.SHARED_LOCAL)
        runBlocking { assertTrue(repo.save(note, repo.policy())) }
    }
    @Test fun `text typed while the Send line waits is asked about before it is replaced`() {
        keptOffCloud()
        open()
        runFromPanel(); idle { exists("shared-send-yes") }
        typeInEditor("$source Typed later.")
        tap("shared-send-yes"); compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertExists()
        assertEquals("nothing is sent before the answer", 0, calls)
        compose.onNodeWithTag("polish-switch-keep").performClick(); compose.waitForIdle()
        assertEquals("$source Typed later.", shown()); assertTrue(versions().isEmpty())
    }
    @Test fun `text already agreed to be replaced is not asked about again at Send`() {
        keptOffCloud()
        open()
        typeInEditor("$source Typed first.")
        runFromPanel(); compose.onNodeWithTag("polish-switch-confirm").performClick()
        idle { exists("shared-send-yes") }
        tap("shared-send-yes"); compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
        idle { shown() == answer }; settled(again = true)
        assertEquals(1, calls)
    }
    /** The page as the app gives it after it read the history again, with an edit typed on the language version. */
    private fun openOnEnglishThenType(): androidx.compose.ui.test.junit4.StateRestorationTester {
        var entries by mutableStateOf(listOf(note))
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme { NotePage(app, repo, entries, note.id, {}, {}) } }
        compose.awaitNotePageSettled()
        generateEnglish()
        entries = listOf(runBlocking { repo.entry(note.id)!! })
        compose.waitForIdle()
        typeInEditor("$answer Typed.")
        return tester
    }
    private fun assertTabAsksAndKeeps() {
        tap("tab-original"); compose.waitForIdle()
        compose.onNodeWithText("Switch version?").assertExists()
        compose.onNodeWithTag("polish-switch-keep").performClick(); compose.waitForIdle()
        assertEquals("$answer Typed.", shown())
    }
    @Test fun `a tab tap after a rotation still asks about unsaved text`() {
        val tester = openOnEnglishThenType()
        compose.waitForIdle()
        tester.emulateSavedInstanceStateRestore()
        compose.awaitNotePageSettled()
        assertEquals("$answer Typed.", shown())
        assertTabAsksAndKeeps()
    }
    @Test fun `a tab tap after a failed save still asks about unsaved text`() {
        openOnEnglishThenType()
        reads.failWrites = true
        // The editor and Save are on before the tap too, so the wait is for the line only a refused save writes.
        tap("note-save"); idle { compose.onAllNodesWithText(userText(app, VersionKeepException.MESSAGE)).fetchSemanticsNodes().isNotEmpty() && enabled("note-save") }
        reads.failWrites = false
        assertEquals(answer, savedText())
        assertTabAsksAndKeeps()
    }
    @Test fun `after a saved edit the word count follows the text and the first tab stops calling it Original (W-022)`() {
        open()
        assertEquals("a fresh note says Original", "Original", text("tab-original"))
        assertTrue(metaLine().contains("6 words"))
        typeInEditor("$source Und noch drei Wörter.")
        tap("note-save"); idle { savedText().endsWith("Wörter.") }; settled()
        idle { metaLine().contains("10 words") }
        assertFalse("the old count is gone", metaLine().contains("6 words"))
        idle { text("tab-original") != "Original" }
        assertEquals("Your edit", text("tab-original"))
    }
    @Test fun `an edit on a language tab stays in that tab and the original stays the original`() {
        open()
        generateEnglish()
        val edited = "$answer Bring the slides."
        versionStore.moveBack(note.id, repo.policy().epoch)
        typeInEditor(edited)
        tap("note-save"); idle { savedText() == edited }; settled(again = true)
        idle { selected("tab-lang-en") }
        assertEquals("Original", text("tab-original"))
        tap("tab-original"); idle { shown() == source }; idle { selected("tab-original") }
        assertEquals(source, savedText())
        tap("tab-lang-en"); idle { shown() == edited }; idle { selected("tab-lang-en") }; settled(again = true)
        assertEquals("the edit cost no run", 1, calls)
        // The model's own version is still there, and a second save in this visit updates the edit and adds no row.
        val twice = "$edited Thanks."
        typeInEditor(twice)
        tap("note-save"); idle { savedText() == twice }; settled(again = true)
        assertEquals(listOf(source, answer, twice), versions().map { it.text })
        assertEquals(listOf("polished_in_en", "polished_in_en"), versions().drop(1).map { it.style })
        compose.onNodeWithTag("tab-lang-en").assertIsSelected()
    }
    /** An English version exists, and the note shows its original words. */
    private fun withEnglishKept(): NoteVersion = runBlocking {
        val now = repo.entry(note.id)!!
        repo.keepRewrite(note.id, answer, "polished_in_en", "m", NoteLabels.hash(now.text), NoteLabels.hash(now.original), repo.policy().epoch)!!
        val english = repo.versionsOf(note.id).single { it.style == "polished_in_en" }
        repo.useVersion(note.id, repo.versionsOf(note.id).first { it.baseline }.id)
        english
    }
    @Test fun `a word fixed on the Recorder while the note shows English is not filed as English`() = runBlocking {
        val english = withEnglishKept()
        repo.useVersion(note.id, english.id)
        val fixed = "Treffen um 12 Uhr am Freitag."
        assertTrue(repo.save(note.copy(text = fixed), repo.policy(), kind = VersionKind.EDIT, visit = "studio:n"))
        val last = versions().inUse(repo.entry(note.id)!!)
        assertEquals(VersionKind.EDIT, last.kind); assertNull(last.style); assertEquals(fixed, last.text)
        assertEquals(listOf(answer), versions().filter { it.style == "polished_in_en" }.map { it.text })
    }
    @Test fun `a matching hash alone does not file an edit under the language, when both texts are the same`() = runBlocking {
        val now = repo.entry(note.id)!!
        repo.keepRewrite(note.id, source, "polished_in_en", "m", NoteLabels.hash(now.text), NoteLabels.hash(now.original), repo.policy().epoch)!!
        val fixed = "Treffen um 12 Uhr am Freitag."
        assertNotNull(repo.update(note.id, fixed, note.title, false, "studio:n", NoteLabels.hash(source)))
        val inUse = versions().inUse(runBlocking { repo.entry(note.id)!! })
        assertEquals(VersionKind.EDIT, inUse.kind); assertNull(inUse.style)
        assertEquals(listOf(source), versions().filter { it.style == "polished_in_en" }.map { it.text })
    }
    @Test fun `a restored page with unsaved typing, after the note moved to English, saves no English version`() {
        val english = withEnglishKept()
        var entries by mutableStateOf(listOf(runBlocking { repo.entry(note.id)!! }))
        val tester = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        tester.setContent { BabbleFlowTheme(false) { NotePage(app, repo, entries, note.id, {}, {}) } }
        compose.awaitNotePageSettled()
        val typed = "$source Und die Folien."
        typeInEditor(typed)
        runBlocking { repo.useVersion(note.id, english.id); entries = listOf(repo.entry(note.id)!!) }
        tester.emulateSavedInstanceStateRestore()
        compose.awaitNotePageSettled()
        awaitLanguageRow()
        assertEquals(typed, shown())
        tap("note-save"); idle { savedText() == typed }
        assertEquals(VersionKind.EDIT, versions().inUse(runBlocking { repo.entry(note.id)!! }).kind)
        assertEquals(listOf(answer), versions().filter { it.style == "polished_in_en" }.map { it.text })
    }
    @Test fun `the Original label names the version kind once the note was changed`() {
        val baseline = NoteVersion("b", "n", VersionKind.TRANSCRIPTION, source, source, null, baseline = true, createdAt = 1)
        assertEquals("Original", originalTabLabel(app, baseline, listOf(baseline)))
        assertEquals("Original", originalTabLabel(app, null, emptyList()))
        val edit = baseline.copy(id = "e", kind = VersionKind.EDIT, text = "$source more", parent = "b", baseline = false, createdAt = 2)
        assertEquals("Your edit", originalTabLabel(app, edit, listOf(baseline, edit)))
    }
    private fun metaLine() = collect(compose.onRoot(useUnmergedTree = true).fetchSemanticsNode()).firstOrNull { Regex("\\d+ words?").containsMatchIn(it) && it.contains("·") }.orEmpty()
    @Test fun `an unsaved edit asks before switching and Keep editing changes nothing`() {
        open()
        typeInEditor("$source Edited.")
        openPanel()
        compose.onNodeWithText("Switch version?").assertDoesNotExist()
        tap("polish-offer-run")
        compose.onNodeWithText("Switch version?").assertExists()
        compose.onNodeWithTag("polish-switch-keep").performClick()
        compose.waitForIdle()
        assertEquals("$source Edited.", shown()); assertEquals(0, calls); assertTrue(versions().isEmpty())
        // Use this version: the editor is replaced by the made version
        tap("polish-offer-run"); compose.onNodeWithTag("polish-switch-confirm").performClick()
        idle { shown() == answer }; idle { selected("tab-lang-en") }; settled(again = true)
        assertEquals(1, calls)
        // On a language tab, an edit also asks before going back to Original
        typeInEditor("$answer Typed.")
        tap("tab-original"); compose.onNodeWithText("Switch version?").assertExists()
        compose.onNodeWithTag("polish-switch-keep").performClick(); compose.waitForIdle()
        assertEquals("$answer Typed.", shown())
    }
    @Test fun `where the note goes is shown before the button, and a moved route sends nothing`() {
        open()
        openPanel()
        compose.onNodeWithTag("polish-line").assertTextContains("Sends this note to OpenRouter (openrouter.ai)", substring = true)
        assertEquals(0, calls)
        // The route changes after the line was shown: the tap sends nothing and says where it goes now.
        app.saveConnection(ProviderProfile("or2", "Elsewhere", "text", "chat", "https://api.groq.com/openai/v1", "m", allowNoKey = true), "")
        app.activateText(ProviderProfile("or2", "Elsewhere", "text", "chat", "https://api.groq.com/openai/v1", "m", allowNoKey = true), true)
        tap("polish-offer-run")
        idle { status().startsWith("Where this goes changed") }
        assertEquals(0, calls); assertTrue(versions().isEmpty())
    }
    @Test fun `two taps in one frame send once`() {
        hold = kotlinx.coroutines.CompletableDeferred()
        open()
        openPanel()
        compose.onNodeWithTag("polish-offer-run").performScrollTo().performTouchInput { click(); click() }
        hold!!.complete(Unit)   // the run ends only now, after both taps, however long they took
        idle { shown() == answer }
        assertEquals(1, calls)
    }
    @Test fun `Cancel leaves a note on a language version exactly as it was`() {
        open()
        generateEnglish()
        val before = versions().map { it.id }; val active = runBlocking { repo.entry(note.id)!!.activeVersionId }
        hold = kotlinx.coroutines.CompletableDeferred(); answer = "A different version."
        tap("polish-again")
        idle { compose.onAllNodesWithTag("polish-cancel").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-cancel").performClick()
        idle { compose.onAllNodesWithTag("polish-cancel").fetchSemanticsNodes().isEmpty() }
        assertEquals(before, versions().map { it.id }); assertEquals(active, runBlocking { repo.entry(note.id)!!.activeVersionId })
        assertEquals("Meeting at 11 on Friday.", savedText())
    }
    @Test fun `phone and my server only refuses cloud and nothing is sent`() {
        gate(false)
        open()
        tap("tab-lang-en")
        idle { exists("polish-offer-refused") }
        assertTrue(text("polish-offer-refused"), text("polish-offer-refused").startsWith("Cloud writing is off"))
        assertFalse("a refusal has no button", exists("polish-offer-run"))
        assertEquals(0, calls); assertEquals(source, shown()); assertTrue(versions().isEmpty())
    }
    @Test fun `a note with no writing connection says to choose one`() {
        prefs.edit().clear().putBoolean("provider_profiles_migrated", true).putString("polished_in_tabs", "en").commit()
        open()
        tap("tab-lang-en")
        idle { exists("polish-offer-refused") }
        assertTrue(text("polish-offer-refused"), text("polish-offer-refused").contains("writing connection")); assertEquals(0, calls)
        assertFalse("a refusal has no button", exists("polish-offer-run"))
    }
    @Test fun `a refused result keeps the original and shows why`() {
        RewriteRun.polishedCall = { _, _, _, _, _ -> throw IllegalArgumentException(PolishedIn.NOT_IN_LANGUAGE) }
        open()
        runFromPanel()
        idle { status() == PolishedIn.NOT_IN_LANGUAGE }
        assertEquals(source, shown()); assertTrue(versions().isEmpty()); assertEquals(source, savedText())
    }
    @Test fun `progress shows in place and Cancel stops the run without a version`() {
        hold = kotlinx.coroutines.CompletableDeferred()
        open()
        runFromPanel()
        idle { compose.onAllNodesWithTag("polish-cancel").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-progress").assertExists(); compose.onNodeWithTag("tab-lang-en").assertIsNotEnabled()
        compose.onNodeWithTag("polish-cancel").performClick()
        idle { compose.onAllNodesWithTag("polish-cancel").fetchSemanticsNodes().isEmpty() }
        assertTrue(versions().isEmpty()); assertEquals(source, savedText()); assertEquals(source, shown())
        compose.onNodeWithTag("tab-lang-en").assertIsEnabled()
    }
    @Test fun `tapping a language tab with no version does not call the engine and shows the panel`() {
        open()
        tap("tab-lang-en")
        idle { exists("polish-offer") && !exists("polish-offer-checking") }
        compose.waitForIdle()
        assertEquals("tapping only views", 0, calls); assertTrue(versions().isEmpty()); assertEquals(source, shown()); assertEquals(source, savedText())
        assertEquals("No English version yet.", text("polish-offer-title"))
        assertTrue(text("polish-line"), text("polish-line").startsWith("Sends this note to OpenRouter (openrouter.ai)") && text("polish-line").endsWith("Their terms apply. May be charged."))
        assertEquals("Uses your writing connection: OpenRouter · m", text("polish-offer-uses"))
        compose.onNodeWithTag("polish-offer-change").assertTextContains("Change")
        compose.onNodeWithTag("polish-offer-run").assertTextContains("Polish and write in English").assertIsEnabled()
        compose.onNodeWithTag("tab-lang-en").assertIsSelected(); compose.onNodeWithTag("tab-original").assertIsNotSelected()
        // Going back to Original closes the panel and still sends nothing.
        tap("tab-original"); compose.waitForIdle()
        assertFalse(exists("polish-offer")); assertEquals(0, calls)
    }
    @Test fun `only the panel button runs it, and the result says which model and connection made it`() {
        open()
        openPanel()
        assertEquals(0, calls)
        tap("polish-offer-run")
        idle { shown() == answer }; idle { selected("tab-lang-en") }
        assertEquals(1, calls); assertFalse("the panel is gone once a version exists", exists("polish-offer"))
        idle { text("polish-status") == "Polished, written in English by m · OpenRouter." }
        compose.onNodeWithTag("polish-again").assertExists()
    }
    private fun description(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("").orEmpty()

    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese the refusal, the tab words and the result line are localised`() {
        gate(false)
        open()
        assertEquals("元のテキスト", text("tab-original"))
        assertEquals("整形済み、Englishで記述", description("tab-lang-en"))
        tap("tab-lang-en")
        idle { exists("polish-offer-refused") }
        assertEquals(app.getString(R.string.tdy_cloud_off_phone_only), text("polish-offer-refused"))
        assertFalse(text("polish-offer-refused"), text("polish-offer-refused").startsWith("Cloud writing"))
    }
    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese the result line and the route line are not English`() {
        open()
        generateEnglish()
        idle { text("polish-status") == resultLine(app, "English", "m", "OpenRouter") }
        assertEquals("整形済み、Englishで記述、m · OpenRouterによる。", text("polish-status"))
        assertFalse(text("polish-line").startsWith("Language tabs"))
        assertTrue(text("polish-line"), text("polish-line").startsWith("言語タブ: "))
    }
    @Test @Config(qualifiers = "ja-w412dp-h892dp-xhdpi") fun `in Japanese a cancelled run on a language version hides the stopped line and shows the result line again`() {
        open()
        generateEnglish()
        hold = kotlinx.coroutines.CompletableDeferred(); answer = "A different version."
        tap("polish-again")
        idle { exists("polish-cancel") }
        compose.onNodeWithTag("polish-cancel").performClick()
        idle { !exists("polish-cancel") && !exists("polish-progress") }
        idle { status().isNotEmpty() }
        assertNotEquals(app.getString(R.string.lo_pit_stopped), status())
        assertEquals(resultLine(app, "English", "m", "OpenRouter"), status())
    }
    @Test fun `the result line names the model and the connection when they are known`() {
        assertEquals("Polished, written in English by m.", resultLine(app, "English", "m", ""))
        assertEquals("Polished, written in English.", resultLine(app, "English", " ", ""))
        assertEquals("Polished, written in English by m · OpenRouter.", resultLine(app, "English", "m", "OpenRouter"))
    }
    @Test fun `Change opens the writing connection chooser and a new choice is read again`() {
        open(); openPanel()
        tap("polish-offer-change")
        compose.waitUntilIdling { compose.onAllNodesWithText("Choose later").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("My GPU server, or choose later").assertCountEquals(0)
        compose.onNodeWithText("Choose later").performClick()
        idle { exists("polish-offer-refused") }
        assertFalse("no connection and no server: no button", exists("polish-offer-run")); assertEquals(0, calls)
    }
    private fun shoot(dark: Boolean, scale: Float) {
        val tag = "${if (dark) "dark" else "light"}-${if (scale == 1f) "1.0" else "1.3"}"
        val out = java.io.File("../artifacts/screenshots").apply { mkdirs() }
        fun snap(name: String) {
            compose.waitForIdle()
            val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
            java.io.File(out, "polish-$name-$tag.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        open(dark, scale)
        openPanel(); snap("panel")
        tap("polish-offer-run"); idle { shown() == answer }; idle { text("polish-status").startsWith("Polished, written in English by") }; snap("result")
    }
    @Test fun screenshotLight10() = shoot(false, 1f)
    @Test fun screenshotDark10() = shoot(true, 1f)
    @Test fun screenshotLight13() = shoot(false, 1.3f)
    @Test fun screenshotDark13() = shoot(true, 1.3f)
    @Test fun `the picker adds a tab, keeps the last three, and a long press removes one`() {
        open()
        openTools(); compose.onNodeWithTag("tools-polish-language").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("polish-search").performTextInput("hind")
        compose.onAllNodesWithTag("polish-lang-ta").assertCountEquals(0)
        compose.onNodeWithTag("polish-lang-hi").assertTextContains("हिन्दी")
        compose.onNodeWithTag("polish-lang-hi").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("tab-lang-hi").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf("hi", "en"), PolishedIn.tabs(prefs))
        for (code in listOf("ja", "zh")) {
            pickFromTools(code)
            compose.waitUntilIdling { compose.onAllNodesWithTag("tab-lang-$code").fetchSemanticsNodes().isNotEmpty() }
        }
        assertEquals(listOf("zh", "ja", "hi"), PolishedIn.tabs(prefs)); compose.onAllNodesWithTag("tab-lang-en").assertCountEquals(0)
        compose.onNodeWithTag("tab-lang-ja").performScrollTo().performTouchInput { longClick() }
        compose.waitUntilIdling { compose.onAllNodesWithTag("tab-lang-ja").fetchSemanticsNodes().isEmpty() }
        assertEquals(listOf("zh", "hi"), PolishedIn.tabs(prefs))
        assertEquals("choosing a language sends nothing", 0, calls)
    }
    @Test fun `no visible text on the tabs or the language list uses the retired words`() {
        open()
        openTools(); compose.onNodeWithTag("tools-polish-language").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithTag("polish-search").fetchSemanticsNodes().isNotEmpty() }
        val all = compose.onAllNodes(isRoot()).fetchSemanticsNodes().flatMap { collect(it) }
        assertTrue(all.isNotEmpty() && all.any { it.contains("Search languages") })
        assertTrue(all.toString(), all.none { it.contains("translat", true) || it.contains("language learning", true) })
    }
    private fun collect(node: androidx.compose.ui.semantics.SemanticsNode): List<String> =
        (node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()) +
            node.children.flatMap { collect(it) }
}
