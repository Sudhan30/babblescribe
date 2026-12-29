package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator

/** The import lane's runner, with a fake decoder, fake routes, a fake gate and a fake clock. The recordings are the real encrypted store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShareImportRuntimeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val base = File(app.cacheDir, "share-runner-${UUID.randomUUID()}")
    private lateinit var store: VoiceRecordingStore
    private lateinit var jobs: ShareJobs
    private lateinit var notes: FakeNotes
    private lateinit var gate: FakeGate
    private val changes = mutableListOf<ShareJob>()
    private val dropped = mutableListOf<String>()

    @Before fun setUp() {
        LiveWork.clearForTest()
        store = VoiceRecordingStore(File(base, "voice-library"), AesHistoryCipher { KeyGenerator.getInstance("AES").generateKey() })
        jobs = ShareJobs(File(base, "share-jobs.json"))
        notes = FakeNotes(); gate = FakeGate()
    }
    @After fun tearDown() { LiveWork.clearForTest(); ShareImportRuntime.resetForTest(); base.deleteRecursively() }

    // ---- fakes ---------------------------------------------------------------------------------------------------------------------------------

    private class FakeGate : ShareGate {
        @Volatile var take = false
        val holds = mutableListOf<Long>(); val releases = mutableListOf<Boolean>()
        override fun takeActive() = take
        override fun holdServer(ms: Long) { holds += ms }
        override fun releaseServer(answered: Boolean) { releases += answered }
    }

    private class FakeNotes : ShareNotes {
        val saved = mutableListOf<TranscriptEntry>()
        var next = TranscriptRepository.ProgressSave.SAVED
        /** What each note holds now. A test sets one to say a note existed before the run. */
        val current = mutableMapOf<String, String>()
        /** The whole of each note a run saved or a test wrote. [current] is its text, which a test may change on its own, as an edit does. */
        val entries = mutableMapOf<String, TranscriptEntry>()
        /** A note an earlier run saved when it held [pieces] pieces. */
        fun put(id: String, text: String, pieces: Int) { current[id] = text; entries[id] = TranscriptEntry(id = id, text = text, segmentCount = pieces) }
        /** The history epoch now; a test raises it to say Clear history ran. */
        var epoch = 0L
        var historyOn = true
        val epochsSaved = mutableListOf<Long>()
        /** Runs at every save, numbered from 0, before and after it writes. A test throws from one to stop the job between two steps. */
        var saveCalls = 0
        var beforeSave: (Int) -> Unit = {}
        var afterSave: (Int) -> Unit = {}
        override suspend fun entry(id: String): TranscriptEntry? = current[id]?.let { (entries[id] ?: TranscriptEntry(id = id, text = it)).copy(text = it) }
        override suspend fun epoch(): Long = epoch
        override suspend fun valid(epoch: Long): Boolean = historyOn && epoch == this.epoch
        override suspend fun save(entry: TranscriptEntry, expectedText: String?, epoch: Long): TranscriptRepository.ProgressSave {
            val call = saveCalls++
            beforeSave(call)
            epochsSaved += epoch
            if (!valid(epoch)) return TranscriptRepository.ProgressSave.REFUSED
            // As the real repository: a note that is not what the caller last wrote is not overwritten.
            if (next != TranscriptRepository.ProgressSave.SAVED) return next
            if (current[entry.id] != expectedText) return TranscriptRepository.ProgressSave.CHANGED
            saved += entry; current[entry.id] = entry.text; entries[entry.id] = entry
            afterSave(call)
            return next
        }
    }

    /** Scripted route: [script] gets the piece index and the call number of that index. */
    private class FakeRoute(val traceRows: List<SpeechStepRow> = emptyList(), val script: suspend (Int, Int) -> PieceResult) : ShareRoute {
        override var fingerprint = "fp-1"
        val calls = mutableListOf<Int>(); val perIndex = mutableMapOf<Int, Int>()
        var releases = 0; var closed = 0
        override val runId = "run"
        var vocabulary = emptyList<String>()
        override fun correct(text: String, checkpoint: () -> Unit) = DictionaryCorrector(vocabulary).correct(text, checkpoint)
        override suspend fun piece(pcm: ByteArray, index: Int): PieceResult { calls += index; val n = perIndex.merge(index, 1, Int::plus)!! - 1; return script(index, n) }
        override fun releasePhone() { releases++ }
        override fun trace() = traceRows
        override fun close() { closed++ }
    }

    private class FakeDecoder(private val store: VoiceRecordingStore, private val seconds: Int, private val result: DecodeResult? = null) : ShareDecoder {
        var calls = 0
        override fun decode(job: ShareJob, cancelled: () -> Boolean): DecodeResult {
            calls++
            if (result != null && result !is DecodeResult.Ok) return result
            val target = ImportRecordingStaging(store, job.id)
            try {
                var left = seconds
                while (left > 0) { val n = minOf(30, left); target.append(ByteArray(n * 32_000)); left -= n }
                target.commit()
            } finally { target.close() }
            return DecodeResult.Ok(seconds * 1000L, false)
        }
    }

    private fun text(s: String) = PieceResult.Text(s, "en", "This phone", "model-x", onPhone = true)

    private fun deps(
        decoder: ShareDecoder = FakeDecoder(store, 90), route: ShareRoute? = FakeRoute { i, _ -> text("word$i") },
        sleep: suspend (Long) -> Unit = {}, waitForServer: suspend () -> Unit = {}, abandoned: () -> Boolean = { false },
        cancelRequested: (String) -> Boolean = { false }, route2: ((ShareJob) -> ShareRoute?)? = null, fingerprint: ((ShareJob) -> String?)? = null,
        clock: () -> Long = { 0L }, stepsFailed: (List<SpeechStepRow>) -> Unit = {}, stepWorked: (String) -> Unit = {},
    ) = ShareDeps(
        jobs = jobs, recordings = store, decoder = decoder, route = route2 ?: { route }, currentFingerprint = fingerprint, notes = notes, gate = gate,
        noteTitle = { ms -> "Shared voice note, ${ShareTitles.clock(ms)}" }, dropStaged = { dropped += it }, waitForServer = waitForServer,
        sleep = sleep, clock = clock, onChange = { changes += it }, abandoned = abandoned, cancelRequested = cancelRequested,
        stepsFailed = stepsFailed, stepWorked = stepWorked,
    )

    private fun add(destination: ShareDestination = ShareDestination.FLOW, id: String = "job-${UUID.randomUUID()}", state: ShareState = ShareState.STAGED): ShareJob {
        val job = ShareJob(id, destination, "en", 1_000, state, historyEpoch = 0)
        assertTrue(jobs.add(job)); return job
    }

    private fun run(id: String, d: ShareDeps) = runBlocking { withTimeout(20_000) { ShareImportRunner(d).run(id) } }

    @Test fun `a job that waited for the server takes its route from the settings as they are then`() {
        val job = add(ShareDestination.NO_CLOUD)
        var server = "fp-1"
        val old = FakeRoute { _, _ -> PieceResult.Waiting }
        val new = FakeRoute { i, _ -> text("word$i") }.also { it.fingerprint = "fp-2" }
        val result = run(job.id, deps(
            decoder = FakeDecoder(store, 30), route2 = { if (server == "fp-1") old else new }, fingerprint = { server },
            // The server is forgotten while the job waits for it.
            waitForServer = { server = "fp-2" },
        ))
        assertTrue(result is ShareRunResult.Done)
        assertEquals("the forgotten server's route is not asked again", listOf(0), old.calls)
        assertEquals(listOf(0), new.calls)
        assertEquals(1, old.closed)
    }

    @Test fun `a queued file that runs while history is off pauses and keeps its staged copy`() {
        val job = add(state = ShareState.QUEUED); val decoder = FakeDecoder(store, 30)
        notes.historyOn = false
        assertTrue(run(job.id, deps(decoder = decoder)) is ShareRunResult.PausedAsk)
        assertEquals(ShareState.PAUSED_ASK, jobs.get(job.id)?.state)
        assertEquals(0, decoder.calls); assertEquals(emptyList<String>(), dropped)
    }

    @Test fun `a file shared before history was cleared is never decoded`() {
        val job = add(state = ShareState.QUEUED); val decoder = FakeDecoder(store, 30)
        notes.epoch = 1
        val result = run(job.id, deps(decoder = decoder))
        assertEquals(ShareFailure.HISTORY_OFF, (result as ShareRunResult.Failed).code)
        assertEquals(0, decoder.calls)
        assertFalse(store.exists(job.id))
    }

    // ---- the whole path --------------------------------------------------------------------------------------------------------------------------

    @Test fun `a file is decoded, transcribed piece by piece, saved as a note and marked done`() {
        val job = add()
        val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(route = route))
        assertTrue(result is ShareRunResult.Done)
        assertEquals(listOf(0, 1, 2), route.calls)
        val done = jobs.get(job.id)!!
        assertEquals(ShareState.DONE, done.state); assertEquals(3, done.piecesDone); assertEquals(3, done.piecesTotal); assertEquals("This phone", done.provider)
        assertEquals("word0 word1 word2", notes.saved.last().text)
        assertEquals("after the decode and again at the end", listOf(job.id, job.id), dropped)
        assertEquals(1, route.closed)
    }

    @Test fun `a shared file shows the saved spelling, keeps what was recognised, and corrects a resumed piece once`() {
        val job = add()
        FakeDecoder(store, 90).decode(job) { false }
        // An earlier run saved piece 0, already corrected once. A second pass over it would turn "red sky" into "Blue Sky".
        store.text(job.id, 0, StudioText("redd sky", "red sky"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesDone = 1, piecesTotal = 3) }
        notes.put(job.id, "red sky", 1)
        val route = FakeRoute { i, _ -> text("redd $i") }.apply { vocabulary = listOf("red | redd", "Blue Sky | red sky") }
        assertTrue(run(job.id, deps(route = route)) is ShareRunResult.Done)
        assertEquals("red sky red 1 red 2", notes.saved.last().text)
        assertEquals("redd sky redd 1 redd 2", notes.saved.last().original)
        assertEquals("red 2", store.text(job.id, 2).text); assertEquals("redd 2", store.text(job.id, 2).original)
    }

    @Test fun `the first text is saved after piece 1, before piece 2 is sent`() {
        val job = add()
        var savedWhenSecondPieceStarted = -1
        lateinit var route: FakeRoute
        route = FakeRoute { i, _ -> if (i == 1) savedWhenSecondPieceStarted = notes.saved.size; text("word$i") }
        run(job.id, deps(route = route))
        assertEquals(1, savedWhenSecondPieceStarted)
        assertEquals(listOf("word0", "word0 word1", "word0 word1 word2"), notes.saved.map { it.text })
    }

    @Test fun `a piece with no speech is saved empty and a file with none at all fails with NO_SPEECH`() {
        val job = add()
        val result = run(job.id, deps(route = FakeRoute { _, _ -> PieceResult.Empty }))
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.NO_SPEECH)
        assertEquals(ShareState.FAILED, jobs.get(job.id)!!.state); assertTrue(notes.saved.isEmpty())
        // A tag only piece counts as empty too.
        val second = add()
        val tags = run(second.id, deps(route = FakeRoute { _, _ -> text("[Music]") }))
        assertTrue(tags is ShareRunResult.Failed)
    }

    // ---- dictation first ---------------------------------------------------------------------------------------------------------------------------

    @Test fun `while a take is live nothing is sent and the job resumes at the same piece after it`() {
        val job = add()
        val liveAtCall = mutableListOf<Boolean>()
        var sleeps = 0
        lateinit var route: FakeRoute
        val releasesAtCall = mutableListOf<Int>()
        route = FakeRoute { i, _ -> liveAtCall += gate.take; releasesAtCall += route.releases; text("word$i") }
        gate.take = true
        val d = deps(route = route, sleep = { sleeps++; if (sleeps == 3) gate.take = false })
        val result = run(job.id, d)
        assertTrue(result is ShareRunResult.Done)
        assertEquals("every piece was sent only after the take ended", listOf(false, false, false), liveAtCall)
        assertEquals(listOf(0, 1, 2), route.calls)
        assertTrue("the phone model was given back before the first piece was sent", releasesAtCall.first() >= 1)
        assertTrue(changes.any { it.state == ShareState.PAUSED_FOR_DICTATION })
        assertEquals(ShareState.RUNNING, changes.first { it.state == ShareState.PAUSED_FOR_DICTATION }.let { changes[changes.indexOf(it) + 1].state })
    }

    @Test fun `a take that starts between two pieces holds the next piece and resumes with it`() {
        val job = add()
        val liveAtCall = mutableListOf<Pair<Int, Boolean>>()
        var sleeps = 0
        val route = FakeRoute { i, _ -> liveAtCall += i to gate.take; if (i == 0) gate.take = true; text("word$i") }
        val d = deps(route = route, sleep = { sleeps++; if (sleeps == 2) gate.take = false })
        run(job.id, d)
        assertEquals(listOf(0 to false, 1 to false, 2 to false), liveAtCall)
        assertEquals("piece 0 was saved before the pause and kept", "word0", notes.saved.first().text)
    }

    @Test fun `a route that reports Paused is asked again at the same piece`() {
        val job = add()
        val route = FakeRoute { i, n -> if (i == 1 && n == 0) PieceResult.Paused else text("word$i") }
        run(job.id, deps(route = route))
        assertEquals(listOf(0, 1, 1, 2), route.calls)
    }

    @Test fun `the job is live for the whole run and not after it, however it ends`() {
        val job = add()
        val seen = mutableListOf<Boolean>()
        run(job.id, deps(route = FakeRoute { i, _ -> seen += LiveWork.jobs.value.any { it.id == job.id && it.kind == LiveKind.SHARE_IMPORT }; text("w$i") }))
        assertEquals(listOf(true, true, true), seen); assertFalse(LiveWork.isLive(job.id))
        val failing = add()
        run(failing.id, deps(route = FakeRoute { _, _ -> PieceResult.Failed(ShareFailure.ROUTE_ALL_FAILED) }))
        assertFalse(LiveWork.isLive(failing.id))
        val decodeFails = add()
        run(decodeFails.id, deps(decoder = FakeDecoder(store, 60, DecodeResult.Failed)))
        assertFalse(LiveWork.isLive(decodeFails.id))
    }

    // ---- waiting and failing ---------------------------------------------------------------------------------------------------------------------

    @Test fun `a route that must wait puts the job in WAITING_FOR_SERVER and asks the same piece again after the wait`() {
        val job = add(ShareDestination.NO_CLOUD)
        var waits = 0
        val route = FakeRoute { i, n -> if (i == 0 && n < 2) PieceResult.Waiting else text("word$i") }
        val d = deps(route = route, waitForServer = { waits++ })
        val result = run(job.id, d)
        assertTrue(result is ShareRunResult.Done)
        assertEquals(2, waits); assertEquals(listOf(0, 0, 0, 1, 2), route.calls)
        assertEquals(2, changes.count { it.state == ShareState.WAITING_FOR_SERVER })
        assertTrue("the phone model is given back while waiting", route.releases >= 2)
    }

    @Test fun `a failed piece fails the job with the route's code and keeps the pieces already saved`() {
        val job = add()
        val route = FakeRoute { i, _ -> if (i == 1) PieceResult.Failed(ShareFailure.ROUTE_ALL_FAILED) else text("word$i") }
        val result = run(job.id, deps(route = route))
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.ROUTE_ALL_FAILED)
        val failed = jobs.get(job.id)!!
        assertEquals(ShareState.FAILED, failed.state); assertEquals(ShareFailure.ROUTE_ALL_FAILED, failed.failure); assertEquals(1, failed.piecesDone)
        assertEquals("word0", notes.saved.last().text)
    }

    @Test fun `a note is titled with the exact length, so clips of different lengths read differently (W-007)`() {
        val job = add()
        run(job.id, deps(decoder = FakeDecoder(store, 11)))
        assertEquals("Shared voice note, 0:11", notes.saved.last().title)
        val other = add()
        run(other.id, deps(decoder = FakeDecoder(store, 25)))
        assertEquals("Shared voice note, 0:25", notes.saved.last().title)
    }

    @Test fun `a failed piece hands the failed steps to the flow, and a piece that works clears its step (W-013)`() {
        val job = add()
        val row = SpeechStepRow(1, 1, "OpenAI", "gpt", SpeechStepRow.FAILED, "KEY_REJECTED", 401, 10, 1000, false)
        val seen = mutableListOf<List<SpeechStepRow>>()
        val route = FakeRoute(listOf(row)) { _, _ -> PieceResult.Failed(ShareFailure.ROUTE_KEY_REJECTED) }
        val result = run(job.id, deps(route = route, stepsFailed = { seen += it }))
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.ROUTE_KEY_REJECTED)
        assertEquals(ShareFailure.ROUTE_KEY_REJECTED, jobs.get(job.id)!!.failure)
        assertEquals(listOf(listOf(row)), seen)
        val worked = mutableListOf<String>()
        run(add().id, deps(stepWorked = { worked += it }))
        assertEquals(listOf("This phone"), worked.distinct())
    }

    @Test fun `no route pauses the job to ask instead of failing it`() {
        val job = add()
        val none = run(job.id, deps(route = null))
        assertTrue(none is ShareRunResult.PausedAsk)
        assertEquals(ShareState.PAUSED_ASK, jobs.get(job.id)!!.state); assertEquals(ShareFailure.ROUTE_NONE, jobs.get(job.id)!!.failure)
        val second = add()
        val viaPiece = run(second.id, deps(route = FakeRoute { _, _ -> PieceResult.Failed(ShareFailure.ROUTE_NONE) }))
        assertTrue(viaPiece is ShareRunResult.PausedAsk); assertEquals(ShareState.PAUSED_ASK, jobs.get(second.id)!!.state)
    }

    @Test fun `every decode failure becomes its code, drops the staged bytes and builds no route`() {
        mapOf(
            DecodeResult.NoAudio to ShareFailure.DECODE_NO_AUDIO, DecodeResult.HasVideo to ShareFailure.DECODE_HAS_VIDEO,
            DecodeResult.Failed to ShareFailure.DECODE_FAILED, DecodeResult.Stalled to ShareFailure.DECODE_STALLED,
        ).forEach { (decode, code) ->
            val job = add(); var built = 0
            val d = ShareDeps(jobs, store, FakeDecoder(store, 60, decode), { built++; null }, notes, gate, { "t" }, { dropped += it }, {}, onChange = { changes += it })
            val result = run(job.id, d)
            assertTrue("$decode", result is ShareRunResult.Failed && result.code == code)
            assertEquals(code, jobs.get(job.id)!!.failure); assertEquals(0, built); assertTrue(dropped.contains(job.id)); assertFalse(store.exists(job.id))
        }
    }

    @Test fun `history turned off while a job runs fails it with SHARE_HISTORY_OFF`() {
        val job = add()
        notes.next = TranscriptRepository.ProgressSave.REFUSED
        val result = run(job.id, deps())
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.HISTORY_OFF)
    }

    @Test fun `a note the user edited meanwhile is never written again but the job finishes`() {
        val job = add()
        notes.next = TranscriptRepository.ProgressSave.CHANGED
        val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(route = route))
        assertTrue(result is ShareRunResult.Done)
        assertTrue(notes.saved.isEmpty()); assertEquals(listOf(0, 1, 2), route.calls)
    }

    // ---- security review fixes ---------------------------------------------------------------------------------------------------------------------

    @Test fun `Clear history during the decode leaves no note and sends no audio`() {
        val job = add()
        val clearing = object : ShareDecoder {
            val inner = FakeDecoder(store, 90)
            override fun decode(job: ShareJob, cancelled: () -> Boolean): DecodeResult = inner.decode(job, cancelled).also { notes.epoch++ }
        }
        val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(decoder = clearing, route = route))
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.HISTORY_OFF)
        assertTrue(notes.saved.isEmpty()); assertTrue(route.calls.isEmpty())
    }

    @Test fun `Clear history while a job waits for a tap stops the resume before any audio is sent`() {
        val job = add()
        FakeDecoder(store, 90).decode(job) { false }
        store.text(job.id, 0, StudioText("early words"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesDone = 1, piecesTotal = 3) }
        notes.put(job.id, "early words", 1); notes.epoch++
        val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(route = route))
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.HISTORY_OFF)
        assertTrue(notes.saved.isEmpty()); assertTrue(route.calls.isEmpty())
    }

    @Test fun `a note deleted while the job waits for a tap is never created again`() {
        val job = add()
        FakeDecoder(store, 90).decode(job) { false }
        store.text(job.id, 0, StudioText("early words"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesDone = 1, piecesTotal = 3) }
        // No note in the fake: the user deleted it.
        val result = run(job.id, deps(route = FakeRoute { i, _ -> text("word$i") }))
        assertTrue(result is ShareRunResult.Done)
        assertTrue("nothing was written", notes.saved.isEmpty())
    }

    @Test fun `every save carries the epoch the job was created in`() {
        val job = add()
        run(job.id, deps())
        assertTrue(notes.epochsSaved.isNotEmpty() && notes.epochsSaved.all { it == 0L })
    }

    @Test fun `a job file from before the epoch field existed still reads and takes the epoch seen at its first run`() {
        val old = ShareJob.parse(ShareJob("old", ShareDestination.FLOW, "en", 1_000).json().also { it.remove("history_epoch") })!!
        assertEquals(ShareJob.NO_EPOCH, old.historyEpoch)
        assertEquals(7L, ShareJob.parse(old.copy(historyEpoch = 7).json())!!.historyEpoch)
        val job = ShareJob("legacy", ShareDestination.FLOW, "en", 1_000); assertTrue(jobs.add(job))
        notes.epoch = 3
        run(job.id, deps())
        assertEquals(3L, jobs.get(job.id)!!.historyEpoch)
    }

    @Test fun `a connection edited mid job rebuilds the route and the old one gets no more audio`() {
        val job = add()
        val first = FakeRoute { i, _ -> text("a$i") }
        val second = FakeRoute { i, _ -> text("b$i") }.also { it.fingerprint = "fp-2" }
        var fp = "fp-1"
        val firstWithEdit = object : ShareRoute by first {
            override suspend fun piece(pcm: ByteArray, index: Int): PieceResult = first.piece(pcm, index).also { fp = "fp-2" }
        }
        val result = run(job.id, deps(route2 = { if (fp == "fp-1") firstWithEdit else second }, fingerprint = { fp }))
        assertTrue(result is ShareRunResult.Done)
        assertEquals(listOf(0), first.calls); assertEquals(listOf(1, 2), second.calls); assertEquals(1, first.closed)
    }

    @Test fun `a connection deleted or turned off mid job pauses the job with ROUTE_NONE and sends nothing more`() {
        val job = add()
        var fp: String? = "fp-1"
        val first = FakeRoute { i, _ -> text("a$i") }
        val route = object : ShareRoute by first {
            override suspend fun piece(pcm: ByteArray, index: Int): PieceResult = first.piece(pcm, index).also { fp = null }
        }
        val result = run(job.id, deps(route = route, fingerprint = { fp }))
        assertTrue(result is ShareRunResult.PausedAsk)
        assertEquals(ShareFailure.ROUTE_NONE, jobs.get(job.id)!!.failure); assertEquals(listOf(0), first.calls); assertEquals(1, first.closed)
    }

    @Test fun `a changed route that cannot be built pauses the job with ROUTE_NONE`() {
        val job = add()
        var fp = "fp-1"
        val first = FakeRoute { i, _ -> text("a$i") }
        val route = object : ShareRoute by first {
            override suspend fun piece(pcm: ByteArray, index: Int): PieceResult = first.piece(pcm, index).also { fp = "fp-9" }
        }
        var builds = 0
        val result = run(job.id, deps(route2 = { builds++; if (builds == 1) route else null }, fingerprint = { fp }))
        assertTrue(result is ShareRunResult.PausedAsk)
        assertEquals(ShareFailure.ROUTE_NONE, jobs.get(job.id)!!.failure); assertEquals(listOf(0), first.calls)
    }

    @Test fun `an unchanged fingerprint keeps the one route for the whole job`() {
        val job = add()
        var builds = 0; val route = FakeRoute { i, _ -> text("w$i") }
        run(job.id, deps(route2 = { builds++; route }, fingerprint = { "fp-1" }))
        assertEquals(1, builds); assertEquals(listOf(0, 1, 2), route.calls)
    }

    @Test fun `the start up recovery leaves the job a runner of this process holds alone`() {
        val held = add(state = ShareState.RUNNING); val other = add(state = ShareState.RUNNING)
        assertEquals(1, jobs.recoverAfterKill(Long.MAX_VALUE, keep = held.id))
        assertEquals(ShareState.RUNNING, jobs.get(held.id)!!.state); assertEquals(ShareState.PAUSED_ASK, jobs.get(other.id)!!.state)
    }

    // ---- the shared note ---------------------------------------------------------------------------------------------------------------------------

    @Test fun `a shared note is not the user's own voice, from the first save to the last`() {
        val flow = add(ShareDestination.FLOW)
        run(flow.id, deps(route = FakeRoute { _, _ -> text("hello new paragraph scratch that world") }))
        val local = add(ShareDestination.NO_CLOUD)
        run(local.id, deps(route = FakeRoute { i, _ -> text("word$i") }))
        val byId = notes.saved.groupBy { it.id }
        byId.getValue(flow.id).forEach {
            assertEquals(TranscriptSource.SHARED, it.source); assertEquals("Shared voice note, 1:30", it.title); assertFalse(TranscriptSource.isOwnVoice(it.source))
            assertEquals("none", it.cleanupOutcome); assertNull(it.cleanupModel); assertNull(it.cleanupProvider); assertEquals(0, it.snippetsUsed)
            assertNull("no automatic title", it.titleSource); assertEquals(flow.id, it.recordingId)
            assertEquals("the words are exactly what the speech step said", "hello new paragraph scratch that world", it.text.lineSequence().first())
        }
        byId.getValue(local.id).forEach { assertEquals(TranscriptSource.SHARED_LOCAL, it.source); assertTrue(TranscriptSource.isKeptOffCloud(it.source)) }
    }

    // ---- resuming and the model --------------------------------------------------------------------------------------------------------------------

    @Test fun `a run after a kill resumes at the next piece and sends no cached piece again`() {
        val job = add()
        // An earlier run decoded the file and saved the text of piece 0, then died.
        FakeDecoder(store, 90).decode(job) { false }
        store.text(job.id, 0, StudioText("early words"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesDone = 1, piecesTotal = 3) }
        notes.put(job.id, "early words", 1)
        val decoder = FakeDecoder(store, 90); val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(decoder = decoder, route = route))
        assertTrue(result is ShareRunResult.Done)
        assertEquals("the file is not decoded twice", 0, decoder.calls); assertEquals(listOf(1, 2), route.calls)
        assertEquals("early words word1 word2", notes.saved.last().text)
    }

    @Test fun `a job that saved its note with new lines still knows it and brings it up to date`() {
        val job = add()
        FakeDecoder(store, 90).decode(job) { false }
        store.text(job.id, 0, StudioText("early words")); store.text(job.id, 1, StudioText("more words"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesDone = 2, piecesTotal = 3) }
        notes.put(job.id, "early words\nmore words", 2)
        assertTrue(run(job.id, deps(decoder = FakeDecoder(store, 90), route = FakeRoute { i, _ -> text("word$i") })) is ShareRunResult.Done)
        assertEquals("early words more words word2", notes.saved.last().text)
    }

    @Test fun `the phone model opens once for the whole job and closes when it ends`() {
        val job = add(ShareDestination.NO_CLOUD)
        var opens = 0
        val wake = FakeWake(); val sessions = java.util.concurrent.CopyOnWriteArrayList<PhoneEngine.Session>()
        val phone = PhoneSide(routeStep("This phone", FakeEngine(EngineNetwork.NONE), phone = true)) { opens++; fakeSession(wake).also { sessions += it } }
        val route = NoCloudRoute(null, phone, setOf("en"), emptyList(), gate)
        run(job.id, deps(route = route))
        // Each session's own signal says its model is gone, however long its load took on the shared thread. The lock goes back in a handler of that signal that
        // can run on another thread a moment later, so wait for the count as well; only then is the exact count meaningful.
        runBlocking { withTimeout(WAIT_MILLIS) { sessions.forEach { it.recognizer.awaitReleased() } } }
        awaitReleases(wake, 1)
        assertEquals(1, opens); assertEquals(1, wake.acquires); assertEquals("released with the model, once", 1, wake.releases)
    }

    @Test fun `a job whose server was forgotten waits for a tap with its audio and says why`() {
        val job = add()
        run(job.id, deps(route = FakeRoute { _, _ -> PieceResult.Failed(ShareFailure.ROUTE_FORGOTTEN) }))
        val after = jobs.get(job.id)!!
        assertEquals(ShareState.PAUSED_ASK, after.state); assertEquals(ShareFailure.ROUTE_FORGOTTEN, after.failure)
        assertTrue(store.exists(job.id))
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        assertEquals(app.getString(R.string.server_forgotten_stopped), ShareText.pausedLine(app, after.failure))
    }

    /** A speech flow of the paired server then a cloud step, as the runner rebuilds it: Forget takes the server out of the next route built. */
    private inner class ServerThenCloud(val server: FakeEngine = FakeEngine { SpeechOutcome.Text("server words", "en") }, val behind: Boolean = false) {
        val cloud = FakeEngine { SpeechOutcome.Text("cloud words", "en") }
        @Volatile var forgot = false
        private fun serverStep() = RouteStep(FlowStep(PAIRED_SERVER_ID, addedAt = 1, id = "s-server"), "GPU", "m", server)
        fun forget() { PairedForgets.removing(null) {}; forgot = true }
        fun flow(): ShareRoute {
            val steps = if (forgot) listOf(routeStep("cloud", cloud)) else if (behind) listOf(routeStep("cloud", cloud), serverStep()) else listOf(serverStep(), routeStep("cloud", cloud))
            return StickyFlowRoute(StudioRoute(false, "m", "p", languages = setOf("en"), steps = steps, run = FlowRun()), gate, FlowExecutor(wait = {}), fingerprint = name())
        }
        fun noCloud(): ShareRoute = if (forgot) flow() else NoCloudRoute(serverStep(), null, setOf("en"), emptyList(), gate, FlowExecutor(wait = {}), { 0L }, fingerprint = name())
        fun name() = if (forgot) "after" else "before"
    }

    private fun assertWaitsForContinue(id: String, f: ServerThenCloud) {
        val after = jobs.get(id)!!
        assertEquals("no request reaches the cloud step before Continue", 0, f.cloud.calls)
        assertEquals(ShareState.PAUSED_ASK, after.state); assertEquals(ShareFailure.ROUTE_FORGOTTEN, after.failure)
        assertTrue(store.exists(id))
    }

    @Test fun `Forget between two pieces pauses the job and Continue takes the route as it is then`() {
        val job = add(); val f = ServerThenCloud()
        val d = deps(route2 = { f.flow() }, fingerprint = { f.name() }, stepWorked = { if (!f.forgot) f.forget() })
        run(job.id, d)
        assertWaitsForContinue(job.id, f)
        assertEquals(1, f.server.calls); assertEquals(1, jobs.get(job.id)!!.piecesDone)
        ShareImportRuntime.resume(app, job.id, jobs, noticeCanceller = {}, starter = {})
        run(job.id, d)
        assertEquals(ShareState.DONE, jobs.get(job.id)!!.state)
        assertEquals(1, f.server.calls); assertEquals(2, f.cloud.calls)
    }

    @Test fun `Forget while a job waits for a dictation pauses it`() {
        val job = add(); val f = ServerThenCloud()
        val d = deps(route2 = { f.flow() }, fingerprint = { f.name() }, stepWorked = { if (!f.forgot) gate.take = true }, sleep = { f.forget(); gate.take = false })
        run(job.id, d)
        assertWaitsForContinue(job.id, f)
        assertEquals(1, f.server.calls)
    }

    @Test fun `Forget while a job waits for the server pauses it`() {
        val job = add(ShareDestination.NO_CLOUD); val f = ServerThenCloud(FakeEngine(EngineNetwork.PRIVATE) { failed(FailureKind.OFFLINE) })
        run(job.id, deps(route2 = { f.noCloud() }, fingerprint = { f.name() }, waitForServer = { f.forget() }))
        assertWaitsForContinue(job.id, f)
        assertEquals(1, f.server.calls)
    }

    @Test fun `a job that Forget paused just before the runner took it is not started`() {
        val job = add(state = ShareState.PAUSED_ASK)
        jobs.update(job.id) { it.copy(failure = ShareFailure.ROUTE_FORGOTTEN) }
        val route = FakeRoute { i, _ -> text("word$i") }
        assertEquals(ShareRunResult.PausedAsk, run(job.id, deps(route = route)))
        assertTrue(route.calls.isEmpty())
        assertEquals(ShareState.PAUSED_ASK, jobs.get(job.id)!!.state)
    }

    /** A job that the server gave one piece of three, waiting for the person's tap. */
    private fun startedJob(f: ServerThenCloud): String {
        val job = add(); var stop = false
        run(job.id, deps(route2 = { f.flow() }, fingerprint = { f.name() }, stepWorked = { stop = true }, abandoned = { stop }))
        assertEquals(1, jobs.get(job.id)!!.piecesDone)
        ShareImportRuntime.resume(app, job.id, jobs, noticeCanceller = {}, starter = {})
        return job.id
    }

    private fun assertContinues(id: String, f: ServerThenCloud) {
        ShareImportRuntime.resume(app, id, jobs, noticeCanceller = {}, starter = {})
        run(id, deps(route2 = { f.flow() }, fingerprint = { f.name() }))
        assertEquals(ShareState.DONE, jobs.get(id)!!.state)
        assertEquals(1, f.server.calls); assertEquals(2, f.cloud.calls)
    }

    @Test fun `Forget while a started job builds its route again pauses it, and Continue goes on`() {
        val f = ServerThenCloud(); val id = startedJob(f)
        run(id, deps(route2 = { f.forget(); f.flow() }, fingerprint = { f.name() }))
        assertWaitsForContinue(id, f)
        assertContinues(id, f)
    }

    @Test fun `a started job picked while the server is being removed waits`() {
        val f = ServerThenCloud(); val id = startedJob(f)
        PairedForgets.removing(null) { f.forgot = true; run(id, deps(route2 = { f.flow() }, fingerprint = { f.name() })) }
        assertWaitsForContinue(id, f)
        assertContinues(id, f)
    }

    @Test fun `a job with no finished piece goes on with the flow as it is when Forget runs while it starts`() {
        val f = ServerThenCloud(); val job = add()
        run(job.id, deps(route2 = { f.forget(); f.flow() }, fingerprint = { f.name() }))
        assertEquals(ShareState.DONE, jobs.get(job.id)!!.state)
        assertEquals(0, f.server.calls); assertEquals(3, f.cloud.calls)
    }

    @Test fun `Forget while the route is checked between two pieces does not move the job on`() {
        val job = add(); val f = ServerThenCloud(); var armed = false
        val d = deps(route2 = { f.flow() }, fingerprint = { if (armed && !f.forgot) f.forget(); f.name() }, stepWorked = { armed = true })
        run(job.id, d)
        assertWaitsForContinue(job.id, f)
        assertEquals(1, f.server.calls)
    }

    @Test fun `a job working on another step goes on when the server is forgotten`() {
        val job = add(); val f = ServerThenCloud(behind = true)
        run(job.id, deps(route2 = { f.flow() }, fingerprint = { f.name() }, stepWorked = { if (!f.forgot) f.forget() }))
        assertEquals(ShareState.DONE, jobs.get(job.id)!!.state)
        assertEquals(3, f.cloud.calls); assertEquals(0, f.server.calls)
    }

    // ---- stopping between two steps: the note ends with every word ---------------------------------------------------------------------------------

    /** The process ends here: not an Exception, so the runner writes nothing on the way out, as after a kill. */
    private class Killed : Error()

    private fun runKilled(id: String, d: ShareDeps) { assertThrows(Killed::class.java) { run(id, d) } }

    private val words = "word0 word1 word2"

    private fun assertFinished(id: String, text: String) {
        assertEquals(ShareState.DONE, jobs.get(id)!!.state)
        assertEquals(text, notes.current[id])
    }

    @Test fun `a note save that fails on a one piece file is made good by the tap to continue`() {
        val job = add()
        notes.beforeSave = { if (it == 0) throw java.io.IOException("storage full") }
        val route = FakeRoute { i, _ -> text("word$i") }
        assertTrue(run(job.id, deps(decoder = FakeDecoder(store, 20), route = route)) is ShareRunResult.PausedAsk)
        assertNull(notes.current[job.id]); assertEquals(0, jobs.get(job.id)!!.piecesDone)
        assertTrue(run(job.id, deps(route = route)) is ShareRunResult.Done)
        assertFinished(job.id, "word0")
        assertEquals("the piece is not sent again", listOf(0), route.calls)
        assertEquals(1, notes.saved.last().segmentCount); assertEquals("This phone", notes.saved.last().provider)
    }

    @Test fun `a job stopped before or after any note save ends with every word in the note`() {
        for (at in 0..2) for (afterWrite in listOf(false, true)) {
            val job = add()
            notes.saveCalls = 0; notes.beforeSave = {}; notes.afterSave = {}
            val kill: (Int) -> Unit = { if (it == at) throw Killed() }
            if (afterWrite) notes.afterSave = kill else notes.beforeSave = kill
            val route = FakeRoute { i, _ -> text("word$i") }
            runKilled(job.id, deps(route = route))
            assertTrue(run(job.id, deps(route = route)) is ShareRunResult.Done)
            assertFinished(job.id, words)
            assertEquals("save $at, after write $afterWrite", listOf(0, 1, 2), route.calls)
            assertEquals(3, notes.saved.last { it.id == job.id }.segmentCount)
        }
    }

    @Test fun `a job stopped again while it brings the note up to date still ends with every word`() {
        val job = add()
        notes.beforeSave = { if (it == 1) throw Killed() }
        runKilled(job.id, deps())
        notes.saveCalls = 0; notes.beforeSave = { if (it == 0) throw Killed() }
        runKilled(job.id, deps())
        notes.beforeSave = {}
        run(job.id, deps())
        assertFinished(job.id, words)
    }

    @Test fun `a note the user edited or deleted is left alone when a cached piece never reached it`() {
        for (change in listOf<(String) -> Unit>({ notes.current[it] = "my own words" }, { notes.current.remove(it) })) {
            val job = add()
            notes.saveCalls = 0; notes.beforeSave = { if (it == 1) throw Killed() }
            runKilled(job.id, deps())
            change(job.id); val left = notes.current[job.id]; val writes = notes.saved.size
            notes.beforeSave = {}
            assertTrue(run(job.id, deps()) is ShareRunResult.Done)
            assertEquals(left, notes.current[job.id]); assertEquals("nothing was written", writes, notes.saved.size)
        }
    }

    @Test fun `once a resume has found the note up to date, deleting it keeps it deleted`() {
        val job = add()
        notes.afterSave = { if (it == 0) throw Killed() }
        runKilled(job.id, deps(decoder = FakeDecoder(store, 20)))
        notes.afterSave = {}
        runKilled(job.id, deps().let { d -> ShareDeps(d.jobs, d.recordings, d.decoder, d.route, d.notes, d.gate, d.noteTitle, { throw Killed() }, d.waitForServer) })
        notes.current.remove(job.id)
        assertTrue(run(job.id, deps()) is ShareRunResult.Done)
        assertNull(notes.current[job.id])
    }

    @Test fun `a job stopped on its last step is not done yet and finishes on the next run`() {
        val job = add()
        FakeDecoder(store, 90).decode(job) { false }
        val d = deps()
        runKilled(job.id, ShareDeps(jobs, store, d.decoder, d.route, notes, gate, d.noteTitle, { throw Killed() }, d.waitForServer))
        assertFalse(jobs.get(job.id)!!.state.finished)
        run(job.id, deps())
        assertFinished(job.id, words)
        assertEquals("complete", store.get(job.id).status)
    }

    @Test fun `what the phone wrote is still known when the job stops before its note`() {
        val job = add(ShareDestination.NO_CLOUD)
        notes.beforeSave = { if (it == 0) throw Killed() }
        runKilled(job.id, deps(decoder = FakeDecoder(store, 20)))
        notes.beforeSave = {}
        run(job.id, deps())
        assertEquals("phone", notes.saved.last().speechMode); assertEquals("This phone", notes.saved.last().provider)
    }

    @Test fun `Clear history while every piece is cached and the note is not written ends the job without a note`() {
        val job = add()
        notes.beforeSave = { if (it == 0) throw Killed() }
        runKilled(job.id, deps(decoder = FakeDecoder(store, 20)))
        notes.beforeSave = {}; notes.epoch++
        val result = run(job.id, deps())
        assertTrue(result is ShareRunResult.Failed && result.code == ShareFailure.HISTORY_OFF)
        assertNull(notes.current[job.id])
    }

    @Test fun `a cancel while the file is decoded ends quietly`() {
        val job = add(); var cancelled = false
        val decoder = object : ShareDecoder {
            override fun decode(job: ShareJob, cancelled_: () -> Boolean): DecodeResult { cancelled = true; return DecodeResult.Failed }
        }
        val result = run(job.id, deps(decoder = decoder, cancelRequested = { cancelled }))
        assertTrue(result is ShareRunResult.Gone)
        assertEquals(ShareFailure.CANCELLED, jobs.get(job.id)!!.failure); assertTrue(dropped.contains(job.id))
        assertTrue(changes.none { it.failure == ShareFailure.DECODE_FAILED })
    }

    @Test fun `deleting exactly the last paragraph is an edit, not an unfinished note`() {
        val job = add()
        notes.afterSave = { if (it == 1) throw Killed() }
        runKilled(job.id, deps())
        notes.afterSave = {}
        notes.current[job.id] = "word0"   // the user took the second paragraph out; the note still says it was written with two pieces
        run(job.id, deps())
        assertEquals("word0", notes.current[job.id])
    }

    @Test fun `a note that exists when no piece is cached is left alone`() {
        val job = add()
        notes.put(job.id, "my own words", 0)
        run(job.id, deps())
        assertEquals("my own words", notes.current[job.id])
    }

    @Test fun `bringing a note up to date keeps what the earlier run knew about it`() {
        val job = add()
        FakeDecoder(store, 20).decode(job) { false }
        store.text(job.id, 0, StudioText("word0"))
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK, piecesTotal = 1, provider = "My server") }
        // The note as an earlier run left it, one piece behind: written before the piece was cached.
        val row = SpeechStepRow(1, 1, "OpenAI", "gpt", SpeechStepRow.OK, "", 200, 10, 1000, false)
        notes.put(job.id, "", 0)
        notes.entries[job.id] = notes.entries.getValue(job.id).copy(model = "model-x", provider = "This phone", recognitionMs = 4_200, speechSteps = listOf(row))
        run(job.id, deps())
        val saved = notes.saved.single()
        assertEquals("word0", saved.text); assertEquals("model-x", saved.model); assertEquals("This phone", saved.provider)
        assertEquals(4_200L, saved.recognitionMs); assertEquals(listOf(row), saved.speechSteps)
    }

    @Test fun `pieces sent after a resume add to the time the note already had`() {
        val job = add()
        var now = 0L
        notes.afterSave = { if (it == 0) throw Killed() }
        runKilled(job.id, deps(clock = { now += 100; now }))
        notes.afterSave = {}
        run(job.id, deps(clock = { now += 100; now }))
        assertEquals(300L, notes.saved.last().recognitionMs)
    }

    @Test fun `an old run that was cancelled does not fail the job when its decode returns`() {
        val job = add()
        runBlocking {
            withTimeout(20_000) {
                val inDecode = CompletableDeferred<Unit>(); val letGo = java.util.concurrent.CountDownLatch(1)
                val decoder = object : ShareDecoder {
                    override fun decode(job: ShareJob, cancelled: () -> Boolean): DecodeResult { inDecode.complete(Unit); letGo.await(); return DecodeResult.Failed }
                }
                val running = launch(Dispatchers.Default) { ShareImportRunner(deps(decoder = decoder)).run(job.id) }
                inDecode.await(); running.cancel(); letGo.countDown(); running.join()
            }
        }
        assertEquals(ShareState.PAUSED_ASK, jobs.get(job.id)!!.state); assertFalse(job.id in dropped)
        assertTrue(changes.none { it.failure == ShareFailure.DECODE_FAILED })
    }

    // ---- the service's side: kill, cancel, timeout -------------------------------------------------------------------------------------------------

    @Test fun `after a kill every job a runner held, and every queued one, waits for a tap and nothing runs on its own`() {
        val held = ShareState.entries.filter { it.heldByRunner }.map { add(state = it) }
        val queued = add(state = ShareState.QUEUED); val staged = add(state = ShareState.STAGED)
        val done = add(state = ShareState.DONE); val failed = add(state = ShareState.FAILED)
        var notices = 0
        val changed = ShareImportRuntime.recoverAfterKill(app, jobs = jobs) { notices++ }
        assertEquals(held.size + 2, changed); assertEquals(1, notices)
        (held + queued + staged).forEach { assertEquals(ShareState.PAUSED_ASK, jobs.get(it.id)!!.state) }
        assertEquals(ShareState.DONE, jobs.get(done.id)!!.state); assertEquals(ShareState.FAILED, jobs.get(failed.id)!!.state)
        assertNull("a paused job is not picked up on its own", jobs.nextRunnable())
    }

    @Test fun `with nothing to recover no notice is posted`() {
        add(state = ShareState.DONE)
        var notices = 0
        assertEquals(0, ShareImportRuntime.recoverAfterKill(app, jobs = jobs) { notices++ }); assertEquals(0, notices)
    }

    @Test fun `a tap to continue queues the paused jobs again and starts the service`() {
        val a = add(state = ShareState.PAUSED_ASK); val b = add(state = ShareState.PAUSED_ASK)
        jobs.update(a.id) { it.copy(failure = ShareFailure.SERVICE_TIMEOUT) }
        var started = 0
        ShareImportRuntime.resume(app, a.id, jobs = jobs) { started++ }
        assertEquals(ShareState.QUEUED, jobs.get(a.id)!!.state); assertEquals("", jobs.get(a.id)!!.failure)
        assertEquals("only the tapped job", ShareState.PAUSED_ASK, jobs.get(b.id)!!.state); assertEquals(1, started)
        ShareImportRuntime.resume(app, null, jobs = jobs) { }
        assertEquals(ShareState.QUEUED, jobs.get(b.id)!!.state)
    }

    @Test fun `when Android ends the service time the running job stops after its piece and waits for a tap`() {
        val job = add()
        var abandoned = false
        val route = FakeRoute { i, _ -> if (i == 0) abandoned = true; text("word$i") }
        val result = run(job.id, deps(route = route, abandoned = { abandoned }))
        assertTrue(result is ShareRunResult.PausedAsk)
        val paused = jobs.get(job.id)!!
        assertEquals(ShareState.PAUSED_ASK, paused.state); assertEquals(ShareFailure.SERVICE_TIMEOUT, paused.failure); assertEquals(1, paused.piecesDone)
        assertEquals("only piece 0 was sent", listOf(0), route.calls)
    }

    @Test fun `cancelling the running coroutine pauses the job to ask, and a user cancel removes it`() {
        val first = add()
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val route = FakeRoute { _, _ -> started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
            val running = launch(Dispatchers.Default) { ShareImportRunner(deps(route = route)).run(first.id) }
            started.await(); running.cancel(); running.join()
        }
        assertEquals(ShareState.PAUSED_ASK, jobs.get(first.id)!!.state); assertFalse(LiveWork.isLive(first.id))
        val second = add(); var cancelled = false
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val route = FakeRoute { _, _ -> started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
            val running = launch(Dispatchers.Default) { ShareImportRunner(deps(route = route, cancelRequested = { cancelled })).run(second.id) }
            started.await(); cancelled = true; running.cancel(); running.join()
        }
        // The job stays, as failed, until its audio is deleted: the caller removes it then (see discardThenForget).
        assertEquals(ShareState.FAILED, jobs.get(second.id)!!.state); assertTrue(dropped.contains(second.id))
    }

    @Test fun `a job made after the process started is not paused by the start up recovery`() {
        val old = ShareJob("old", ShareDestination.FLOW, "en", 100, ShareState.RUNNING); val fresh = ShareJob("fresh", ShareDestination.FLOW, "en", 900, ShareState.STAGED)
        jobs.add(old); jobs.add(fresh)
        assertEquals(1, ShareImportRuntime.recoverAfterKill(app, before = 500, jobs = jobs) { })
        assertEquals(ShareState.PAUSED_ASK, jobs.get("old")!!.state); assertEquals(ShareState.STAGED, jobs.get("fresh")!!.state)
    }

    @Test fun `the staged bytes are given back when a job finishes, also after a kill that came after the decode`() {
        val job = add()
        FakeDecoder(store, 60).decode(job) { false }   // the recording is committed, the staged bytes were not dropped
        jobs.update(job.id) { it.copy(state = ShareState.PAUSED_ASK) }
        run(job.id, deps())
        assertTrue(dropped.contains(job.id))
    }

    @Test fun `a job added after the last open slot is refused, and a finished job frees its slot`() {
        repeat(ShareJobs.MAX_OPEN) { add() }
        assertFalse(jobs.add(ShareJob("one-too-many", ShareDestination.FLOW, "en", 5)))
        jobs.update(jobs.all().first().id) { it.copy(state = ShareState.DONE) }
        assertTrue(jobs.add(ShareJob("fits-now", ShareDestination.FLOW, "en", 6)))
    }

    // ---- note behaviour and visibility (share audio PR 6) ----------------------------------------------------------------------------------------

    @Test fun `a note holds speech mode phone when the phone wrote a piece, and remote when it did not`() {
        val phone = add(ShareDestination.NO_CLOUD)
        run(phone.id, deps(route = FakeRoute { i, _ -> text("word$i") }))
        assertEquals("phone", notes.saved.last().speechMode)
        val server = add(ShareDestination.NO_CLOUD)
        run(server.id, deps(route = FakeRoute { i, _ -> PieceResult.Text("word$i", "en", "My server", "m", onPhone = false) }))
        assertEquals("remote", notes.saved.last().speechMode)
    }

    @Test fun `a slow run writes a recognition time a backup accepts`() {
        val job = add()
        var now = 0L
        run(job.id, deps(route = FakeRoute { i, _ -> text("word$i") }, clock = { now += 7_200_000L; now }))
        assertTrue(notes.saved.isNotEmpty())
        notes.saved.forEach { assertEquals(3_600_000L, it.recognitionMs) }
    }

    @Test fun `Retry queues a failed job whose audio is decoded and nothing else`() {
        val route = add(id = "r1").also { jobs.update(it.id) { j -> j.copy(state = ShareState.FAILED, failure = ShareFailure.ROUTE_ALL_FAILED) } }
        val unreadable = add(id = "r2").also { jobs.update(it.id) { j -> j.copy(state = ShareState.FAILED, failure = ShareFailure.DECODE_FAILED) } }
        val started = mutableListOf<Int>()
        assertNull(ShareImportRuntime.retry(app, route.id, jobs) { started += 1 })
        assertEquals(ShareState.QUEUED, jobs.get(route.id)!!.state); assertEquals("", jobs.get(route.id)!!.failure); assertEquals(1, started.size)
        assertNull(ShareImportRuntime.retry(app, unreadable.id, jobs) { started += 1 })
        assertEquals(ShareState.FAILED, jobs.get(unreadable.id)!!.state); assertEquals("no service for a file that cannot be read again", 1, started.size)
        assertTrue(ShareText.canRetry(jobs.get(route.id)!!.copy(state = ShareState.FAILED, failure = ShareFailure.SERVICE_TIMEOUT)))
        assertFalse(ShareText.canRetry(jobs.get(route.id)!!.copy(state = ShareState.FAILED, failure = ShareFailure.NO_SPEECH)))
    }

    @Test fun `Dismiss removes a failed job and leaves a running one`() {
        val failed = add(id = "d1").also { jobs.update(it.id) { j -> j.copy(state = ShareState.FAILED, failure = ShareFailure.NO_SPEECH) } }
        val running = add(id = "d2").also { jobs.update(it.id) { j -> j.copy(state = ShareState.RUNNING) } }
        ShareImportRuntime.audioDiscarder = { _, _ -> true }
        ShareImportRuntime.dismiss(app, failed.id, jobs); ShareImportRuntime.dismiss(app, running.id, jobs)
        waitFor("the failed job goes once its audio is deleted") { jobs.get(failed.id) == null }; assertNotNull(jobs.get(running.id))
    }

    @Test fun `a job change bumps the revision a screen reads`() {
        val before = jobs.changes.value
        val job = add()
        assertTrue(jobs.changes.value > before)
        val mid = jobs.changes.value
        jobs.update(job.id) { it.copy(piecesDone = 1) }
        assertTrue(jobs.changes.value > mid)
    }

    // ---- security review fixes ----

    @Test fun `Dismiss and Cancel of a job nobody runs take its audio away through the delete path, and Dismiss of a running job does nothing`() {
        val discarded = java.util.Collections.synchronizedList(mutableListOf<String>())
        ShareImportRuntime.audioDiscarder = { _, id -> discarded += id; true }
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val real = ShareJobs.get(app)
        real.add(ShareJob("f1", ShareDestination.NO_CLOUD, "en", 1, ShareState.FAILED, failure = ShareFailure.NO_SPEECH))
        real.add(ShareJob("p1", ShareDestination.NO_CLOUD, "en", 2, ShareState.PAUSED_ASK, failure = ShareFailure.ROUTE_NONE))
        real.add(ShareJob("r1", ShareDestination.NO_CLOUD, "en", 3, ShareState.PAUSED_ASK))
        ShareImportRuntime.dismiss(app, "f1"); ShareImportRuntime.cancel(app, "p1"); ShareImportRuntime.dismiss(app, "r1")
        // The job goes AFTER the discarder has returned (discardThenForget removes it only when the delete worked), so waiting for the discarder to be
        // called is not enough: the job can still be listed, marked FAILED. Wait for the removal itself, on the job list's own change signal.
        runBlocking { withTimeout(20_000) { real.changes.first { real.get("f1") == null && real.get("p1") == null } } }
        assertEquals(setOf("f1", "p1"), discarded.toSet())
        assertNull(real.get("f1")); assertNull(real.get("p1")); assertNotNull("Dismiss only ends a failed job", real.get("r1"))
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
    }

    @Test fun `a job cancelled while it runs has its audio taken away once the runner let go`() {
        val discarded = mutableListOf<String>()
        ShareImportRuntime.audioDiscarder = { _, id -> discarded += id; true }
        val job = add()
        val started = CompletableDeferred<Unit>()
        val route = FakeRoute { _, _ -> started.complete(Unit); kotlinx.coroutines.awaitCancellation() }
        runBlocking {
            withTimeout(20_000) {
                val all = launch(Dispatchers.Default) { ShareImportRuntime.runAll(app, deps(route = route, cancelRequested = ShareImportRuntime::cancelRequested)) }
                started.await()
                ShareImportRuntime.cancel(app, job.id)
                all.join()
            }
        }
        assertEquals(listOf(job.id), discarded)
    }

    @Test fun `a repeated change for the same state counts its Diagnostics code once`() {
        c().appPrefs().edit().clear().commit()
        val failed = ShareJob("cnt", ShareDestination.NO_CLOUD, "en", 1, ShareState.FAILED, failure = ShareFailure.DECODE_FAILED)
        repeat(3) { ShareImportRuntime.changed(app, failed) }
        assertEquals(1, ShareTrouble.counts(app)["DECODE_FAILED"])
        ShareImportRuntime.changed(app, failed.copy(state = ShareState.QUEUED, failure = ""))
        ShareImportRuntime.changed(app, failed)
        assertEquals("a new failure after a retry counts again", 2, ShareTrouble.counts(app)["DECODE_FAILED"])
    }
    private fun c() = app

    // ---- follow up: shared recordings stay shared when cleanup fails ----

    private fun waitFor(what: String, test: () -> Boolean) { val end = System.nanoTime() + 10_000_000_000L; while (System.nanoTime() < end) { if (test()) return; Thread.sleep(5) }; fail(what) }

    @Test fun `a delete that fails keeps the job as failed so its recording stays hidden, and Dismiss tries again`() {
        var works = false; val tries = java.util.Collections.synchronizedList(mutableListOf<String>())
        ShareImportRuntime.audioDiscarder = { _, id -> tries += id; works }
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val real = ShareJobs.get(app)
        real.add(ShareJob("k1", ShareDestination.NO_CLOUD, "en", 1, ShareState.FAILED, failure = ShareFailure.NO_SPEECH))
        ShareImportRuntime.dismiss(app, "k1")
        waitFor("first try") { tries.size == 1 }
        Thread.sleep(50)
        assertEquals("the job stays, failed", ShareState.FAILED, real.get("k1")!!.state)
        assertTrue("and its recording is still hidden from the audio rows", "k1" in real.openIds())
        works = true
        ShareImportRuntime.dismiss(app, "k1")
        waitFor("job removed after a delete that worked") { real.get("k1") == null }
        assertEquals(2, tries.size)
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
    }

    @Test fun `Cancel of a job nobody runs makes it failed first and removes it only after the delete worked`() {
        var works = false; val tries = java.util.Collections.synchronizedList(mutableListOf<String>())
        ShareImportRuntime.audioDiscarder = { _, id -> tries += id; works }
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val real = ShareJobs.get(app)
        real.add(ShareJob("k2", ShareDestination.FLOW, "en", 1, ShareState.PAUSED_ASK, failure = ShareFailure.ROUTE_NONE))
        ShareImportRuntime.cancel(app, "k2")
        waitFor("a try") { tries.size == 1 }; Thread.sleep(50)
        val kept = real.get("k2")!!
        assertEquals(ShareState.FAILED, kept.state); assertFalse("nothing runs it", kept.state.runnable); assertEquals("a cancel is its own code, not a decode failure", ShareFailure.CANCELLED, kept.failure)
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
    }

    @Test fun `a delete that throws is a failed delete, and an error keeps the audio`() {
        runBlocking {
        ShareImportRuntime.resetForTest()
        ShareImportRuntime.audioDiscarder = { _, _ -> error("disk") }
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
        val real = ShareJobs.get(app)
        real.add(ShareJob("k3", ShareDestination.NO_CLOUD, "en", 1, ShareState.FAILED, failure = ShareFailure.NO_SPEECH))
        ShareImportRuntime.discardThenForget(app, "k3", real)
        assertEquals(ShareState.FAILED, real.get("k3")!!.state)
        ShareImportRuntime.audioDiscarder = { _, _ -> true }
        ShareImportRuntime.discardThenForget(app, "k3", real)
        assertNull(real.get("k3"))
        }
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete()
    }

    @Test fun `the origin of a shared recording outlives its job and decides the source before studio`() {
        val h = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ori-${UUID.randomUUID()}.db"), AesHistoryCipher { KeyGenerator.getInstance("AES").generateKey() }), null, null)
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete(); File(app.noBackupFilesDir, "share-origins.json").delete()
        val real = ShareJobs.get(app)
        real.add(ShareJob("o1", ShareDestination.NO_CLOUD, "en", 1)); real.add(ShareJob("o2", ShareDestination.FLOW, "en", 2))
        real.remove("o1"); real.remove("o2")
        assertEquals(TranscriptSource.SHARED_LOCAL, SharedSources.of(h, app, "o1", "o1")); assertEquals(TranscriptSource.SHARED, SharedSources.of(h, app, "o2", "o2"))
        assertEquals("truly no note and no trace is the user's own", "studio", SharedSources.of(h, app, "nobody", "nobody"))
        assertTrue(real.knownIds().containsAll(setOf("o1", "o2")))
        assertEquals("the origin survives a restart", TranscriptSource.SHARED_LOCAL, ShareJobs(File(app.noBackupFilesDir, "share-jobs.json")).origin("o1"))
        ShareJobs.resetForTest(); File(app.noBackupFilesDir, "share-jobs.json").delete(); File(app.noBackupFilesDir, "share-origins.json").delete()
    }

    @Test fun `a note that exists but cannot be read is taken as shared_local, never studio`() {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val db = TranscriptDatabase(app, "unr-${UUID.randomUUID()}.db")
        val good = TranscriptRepository(app, TranscriptStore(db, AesHistoryCipher { key }), null, null)
        runBlocking { good.save(TranscriptEntry(id = "u1", text = "hello", source = "studio"), good.policy()) }
        // The same rows read with another key: the note is there and cannot be decrypted.
        val broken = TranscriptRepository(app, TranscriptStore(db, AesHistoryCipher { KeyGenerator.getInstance("AES").generateKey() }), null, null)
        assertEquals(TranscriptSource.SHARED_LOCAL, SharedSources.of(broken, app, "u1", "u1"))
        assertEquals("studio", SharedSources.of(good, app, "u1", "u1"))
    }

    @Test fun `each note's ready notice has an intent of its own`() {
        val a = ShareImportService.openNote(app, "same-code-a"); val b = ShareImportService.openNote(app, "same-code-b")
        assertNotEquals("data differs, so the two never share a PendingIntent", shadowIntent(a).data, shadowIntent(b).data)
        assertEquals("same-code-a", shadowIntent(a).getStringExtra("note"))
    }
    private fun shadowIntent(p: android.app.PendingIntent) = org.robolectric.Shadows.shadowOf(p).savedIntent

    @Test fun `an origin is never dropped by inference, only through the delete paths`() {
        val dir = File(base, "origins"); dir.mkdirs()
        val list = ShareJobs(File(dir, "share-jobs.json"))
        repeat(1001) { n ->
            val id = "s$n"
            assertTrue(list.add(ShareJob(id, if (n % 2 == 0) ShareDestination.NO_CLOUD else ShareDestination.FLOW, "en", n.toLong())))
            list.update(id) { it.copy(state = ShareState.DONE) }
        }
        // No recording exists anywhere in this test: a missing local recording must keep its origin (it can come back from the server or a restore).
        list.add(ShareJob("fresh", ShareDestination.FLOW, "en", 5_000))
        assertEquals(1002, list.knownIds().count { it.startsWith("s") || it == "fresh" })
        assertEquals(TranscriptSource.SHARED_LOCAL, list.origin("s0")); assertEquals(TranscriptSource.SHARED, list.origin("s1"))
        list.remove("s0")
        assertEquals("removing the job keeps the origin", TranscriptSource.SHARED_LOCAL, list.origin("s0"))
        list.forgetOrigin("s0")
        assertNull(list.origin("s0")); assertEquals(TranscriptSource.SHARED, list.origin("s1"))
        // Delete all history keeps the origin of anything that still has a job; without that rule it goes.
        list.forgetOrigins(listOf("s1", "fresh"), keepJobs = true)
        assertEquals(TranscriptSource.SHARED, list.origin("s1")); assertEquals(TranscriptSource.SHARED, list.origin("fresh"))
        list.forgetOrigins(listOf("s1", "fresh"))
        assertNull(list.origin("s1")); assertNull(list.origin("fresh"))
    }

    @Test fun `an unreadable origin list is set aside, never overwritten, and every recording with no note is taken as shared`() {
        val dir = File(base, "corrupt"); dir.mkdirs()
        File(dir, "share-origins.json").writeText("{ this is not json")
        val list = ShareJobs(File(dir, "share-jobs.json"))
        assertEquals(TranscriptSource.SHARED_LOCAL, list.origin("any-recording"))
        assertTrue(list.originsUnreadable())
        assertEquals("the bad file is kept as it was", "{ this is not json", File(dir, "share-origins.corrupt").readText())
        // New shares still work and write a fresh list; the bad file is not touched, and the strict answer stays.
        assertTrue(list.add(ShareJob("c1", ShareDestination.FLOW, "en", 1)))
        assertEquals("{ this is not json", File(dir, "share-origins.corrupt").readText())
        assertEquals(TranscriptSource.SHARED_LOCAL, list.origin("c1")); assertEquals(TranscriptSource.SHARED_LOCAL, list.origin("a-studio-take"))
        val h = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "cor-${UUID.randomUUID()}.db"), AesHistoryCipher { KeyGenerator.getInstance("AES").generateKey() }), null, null)
        assertEquals("a take with no note and no trace is no longer taken as the user's own", TranscriptSource.SHARED_LOCAL, SharedSources.of(h, app, "nobody", "a-studio-take").let { id -> list.sourceFor("a-studio-take") ?: id })
    }

    @Test fun `a job whose origin cannot be written is not saved`() {
        val dir = File(base, "nowrite"); dir.mkdirs()
        val list = ShareJobs(File(dir, "share-jobs.json")) { _, _ -> throw java.io.IOException("disk full") }
        assertFalse(list.add(ShareJob("w1", ShareDestination.NO_CLOUD, "en", 1)))
        assertNull(list.get("w1")); assertEquals(0, list.openCount())
    }

    @Test fun `a job list from before origins existed gets its origins when it is read`() {
        val dir = File(base, "backfill"); dir.mkdirs()
        val old = ShareJobs(File(dir, "share-jobs.json")); old.add(ShareJob("b1", ShareDestination.NO_CLOUD, "en", 1))
        File(dir, "share-origins.json").delete()
        val fresh = ShareJobs(File(dir, "share-jobs.json"))
        assertEquals(1, fresh.all().size)
        assertEquals(TranscriptSource.SHARED_LOCAL, fresh.origin("b1"))
    }

    @Test fun `a job that was cancelled and waits for its audio to go is never started or brought back`() {
        val job = add()
        jobs.update(job.id) { it.copy(state = ShareState.FAILED, failure = ShareFailure.DECODE_FAILED) }
        val route = FakeRoute { i, _ -> text("word$i") }
        val result = run(job.id, deps(route = route))
        assertTrue(result is ShareRunResult.Gone)
        assertEquals(ShareState.FAILED, jobs.get(job.id)!!.state); assertTrue(route.calls.isEmpty())
        assertTrue("nothing decoded, nothing saved", notes.saved.isEmpty())
    }

    // ---- gaps: unexpected errors, the finish race, the paused notice ----

    @Test fun `an unexpected exception pauses the job to ask instead of leaving it running`() {
        val job = add()
        val result = run(job.id, deps(route = FakeRoute { i, _ -> if (i == 1) throw IllegalArgumentException("Transcript parts must be saved in order") else text("w$i") }))
        assertTrue(result is ShareRunResult.PausedAsk)
        val after = jobs.get(job.id)!!
        assertEquals(ShareState.PAUSED_ASK, after.state); assertEquals(ShareFailure.ROUTE_ALL_FAILED, after.failure)
        assertFalse(LiveWork.isLive(job.id));
    }

    @Test fun `a job queued while the last run is finishing still runs, and the service goes idle only after it`() {
        val first = add()
        var idle = 0; var second: ShareJob? = null; var secondDoneAtIdle = false
        runBlocking {
            withTimeout(20_000) {
                ShareImportRuntime.runUntilIdle(
                    app, lock = Any(), deps = { deps(route = FakeRoute { i, _ -> text("w$i") }) },
                    afterRun = { if (second == null) second = add(state = ShareState.QUEUED) },
                    onIdle = { idle++; secondDoneAtIdle = second?.let { jobs.get(it.id)?.state == ShareState.DONE } == true },
                )
            }
        }
        assertEquals(ShareState.DONE, jobs.get(first.id)!!.state)
        assertEquals(1, idle); assertTrue("the late job ran before the service went idle", secondDoneAtIdle)
    }

    @Test fun `a time limit ends the loop even when a job is still runnable`() {
        add()
        var idle = 0
        ShareImportRuntime.abandon()
        runBlocking { withTimeout(20_000) { ShareImportRuntime.runUntilIdle(app, lock = Any(), deps = { deps() }, onIdle = { idle++ }) } }
        assertEquals(1, idle)
    }

    @Test fun `a tap to continue takes the paused notice away once no job is left paused`() {
        val a = add(state = ShareState.PAUSED_ASK); val b = add(state = ShareState.PAUSED_ASK)
        var cancels = 0
        ShareImportRuntime.resume(app, a.id, jobs = jobs, noticeCanceller = { cancels++ }) { }
        assertEquals("another job still waits for its tap", 0, cancels)
        ShareImportRuntime.resume(app, b.id, jobs = jobs, noticeCanceller = { cancels++ }) { }
        assertEquals(1, cancels)
    }

    @Test fun `a paused job that has no way to transcribe says so, and any other pause says to tap`() {
        val none = ShareJob("p", ShareDestination.FLOW, "en", 1, ShareState.PAUSED_ASK, failure = ShareFailure.ROUTE_NONE)
        assertEquals(app.getString(R.string.share_import_failed_route), ShareText.rowLine(app, none))
        assertEquals(app.getString(R.string.share_import_failed_route), ShareText.pausedLine(app, ShareFailure.ROUTE_NONE))
        assertEquals(app.getString(R.string.share_import_continue_text), ShareText.rowLine(app, none.copy(failure = ShareFailure.SERVICE_TIMEOUT)))
        assertEquals(app.getString(R.string.share_import_continue_text), ShareText.rowLine(app, none.copy(failure = "")))
    }

    @Test fun `a user cancel that surfaces as a plain exception ends cancelled and posts no continue notice`() {
        val job = add()
        var cancel = false
        val result = run(job.id, deps(route = FakeRoute { _, _ -> cancel = true; throw IllegalStateException("boom") }, cancelRequested = { cancel }))
        assertTrue(result is ShareRunResult.Gone)
        assertEquals(ShareState.FAILED, jobs.get(job.id)!!.state)
        assertEquals("a user cancel is stored as CANCELLED, never as a decode failure", ShareFailure.CANCELLED, jobs.get(job.id)!!.failure)
        assertTrue("a paused state is what posts the continue notice", changes.none { it.state == ShareState.PAUSED_ASK })
    }

    @Test fun `a time limit that surfaces as a plain exception pauses with SERVICE_TIMEOUT`() {
        val job = add()
        var abandoned = false
        val result = run(job.id, deps(route = FakeRoute { _, _ -> abandoned = true; throw IllegalStateException("boom") }, abandoned = { abandoned }))
        assertTrue(result is ShareRunResult.PausedAsk)
        assertEquals(ShareFailure.SERVICE_TIMEOUT, jobs.get(job.id)!!.failure)
    }

    @Test fun `a job resumed during teardown gets a continue notice, and nothing is posted when none waits`() {
        var posted = 0
        ShareImportService.noticeIfWaiting(app, jobs) { posted++ }
        assertEquals(0, posted)
        add(state = ShareState.QUEUED)
        ShareImportService.noticeIfWaiting(app, jobs) { posted++ }
        assertEquals(1, posted)
    }
}
