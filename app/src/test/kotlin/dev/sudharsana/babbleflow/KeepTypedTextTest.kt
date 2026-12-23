@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import androidx.compose.runtime.setValue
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
    private lateinit var versionStore: NoteVersions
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
        versionStore = NoteVersions(NoteVersionDatabase(app, "ktt-v-${UUID.randomUUID()}.db"), cipher)
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ktt-h-${UUID.randomUUID()}.db"), cipher), null, versionStore)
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
    private fun note(source: String = "studio") = TranscriptEntry(id = "n", text = "um hello there", original = "um hello there", title = "Mine", source = source, createdAt = anHourAgo())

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
        // It can run before any page is up, so it is not a Compose wait.
        awaitIdling("the take on the Recorder", seen = { controller.state.value.message }) { controller.state.value.phase == StudioPhase.READY }
        controller.setDraft(controller.state.value.sessionId, "typed on the Recorder")
    }

    @Test fun `neither new transcription replaces an unsaved draft on the Recorder`() {
        recorderDraft()
        withRecording(); compose.awaitTag("shared-better")
        compose.waitUntilIdling { exists("rerun-reason") }
        assertEquals("Finish the last take in BabbleScribe first", textOf("rerun-reason"))
        assertFalse(enabled("transcribe-again")); assertFalse(enabled("shared-better"))
        compose.runOnUiThread { controller.setDraft(controller.state.value.sessionId, controller.state.value.text!!.text) }
        compose.waitUntilIdling { enabled("transcribe-again") && enabled("shared-better") }
    }

    @Test fun `a take without words does not replace an unsaved draft on the Recorder`() {
        recorderDraft()
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        compose.setContent { BabbleFlowTheme(false) { AudioOnlyDetail(app, store.get(id), RowState.NOT_TRANSCRIBED, StudioViewModel(controller, false), {}, {}) } }
        compose.awaitTag("audio-held")
        compose.onNodeWithTag("audio-action").assertIsNotEnabled()
    }

    /** A draft appears on the Recorder while a new transcription waits for an answer: nothing may run over it. */
    private fun refusedAtTheLastMoment(run: () -> Unit) {
        val draft = controller.state.value.sessionId
        run()
        // The dock ("rerun-reason") and the audio page ("audio-held") say the same words as soon as the draft exists, before any answer is tapped. Only the
        // line the refused run writes counts. After Save it is written once the save has landed, so what follows can read the store.
        val refusal = hasText("Finish the last take in BabbleScribe first") and !hasTestTag("rerun-reason") and !hasTestTag("audio-held")
        compose.waitUntilIdling { compose.onAllNodes(refusal).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals(0, closed); assertTrue(navigated.isEmpty()); assertEquals(draft, controller.state.value.sessionId)
    }

    @Test fun `a draft that appears during the save question stops the better transcript`() {
        withRecording(); compose.awaitTag("shared-better")
        type("words I typed")
        compose.waitUntilIdling { enabled("shared-better") }; compose.onNodeWithTag("shared-better").performClick()
        compose.waitUntilIdling { exists("unsaved-save") }; armed()
        recorderDraft()
        refusedAtTheLastMoment { compose.onNodeWithTag("unsaved-save").performClick() }
        assertEquals("the save still happened", "words I typed", stored())
    }

    @Test fun `a draft that appears under the Transcribe again sheet stops it`() {
        withRecording()
        compose.waitUntilIdling { enabled("transcribe-again") }; compose.onNodeWithTag("transcribe-again").performTouchInput { click() }
        compose.waitUntilIdling { exists("transcribe-again-sheet") }
        compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
        recorderDraft()
        refusedAtTheLastMoment { compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).performClick() }
    }

    @Test fun `a draft that appears under the sheet stops a take without words too`() {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        compose.setContent { BabbleFlowTheme(false) { AudioOnlyDetail(app, store.get(id), RowState.NOT_TRANSCRIBED, StudioViewModel(controller, false), { navigated += it }, { closed++ }) } }
        compose.awaitTag("audio-action")
        compose.onNodeWithTag("audio-action").performClick()
        compose.waitUntilIdling { exists("transcribe-again-sheet") }
        compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
        recorderDraft()
        refusedAtTheLastMoment { compose.onAllNodesWithText("Transcribe again").filterToOne(hasClickAction() and hasAnyAncestor(hasTestTag("transcribe-again-sheet"))).performClick() }
    }

    // ---- a save never writes over words this editor has not seen ----

    private fun versions() = runBlocking { repo.versionsOf("n") }.map { it.text }
    private fun saveNow() { compose.tapSaveOnNotePage(); compose.waitUntilIdling { !exists("note-save") } }
    private fun changedElsewhere(words: String) = runBlocking { repo.update("n", words, "Mine", false, "elsewhere") }

    @Test fun `ten saves of one editor stay one edit`() {
        show(note())
        for (i in 1..10) { type("edit number $i"); saveNow() }
        assertEquals(listOf("um hello there", "edit number 10"), versions())
    }

    @Test fun `words saved elsewhere while the person types stay as a version`() {
        app(); changedElsewhere("newer words"); compose.waitForIdle()
        versionStore.moveBack("n", repo.policy().epoch)
        saveNow()
        assertEquals("words I typed", stored()); assertTrue(versions().toString(), "newer words" in versions())
        val kept = versions().size
        type("words I typed on"); saveNow()
        assertEquals("later saves merge as before", kept, versions().size)
    }

    @Test fun `a version switch moves what the editor has seen`() {
        runBlocking { repo.save(note(), repo.policy()); repo.update("n", "edit A", "Mine", false, "v"); repo.useRaw("n") }
        show(runBlocking { repo.entry("n")!! })
        compose.onNodeWithTag("note-more").performClick()
        compose.waitUntilIdling { exists("menu-versions") }; compose.onNodeWithTag("menu-versions").performClick()
        compose.waitUntilIdling { exists("versions-sheet") }; compose.mainClock.advanceTimeBy(1_000)
        val edit = runBlocking { repo.versionsOf("n") }.first { it.text == "edit A" }.id
        compose.onNodeWithTag("use-$edit").performScrollTo().performClick()
        compose.waitUntilIdling { editor() == "edit A" }
        val before = versions().size
        type("edit B"); saveNow()
        assertEquals(versions().toString(), before, versions().size)
    }

    @Test fun `a page that comes back with nothing typed shows the note as it is now`() {
        app(typed = false); ask(Routes.STUDIO)
        compose.waitUntilIdling { !exists("note-dock") }
        changedElsewhere("newer words"); compose.waitForIdle()
        OpenNote.request("n"); ask()
        compose.waitUntilIdling { editor() == "newer words" }
        assertFalse("nothing was typed", exists("note-save"))
    }

    @Test fun `a page restored with the saved text and an old hash does not start a second edit`() {
        runBlocking { repo.save(note(), repo.policy()) }
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        var current by androidx.compose.runtime.mutableStateOf(note())
        restoration.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(current), "n", { navigated += it }, { closed++ }, controller = StudioViewModel(controller, false)) } }
        compose.awaitTag("transcript-text"); compose.awaitNotePageSettled()
        // What a rotation during a save leaves: the page's text is the note's text, its hash is the one from before.
        type("edit one")
        changedElsewhere("edit one")
        compose.runOnUiThread { current = runBlocking { repo.entry("n")!! } }; compose.waitForIdle()
        restoration.emulateSavedInstanceStateRestore(); compose.awaitTag("transcript-text"); compose.awaitNotePageSettled()
        type("edit two"); saveNow()
        assertEquals(listOf("um hello there", "edit two"), versions())
    }

    /** Opening the note again shows the editor that holds the typed words, and saving them keeps what was written to the note meanwhile. */
    @Test fun `the note opened again from Notes shows its typed words, and saving them erases no other write`() {
        runBlocking { repo.save(note(), repo.policy()) }
        compose.setContent { BabbleFlowApp(compose.activity, Routes.HOME, repo, screenRequests = requests) }
        tapRow("Mine"); compose.waitUntilIdling { editor() == "um hello there" }; compose.awaitNotePageSettled()
        type("words I typed"); ask(Routes.SETTINGS)
        compose.waitUntilIdling { !exists("note-dock") }
        changedElsewhere("written elsewhere")
        tab(R.string.routes_title_history); tapRow("Mine")
        compose.waitUntilIdling { editor() == "words I typed" }; compose.awaitNotePageSettled()
        saveNow()
        assertEquals("words I typed", stored())
        assertTrue(versions().toString(), "written elsewhere" in versions())
    }
    private fun tab(title: Int) { compose.onAllNodes(hasText(app.getString(title)) and hasClickAction()).onLast().performClick(); compose.waitForIdle() }

    @Test fun `asking for a note under another one's typed words says to save first`() {
        app(); OpenNote.request("m"); ask()
        compose.waitUntilIdling { editor() == "the other note" }
        type("typed in the other"); OpenNote.request("n"); ask()
        compose.waitUntilIdling { compose.onAllNodesWithText("Save your changes first").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("typed in the other", editor())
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
