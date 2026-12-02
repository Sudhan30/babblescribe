package dev.sudharsana.babbleflow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom

/** The screen facing side of recordings in Google backups: the choice, the sizes, the restore picker and its summary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleCloudBackupRecordingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val drive = FakeDrive { System.currentTimeMillis() }
    private val kit = LibraryKit(RuntimeEnvironment.getApplication())
    private val keystore = FakeKeystore()
    private val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() })
    private val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
    private val engine = GoogleBackup(index, link, kit.source(), { drive }, "Test phone", "1", { System.currentTimeMillis() }, SecureRandom(), Mutex())
    private val restoreKit = LibraryKit(RuntimeEnvironment.getApplication())
    private val target = KitTarget(restoreKit, File(RuntimeEnvironment.getApplication().cacheDir, "scratch-ctl"))
    private val cloud = GoogleCloudBackup(
        link, scope, engine, index, backupOffered = true,
        passwordRules = object : PasswordRules {
            override fun strength(password: CharSequence, emailName: String?) = "OK"
            override fun problem(password: CharSequence, emailName: String?): String? = null
            override fun suggest() = "x".toCharArray()
        },
        restorer = GoogleRestore(index, link, { drive }, target, { true }, Mutex()),
        recordingSummary = { localRecordingSummary(kit.root) },
    )

    private fun waitFor(condition: () -> Boolean) = runBlocking { withTimeout(20_000) { while (!condition()) kotlinx.coroutines.delay(20) } }
    private fun setUp() {
        kit.add("rec-a", FakeBackupRecording.pcm(1, 3, 4000), createdAt = 1_700_000_001_000L)
        kit.add("rec-b", FakeBackupRecording.pcm(2, 2, 4000), createdAt = 1_700_000_002_000L)
        index.connect("me@example.com"); cloud.refresh()
        cloud.setUpBackup(scope, "a long enough password".toCharArray(), true, true)
        waitFor { cloud.backup.value.setUp }
    }

    @Test fun `recordings are off by default and the picker shows how many there are and how big`() {
        setUp()
        waitFor { cloud.backup.value.recordingCount == 2 } // the library is read off the main thread
        val status = cloud.backup.value
        assertFalse(status.includeRecordings)
        assertEquals(2, status.recordingCount); assertTrue(status.recordingBytes > 20_000)
        assertEquals("Recordings (2 · 0 MB)", recordingsLabel(org.robolectric.RuntimeEnvironment.getApplication(), status))
        assertEquals("Recordings", recordingsLabel(org.robolectric.RuntimeEnvironment.getApplication(), CloudBackupStatus()))
        assertEquals("Recordings (56 · 2.3 GB)", recordingsLabel(org.robolectric.RuntimeEnvironment.getApplication(), CloudBackupStatus(recordingCount = 56, recordingBytes = (2.3 * 1024 * 1024 * 1024).toLong())))
    }

    @Test fun `the library is read once per refresh, off the calling thread, and not by every status read`() {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val counting = GoogleCloudBackup(link, scope, engine, index, backupOffered = true, recordingSummary = { calls += Thread.currentThread().name.substringBefore(" @"); 2 to 1000L })
        waitFor { calls.size == 1 } // once at the start
        index.connect("me@example.com"); counting.refresh()
        waitFor { calls.size == 2 }
        // Status reads that do not refresh (a choice changed, a button) never list the library again.
        repeat(5) { counting.setComponents(true, true, it % 2 == 0) }
        Thread.sleep(200)
        assertEquals(2, calls.size)
        assertTrue("never on the thread that asked: ${calls}", calls.none { it == Thread.currentThread().name.substringBefore(" @") })
        assertEquals(2, counting.backup.value.recordingCount); assertEquals(1000L, counting.backup.value.recordingBytes)
    }

    @Test fun `a partial restore says what arrived and that running it again continues`() {
        setUp()
        cloud.setComponents(true, true, true)
        runBlocking { assertEquals("OK", engine.run().code) }
        cloud.findBackups(scope, null); waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        var seen = 0
        val blobs = drive.files.values.filter { it.name.startsWith("B-") }.map { it.name }.toSet()
        drive.before = { op, name -> if (op == "download" && name in blobs && ++seen == 3) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        cloud.restoreBackup(scope, cloud.restore.value.choices.single().id, notes = false, settings = false, recordings = true)
        waitFor { cloud.restore.value.stage == RestoreStage.DONE }
        val text = cloud.restore.value.result.orEmpty()
        assertTrue(text, text.startsWith("Restored 1 recordings; skipped 0 that were already here."))
        assertTrue(text, text.endsWith("Stopped early: could not reach Google. Restore again to continue; what arrived is kept."))
    }

    @Test fun `the metered network answer reaches the screen, and a failing check means not metered`() {
        var metered = true
        val c = GoogleCloudBackup(link, scope, engine, index, backupOffered = true, metered = { if (metered) true else throw IllegalStateException("no network service") })
        assertTrue(c.onMeteredNetwork())
        metered = false
        assertFalse(c.onMeteredNetwork())
        assertFalse(GoogleCloudBackup(link, scope).onMeteredNetwork())
    }

    @Test fun `choosing recordings is kept, shown, and used by the next backup`() {
        setUp()
        cloud.setComponents(true, true, true)
        assertTrue(cloud.backup.value.includeRecordings); assertTrue(engine.includeRecordings())
        runBlocking { assertEquals("OK", engine.run().code) }
        assertEquals("the notes and two blobs for each recording", 1 + 4, drive.names("B-").size)
        cloud.setComponents(true, false, false)
        assertFalse(cloud.backup.value.includeRecordings); assertFalse(cloud.backup.value.includeSettings)
        assertTrue("the version choice is kept", cloud.backup.value.includeVersions)
    }

    @Test fun `a run that has recordings left says how many`() {
        setUp()
        cloud.setComponents(true, true, true)
        drive.partBytes = 1024; drive.afterPart = { Thread.sleep(0) }
        val slow = GoogleBackup(index, link, kit.source(), { drive }, "Test phone", "1", { System.currentTimeMillis() + counter.addAndGet(60_000) }, SecureRandom(), Mutex(), sliceMillis = 1)
        val result = runBlocking { slow.run() }
        assertEquals("CONTINUE", result.code)
        assertTrue(result.remaining > 0)
        cloud.refresh()
        assertEquals(result.remaining, cloud.backup.value.recordingsLeft)
    }
    private val counter = java.util.concurrent.atomic.AtomicLong()

    @Test fun `the restore picker lists the recordings of a backup and restoring them says what arrived`() {
        setUp()
        cloud.setComponents(true, true, true)
        runBlocking { assertEquals("OK", engine.run().code) }
        cloud.findBackups(scope, null)
        waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        val choice = cloud.restore.value.choices.single()
        assertEquals(2, choice.recordings); assertTrue(choice.recordingBytes > 20_000)
        cloud.restoreBackup(scope, choice.id, notes = false, settings = false, recordings = true)
        waitFor { cloud.restore.value.stage == RestoreStage.DONE }
        assertEquals("Restored 2 recordings; skipped 0 that were already here.", cloud.restore.value.result)
        assertEquals(setOf("rec-a", "rec-b"), restoreKit.store.entries().map { it.id }.toSet())
        // Again: the session was closed on success, so list again.
        cloud.dismissRestore()
        cloud.findBackups(scope, null); waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        cloud.restoreBackup(scope, cloud.restore.value.choices.single().id, notes = false, settings = false, recordings = true)
        waitFor { cloud.restore.value.stage == RestoreStage.DONE }
        assertEquals("Restored 0 recordings; skipped 2 that were already here.", cloud.restore.value.result)
    }

    @Test fun `a recording kept apart is told plainly`() {
        setUp()
        cloud.setComponents(true, true, true)
        runBlocking { assertEquals("OK", engine.run().code) }
        restoreKit.add("rec-a", FakeBackupRecording.pcm(9, 1), createdAt = 1_600_000_000_000L)
        cloud.findBackups(scope, null); waitFor { cloud.restore.value.stage == RestoreStage.LISTED }
        cloud.restoreBackup(scope, cloud.restore.value.choices.single().id, notes = false, settings = false, recordings = true)
        waitFor { cloud.restore.value.stage == RestoreStage.DONE }
        val text = cloud.restore.value.result.orEmpty()
        assertEquals("Restored 1 recordings; skipped 0 that were already here. 1 were kept as they are on this phone because another recording has the same id.", text)
    }
}
