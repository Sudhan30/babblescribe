@file:Suppress("ViewModelConstructorInComposable")

package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/**
 * What a shared note shows on its page (design share-audio-in, sections 5 and 6): the Q5 question before the title tool and the language tabs send to a
 * cloud connection, the "First 40 minutes only" and "Transcribing, 3 of 9" lines, and the Q9 better transcript action.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedNotePageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val freshPageRead = FreshNotePageReadMemory()
    private val app get() = compose.activity
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: StudioController
    private val oldService = TitleSuggester.serviceFor
    private val oldPolished = RewriteRun.polishedCall
    private val oldAnswers = SharedNoteLines.serverAnswers
    private val titleCalls = java.util.concurrent.atomic.AtomicInteger()
    private val polishedCalls = java.util.concurrent.atomic.AtomicInteger()
    private val text = "Treffen um 11 Uhr am Freitag."

    @Before fun setup() {
        awaitStartupStamp(app) // the startup share recovery must not flip a job this test seeds
        app.appPrefs().edit().clear().putBoolean("provider_profiles_migrated", true).commit()
        ShareJobs.resetForTest()
        File(app.noBackupFilesDir, "share-jobs.json").delete()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "snp-h-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "snp-v-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "snp-${UUID.randomUUID()}"), cipher)
        controller = StudioController(app, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("x") }, { error("unused") }, { true })
        TitleSuggester.serviceFor = { TitleService { _, _, _ -> titleCalls.incrementAndGet(); "Friday meeting" } }
        RewriteRun.polishedCall = { _, _, _, _, _ -> polishedCalls.incrementAndGet(); "Meeting at 11 on Friday." }
        titleCalls.set(0); polishedCalls.set(0)
        SharedNoteLines.serverAnswers = { true }
    }
    @After fun cleanup() {
        TitleSuggester.serviceFor = oldService; RewriteRun.polishedCall = oldPolished; SharedNoteLines.serverAnswers = oldAnswers
        controller.close(); VoiceRecordingStore.resetForTest(); store.root.deleteRecursively(); File(app.noBackupFilesDir, "share-jobs.json").delete(); ShareJobs.resetForTest()
    }

    private fun cloud() {
        val p = ProviderProfile("or", "OpenRouter", "text", "chat", "https://openrouter.ai/api/v1", "m", allowNoKey = true)
        app.saveConnection(p, ""); app.activateText(p, true); PolishFlows.choose(app, true, p.id, p.model)
        app.saveConnection(ProviderProfile("sp", "Speech", "speech", "transcription", "https://nas.local/v1", "w", allowNoKey = true), "")
        SpeechFlows.save(app, SpeechFlow(2, listOf(FlowStep("sp", addedAt = 1, model = "w")), cloudAllowed = true))
    }
    private fun recording(): String {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s())
        store.update(store.get(id).copy(status = "complete")); return id
    }
    private var navigated: String? = null
    private fun show(entry: TranscriptEntry) {
        runBlocking { repo.save(entry, repo.policy()) }
        navigated = null
        compose.setContent { BabbleFlowTheme(false) { NotePage(app, repo, listOf(entry), entry.id, { navigated = it }, {}, controller = StudioViewModel(controller, false)) } }
        compose.awaitTag("transcript-text")
        compose.awaitNotePageSettled()
    }
    private fun note(source: String, extra: TranscriptEntry.() -> TranscriptEntry = { this }) = TranscriptEntry(id = "n", text = text, original = text, title = "Mine", reportedLanguage = "de", source = source).extra()
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun textOf(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    private fun enabled(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
    private fun tap(tag: String) { compose.waitUntilIdling { enabled(tag) }; compose.onNodeWithTag(tag).performScrollTo().performClick() }

    // ---- Suggest title ----

    @Test fun `Suggest title on a shared_local note asks first and sends only after Send`() {
        cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        tap("suggest-title")
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals("This note was kept off the cloud. Send it to OpenRouter (openrouter.ai)?", textOf("shared-send-text")); assertEquals(0, titleCalls.get())
        tap("shared-send-yes")
        compose.waitUntilIdling { titleCalls.get() == 1 }
    }
    @Test fun `Cancel on the title question sends nothing`() {
        cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        tap("suggest-title"); compose.waitUntilIdling { exists("shared-send-line") }
        tap("shared-send-cancel"); compose.waitForIdle()
        assertFalse(exists("shared-send-line")); assertEquals(0, titleCalls.get())
    }
    @Test fun `Suggest title on a shared note that was not kept off the cloud, and on an ordinary note, sends at once`() {
        listOf(TranscriptSource.SHARED, "studio").forEach { source ->
            titleCalls.set(0); cloud(); show(note(source))
            tap("suggest-title")
            compose.waitUntilIdling { titleCalls.get() == 1 }
            assertFalse(source, exists("shared-send-line"))
            compose.activityRule.scenario.recreate()
        }
    }

    // ---- Language tabs ----

    /** The Tools sheet waits out the double tap timeout before it takes a touch. */
    private fun pickFromTools(code: String) {
        compose.waitUntilIdling { enabled("dock-tools") }; compose.onNodeWithTag("dock-tools").performClick()
        compose.waitUntilIdling { exists("note-tools-sheet") }; compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("tools-polish-language").performClick()
        compose.waitUntilIdling { exists("polish-sheet") }; compose.onNodeWithTag("polish-lang-$code").performClick()
    }
    @Test fun `a language tab on a shared_local note asks before the polish call and sends only after Send`() {
        PolishedIn.saveTabs(app.appPrefs(), listOf("en")); cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        tap("tab-lang-en")
        compose.waitUntilIdling { exists("polish-offer") && !exists("polish-offer-checking") }
        tap("polish-offer-run")
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals("This note was kept off the cloud. Send it to OpenRouter (openrouter.ai)?", textOf("shared-send-text")); assertEquals(0, polishedCalls.get())
        tap("shared-send-yes")
        compose.waitUntilIdling { polishedCalls.get() == 1 }
    }
    @Test fun `a language picked from the Tools sheet on a shared_local note takes the same path and asks before it sends`() {
        cloud(); show(note(TranscriptSource.SHARED_LOCAL))
        assertFalse("no language was ever picked: no row", exists("polish-tabs"))
        pickFromTools("en")
        compose.waitUntilIdling { exists("polish-offer") && !exists("polish-offer-checking") }
        assertEquals("picking sends nothing and asks nothing", 0, polishedCalls.get()); assertFalse(exists("shared-send-line"))
        tap("polish-offer-run")
        compose.waitUntilIdling { exists("shared-send-line") }
        assertEquals(0, polishedCalls.get())
        tap("shared-send-cancel"); compose.waitForIdle()
        assertEquals("Cancel sends nothing", 0, polishedCalls.get())
        tap("polish-offer-run"); compose.waitUntilIdling { exists("shared-send-line") }
        tap("shared-send-yes")
        compose.waitUntilIdling { polishedCalls.get() == 1 }
    }
    @Test fun `a language tab on an ordinary note polishes without the question`() {
        PolishedIn.saveTabs(app.appPrefs(), listOf("en")); cloud(); show(note("studio"))
        tap("tab-lang-en")
        compose.waitUntilIdling { exists("polish-offer") && !exists("polish-offer-checking") }
        tap("polish-offer-run")
        compose.waitUntilIdling { polishedCalls.get() == 1 }
        assertFalse(exists("shared-send-line"))
    }

    // ---- the lines under the details ----

    private fun job(state: ShareState = ShareState.RUNNING, done: Int = 2, total: Int = 9, cut: Boolean = true) =
        ShareJob("n", ShareDestination.NO_CLOUD, "de", 1, state, piecesDone = done, piecesTotal = total, cutAt40 = cut)

    @Test fun `a cut file and a running job show their two lines, and the progress follows the job`() {
        ShareJobs.get(app).add(job())
        show(note(TranscriptSource.SHARED_LOCAL))
        compose.awaitTag("shared-cut-line")
        assertEquals("First 40 minutes only", textOf("shared-cut-line")); assertEquals("Transcribing, 3 of 9", textOf("shared-progress-line"))
        ShareJobs.get(app).update("n") { it.copy(piecesDone = 5) }
        compose.waitUntilIdling { textOf("shared-progress-line") == "Transcribing, 6 of 9" }
        ShareJobs.get(app).update("n") { it.copy(state = ShareState.DONE, piecesDone = 9) }
        compose.waitUntilIdling { !exists("shared-progress-line") }
        assertEquals("the cut line stays after the work is done", "First 40 minutes only", textOf("shared-cut-line"))
    }
    @Test fun `a job that waits shows where it waits, and a file that was not cut has no cut line`() {
        ShareJobs.get(app).add(job(ShareState.WAITING_FOR_SERVER, cut = false))
        show(note(TranscriptSource.SHARED_LOCAL))
        compose.awaitTag("shared-progress-line")
        assertEquals("Waiting for your server", textOf("shared-progress-line")); assertFalse(exists("shared-cut-line"))
    }
    @Test fun `a note of your own voice shows neither line even if a job has its id`() {
        ShareJobs.get(app).add(job())
        show(note("studio"))
        compose.waitForIdle()
        assertFalse(exists("shared-cut-line")); assertFalse(exists("shared-progress-line"))
    }

    // ---- the better transcript (Q9) ----

    private fun better(source: String = TranscriptSource.SHARED_LOCAL, mode: String = "phone") {
        val id = recording()
        show(note(source) { copy(recordingId = id, speechMode = mode) })
        compose.awaitTag("transcribe-again")
    }

    @Test fun `a note the phone wrote offers a better transcript once the server answers, and the tap opens Studio`() {
        better()
        compose.awaitTag("shared-better")
        assertEquals("Get a better transcript from your server", textOf("shared-better")); assertTrue(exists("shared-better-hint"))
        assertEquals("nothing runs by itself", null, navigated)
        compose.waitUntilIdling { enabled("shared-better") }; compose.onNodeWithTag("shared-better").performClick()
        compose.waitUntilIdling { navigated == Routes.STUDIO }
    }
    @Test fun `no better transcript while the server does not answer`() {
        SharedNoteLines.serverAnswers = { false }
        better(); compose.waitForIdle()
        assertFalse(exists("shared-better"))
    }
    @Test fun `no better transcript for a note the server wrote, for a shared note that may use the cloud, or for an ordinary note`() {
        better(mode = "remote"); compose.waitForIdle(); assertFalse("server wrote it", exists("shared-better"))
        compose.activityRule.scenario.recreate()
        better(source = TranscriptSource.SHARED); compose.waitForIdle(); assertFalse("flow note", exists("shared-better"))
        compose.activityRule.scenario.recreate()
        better(source = "studio"); compose.waitForIdle(); assertFalse("own voice", exists("shared-better"))
    }
    // ---- no second pass on a recording whose share job is not finished ----

    @Test fun `while the share job is unfinished neither Transcribe again nor a better transcript is offered, and a wait line says why`() {
        ShareJobs.get(app).add(job(ShareState.RUNNING, cut = false))
        better()
        compose.awaitTag("rerun-reason")
        assertEquals(app.getString(R.string.note_rerun_share_wait), textOf("rerun-reason"))
        assertFalse(enabled("transcribe-again")); assertFalse(enabled("shared-better"))
        ShareJobs.get(app).update("n") { it.copy(state = ShareState.DONE, piecesDone = 9) }
        compose.waitUntilIdling { enabled("transcribe-again") && enabled("shared-better") }
        assertFalse(exists("rerun-reason"))
    }
    @Test fun `a paused share job holds the note too, and a failed one does not`() {
        ShareJobs.get(app).add(job(ShareState.PAUSED_ASK, cut = false))
        better()
        compose.awaitTag("rerun-reason"); assertFalse(enabled("transcribe-again"))
        ShareJobs.get(app).update("n") { it.copy(state = ShareState.FAILED, failure = ShareFailure.ROUTE_NONE) }
        compose.waitUntilIdling { enabled("transcribe-again") }
    }
    @Test fun `a live share import with no job row also holds the note`() {
        LiveWork.register("n", LiveKind.SHARE_IMPORT)
        try {
            better()
            compose.awaitTag("rerun-reason"); assertFalse(enabled("transcribe-again"))
        } finally { LiveWork.unregister("n") }
        compose.waitUntilIdling { enabled("transcribe-again") }
    }
    @Test fun `ShareWork only counts unfinished jobs of that id`() {
        val jobs = ShareJobs.get(app)
        jobs.add(job(ShareState.QUEUED, cut = false))
        assertTrue(ShareWork.unfinished(listOf("x", "n"), jobs, emptySet()))
        assertFalse(ShareWork.unfinished(listOf("x"), jobs, emptySet()))
        assertFalse(ShareWork.unfinished(listOf(""), jobs, emptySet()))
        jobs.update("n") { it.copy(state = ShareState.DONE) }
        assertFalse(ShareWork.unfinished(listOf("n"), jobs, emptySet()))
        assertTrue(ShareWork.unfinished(listOf("n"), jobs, setOf(LiveJob("n", LiveKind.SHARE_IMPORT))))
        assertFalse("a take of the same id is the studio's own rule", ShareWork.unfinished(listOf("n"), jobs, setOf(LiveJob("n", LiveKind.TAKE))))
    }
    @Test fun `the override is exactly the paired server with polishing off and its consent`() {
        val entry = note(TranscriptSource.SHARED_LOCAL) { copy(speechMode = "phone", requestedLanguage = "ta") }
        val o = SharedNoteLines.betterOverride(entry, now = 77)
        assertEquals(SpeechChoice(PAIRED_SERVER_ID, "", "ta"), o.speech); assertEquals(PolishChoice.Off, o.polish); assertEquals(77L, o.consentAt)
        assertNull(SharedNoteLines.betterOverride(entry.copy(requestedLanguage = "auto")).speech!!.language)
        assertTrue(SharedNoteLines.phoneWroteIt(entry)); assertFalse(SharedNoteLines.phoneWroteIt(entry.copy(speechMode = "remote")))
    }

    // ---- the listen back player (shared notes only) ----

    private fun withAudio(source: String, status: String = "complete") {
        // A shared note owns the recording of its own id.
        val id = "n"; if (store.exists(id)) store.delete(id); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = status))
        show(note(source) { copy(recordingId = id) })
    }

    @Test fun `a shared note with its audio shows the player, labelled, and the controls are 48dp`() {
        listOf(TranscriptSource.SHARED_LOCAL, TranscriptSource.SHARED).forEach { source ->
            withAudio(source)
            compose.awaitTag("shared-note-player")
            compose.onNodeWithContentDescription("Play audio", useUnmergedTree = true).assertExists()
            val small = TouchTargets.small(compose, compose.activity.resources.displayMetrics.density)
            assertTrue("$source $small", small.none { it.first.contains("Play audio") || it.first.contains("Pause audio") })
            compose.activityRule.scenario.recreate()
        }
    }
    @Test fun `a recorded note keeps the page free of a player`() {
        withAudio("studio"); compose.awaitTag("transcribe-again"); compose.waitForIdle()
        assertFalse(exists("shared-note-player"))
    }
    @Test fun `a shared note has no player while a take is live, while a share job works, or while the recording is busy`() {
        LiveWork.register("n", LiveKind.TAKE)
        try { withAudio(TranscriptSource.SHARED_LOCAL); compose.waitForIdle(); assertFalse("live", exists("shared-note-player")) } finally { LiveWork.unregister("n") }
        compose.activityRule.scenario.recreate()
        ShareJobs.get(app).add(job())
        withAudio(TranscriptSource.SHARED_LOCAL); compose.awaitTag("shared-progress-line"); assertFalse("share job", exists("shared-note-player"))
        ShareJobs.get(app).update("n") { it.copy(state = ShareState.DONE, piecesDone = 9) }
        compose.waitUntilIdling { exists("shared-note-player") }
        compose.activityRule.scenario.recreate()
        ShareJobs.resetForTest()
        withAudio(TranscriptSource.SHARED_LOCAL, status = "restoring"); compose.waitForIdle(); assertFalse("busy", exists("shared-note-player"))
    }
    @Test fun `a shared note without a recording has no player`() {
        show(note(TranscriptSource.SHARED_LOCAL)); compose.waitForIdle()
        assertFalse(exists("shared-note-player"))
    }
    @Test fun `a shared note whose recording has another id gets no player`() {
        val id = recording()
        show(note(TranscriptSource.SHARED_LOCAL) { copy(recordingId = id) })
        compose.waitForIdle(); assertFalse(exists("shared-note-player"))
    }
}
