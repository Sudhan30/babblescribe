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

/**
 * Retry after a refused model on Transcribe again keeps the polishing the person chose on purpose, never "as now" on another person's words,
 * and still runs the privacy gate on the route it sends (security review of the retry rule, L1 and the gate test of L2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetryPolishAfterModelChangeTest {
    private val dispatcher = StandardTestDispatcher()
    @get:Rule val main = MainDispatcherRule(dispatcher)
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var store: VoiceRecordingStore
    private val controllers = mutableListOf<StudioController>()
    private var cleanups = 0

    private class Engine(private val refuse: Boolean) : SpeechEngine {
        override val caps = EngineCaps(null, null, true, true, null, EngineNetwork.PRIVATE)
        override suspend fun transcribe(req: SpeechRequest, deadline: StepDeadline): SpeechOutcome =
            if (refuse) SpeechOutcome.Failed(FailureKind.BAD_REQUEST, Delivery.NOT_SENT, null, 400, "model refused", modelHint = true) else SpeechOutcome.Text("part", null)
    }
    private fun speechRoute(engine: SpeechEngine, model: String, cleanup: DictationCleanupRoute?, cloudAllowed: Boolean): StudioRoute {
        val server = ServerConfig(baseUrl = "https://a.example/v1", model = model)
        val json = org.json.JSONObject().put("id", "svc").put("base_url", "https://a.example/v1").put("model", model).toString()
        val step = RouteStep(FlowStep("svc", addedAt = 1, id = "s-svc", model = model), "Svc", model, engine, server, "k1", json)
        return StudioRoute(false, model, "Svc", server, "k1", steps = listOf(step), run = FlowRun(), fingerprint = "fp:$model", automaticCleanup = cleanup, cloudAllowed = cloudAllowed)
    }

    @Before fun setup() {
        StudioSeams.sourceReadOffMain = true
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        app.appPrefs().edit().clear().commit()
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "rp-${UUID.randomUUID()}.db"), cipher), null, NoteVersions(NoteVersionDatabase(app, "rpv-${UUID.randomUUID()}.db"), cipher))
        store = VoiceRecordingStore.createForTest(File(app.cacheDir, "rp-${UUID.randomUUID()}"), cipher)
    }
    @After fun cleanup() { controllers.forEach { it.close() }; VoiceRecordingStore.resetForTest(); store.root.deleteRecursively(); ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete() }

    /** A polishing connection at [url], returned as the route the flow would capture before any gate. */
    private fun polishRoute(url: String): DictationCleanupRoute {
        val p = ProviderProfile("cleanup", "Cleanup", "text", "chat", url, "model", allowNoKey = true)
        app.saveConnection(p, ""); PolishFlows.choose(app, true, p.id, p.model)
        return CleanupRouting.captureUngated(app)!!
    }

    /** Recovers a note, lets the speech model be refused, then Retry on a route that differs only in the model. Returns the controller once the retry has finished. */
    private fun TestScope.refusedThenRetried(source: String, polish: PolishChoice, cleanup: DictationCleanupRoute, cloudAllowed: Boolean = true): StudioController {
        val id = UUID.randomUUID().toString(); store.create(id, 16000); store.append(id, TestPcm.speech1s()); store.update(store.get(id).copy(status = "complete"))
        runBlocking { assertTrue(repo.save(TranscriptEntry(id = id, text = "old words", recordingId = id, source = source), repo.policy())) }
        var current = speechRoute(Engine(true), "m1", cleanup, cloudAllowed)
        cleanups = 0
        val c = main.own(StudioController(app, repo, { error("no mic") }, RoutedSpeech(app), { current }, { true },
            DictationCleaner { doc, _, _, _, _ -> cleanups++; DictationCleanupResult(doc.preview(true), "cleaned") }, overrideRoute = { current })).also { controllers += it }
        c.recover(store.get(id), RouteOverride(null, polish), id)
        awaitTrue("refused", seen = { "${c.state.value.phase} ${c.state.value.message}" }) { dispatcher.scheduler.runCurrent(); c.state.value.phase == StudioPhase.ERROR }
        assertTrue(c.state.value.retry); assertTrue(c.state.value.failure?.modelHint == true)
        current = speechRoute(Engine(false), "m2", cleanup, cloudAllowed)
        c.retry()
        awaitTrue("ready", seen = { "${c.state.value.phase} ${c.state.value.message}" }) { dispatcher.scheduler.runCurrent(); c.state.value.phase == StudioPhase.READY }
        return c
    }

    @Test fun `a polishing connection chosen on purpose still polishes a shared note after Retry with another model`() = runTest(dispatcher) {
        val cleanup = polishRoute("https://cleanup.local/v1")
        refusedThenRetried(TranscriptSource.SHARED, PolishChoice.Step("cleanup", "model"), cleanup)
        assertTrue("the chosen polishing ran", cleanups > 0)
    }
    @Test fun `polishing as now stays off for a shared note after Retry with another model`() = runTest(dispatcher) {
        val cleanup = polishRoute("https://cleanup.local/v1")
        refusedThenRetried(TranscriptSource.SHARED, PolishChoice.AsNow, cleanup)
        assertEquals(0, cleanups)
    }
    @Test fun `the privacy gate still strips a cloud polishing connection from the retry route`() = runTest(dispatcher) {
        // Not a private take and not a shared note: only the gate keeps a cloud polishing step out when the flow forbids the cloud.
        val cloud = polishRoute("https://api.cloud-service.example/v1")
        refusedThenRetried("studio", PolishChoice.Step("cleanup", "model"), cloud, cloudAllowed = false)
        assertEquals("a cloud polishing connection never ran", 0, cleanups)
    }
}
