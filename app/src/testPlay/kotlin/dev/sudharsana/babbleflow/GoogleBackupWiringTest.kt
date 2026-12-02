package dev.sudharsana.babbleflow

import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.utils.WorkForegroundUpdater
import androidx.work.impl.utils.WorkProgressUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.UUID

/** The two lines that connect the automatic backup to the screen and to the notices, run for real (G8 audit): the running state and the worker's flag. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupWiringTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun info(state: WorkInfo.State) = WorkInfo(UUID.randomUUID(), state, emptySet())

    // --- The running state the screen gets ---

    @Test fun `the running state reads the one time work and the automatic work by their names, so an automatic run in progress shows`() {
        val byName = mapOf(
            GoogleBackupRuntime.WORK_RUN to MutableStateFlow(emptyList<WorkInfo>()),
            GoogleBackupRuntime.WORK_PERIODIC to MutableStateFlow(listOf(info(WorkInfo.State.ENQUEUED))),
        )
        val flow = runningFlow { name -> byName.getValue(name) }
        assertFalse("the periodic work is always queued", runBlocking { flow.first() })
        byName.getValue(GoogleBackupRuntime.WORK_PERIODIC).value = listOf(info(WorkInfo.State.RUNNING))
        assertTrue("an automatic run in progress", runBlocking { flow.first() })
        byName.getValue(GoogleBackupRuntime.WORK_PERIODIC).value = listOf(info(WorkInfo.State.SUCCEEDED))
        byName.getValue(GoogleBackupRuntime.WORK_RUN).value = listOf(info(WorkInfo.State.ENQUEUED))
        assertTrue("Back up now from the moment it is queued", runBlocking { flow.first() })
    }

    @Test fun `asking for a name that is neither work gives nothing, so a wrong name cannot pass`() {
        val flow = runningFlow { name -> if (name == "google-backup" || name == "google-backup-run") flowOf(listOf(info(WorkInfo.State.RUNNING))) else flowOf(emptyList()) }
        assertTrue(runBlocking { flow.first() })
        assertEquals("google-backup", GoogleBackupRuntime.WORK_PERIODIC); assertEquals("google-backup-run", GoogleBackupRuntime.WORK_RUN)
    }

    // --- The worker, run for real with its engine and notices replaced ---

    private class Calls { val followUps = mutableListOf<Boolean>(); val notices = mutableListOf<String>(); var cleared = 0 }

    private fun worker(scheduled: Boolean?, engine: GoogleBackup, calls: Calls): GoogleBackupWorker {
        runCatching { WorkManager.initialize(app, androidx.work.Configuration.Builder().setExecutor { it.run() }.build()) }
        val impl = WorkManagerImpl.getInstance(app)
        val cfg = impl.configuration
        val data = Data.Builder().apply { if (scheduled != null) putBoolean(GoogleBackupScheduler.INPUT_SCHEDULED, scheduled) }.build()
        val params = WorkerParameters(
            UUID.randomUUID(), data, emptyList(), WorkerParameters.RuntimeExtras(), 1, 0, cfg.executor, cfg.workerCoroutineContext, impl.workTaskExecutor,
            cfg.workerFactory, WorkProgressUpdater(impl.workDatabase, impl.workTaskExecutor), WorkForegroundUpdater(impl.workDatabase, impl.processor, impl.workTaskExecutor),
        )
        return object : GoogleBackupWorker(app, params) {
            override fun backup() = engine
            override fun followUp(scheduled: Boolean) { calls.followUps += scheduled }
            override fun notify(code: String): Boolean { calls.notices += code; return true }
            override fun clearNotice() { calls.cleared++ }
        }
    }

    private class Setup(slice: Long = GoogleBackup.SLICE_MS, recordings: Boolean = false) {
        var now = 1_700_000_000_000L
        val drive = FakeDrive { now }
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
        val auth = GrantingAuthorizer()
        val link = GoogleAccountLink(auth, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val source = RecordingSource(if (recordings) listOf(FakeBackupRecording("big", FakeBackupRecording.pcm(2, 60, 500_000))) else emptyList())
        val engine = GoogleBackup(index, link, source, { drive }, "Phone", "1", { now }, SecureRandom(), Mutex(), sliceMillis = slice)
        init {
            runBlocking { engine.setUp("correct horse battery staple".toCharArray(), true, true) }
            if (recordings) { BackupLedger(index).setComponents(true, true, true); drive.partBytes = 1024 * 1024 }
            engine.setSchedule(ScheduleSettings(ScheduleSettings.DAILY))
        }
    }

    @Test fun `the work's automatic flag reaches the follow-up slice, on and off, and a missing flag means off`() {
        for (flag in listOf(true, false, null)) {
            val s = Setup(slice = 0, recordings = true)
            val calls = Calls()
            val result = runBlocking { worker(flag, s.engine, calls).doWork() }
            assertEquals(androidx.work.ListenableWorker.Result.success(), result)
            assertEquals("flag $flag", listOf(flag == true), calls.followUps)
        }
    }

    @Test fun `only the automatic work can raise a notice, and a good run clears one`() {
        for (flag in listOf(true, false)) {
            val s = Setup()
            s.auth.failWith = AuthOutcome.Failed("AUTH")
            val calls = Calls()
            repeat(4) { s.now += 3_600_000L; runBlocking { worker(flag, s.engine, calls).doWork() } }
            assertEquals("flag $flag", if (flag) listOf("AUTH") else emptyList<String>(), calls.notices)
        }
        val s = Setup()
        val calls = Calls()
        s.auth.failWith = AuthOutcome.Failed("AUTH")
        repeat(3) { s.now += 3_600_000L; runBlocking { worker(true, s.engine, calls).doWork() } }
        assertEquals(listOf("AUTH"), calls.notices)
        s.auth.failWith = null; s.now += 3_600_000L
        runBlocking { worker(true, s.engine, calls).doWork() }
        assertEquals("the good automatic run cleared the notice", 1, calls.cleared)
    }
}
