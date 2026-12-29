package dev.sudharsana.babbleflow

import android.app.NotificationManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

/** What Delete all and deleting one note do to shared files that are waiting, paused or failed, through the public delete paths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeleteSharedFilesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var repo: TranscriptRepository
    private lateinit var audio: VoiceRecordingStore
    private lateinit var jobs: ShareJobs
    private val staging get() = File(app.filesDir, "import-staging")

    @Before fun setup() {
        awaitStartupStamp(app as BabbleFlowApplication)
        app.appPrefs().edit().clear().commit()
        LiveWork.clearForTest()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "ds-${UUID.randomUUID()}.db"), AesHistoryCipher { key }))
        audio = VoiceRecordingStore.createForTest(File(app.cacheDir, "ds-audio-${UUID.randomUUID()}"), AesHistoryCipher { key })
        ShareJobs.resetForTest()
        File(app.noBackupFilesDir, "share-jobs.json").delete(); File(app.noBackupFilesDir, "share-origins.json").delete()
        staging.deleteRecursively()
        jobs = ShareJobs.get(app)
    }
    @After fun cleanup() { LiveWork.clearForTest(); ShareJobs.resetForTest(); VoiceRecordingStore.resetForTest(); audio.root.deleteRecursively() }

    private fun job(id: String, state: ShareState, decodedPieces: Int = 0): String {
        assertTrue(jobs.add(ShareJob(id, ShareDestination.FLOW, "en", 1_000, state, piecesTotal = decodedPieces, durationMs = decodedPieces * 30_000L, historyEpoch = 0)))
        return id
    }
    private fun staged(id: String): File = File(staging.apply { mkdirs() }, "$id.bin").apply { writeBytes(ByteArray(64)) }
    private fun record(id: String, server: String = "") {
        audio.create(id, 16000); audio.append(id, ByteArray(3200)); audio.modify(id) { it.copy(serverUrl = server) }
    }
    private fun note(id: String, recordingId: String = id) = runBlocking { repo.save(TranscriptEntry(id = id, text = "words of $id", recordingId = recordingId), repo.policy()) }
    private fun noticeShown() = app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.tag == "continue" }

    @Test fun `delete all removes every unfinished shared file, its staged audio and the continue notice`() {
        val first = job("paused", ShareState.PAUSED_ASK); val second = job("queued", ShareState.QUEUED)
        val failed = job("failed", ShareState.FAILED); val done = job("done", ShareState.DONE, 1)
        val partial = job("partial", ShareState.PAUSED_ASK, 3)
        val files = listOf(first, second, failed).map { staged(it) }
        record(partial); note(partial)
        ShareImportService.postContinueNotice(app)
        assertNull(runBlocking { NoteDeletion.deleteAll(app, { null }, repo) })
        assertEquals(listOf(done), jobs.all().map { it.id })
        files.forEach { assertFalse("staged audio stays: ${it.name}", it.exists()) }
        assertFalse(audio.exists(partial))
        assertFalse("the Tap to continue notice stays", noticeShown())
        // Continue finds nothing to bring back.
        ShareImportRuntime.resume(app, starter = {})
        assertNull(jobs.nextRunnable())
        // A file that never had audio, and one whose audio was only on this phone, are forgotten.
        assertNull(jobs.origin(first)); assertNull(jobs.origin(partial))
    }

    @Test fun `delete all finishes once the audio is gone, even when a speaker pass starts meanwhile`() {
        record("a"); note("a")
        var asked = 0
        val refusal = runBlocking { NoteDeletion.deleteAll(repo, audio, MeetingRuntime.get(app), pass = { PassUi(running = asked++ > 0) }) { null } }
        assertNull(refusal)
        assertFalse(audio.exists("a"))
        assertTrue("the notes stay after their audio is gone", runBlocking { repo.ids() }.isEmpty())
    }

    @Test fun `delete all keeps the shared origin of audio a server may hold`() {
        val synced = job("synced", ShareState.PAUSED_ASK, 2); record(synced, server = "https://speech.example/v1")
        assertNull(runBlocking { NoteDeletion.deleteAll(app, { null }, repo) })
        assertNotNull(jobs.origin(synced))
    }

    @Test fun `delete all is refused while a shared file is being worked on, even before it has any audio`() {
        val running = job("running", ShareState.DECODING); val file = staged(running)
        record("other"); note("other")
        LiveWork.register(running, LiveKind.SHARE_IMPORT)
        assertEquals(DeleteRefusal.SharedFile, runBlocking { NoteDeletion.deleteAll(app, { null }, repo) })
        assertTrue(file.exists()); assertNotNull(jobs.get(running)); assertTrue(audio.exists("other")); assertNotNull(runBlocking { repo.entry("other") })
    }

    @Test fun `deleting one note removes its unfinished shared file and no other`() {
        val mine = job("mine", ShareState.PAUSED_ASK); val other = job("theirs", ShareState.PAUSED_ASK)
        val gone = staged(mine); val stays = staged(other)
        note(mine)
        ShareImportService.postContinueNotice(app)
        assertNull(runBlocking { NoteDeletion.delete(app, mine, false, null, repo) })
        assertEquals(listOf(other), jobs.all().map { it.id })
        assertFalse(gone.exists()); assertTrue(stays.exists())
        assertTrue("another file still waits for its tap", noticeShown())
    }

    @Test fun `the continue notice stays while another file is queued with no service`() {
        val mine = job("mine", ShareState.PAUSED_ASK); job("queued", ShareState.QUEUED)
        note(mine)
        ShareImportService.postContinueNotice(app)
        assertNull(runBlocking { NoteDeletion.delete(app, mine, false, null, repo) })
        assertTrue(noticeShown())
    }

    @Test fun `delete all takes the shared files away before it wipes the audio`() {
        val partial = job("partial", ShareState.PAUSED_ASK, 3); record(partial)
        var audioThereWhenGone: Boolean? = null
        runBlocking {
            val watch = launch(Dispatchers.Unconfined) { jobs.changes.collect { if (audioThereWhenGone == null && jobs.all().isEmpty()) audioThereWhenGone = audio.exists(partial) } }
            assertNull(NoteDeletion.deleteAll(app, { null }, repo))
            watch.cancel()
        }
        assertEquals("a kill during the wipe leaves nothing to continue", true, audioThereWhenGone)
    }

    /** The screen is recreated: the work it started is cancelled as soon as the shared file has been taken in hand. */
    @Test fun `deleting one note finishes when its screen goes away part way`() {
        val id = job("mine", ShareState.PAUSED_ASK, 2); record(id); note(id)
        runBlocking {
            var caller: Job? = null
            val before = jobs.changes.value
            val watch = launch(Dispatchers.Unconfined) { jobs.changes.collect { if (it > before) caller?.cancel() } }
            caller = launch(start = CoroutineStart.LAZY) { NoteDeletion.delete(app, id, false, null, repo) }
            caller!!.start(); caller!!.join()
            watch.cancel()
        }
        assertNull(runBlocking { repo.entry(id) })
        assertFalse(audio.exists(id)); assertNull(jobs.get(id))
    }

    @Test fun `continue does not queue a file a delete took while the list was being read`() {
        job("first", ShareState.PAUSED_ASK); job("second", ShareState.PAUSED_ASK)
        runBlocking {
            val before = jobs.changes.value
            // As the first one is queued, a delete takes the second in hand.
            val watch = launch(Dispatchers.Unconfined) {
                jobs.changes.collect { if (it == before + 1) jobs.update("second") { job -> job.copy(state = ShareState.FAILED, failure = ShareFailure.CANCELLED) } }
            }
            ShareImportRuntime.resume(app, starter = {})
            watch.cancel()
        }
        assertEquals(ShareState.FAILED, jobs.get("second")?.state)
    }

    @Test fun `deleting a copy of a note leaves the original note's shared file`() {
        val original = job("original", ShareState.PAUSED_ASK, 2); record(original)
        note(original); note("copy", recordingId = original)
        assertNull(runBlocking { NoteDeletion.delete(app, "copy", false, null, repo) })
        assertEquals(ShareState.PAUSED_ASK, jobs.get(original)?.state)
        assertTrue(audio.exists(original))
    }

    @Test fun `a refused delete leaves the shared file as it was`() {
        val held = job("kept", ShareState.PAUSED_ASK, 2); record(held, server = "https://gone.example/v1"); note(held)
        assertEquals(DeleteRefusal.ServerNotPaired, runBlocking { NoteDeletion.delete(app, held, true, null, repo) })
        assertEquals(ShareState.PAUSED_ASK, jobs.get(held)?.state)
        assertEquals("", jobs.get(held)?.failure)
    }

    @Test fun `while a note is being deleted no runner can take its shared file`() {
        val id = job("raced", ShareState.QUEUED); note(id)
        var during: ShareState? = null
        val meetings = MeetingStore(MeetingDatabase(app, "ds-m-${UUID.randomUUID()}.db"), AesHistoryCipher { KeyGenerator.getInstance("AES").generateKey() })
        assertNull(runBlocking {
            NoteDeletion.delete(repo, audio, meetings, id, false, null, {}, afterAudio = { during = jobs.get(id)?.state }, shares = ShareCleanup(jobs) {})
        })
        assertTrue("the runner skips a finished job: $during", during!!.finished)
        assertNull(jobs.get(id))
    }

    private fun madeSpeech() = listOf(File(app.noBackupFilesDir, "voice-jobs/j"), File(app.noBackupFilesDir, "generated-speech/j"), File(app.cacheDir, "voice-exports"))
        .map { File(it.apply { mkdirs() }, "kept.bin").apply { writeText("words") } }

    @Test fun `delete all removes speech made with a personal voice and its text`() {
        val files = madeSpeech()
        assertNotNull(runBlocking { NoteDeletion.deleteAll(app, { StudioState(phase = StudioPhase.PROCESSING) }, repo) })
        files.forEach { assertTrue("a refused delete removes nothing", it.exists()) }
        assertNull(runBlocking { NoteDeletion.deleteAll(app, { null }, repo) })
        files.forEach { assertFalse("stays: $it", it.exists()) }
    }

    @Test fun `speech that cannot be removed leaves the notes and their audio`() {
        record("a"); note("a")
        val waiting = job("waiting", ShareState.PAUSED_ASK); val file = staged(waiting)
        val failed = runCatching { runBlocking { NoteDeletion.deleteAll(repo, audio, MeetingRuntime.get(app), shares = ShareCleanup.get(app), speech = { throw java.io.IOException("locked") }) { null } } }
        assertTrue(failed.isFailure)
        assertTrue(audio.exists("a")); assertEquals(1, runBlocking { repo.entries() }.size)
        assertEquals(listOf(waiting), jobs.all().map { it.id }); assertTrue(file.exists())
    }

    @Test fun `a shared copy that will not go does not block delete all`() {
        val stuck = File(app.cacheDir, "voice-exports/stuck").apply { mkdirs() }
        File(stuck, "copy.wav").writeText("words")
        record("a"); note("a")
        assertTrue(stuck.setWritable(false))
        try { assertNull(runBlocking { NoteDeletion.deleteAll(app, { null }, repo) }) } finally { stuck.setWritable(true) }
        assertFalse(audio.exists("a"))
        stuck.deleteRecursively()
    }
}
