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
import org.robolectric.annotation.Config
import java.security.SecureRandom

/** The screen facing side of Change password, Start over, Delete backups and Disconnect with deletion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleCloudAdminTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val drive = FakeDrive { System.currentTimeMillis() }
    private val keystore = FakeKeystore()
    private val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() })
    private val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
    private val source = object : BackupSource {
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
            BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES, BackupArchive.encodeDocument(BackupSnapshot(0, emptyList(), org.json.JSONObject(), emptyMap(), null)), 0, includeVersions))
    }
    private val engine = GoogleBackup(index, link, source, { drive }, "Phone", "1", { System.currentTimeMillis() }, SecureRandom(), Mutex())
    private val admin = GoogleBackupAdmin(index, link, { drive }, {}, { true }, Mutex())
    private val old = "a long enough password"
    private val new = "another long enough password"
    private val cloud = GoogleCloudBackup(link, scope, engine, index, backupOffered = true, admin = admin)

    private fun waitFor(condition: () -> Boolean) = runBlocking { withTimeout(20_000) { while (!condition()) kotlinx.coroutines.delay(20) } }
    private fun setUp() {
        index.connect("me@example.com"); cloud.refresh()
        runBlocking { assertEquals(SetUpResult.DONE, engine.setUp(old.toCharArray(), true, true)) }
        cloud.refresh()
        runBlocking { assertEquals("OK", engine.run().code) }
    }

    @Test fun `changing the password shows busy, says what happened and counts the finish so the dialog can close`() {
        setUp()
        val oldChars = old.toCharArray(); val newChars = new.toCharArray()
        val before = cloud.backup.value.adminDone
        cloud.changePassword(scope, oldChars, newChars)
        waitFor { !cloud.backup.value.adminBusy && cloud.backup.value.adminDone == before + 1 }
        assertEquals("Backup password changed. Other phones keep working; use the new password to restore.", cloud.backup.value.message)
        assertTrue(oldChars.all { it == '\u0000' }); assertTrue(newChars.all { it == '\u0000' })
        assertTrue(runCatching { BackupVault.openKeyFile(new.toCharArray(), drive.files.values.single { it.name.startsWith("K-") }.bytes).close() }.isSuccess)
    }

    @Test fun `a wrong current password is explained and the dialog stays open`() {
        setUp()
        val before = cloud.backup.value.adminDone
        cloud.changePassword(scope, "not the password".toCharArray(), new.toCharArray())
        waitFor { !cloud.backup.value.adminBusy && cloud.backup.value.message != null }
        assertEquals("That is not your current backup password.", cloud.backup.value.message); assertEquals(before, cloud.backup.value.adminDone)
    }

    @Test fun `the screen lock path sends no old password`() {
        setUp()
        val before = cloud.backup.value.adminDone
        cloud.changePassword(scope, null, new.toCharArray())
        waitFor { cloud.backup.value.adminDone == before + 1 }
    }

    @Test fun `nothing starts without keys, while a backup runs, or twice at once, and typed passwords are wiped`() {
        index.connect("me@example.com"); cloud.refresh()
        val a = new.toCharArray(); val b = old.toCharArray()
        cloud.changePassword(scope, b, a)
        assertTrue(a.all { it == '\u0000' }); assertTrue(b.all { it == '\u0000' }); assertTrue(drive.log.isEmpty())
        val c = new.toCharArray(); cloud.startOver(scope, c); assertTrue(c.all { it == '\u0000' })
        setUp()
        val running = kotlinx.coroutines.flow.MutableStateFlow(true)
        val busy = GoogleCloudBackup(link, scope, engine, index, backupOffered = true, running = running, admin = admin)
        waitFor { busy.backup.value.running }
        val d = new.toCharArray(); busy.startOver(scope, d); assertTrue(d.all { it == '\u0000' })
        assertTrue("nothing was deleted", drive.files.size >= 2)
    }

    @Test fun `starting over reports it, and the next backup uploads everything again`() {
        setUp()
        val before = cloud.backup.value.adminDone
        cloud.startOver(scope, new.toCharArray())
        waitFor { cloud.backup.value.adminDone == before + 1 }
        assertEquals("Started over. Your old backups were deleted; other phones will ask for the new password.", cloud.backup.value.message)
        assertEquals("the new key file and its seal", 2, drive.files.size)
        runBlocking { assertEquals("OK", engine.run().code) }
    }

    @Test fun `deleting the backups turns backing up off here`() {
        setUp()
        cloud.deleteBackups(scope)
        waitFor { !cloud.backup.value.adminBusy && !cloud.backup.value.setUp }
        assertEquals("Your backups were deleted from Google. Notes on this phone stay. Backing up is off.", cloud.backup.value.message)
        assertTrue(drive.files.isEmpty())
    }

    @Test fun `disconnecting with the box ticked deletes the backups first, then disconnects`() {
        setUp()
        cloud.disconnect(scope, alsoDeleteBackups = true)
        waitFor { cloud.ui.value.mode == CloudBackupMode.OFF }
        assertTrue(drive.files.isEmpty()); assertNull(index.email())
    }

    @Test fun `if the deletion fails nothing is disconnected`() {
        setUp()
        drive.before = { op, _ -> if (op == "delete") throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        cloud.disconnect(scope, alsoDeleteBackups = true)
        waitFor { !cloud.backup.value.adminBusy && cloud.ui.value.message != null }
        assertEquals(CloudBackupMode.ON, cloud.ui.value.mode); assertNotNull(index.email())
        assertEquals("Your backups could not be deleted (some may be gone), so Google is still connected. Backing up is paused until you try again.", cloud.ui.value.message)
        assertTrue(drive.files.isNotEmpty())
    }

    @Test fun `disconnecting without the box leaves the backups where they are`() {
        setUp()
        val files = drive.files.size
        cloud.disconnect(scope, alsoDeleteBackups = false)
        waitFor { cloud.ui.value.mode == CloudBackupMode.OFF }
        assertEquals(files, drive.files.size)
    }

    @Test fun `a Start over that stops part way says backing up is paused, and Back up now does nothing until it is finished`() {
        setUp()
        var enqueued = 0
        val c = GoogleCloudBackup(link, scope, engine, index, backupOffered = true, enqueueRun = { enqueued++ }, admin = admin)
        c.refresh()
        drive.before = { op, name -> if (op == "delete" && name?.startsWith("K-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        c.startOver(scope, new.toCharArray())
        waitFor { !c.backup.value.adminBusy && c.backup.value.message != null }
        assertEquals("Could not reach Google part way. Some backups may be gone. Backing up is paused until you try again.", c.backup.value.message)
        assertEquals("start_over", c.backup.value.paused)
        c.backUpNow(); assertEquals(0, enqueued)
        drive.before = { _, _ -> }
        c.startOver(scope, new.toCharArray())
        waitFor { c.backup.value.paused == null && c.backup.value.adminDone == 1 }
        c.backUpNow(); assertEquals(1, enqueued)
    }

    @Test fun `deleting through Delete all history reports a refusal, a failure and a success`() {
        setUp()
        assertNull(runBlocking { cloud.deleteBackupsAndWait() }.also { assertTrue(drive.files.isEmpty()) })
        // Nothing is on: refused with the reason, not silently skipped.
        assertEquals("A backup or another change is running. Wait for it to finish, then delete the backups in Settings, Backup and restore.", runBlocking { cloud.deleteBackupsAndWait() })
        setUp2()
    }

    private fun setUp2() {
        // A failure part way, on a fresh phone.
        val ks = FakeKeystore()
        val idx = BackupIndex(BackupIndexTest.MemoryStore(), { ks.cipher() }, { ks.delete() }).also { it.connect("me@example.com") }
        val lk = GoogleAccountLink(GrantingAuthorizer(), idx, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val eng = GoogleBackup(idx, lk, source, { drive }, "Phone", "1", { System.currentTimeMillis() }, SecureRandom(), Mutex())
        runBlocking { eng.setUp(old.toCharArray(), true, true); eng.run() }
        val c = GoogleCloudBackup(lk, scope, eng, idx, backupOffered = true, admin = GoogleBackupAdmin(idx, lk, { drive }, {}, { true }, Mutex()))
        c.refresh()
        drive.before = { op, _ -> if (op == "delete") throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        val problem = runBlocking { c.deleteBackupsAndWait() }
        drive.before = { _, _ -> }
        assertEquals("Google Drive did not finish. Some backups may be gone. Backing up is paused until you try again.", problem)
    }
}
