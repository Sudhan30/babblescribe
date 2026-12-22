@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** Words a person typed on a note are never dropped without a question: not by a tool's result, a new transcription or a request from outside. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeepTypedTextTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val cipher = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { key -> AesHistoryCipher { key } }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: StudioController
    private var oldCleaner: ((android.content.Context) -> DictationCleaner)? = null
    private val oldService = TitleSuggester.serviceFor
    private val oldAnswers = SharedNoteLines.serverAnswers
    private val titleCalls = java.util.concurrent.atomic.AtomicInteger()
    private var closed = 0
    private val navigated = mutableListOf<String>()

    /** A run that stays "still running" until the test completes [gate]. */
    private class Fake : DictationCleaner {
        @Volatile var calls = 0
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        override suspend fun clean(document: CleanupDocument, route: DictationCleanupRoute, language: String, dictionary: List<String>, progress: (Int) -> Unit): DictationCleanupResult {
            calls++; gate.await()
            return DictationCleanupResult("Hello there.", "cleaned", style = PolishStyles.LIGHT, cleanedSections = 1, totalSections = 1)
        }
    }

    @Before fun setup() {
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).putString(FirstRun.KEY, "phone").commit()
        oldCleaner = PolishSample.cleanerFor
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ktt-h-${UUID.randomUUID()}.db"), cipher), null,
            NoteVersions(NoteVersionDatabase(app, "ktt-v-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "ktt-${UUID.randomUUID()}"), cipher)
        controller = StudioController(app, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
        TitleSuggester.serviceFor = { TitleService { _, _, _ -> titleCalls.incrementAndGet(); "Friday meeting" } }
        SharedNoteLines.serverAnswers = { true }
    }
    @After fun cleanup() {
        oldCleaner?.let { PolishSample.cleanerFor = it }; TitleSuggester.serviceFor = oldService; SharedNoteLines.serverAnswers = oldAnswers
        controller.close(); VoiceRecordingStore.resetForTest(); store.root.deleteRecursively()
    }

    private fun cloud() {
        val p = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        app.saveConnection(p, ""); app.activateText(p, true); PolishFlows.choose(app, true, p.id, p.model)
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
    }
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun textOf(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun editor() = compose.onAllNodesWithTag("transcript-text").fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
    private fun enabled(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
    private fun tap(tag: String) { compose.waitUntilIdling { enabled(tag) }; compose.onNodeWithTag(tag).performScrollTo().performClick() }
    private fun type(words: String) = compose.onNodeWithTag("transcript-text").performTextReplacement(words)
    private fun stored(id: String = "n") = runBlocking { repo.entry(id)!!.text }
    private fun dialogBack() = compose.runOnUiThread { ShadowDialog.getLatestDialog().onBackPressed() }
    private fun openTools() {
        compose.waitUntilIdling { enabled("dock-tools") }; compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { exists("note-tools-sheet") }; compose.mainClock.advanceTimeBy(1_000)
    }
    private fun armed() = compose.waitUntilIdling { enabled("unsaved-discard") }
    private fun show(entry: TranscriptEntry, live: Boolean = true) {
        runBlocking { repo.save(entry, repo.policy()) }
        compose.setContent {
            // The list follows the store, as the app's does, so a Save reaches the page.
            val revision by repo.changes.collectAsState()
            val entries by produceState(listOf(entry), revision) { if (live) value = repo.entries() }
            BabbleFlowTheme(false) { NotePage(app, repo, entries, entry.id, { navigated += it }, { closed++ }, controller = StudioViewModel(controller, false)) }
        }
        compose.awaitTag("transcript-text")
        compose.awaitNotePageSettled()
    }
    private fun note(source: String = "studio") = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Mine", source = source)

    // ---- A: Keep ----

    @Test fun `Keep never replaces words typed after the run, and the finished result survives`() {
        cloud(); val fake = Fake(); PolishSample.cleanerFor = { fake }
        show(note()); openTools()
        tap("tidy-light"); compose.waitUntilIdling { fake.calls == 1 }
        dialogBack(); compose.waitUntilIdling { !exists("note-tools-sheet") }
        fake.gate.complete(Unit)
        compose.waitUntilIdling { enabled("transcript-text") }
        type("um hello there and my own words")
        openTools(); compose.waitUntilIdling { exists("tidy-keep") }
        assertEquals("Save your changes first", textOf("tidy-held"))
        compose.onNodeWithTag("tidy-keep").assertIsNotEnabled().performClick()
        compose.waitForIdle()
        assertEquals("um hello there and my own words", editor()); assertEquals("um hello there", stored())
        // Back leaves the review without dropping it, so Save can be reached.
        dialogBack(); compose.waitUntilIdling { !exists("note-tools-sheet") }
        compose.tapSaveOnNotePage(); compose.waitUntilIdling { stored() == "um hello there and my own words" }
        openTools(); compose.waitUntilIdling { textOf("tidy-held") == "The note changed while this ran. Try again." }
        assertEquals("the paid answer is still there to read and copy", "Hello there.", textOf("tidy-preview"))
        compose.onNodeWithTag("tidy-keep").assertIsNotEnabled()
        assertEquals("um hello there and my own words", stored())
        assertEquals("one request", 1, fake.calls)
    }

    // ---- B: a new transcription ----

    private fun withRecording(live: Boolean = true) {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        show(note(TranscriptSource.SHARED_LOCAL).copy(recordingId = id, speechMode = "phone"), live)
        compose.awaitTag("transcribe-again")
    }
    private fun asksThenSaves(run: () -> Unit) {
        type("words I typed")
        run(); compose.waitUntilIdling { exists("unsaved-save") }
        assertEquals("nothing left the page", 0, closed); assertTrue(navigated.isEmpty())
        assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        armed()
        compose.onNodeWithTag("unsaved-keep").performClick(); compose.waitUntilIdling { !exists("unsaved-save") }
        assertEquals("words I typed", editor()); assertEquals(0, closed)
        run(); compose.waitUntilIdling { exists("unsaved-save") }
        armed(); compose.onNodeWithTag("unsaved-save").performClick()
        compose.waitUntilIdling { closed == 1 }
        compose.waitUntilIdling { controller.state.value.phase != StudioPhase.IDLE }
        assertEquals(listOf(Routes.STUDIO), navigated); assertEquals("words I typed", stored())
    }

    @Test fun `a better transcript asks before it drops typed words`() {
        withRecording(); compose.awaitTag("shared-better")
        asksThenSaves { compose.waitUntilIdling { enabled("shared-better") }; compose.onNodeWithTag("shared-better").performClick() }
    }

    @Test fun `Transcribe again asks before it drops typed words`() {
        withRecording()
        asksThenSaves {
            compose.waitUntilIdling { enabled("transcribe-again") }; compose.onNodeWithTag("transcribe-again").performTouchInput { click() }
            compose.waitUntilIdling { exists("transcribe-again-sheet") }
            compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
            compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).performClick()
        }
    }

    private fun transcribeAgain() {
        compose.waitUntilIdling { enabled("transcribe-again") }; compose.onNodeWithTag("transcribe-again").performTouchInput { click() }
        compose.waitUntilIdling { exists("transcribe-again-sheet") }
        compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
        compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).performClick()
    }

    @Test fun `Discard changes transcribes and leaves the saved words alone`() {
        withRecording(); type("words I typed"); transcribeAgain()
        compose.waitUntilIdling { exists("unsaved-save") }; armed()
        compose.onNodeWithTag("unsaved-discard").performClick()
        compose.waitUntilIdling { closed == 1 && controller.state.value.phase != StudioPhase.IDLE }
        assertEquals(listOf(Routes.STUDIO), navigated); assertEquals("um hello there", stored())
    }

    @Test fun `a save that fails starts no transcription`() {
        // The list stays as it was, so the page is still open over a note the store no longer has.
        withRecording(live = false); type("words I typed"); transcribeAgain()
        compose.waitUntilIdling { exists("unsaved-save") }; armed()
        runBlocking { repo.delete("n") }
        compose.onNodeWithTag("unsaved-save").performClick()
        compose.waitUntilIdling { compose.onAllNodesWithText(app.getString(R.string.note_save_failed)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, closed); assertTrue(navigated.isEmpty()); assertEquals(StudioPhase.IDLE, controller.state.value.phase)
        assertEquals("words I typed", editor())
    }

    @Test fun `the question's answers ignore the tap that asked`() {
        show(note()); type("words I typed")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription(app.getString(R.string.notes_back_to_list)).performClick()
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.onNodeWithTag("unsaved-discard").assertIsNotEnabled(); compose.onNodeWithTag("unsaved-save").assertIsNotEnabled()
        compose.mainClock.autoAdvance = true
        armed()
    }

    /** A take on the Recorder whose text was edited there and not saved. */
    private fun recorderDraft() {
        cloud()
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        compose.runOnUiThread { controller.recover(store.get(id), RouteOverride(null, PolishChoice.Off)) }
        // No page is up yet, so there is nothing for a Compose wait to watch.
        val until = System.nanoTime() + 20_000_000_000
        while (controller.state.value.phase != StudioPhase.READY && System.nanoTime() < until) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals(controller.state.value.message, StudioPhase.READY, controller.state.value.phase)
        controller.setDraftDirty(true)
    }

    @Test fun `neither new transcription replaces an unsaved draft on the Recorder`() {
        recorderDraft()
        withRecording(); compose.awaitTag("shared-better")
        compose.waitUntilIdling { exists("rerun-reason") }
        assertEquals("Finish the last take in BabbleScribe first", textOf("rerun-reason"))
        assertFalse(enabled("transcribe-again")); assertFalse(enabled("shared-better"))
        compose.runOnUiThread { controller.setDraftDirty(false) }
        compose.waitUntilIdling { enabled("transcribe-again") && enabled("shared-better") }
    }

    @Test fun `a take without words does not replace an unsaved draft on the Recorder`() {
        recorderDraft()
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        compose.setContent { BabbleFlowTheme(false) { AudioOnlyDetail(app, store.get(id), RowState.NOT_TRANSCRIBED, StudioViewModel(controller, false), {}, {}) } }
        compose.awaitTag("audio-held")
        compose.onNodeWithTag("audio-action").assertIsNotEnabled()
    }

    // ---- C: Create draft while Send waits ----

    @Test fun `a changed setting drops the waiting Create draft question`() {
        cloud()
        compose.setContent { BabbleFlowTheme(false) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            TextTools(app, "um hello there", {}, privateSession = false, source = TranscriptSource.SHARED_LOCAL)
        } } }
        fun ask() {
            compose.onNode(hasText("Create", substring = true) and hasText("draft", substring = true) and hasClickAction()).performScrollTo().performClick()
            compose.waitUntilIdling { exists("shared-send-line") }
        }
        fun dropped() = compose.waitUntilIdling { !exists("shared-send-line") }
        ask(); compose.onNodeWithText(app.getString(R.string.tt_tone_casual)).performScrollTo().performClick(); dropped()
        ask(); compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("Be brief."); dropped()
        ask(); compose.onNodeWithTag("draft-format").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(DraftFormat.picker.first { it != DraftFormat.EMAIL }.labelRes)).performClick(); dropped()
    }

    // ---- D: Suggest title ----

    @Test fun `Suggest title waits for typed words to be saved`() {
        cloud(); show(note())
        type("words I typed"); tap("suggest-title")
        compose.waitUntilIdling { textOf("title-note") == "Save your changes first" }
        assertEquals(0, titleCalls.get())
        assertTrue(compose.onNodeWithTag("title-note").fetchSemanticsNode().config.contains(SemanticsProperties.LiveRegion))
        compose.tapSaveOnNotePage(); compose.waitUntilIdling { stored() == "words I typed" && !exists("title-note") }
        type("more words"); compose.waitForIdle()
        assertFalse("the line must not come back and move the text", exists("title-note"))
        type("words I typed"); compose.waitForIdle()
        tap("suggest-title"); compose.waitUntilIdling { titleCalls.get() == 1 }
    }

    @Test fun `words typed while the title question waits are not left out`() {
        cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        tap("suggest-title"); compose.waitUntilIdling { exists("shared-send-line") }
        type("words I typed")
        tap("shared-send-yes")
        compose.waitUntilIdling { textOf("title-note") == "Save your changes first" }
        assertEquals(0, titleCalls.get())
    }

    @Test fun `no cloud question is asked for a title while the typed words are not saved`() {
        cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        type("words I typed"); tap("suggest-title")
        compose.waitUntilIdling { textOf("title-note") == "Save your changes first" }
        assertFalse(exists("shared-send-line")); assertEquals(0, titleCalls.get())
    }

    // ---- requests from outside the app ----

    private val requests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private fun app(typed: Boolean = true) {
        runBlocking {
            repo.save(note(), repo.policy())
            repo.save(TranscriptEntry(id = "m", text = "the other note", title = "Other"), repo.policy())
        }
        OpenNote.request("n")
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HISTORY, repo, screenRequests = requests) }
        compose.waitUntilIdling { editor() == "um hello there" }
        compose.awaitNotePageSettled()
        if (typed) type("words I typed")
    }
    private fun ask(screen: String = Routes.HISTORY) { compose.runOnIdle { requests.tryEmit(screen) }; compose.waitForIdle() }
    private fun systemBack() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    private fun backToTypedWords() {
        compose.waitUntilIdling { editor() == "words I typed" }
        assertEquals("um hello there", stored())
    }

    @Test fun `a request for the list keeps the note with typed words under it`() {
        app(); OpenNote.requestList(); ask()
        compose.waitUntilIdling { !exists("note-dock") }
        systemBack(); backToTypedWords()
    }

    @Test fun `opening another note keeps the typed words under it`() {
        app(); OpenNote.request("m"); ask()
        compose.waitUntilIdling { editor() == "the other note" }
        systemBack(); backToTypedWords()
    }

    @Test fun `opening another note from another tab keeps the typed words of the note left behind`() {
        app(); ask(Routes.SETTINGS)
        compose.waitUntilIdling { !exists("note-dock") }
        OpenNote.request("m"); ask()
        compose.waitUntilIdling { editor() == "the other note" }
        systemBack(); backToTypedWords()
    }

    // ---- one editor per note ----

    /** Saves what the open editor holds, then one Back must reach the list: there is no second page of this note under it. */
    private fun saveThenOneBackLeavesTheNote() {
        compose.tapSaveOnNotePage(); compose.waitUntilIdling { !exists("note-save") && stored() == "words I typed" }
        systemBack(); compose.waitUntilIdling { !exists("note-dock") }
    }
    private fun tapRow(title: String) {
        compose.waitUntilIdling { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(title).onFirst().performClick(); compose.waitForIdle()
    }

    @Test fun `tapping the note in the list shows the page that holds the typing`() {
        app(); OpenNote.requestList(); ask()
        compose.waitUntilIdling { !exists("note-dock") }
        tapRow("Mine"); compose.waitUntilIdling { editor() == "words I typed" }
        saveThenOneBackLeavesTheNote()
    }

    @Test fun `a request for the note again after another one shows the page that holds the typing`() {
        app(); OpenNote.request("m"); ask()
        compose.waitUntilIdling { editor() == "the other note" }
        OpenNote.request("n"); ask()
        backToTypedWords()
        saveThenOneBackLeavesTheNote()
    }

    @Test fun `the note tapped on Home shows the page left behind under Notes`() {
        app(); ask(Routes.HOME)
        compose.waitUntilIdling { !exists("note-dock") }
        tapRow("Mine"); backToTypedWords()
        saveThenOneBackLeavesTheNote()
    }

    @Test fun `the list asked for over a second note keeps the typing`() {
        app(); OpenNote.request("m"); ask()
        compose.waitUntilIdling { editor() == "the other note" }
        OpenNote.requestList(); ask()
        compose.waitUntilIdling { !exists("note-dock") }
        systemBack(); backToTypedWords()
    }

    @Test fun `the Notes tab from Insights over a note keeps the typing`() {
        app(); ask(Routes.INSIGHTS)
        compose.waitUntilIdling { !exists("note-dock") }
        compose.onNode(hasText(app.getString(R.string.routes_title_history)) and hasClickAction()).performClick()
        backToTypedWords()
    }

    @Test fun `a second note shows its own words, not those of the note it replaced`() {
        app(typed = false); OpenNote.request("m"); ask()
        compose.waitUntilIdling { compose.onAllNodesWithText("Other").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the other note", editor())
        assertFalse("nothing was typed", exists("note-save"))
        systemBack(); compose.waitUntilIdling { !exists("note-dock") }
        assertEquals("the other note", stored("m")); assertEquals("um hello there", stored("n"))
    }
}
