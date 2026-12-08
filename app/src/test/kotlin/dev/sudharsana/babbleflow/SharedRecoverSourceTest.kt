package dev.sudharsana.babbleflow

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** A shared voice note stays a shared voice note when Studio transcribes it again (security review of share audio PR 6, M1). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedRecoverSourceTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private val storeField get() = VoiceRecordingStore::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val controllers = mutableListOf<StudioController>()

    @Before fun setup() {
        StudioSeams.sourceReadOffMain = true
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        app.appPrefs().edit().clear().commit()
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "src-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "srv-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore(File(app.cacheDir, "src-${UUID.randomUUID()}"), cipher); storeField.set(null, store)
    }
    @After fun cleanup() { controllers.forEach { it.close() }; storeField.set(null, null); store.root.deleteRecursively(); ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete() }

    private fun recording(): String { val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete")); return id }
    private fun waitUntil(what: String, test: () -> Boolean) = awaitTrue(what, seen = { controllers.lastOrNull()?.state?.value?.let { "${it.phase} message=${it.message} privateSession=${it.privateSession}" } }, condition = test)
    private fun recoverPending(c: StudioController) = (StudioController::class.java.getDeclaredField("recoverPending").apply { isAccessible = true }.get(c) as java.util.concurrent.atomic.AtomicBoolean).get()
    private var cleanups = 0

    private fun controller(): StudioController {
        val p = ProviderProfile("cleanup", "Cleanup", "text", "chat", "https://cleanup.local/v1", "model", allowNoKey = true)
        app.saveConnection(p, ""); PolishFlows.choose(app, true, p.id, p.model)
        val route = StudioRoute(false, "whisper-large-v3", "Fixture GPU", automaticCleanup = CleanupRouting.capture(app))
        cleanups = 0
        return main.own(StudioController(app, repo, { error("no mic") }, StudioSpeechProcessor { _, _ -> StudioText("um hello world") }, { route }, { true },
            DictationCleaner { doc, _, _, _, _ -> cleanups++; DictationCleanupResult(doc.preview(true), "cleaned") }, overrideRoute = { route })).also { controllers += it }
    }

    private fun rerun(source: String, noteId: String? = null, id: String = recording(), saveNote: Boolean = true): Pair<StudioController, String> {
        if (saveNote) runBlocking { assertTrue(repo.save(TranscriptEntry(id = noteId ?: id, text = "old words", recordingId = id, source = source), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), noteId ?: id)
        // The note's source is read off the main thread, and nothing starts before it answers.
        waitUntil("started") { dispatcher.scheduler.runCurrent(); c.state.value.phase != StudioPhase.IDLE }
        return c to id
    }

    @Test fun `a shared_local note is transcribed again as shared_local, with no polishing and no snippets or voice command phrase`() = runTest(dispatcher) {
        val (c, id) = rerun(TranscriptSource.SHARED_LOCAL)
        assertEquals(TranscriptSource.SHARED_LOCAL, c.state.value.source); assertNull(c.state.value.commandPhrase)
        waitUntil("ready") { runCurrent(); c.state.value.phase == StudioPhase.READY }
        assertEquals("polishing is off for another person's words", 0, cleanups)
        assertEquals(TranscriptSource.SHARED_LOCAL, repo.entry(id)!!.source); assertEquals("um hello world", repo.entry(id)!!.text)
        assertEquals("the state a Studio tool reads", TranscriptSource.SHARED_LOCAL, c.state.value.source)
    }
    @Test fun `a shared note keeps shared, and an ordinary note is still studio and still polishes`() = runTest(dispatcher) {
        val (shared, sid) = rerun(TranscriptSource.SHARED)
        assertEquals(TranscriptSource.SHARED, shared.state.value.source)
        waitUntil("shared ready") { runCurrent(); shared.state.value.phase == StudioPhase.READY }; assertEquals(0, cleanups)
        val (own, oid) = rerun("studio")
        assertEquals("studio", own.state.value.source)
        waitUntil("own ready") { runCurrent(); own.state.value.phase == StudioPhase.READY }
        assertTrue("an ordinary note is polished as before", cleanups > 0); assertEquals("studio", repo.entry(oid)!!.source); assertNotNull(sid)
    }
    @Test fun `a recording of a shared file whose note was never written takes its source from the job`() = runTest(dispatcher) {
        val id = recording()
        ShareJobs.get(app).add(ShareJob(id, ShareDestination.NO_CLOUD, "en", 1, ShareState.PAUSED_ASK, failure = ShareFailure.ROUTE_NONE))
        val (c, _) = rerun("studio", id = id, saveNote = false)
        assertEquals(TranscriptSource.SHARED_LOCAL, c.state.value.source)
        assertEquals(TranscriptSource.SHARED, ShareJob(id, ShareDestination.FLOW, "en", 1).noteSource())
        assertEquals("studio", SharedSources.of(repo, app, "nobody", "nobody"))
    }
    @Test fun `no automatic title is made for a shared note`() = runTest(dispatcher) {
        // The title rule reads the entry's source, which is now the note's.
        val (c, id) = rerun(TranscriptSource.SHARED_LOCAL)
        waitUntil("ready") { runCurrent(); c.state.value.phase == StudioPhase.READY }
        assertFalse(TranscriptSource.isOwnVoice(repo.entry(id)!!.source))
    }
    @Test fun `nothing starts until the source has been read, and a second tap while it is read starts no second run`() = runTest(dispatcher) {
        val id = recording()
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = TranscriptSource.SHARED_LOCAL), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        assertEquals("the read is still pending, so the session has not started", StudioPhase.IDLE, c.state.value.phase)
        waitUntil("started") { dispatcher.scheduler.runCurrent(); c.state.value.phase != StudioPhase.IDLE }
        assertEquals(TranscriptSource.SHARED_LOCAL, c.state.value.source)
        waitUntil("ready") { runCurrent(); c.state.value.phase == StudioPhase.READY }
        assertEquals(0, cleanups)
    }
    @Test fun `turning Private session on while the source is read changes nothing, and the run is not private`() = runTest(dispatcher) {
        val id = recording()
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = "studio"), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        c.privateSession(true)
        assertFalse("the switch is refused while the read is pending", c.state.value.privateSession)
        waitUntil("started") { dispatcher.scheduler.runCurrent(); c.state.value.phase != StudioPhase.IDLE }
        assertFalse(c.state.value.privateSession)
        waitUntil("ready") { runCurrent(); c.state.value.phase == StudioPhase.READY }
        assertFalse(c.state.value.privateSession)
    }
    @Test fun `a Private session switched on while the source is read stops the run and shows the message`() = runTest(dispatcher) {
        val id = recording()
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = "studio"), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        c.setPrivateSessionForTest(true)
        // The note's source is read on an IO thread and the answer comes back through the test dispatcher: wait for the refusal itself.
        awaitTrue("the Private refusal message", seen = { "${c.state.value.phase} message=${c.state.value.message}" }) { dispatcher.scheduler.runCurrent(); c.state.value.message == StudioController.PRIVATE_RECOVER_MESSAGE }
        dispatcher.scheduler.runCurrent()
        assertEquals(StudioPhase.IDLE, c.state.value.phase)
        assertEquals(StudioController.PRIVATE_RECOVER_MESSAGE, c.state.value.message)
        assertEquals("no run started, so nothing was polished", 0, cleanups)
    }
    @Test fun `refusing the Private switch while the source is read tells the user to wait`() = runTest(dispatcher) {
        val id = recording()
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = "studio"), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        c.privateSession(true)
        assertEquals(StudioController.RECOVER_WAIT_MESSAGE, c.state.value.message)
    }
    @Test fun `a Cancel while the source is read means the run never starts`() = runTest(dispatcher) {
        val id = recording()
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = "studio"), repo.policy())) }
        val c = controller()
        c.recover(store.get(id), RouteOverride(null, PolishChoice.AsNow), id)
        c.cancel()
        // The read still ends on its IO thread; wait for it, so that a run that wrongly started after the Cancel would show here.
        awaitTrue("the pending source read to end", seen = { "${c.state.value.phase} pending=${recoverPending(c)}" }) { dispatcher.scheduler.runCurrent(); !recoverPending(c) }
        dispatcher.scheduler.runCurrent()
        assertEquals(StudioPhase.IDLE, c.state.value.phase)
    }
}
