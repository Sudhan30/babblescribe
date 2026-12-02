package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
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

/** Audit follow-ups for #102 and #104: Drive's time, leftovers, unconfirmed backups, hostile listings, memory, cancelling, key files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleHardeningTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val hour = 3_600_000L
    private var driveTime = 1_700_000_000_000L
    private var phoneTime = 1_700_000_000_000L
    private val drive = FakeDrive { driveTime }
    private val auth = GrantingAuthorizer()
    private val password = "correct horse battery staple".toCharArray()

    private val validNotes = object : BackupSource {
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
            BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES,
                BackupArchive.encodeDocument(BackupSnapshot(0, listOf(TranscriptEntry(id = "n1", createdAt = 1_700_000_000_000, text = "hello")), org.json.JSONObject(), emptyMap(), null)), 1, includeVersions),
        )
    }

    private inner class Phone(val label: String, val source: BackupSource = validNotes) {
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { phoneTime }).also { it.connect("me@example.com", "me@example.com") }
        val link = GoogleAccountLink(auth, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        fun engine() = GoogleBackup(index, link, source, { drive }, label, "1", { phoneTime }, SecureRandom(), Mutex())
        fun setUp() = runBlocking { engine().setUp(password.copyOf(), true, true) }
        fun backUp(): RunResult = runBlocking { engine().run() }
        fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
        val target = NotesTarget()
        fun restorer(open: ((CharArray, ByteArray) -> BackupVault)? = null) =
            if (open == null) GoogleRestore(index, link, { drive }, target, { true }, Mutex()) else GoogleRestore(index, link, { drive }, target, { true }, Mutex(), open)
        fun list(pw: CharArray? = password.copyOf()) = runBlocking { restorer().list(pw) }
    }

    private class NotesTarget : RestoreTarget {
        val notes = mutableListOf<BackupSnapshot>()
        override suspend fun importNotes(snapshot: BackupSnapshot): BackupImportResult { notes += snapshot; return BackupImportResult(snapshot.entries.size, 0, 0) }
        override fun applySettings(snapshot: BackupSnapshot) = true
    }

    private fun restoreJobOf(cloud: GoogleCloudBackup): kotlinx.coroutines.Job =
        GoogleCloudBackup::class.java.getDeclaredField("restoreJob").apply { isAccessible = true }.get(cloud) as kotlinx.coroutines.Job

    private fun blobs() = drive.files.values.filter { it.name.startsWith("B-") }

    // --- R1: Drive's time decides what is old ---

    @Test fun `clean up uses the time of the file just uploaded, not the phone clock`() {
        val a = Phone("A"); a.setUp()
        assertEquals("OK", a.backUp().code)
        val old = "B-" + "a".repeat(32); val young = "B-" + "b".repeat(32)
        drive.put(old, ByteArray(100), modifiedAt = driveTime - 30 * hour)
        drive.put(young, ByteArray(100), modifiedAt = driveTime - 1 * hour)
        // The phone's clock is wrong by a hundred days, either way.
        for (skew in listOf(-100L * 24 * hour, 100L * 24 * hour)) {
            phoneTime = driveTime + skew
            assertEquals("OK", a.backUp().code)
            assertTrue("a day old blob is deleted whatever the phone says (skew $skew)", drive.files.values.none { it.name == old })
            assertTrue("a young blob is kept whatever the phone says (skew $skew)", drive.files.values.any { it.name == young })
        }
    }

    // --- R2: copies that could not be deleted ---

    private fun notesBlob() = blobs().first()

    @Test fun `a failed delete of the old copy does not fail the backup, and a later run removes the copy that is not ours`() {
        val a = Phone("A"); a.setUp()
        assertEquals("OK", a.backUp().code)
        val name = notesBlob().name
        // The copy in Drive is no longer the bytes this phone uploaded.
        notesBlob().let { it.bytes = it.bytes.copyOf().also { b -> b[b.size - 1] = (b[b.size - 1] + 1).toByte() } }
        drive.before = { op, _ -> if (op == "delete") throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        driveTime += hour; phoneTime += hour
        assertEquals("the backup itself is done", "OK", a.backUp().code)
        assertEquals("both copies are still there", 2, drive.files.values.count { it.name == name })
        drive.before = { _, _ -> }
        driveTime += hour; phoneTime += hour
        assertEquals("OK", a.backUp().code)
        val left = drive.files.values.filter { it.name == name }
        assertEquals(1, left.size)
        assertEquals(BackupLedger(a.index).blob(name)!!.md5, java.security.MessageDigest.getInstance("MD5").digest(left.single().bytes).toHex())
    }

    @Test fun `restore tries every file of a name, so a bad copy listed first does not hide the good one`() {
        val a = Phone("A"); a.setUp(); assertEquals("OK", a.backUp().code)
        val good = notesBlob()
        val garbage = good.bytes.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() }
        drive.files.remove(good.id)
        drive.put(good.name, garbage); drive.put(good.name, good.bytes)
        val session = (a.list(null) as ListResult.Found).session
        val result = runBlocking { a.restorer().restore(session, session.choices.first(), notes = true, settings = false) }
        assertTrue("got ${(result as? RestoreResult.Failed)?.reason}", result is RestoreResult.Done)
        assertEquals(1, a.target.notes.size)
        session.close()
    }

    // --- R3: a backup that was never read back ---

    @Test fun `a manifest that could not be read back is removed by the next run`() {
        val a = Phone("A"); a.setUp()
        var failed = false
        drive.before = { op, name -> if (op == "download" && name?.startsWith("M-") == true && !failed) { failed = true; throw DriveException(DriveErrorKind.NETWORK, message = "x") } }
        assertEquals("NETWORK", a.backUp().code)
        val unconfirmed = BackupLedger(a.index).pendingManifest()
        assertNotNull(unconfirmed)
        assertEquals(1, drive.names("M-").size)
        drive.before = { _, _ -> }
        driveTime += hour; phoneTime += hour
        assertEquals("OK", a.backUp().code)
        assertEquals("only the confirmed manifest is left", listOf(BackupLedger(a.index).last()!!.manifest), drive.names("M-"))
        assertFalse(unconfirmed in drive.names("M-")); assertNull(BackupLedger(a.index).pendingManifest())
    }

    @Test fun `a confirmed backup leaves nothing pending`() {
        val a = Phone("A"); a.setUp(); assertEquals("OK", a.backUp().code)
        assertNull(BackupLedger(a.index).pendingManifest())
    }

    // --- #104 L2, L3: memory ---

    @Test fun `a phone too short of memory for the password check says so, not that the password is wrong`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B")
        val result = runBlocking { b.restorer { _, _ -> throw PasswordKeyOutOfMemory(OutOfMemoryError()) }.list(password.copyOf()) }
        assertEquals(RestoreFailure.OUT_OF_MEMORY, (result as ListResult.Failed).reason)
    }

    @Test fun `a blob that runs the phone out of memory fails the restore cleanly and writes nothing`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val session = (a.list(null) as ListResult.Found).session
        drive.before = { op, name -> if (op == "download" && name?.startsWith("B-") == true) throw OutOfMemoryError("big blob") }
        val result = runBlocking { a.restorer().restore(session, session.choices.first(), notes = true, settings = true) }
        assertEquals(RestoreFailure.OUT_OF_MEMORY, (result as RestoreResult.Failed).reason)
        assertTrue(a.target.notes.isEmpty())
        session.close()
    }

    // --- #104 L4, L6: hostile or flaky listings ---

    @Test fun `junk manifests cost a bounded number of downloads and the real newest backup is still listed`() {
        val a = Phone("A"); a.setUp(); driveTime += 10 * hour; a.backUp()
        val real = drive.files.values.first { it.name.startsWith("M-") }
        repeat(150) { drive.put("M-" + "%032x".format(it + 1), ByteArray(100_000), modifiedAt = driveTime - 5 * hour - it) }
        drive.log.clear()
        val found = a.list(null) as ListResult.Found
        found.session.use {
            assertEquals(1, it.choices.size); assertEquals(150, it.skipped)
            assertTrue("at most 100 manifests were opened", drive.log.count { l -> l.startsWith("download:M-") } <= 100)
        }
        assertTrue(real.name in drive.names("M-"))
    }

    @Test fun `listing downloads at most a fixed number of bytes in all`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        repeat(90) { drive.put("M-" + "%032x".format(it + 1), ByteArray(1_000_000), modifiedAt = driveTime + 1 + it) }
        drive.log.clear()
        (a.list(null) as ListResult.Found).session.use { assertTrue("junk beyond the budget is counted, not downloaded: ${it.skipped}", it.skipped >= 90 - 67) }
        assertTrue(drive.log.count { it.startsWith("download:M-") } <= 68)
    }

    @Test fun `a network error on a manifest is a network error, not a manifest that could not be opened`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        drive.before = { op, name -> if (op == "download" && name?.startsWith("M-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        val result = a.list(null)
        assertEquals(RestoreFailure.NETWORK, (result as ListResult.Failed).reason)
        drive.before = { _, _ -> }
        (a.list(null) as ListResult.Found).session.use { assertFalse("no false warning that backups are missing", it.rollbackWarning) }
    }

    // --- Key files with planted times ---

    private fun plantEarlierKeyFile() { drive.put("K-" + "9".repeat(32), ByteArray(BackupVault.KEY_FILE_BYTES) { 7 }, modifiedAt = driveTime - 100 * hour) }

    @Test fun `a key file planted with an early time does not make the right password fail`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        plantEarlierKeyFile()
        val b = Phone("B")
        (b.list() as ListResult.Found).session.use { assertEquals(1, it.choices.size) }
        val other = Phone("C")
        assertEquals(SetUpResult.DONE, other.setUp())
        assertEquals(BackupLedger(a.index).keyIdHex(), BackupLedger(other.index).keyIdHex())
        assertEquals(RestoreFailure.WRONG_PASSWORD, ((b.list("another long wrong password".toCharArray())) as ListResult.Failed).reason)
        assertEquals(SetUpResult.WRONG_PASSWORD, runBlocking { Phone("D").engine().setUp("another long wrong password".toCharArray(), true, true) })
    }

    // --- #104 L5: Disconnect and Cancel end a listing ---

    @Test fun `Cancel and Disconnect during a listing end it, and its keys are wiped when it finishes`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val appScope = CoroutineScope(Dispatchers.Default)
        val cloud = GoogleCloudBackup(a.link, appScope, a.engine(), a.index, backupOffered = true, restorer = GoogleRestore(a.index, a.link, { drive }, a.target, { true }, Mutex()))
        cloud.refresh()
        for (viaDisconnect in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            drive.before = { op, _ -> if (op == "list") runBlocking { gate.await() } }
            cloud.findBackups(appScope, null)
            assertEquals(RestoreStage.WORKING, cloud.restore.value.stage)
            val job = restoreJobOf(cloud)
            if (viaDisconnect) cloud.disconnect(appScope) else cloud.dismissRestore()
            assertEquals(CloudRestoreUi(), cloud.restore.value)
            gate.complete(Unit)
            // The listing ends by itself; nothing it found may stay.
            runBlocking { withTimeout(10_000) { job.join() } }
            val field = GoogleCloudBackup::class.java.getDeclaredField("session").apply { isAccessible = true }
            assertNull("no keys are kept after the listing was cancelled", field.get(cloud))
            assertEquals(CloudRestoreUi(), cloud.restore.value)
            drive.before = { _, _ -> }
            if (viaDisconnect) break
        }
    }

    // --- N3: the Drive-time half of the reuse check ---

    @Test fun `a blob that is old by Drive's time is not reused even when the phone clock jumped back and says it is young`() {
        val a = Phone("A"); a.setUp(); assertEquals("OK", a.backUp().code)
        val name = notesBlob().name
        // No manifest of this phone protects the blob any more; only its age can.
        a.index.update { it.remove("refs") }
        // 13 hours pass at Google; another phone's backup lands (a newer file in the folder); this phone's clock was set back an hour.
        driveTime += 13 * hour
        drive.put("M-" + "c".repeat(32), ByteArray(100), modifiedAt = driveTime)
        phoneTime -= hour
        drive.log.clear()
        assertEquals("OK", a.backUp().code)
        assertTrue("the notes blob went up again instead of being reused", drive.log.any { it.startsWith("start:") && it.removePrefix("start:") == name } || drive.uploads().contains(name))
    }

    @Test fun `the same blob is reused while both clocks say it is young`() {
        val a = Phone("A"); a.setUp(); assertEquals("OK", a.backUp().code)
        val name = notesBlob().name
        a.index.update { it.remove("refs") }
        driveTime += 2 * hour; phoneTime += 2 * hour
        drive.put("M-" + "c".repeat(32), ByteArray(100), modifiedAt = driveTime)
        drive.log.clear()
        assertEquals("OK", a.backUp().code)
        assertFalse(drive.uploads().contains(name))
    }

    @Test fun `a listing that fails after it was cancelled does not bring the password prompt back`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val appScope = CoroutineScope(Dispatchers.Default)
        val cloud = GoogleCloudBackup(a.link, appScope, a.engine(), a.index, backupOffered = true, restorer = GoogleRestore(a.index, a.link, { drive }, a.target, { true }, Mutex()))
        cloud.refresh()
        val gate = CompletableDeferred<Unit>()
        val entered = java.util.concurrent.CountDownLatch(1)
        drive.before = { op, _ -> if (op == "list") { entered.countDown(); runBlocking { gate.await() } } }
        cloud.findBackups(appScope, null)
        assertTrue("the listing is under way", entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val job = restoreJobOf(cloud)
        cloud.dismissRestore()
        a.index.wipe() // the keys are gone, so the finishing listing would now ask for the password
        gate.complete(Unit)
        runBlocking { withTimeout(10_000) { job.join() } }
        assertEquals("the cancelled listing shows nothing", CloudRestoreUi(), cloud.restore.value)
    }
}
