package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

/** Change password, Start over and Delete backups (ADR-008 G9), against a fake Drive shared by several phones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupAdminTest {
    private var now = 1_700_000_000_000L
    private val drive = FakeDrive { now }
    private val auth = GrantingAuthorizer()
    private val oldPassword = "correct horse battery staple"
    private val newPassword = "a completely different long password"
    private val hour = 3_600_000L

    private val source = object : BackupSource {
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) = listOf(
            BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES, BackupArchive.encodeDocument(BackupSnapshot(0,
                listOf(TranscriptEntry(id = "n1", createdAt = 1_700_000_000_000, text = "hello")), org.json.JSONObject(), emptyMap(), null)), 1, includeVersions),
        )
    }

    private inner class Phone(val label: String) {
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com") }
        val link = GoogleAccountLink(auth, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        var cancelled = 0
        val engine get() = GoogleBackup(index, link, source, { drive }, label, "1", { now }, SecureRandom(), Mutex())
        val admin get() = GoogleBackupAdmin(index, link, { drive }, { cancelled++ }, { true }, Mutex())
        fun setUp(pw: String = oldPassword) = runBlocking { engine.setUp(pw.toCharArray(), true, true) }
        fun backUp(): RunResult = runBlocking { engine.run() }
        fun change(proof: OldProof, pw: String = newPassword) = runBlocking { admin.changePassword(proof, pw.toCharArray()) }
        fun restoreList(pw: String?) = runBlocking { GoogleRestore(index, link, { drive }, object : RestoreTarget {
            override suspend fun importNotes(snapshot: BackupSnapshot) = BackupImportResult(0, 0, 0)
            override fun applySettings(snapshot: BackupSnapshot) = true
        }, { true }, Mutex()).list(pw?.toCharArray()) }
        fun ledger() = BackupLedger(index)
        fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
    }

    private fun keyFiles() = drive.files.values.filter { it.name.startsWith("K-") }
    private fun opens(file: FakeDrive.Stored, pw: String) = runCatching { BackupVault.openKeyFile(pw.toCharArray(), file.bytes).close() }.isSuccess

    // --- Change password ---

    @Test fun `changing the password rewraps the same key with one key file, the new password opens it, the old does not, old backups still restore`() {
        val a = Phone("A"); assertEquals(SetUpResult.DONE, a.setUp()); assertEquals("OK", a.backUp().code)
        val before = keyFiles().single(); val name = before.name; val beforeBytes = before.bytes.copyOf()
        now += hour
        assertEquals(AdminResult.DONE, a.change(OldProof.Password(oldPassword.toCharArray())))
        val after = keyFiles()
        assertEquals("exactly one key file, with the same name (the key id)", listOf(name), after.map { it.name })
        assertFalse(after.single().bytes.contentEquals(beforeBytes))
        assertTrue(opens(after.single(), newPassword)); assertFalse(opens(after.single(), oldPassword))
        assertArrayEquals(after.single().bytes, a.ledger().keyFile())
        // A new phone restores the old backups with the new password only.
        val c = Phone("C")
        assertEquals(RestoreFailure.WRONG_PASSWORD, (c.restoreList(oldPassword) as ListResult.Failed).reason)
        (c.restoreList(newPassword) as ListResult.Found).session.use { assertEquals(1, it.choices.size) }
    }

    @Test fun `the phone's screen lock is enough when the old password is forgotten`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        assertEquals(AdminResult.DONE, a.change(OldProof.ScreenLock))
        assertTrue(opens(keyFiles().single(), newPassword))
    }

    @Test fun `a wrong old password changes nothing`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val before = keyFiles().single().bytes.copyOf()
        assertEquals(AdminResult.WRONG_PASSWORD, a.change(OldProof.Password("not the password at all".toCharArray())))
        assertArrayEquals(before, keyFiles().single().bytes)
    }

    @Test fun `the typed passwords are wiped whatever happens`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val old = "not the password at all".toCharArray(); val new = newPassword.toCharArray()
        runBlocking { a.admin.changePassword(OldProof.Password(old), new) }
        assertTrue(old.all { it == '\u0000' }); assertTrue(new.all { it == '\u0000' })
    }

    @Test fun `a delete that fails part way leaves the phone and Drive both holding the new openable pair, and a later run removes the old copies`() {
        for (failAt in 1..2) for (newestFirst in listOf(false, true)) {
            drive.files.clear(); drive.newestFirst = newestFirst
            val a = Phone("A$failAt$newestFirst"); a.setUp(); a.backUp()
            val oldKey = keyFiles().single().bytes.copyOf()
            now += hour
            var deletes = 0
            drive.before = { op, _ -> if (op == "delete" && ++deletes == failAt) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
            assertEquals("the change is in force but not complete, and says so", AdminResult.INCOMPLETE, a.change(OldProof.ScreenLock))
            assertTrue("a cleanup is pending", a.ledger().keyCleanup())
            drive.before = { _, _ -> }
            val ledgerKey = a.ledger().keyFile()!!
            assertFalse("the phone holds the new key file", ledgerKey.contentEquals(oldKey)); assertEquals(2L, a.ledger().keyGen())
            assertTrue("Drive holds the new key file, openable with the new password", keyFiles().any { it.bytes.contentEquals(ledgerKey) && opens(it, newPassword) })
            assertTrue("a seal for it is there", sealFiles().any { a.vault().verifyKeyFile(ledgerKey, it.bytes) == 2L })
            now += hour
            assertEquals("OK", a.backUp().code)
            assertEquals("the next run removed what was left", 1, keyFiles().size); assertEquals(1, sealFiles().size)
            assertFalse("and cleared the marker", a.ledger().keyCleanup())
            assertArrayEquals(ledgerKey, keyFiles().single().bytes)
            assertTrue(newPhoneCanRestoreWith(newPassword))
        }
        drive.newestFirst = false
    }

    @Test fun `another phone keeps working after a password change, and its older copy of the key file never undoes it`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B"); assertEquals(SetUpResult.DONE, b.setUp()); now += hour; assertEquals("OK", b.backUp().code)
        assertEquals(AdminResult.DONE, a.change(OldProof.ScreenLock))
        val changed = keyFiles().single().bytes.copyOf()
        // B still holds the old key file bytes; the file in Drive has the same name and other bytes.
        assertFalse(changed.contentEquals(b.ledger().keyFile()))
        now += hour
        assertEquals("OK", b.backUp().code)
        assertArrayEquals("the new key file was not replaced by B's older copy", changed, keyFiles().single().bytes)
        assertArrayEquals("B adopted it", changed, b.ledger().keyFile())
        assertEquals(1, keyFiles().size)
        assertTrue(opens(keyFiles().single(), newPassword))
    }

    @Test fun `a really damaged key file is still put back`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val good = keyFiles().single().bytes.copyOf()
        fun flip(at: Int) = { f: FakeDrive.Stored -> f.bytes = f.bytes.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() } }
        // The same Drive file with other bytes is damage whatever it looks like: a flipped bit in the header, the salt, the wrapped key or the tag.
        for (damage in listOf({ f: FakeDrive.Stored -> f.bytes = ByteArray(112) { 7 } }, { f: FakeDrive.Stored -> f.bytes = f.bytes.copyOf(50) }, flip(10), flip(40), flip(60), flip(100), flip(111))) {
            damage(keyFiles().single())
            now += hour
            assertEquals("OK", a.backUp().code)
            assertArrayEquals(good, keyFiles().single().bytes)
        }
    }

    @Test fun `a key file of another key id under this name is not adopted`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val name = keyFiles().single().name
        val stranger = BackupVault.create(); val strangerFile = stranger.createKeyFile("another strange long password".toCharArray())
        // A new Drive file (so not the one this phone knows) with the right name and the wrong key.
        drive.files.values.removeAll { it.name == name }
        drive.put(name, strangerFile)
        now += hour
        assertEquals("OK", a.backUp().code)
        assertTrue("A's own key file is back", opens(keyFiles().single(), oldPassword)); assertEquals(name, keyFiles().single().name)
    }

    @Test fun `changing the password needs keys, a connection and an offering build`() {
        val fresh = Phone("F")
        assertEquals(AdminResult.NOT_SET_UP, fresh.change(OldProof.ScreenLock))
        val a = Phone("A"); a.setUp(); a.backUp()
        auth.failWith = AuthOutcome.Failed("AUTH")
        assertEquals(AdminResult.AUTH, a.change(OldProof.ScreenLock)); auth.failWith = null
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(AdminResult.NETWORK, a.change(OldProof.ScreenLock)); drive.before = { _, _ -> }
        val closed = GoogleBackupAdmin(a.index, a.link, { drive }, {}, { false }, Mutex())
        assertEquals(AdminResult.NOT_OFFERED, runBlocking { closed.changePassword(OldProof.ScreenLock, newPassword.toCharArray()) })
        a.index.wipe()
        assertEquals(AdminResult.NOT_CONNECTED, a.change(OldProof.ScreenLock))
        // The account was started over elsewhere: this key file is gone and another is there.
        val b = Phone("B"); b.setUp(); b.backUp()
        drive.files.clear(); val c = Phone("C"); c.setUp("another long password for c"); c.backUp()
        assertEquals(AdminResult.KEY_CHANGED, b.change(OldProof.ScreenLock))
    }

    // --- Start over ---

    @Test fun `starting over deletes every file, makes a new key, and other phones stop with KEY_CHANGED`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B"); b.setUp(); now += hour; b.backUp()
        drive.put("B-" + "e".repeat(32), ByteArray(40)); drive.put("something-else", ByteArray(5))
        val oldId = a.ledger().keyIdHex()
        now += hour
        assertEquals(AdminResult.DONE, runBlocking { a.admin.startOver(newPassword.toCharArray()) })
        assertEquals("only the new key file and its seal", 2, drive.files.size)
        val key = keyFiles().single()
        assertNotEquals(oldId, a.ledger().keyIdHex()); assertEquals("K-" + a.ledger().keyIdHex(), key.name)
        assertTrue(opens(key, newPassword)); assertFalse(opens(key, oldPassword))
        // The other phone finds its key id gone.
        now += hour
        assertEquals("KEY_CHANGED", b.backUp().code)
        // A backs up again from scratch under the new key, keeping its sequence number going.
        val seqBefore = a.ledger().deviceId()
        assertEquals("OK", a.backUp().code)
        assertEquals(seqBefore, a.ledger().deviceId())
        (Phone("C").restoreList(newPassword) as ListResult.Found).session.use { assertEquals(1, it.choices.size) }
    }

    @Test fun `if an old key file cannot be deleted nothing new is made, so the old key still wins nowhere it should not`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val oldId = a.ledger().keyIdHex()
        drive.before = { op, name -> if (op == "delete" && name?.startsWith("K-") == true) throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        assertEquals(AdminResult.SERVER, runBlocking { a.admin.startOver(newPassword.toCharArray()) })
        drive.before = { _, _ -> }
        assertEquals("no new key file was uploaded", listOf("K-$oldId"), keyFiles().map { it.name })
        assertEquals("this phone still has its keys", oldId, a.ledger().keyIdHex())
        assertEquals("start_over", a.ledger().paused())
        val filesBefore = drive.files.values.map { it.name to it.bytes.toList() }
        assertEquals("PAUSED", a.backUp().code)
        assertEquals("the paused run touched nothing in Drive", filesBefore, drive.files.values.map { it.name to it.bytes.toList() })
        assertEquals("a password change is refused too", AdminResult.PAUSED, a.change(OldProof.ScreenLock))
    }

    @Test fun `a folder that is not empty afterwards is a failure and nothing new is made`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val oldKey = keyFiles().single().name
        drive.undeletable += oldKey // Drive says the old key file is deleted, and lists it again
        assertEquals(AdminResult.SERVER, runBlocking { a.admin.startOver(newPassword.toCharArray()) })
        assertEquals("no new key file next to the old one", listOf(oldKey), keyFiles().map { it.name })
        assertEquals("start_over", a.ledger().paused())
        assertEquals("the old key must not be put back by the next run", "PAUSED", a.backUp().code)
    }

    @Test fun `starting over needs keys on this phone`() {
        val fresh = Phone("F")
        assertEquals(AdminResult.NOT_SET_UP, runBlocking { fresh.admin.startOver(newPassword.toCharArray()) })
        assertTrue(drive.files.isEmpty())
    }

    // --- Delete backups ---

    @Test fun `deleting the backups leaves no file, turns backing up off here, and stops the schedule`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        a.engine.setSchedule(ScheduleSettings(ScheduleSettings.DAILY))
        assertEquals(AdminResult.DONE, runBlocking { a.admin.deleteBackups() })
        assertTrue("zero files", drive.files.isEmpty())
        assertEquals(1, a.cancelled)
        assertFalse(a.ledger().isSetUp()); assertEquals(ScheduleSettings.OFF, a.ledger().schedule().mode)
        assertEquals("NOT_SET_UP", a.backUp().code)
        assertNotNull("the device id stays", a.ledger().deviceId())
        // Turning backup on again starts clean.
        assertEquals(SetUpResult.DONE, a.setUp()); assertEquals("OK", a.backUp().code)
    }

    @Test fun `a deletion that fails part way keeps the keys and says so`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        var n = 0
        drive.before = { op, _ -> if (op == "delete" && ++n == 2) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(AdminResult.NETWORK, runBlocking { a.admin.deleteBackups() })
        drive.before = { _, _ -> }
        assertTrue("the keys are kept so the same action can be repeated", a.ledger().isSetUp())
        assertEquals("the schedule stopped as soon as deleting began", 1, a.cancelled); assertEquals("delete", a.ledger().paused())
        assertEquals("backing up is paused, so nothing is re-uploaded while files are going", "PAUSED", a.backUp().code)
        assertEquals(AdminResult.DONE, runBlocking { a.admin.deleteBackups() }); assertTrue(drive.files.isEmpty()); assertNull(a.ledger().paused())
    }

    @Test fun `an empty account deletes cleanly`() {
        val a = Phone("A"); a.setUp()
        drive.files.clear()
        assertEquals(AdminResult.DONE, runBlocking { a.admin.deleteBackups() })
    }

    // --- Key files are authenticated (audit M1) ---

    private fun sealFiles() = drive.files.values.filter { it.name.startsWith("A-") }
    private fun newPhoneCanRestoreWith(pw: String) = (Phone("N" + System.nanoTime()).restoreList(pw) as? ListResult.Found)?.session?.use { it.choices.isNotEmpty() } == true
    private fun newPhoneCanRestore() = (Phone("N" + System.nanoTime()).restoreList(oldPassword) as? ListResult.Found)?.session?.use { it.choices.isNotEmpty() } == true

    @Test fun `a planted key file with a copied header is ignored and healed away, and a new phone still restores`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single(); val name = real.name; val good = real.bytes.copyOf()
        // Someone with write access deletes the real key file and its seal and plants a file with the same public header and other contents.
        val fake = good.copyOf().also { for (i in 60 until it.size) it[i] = (it[i] + 1).toByte() }
        drive.files.values.removeAll { it.name == name || it.name.startsWith("A-") }
        drive.put(name, fake); drive.put(sealFiles().firstOrNull()?.name ?: ("A-" + name.removePrefix("K-")), ByteArray(40) { 9 })
        now += hour
        assertEquals("OK", a.backUp().code)
        assertArrayEquals("the phone put its own copy back", good, keyFiles().single().bytes)
        assertEquals("one seal, and it is the real one", 1, sealFiles().size)
        assertTrue("a new phone with the right password is not told it is wrong", newPhoneCanRestore())
    }

    @Test fun `a planted file next to the real one is removed so a new phone does not find it first`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val name = keyFiles().single().name; val good = keyFiles().single().bytes.copyOf()
        drive.put(name, good.copyOf().also { it[70] = (it[70] + 1).toByte() }, modifiedAt = now - 100 * hour) // earlier, so it would be tried first
        now += hour
        assertEquals("OK", a.backUp().code)
        assertEquals(1, keyFiles().size); assertArrayEquals(good, keyFiles().single().bytes)
    }

    @Test fun `an old authentic pair put back after a password change is not believed`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val oldKey = keyFiles().single().bytes.copyOf(); val oldSeal = sealFiles().single().bytes.copyOf()
        assertEquals(AdminResult.DONE, a.change(OldProof.ScreenLock))
        val newKey = keyFiles().single().bytes.copyOf()
        // The replay: the old pair (both authentic, generation 1) replaces the new one.
        drive.files.values.removeAll { it.name.startsWith("K-") || it.name.startsWith("A-") }
        drive.put(keyFiles().firstOrNull()?.name ?: "K-" + a.ledger().keyIdHex(), oldKey); drive.put("A-" + a.ledger().keyIdHex(), oldSeal)
        now += hour
        assertEquals("OK", a.backUp().code)
        assertArrayEquals("generation 2 is back", newKey, keyFiles().single().bytes)
        assertTrue(opens(keyFiles().single(), newPassword)); assertFalse(opens(keyFiles().single(), oldPassword))
    }

    @Test fun `a phone never lowers its generation, so a missing seal sealed again at 1 by a new phone plus a replayed old pair does not undo the change`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val oldKey = keyFiles().single().bytes.copyOf(); val oldSeal = sealFiles().single().bytes.copyOf()
        assertEquals(AdminResult.DONE, a.change(OldProof.ScreenLock))
        val newKey = keyFiles().single().bytes.copyOf()
        assertEquals(2L, a.ledger().keyGen())
        // Someone with write access deletes the seal; a new phone sets up with the new password and seals the current key file at generation 1;
        // then the old authentic pair (also generation 1) is put back.
        drive.files.values.removeAll { it.name.startsWith("A-") }
        val b = Phone("B"); assertEquals(SetUpResult.DONE, b.setUp(newPassword))
        drive.put("K-" + a.ledger().keyIdHex(), oldKey, modifiedAt = now - 100 * hour); drive.put("A-" + a.ledger().keyIdHex(), oldSeal)
        now += hour
        assertEquals("OK", a.backUp().code)
        assertEquals("the generation was not lowered to match", 2L, a.ledger().keyGen())
        assertArrayEquals(newKey, a.ledger().keyFile())
        assertEquals(1, keyFiles().size); assertArrayEquals(newKey, keyFiles().single().bytes)
        assertEquals(1, sealFiles().size); assertEquals("resealed at its own generation", 2L, a.vault().verifyKeyFile(newKey, sealFiles().single().bytes))
        assertTrue(opens(keyFiles().single(), newPassword)); assertFalse(opens(keyFiles().single(), oldPassword))
    }

    @Test fun `a cleanup that keeps failing keeps its marker, and a new phone refuses the old password while the old file exists`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        now += hour
        drive.before = { op, name -> if (op == "delete" && name != null) throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        assertEquals(AdminResult.INCOMPLETE, a.change(OldProof.ScreenLock))
        now += hour
        assertEquals("OK", a.backUp().code)
        assertTrue("the marker stays until the old copies are gone", a.ledger().keyCleanup())
        drive.before = { _, _ -> }
        assertEquals("the old key file is still in Drive", 2, keyFiles().size)
        // A new phone with the OLD password: the old file opens, but it is not the one in force.
        val old = Phone("N1"); assertEquals(SetUpResult.PASSWORD_CHANGED, old.setUp(oldPassword))
        assertEquals(RestoreFailure.PASSWORD_CHANGED, (Phone("N2").restoreList(oldPassword) as ListResult.Failed).reason)
        assertNull("nothing was saved on the refused phone", old.ledger().masterKey())
        // With the NEW password both work, although the old file is older and listed first.
        assertEquals(SetUpResult.DONE, Phone("N3").setUp(newPassword))
        assertTrue(newPhoneCanRestoreWith(newPassword))
        assertEquals("the old password is still refused after those", RestoreFailure.PASSWORD_CHANGED, (Phone("N4").restoreList(oldPassword) as ListResult.Failed).reason)
        // Once deleting works, the next run finishes the cleanup.
        now += hour
        assertEquals("OK", a.backUp().code)
        assertFalse(a.ledger().keyCleanup()); assertEquals(1, keyFiles().size)
        assertEquals(RestoreFailure.WRONG_PASSWORD, (Phone("N5").restoreList(oldPassword) as ListResult.Failed).reason)
    }

    @Test fun `junk key files and seals cannot hide the real pair in either listing order`() {
        for (newest in listOf(false, true)) { drive.files.clear(); drive.newestFirst = newest; junkCannotHideTheRealPair() }
        drive.newestFirst = false
    }

    private fun junkCannotHideTheRealPair() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B"); assertEquals(SetUpResult.DONE, b.setUp()); b.backUp()
        assertEquals(AdminResult.DONE, a.change(OldProof.ScreenLock))
        val name = "K-" + a.ledger().keyIdHex(); val sealName = "A-" + a.ledger().keyIdHex()
        val newKey = keyFiles().single().bytes.copyOf(); val newSeal = sealFiles().single().bytes.copyOf()
        val random = java.util.Random(7)
        drive.files.values.removeAll { it.name == name || it.name == sealName }
        repeat(9) { drive.put(name, ByteArray(newKey.size).also { random.nextBytes(it) }, modifiedAt = now - 200 * hour) }
        repeat(9) { drive.put(sealName, ByteArray(40).also { random.nextBytes(it) }, modifiedAt = now - 200 * hour) }
        drive.put(name, newKey); drive.put(sealName, newSeal)
        now += hour
        assertEquals("OK", b.backUp().code)
        assertEquals("B adopted the change it had missed", 2L, b.ledger().keyGen()); assertArrayEquals(newKey, b.ledger().keyFile())
        assertEquals(1, keyFiles().size); assertArrayEquals("the real pair is still there", newKey, keyFiles().single().bytes)
        assertEquals(1, sealFiles().size); assertArrayEquals(newSeal, sealFiles().single().bytes)
        assertTrue(opens(keyFiles().single(), newPassword))
    }

    @Test fun `more key files than can be looked at stop a password change and a backup run with nothing deleted or uploaded`() {
        for (newest in listOf(false, true)) { drive.files.clear(); drive.newestFirst = newest; tooManyKeyFiles() }
        drive.newestFirst = false
    }

    private fun tooManyKeyFiles() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val name = "K-" + a.ledger().keyIdHex()
        val random = java.util.Random(3)
        // Copies of the real public header with a garbage tail: not provably fake without the password, so they must not be deleted.
        val header = keyFiles().first().bytes.copyOf()
        repeat(GoogleKeyFiles.LIMIT + 5) { drive.put(name, header.copyOf().also { h -> for (i in 70 until h.size) h[i] = random.nextInt().toByte() }, modifiedAt = now - 300 * hour) }
        val before = drive.files.values.map { it.id to it.bytes.toList() }.toSet()
        val uploadsBefore = drive.uploads().size
        assertEquals(AdminResult.KEY_FILES, a.change(OldProof.ScreenLock))
        now += hour
        assertEquals("KEY_FILES", a.backUp().code)
        assertEquals("nothing was deleted or changed", before, drive.files.values.map { it.id to it.bytes.toList() }.toSet())
        assertEquals("nothing was uploaded", uploadsBefore, drive.uploads().size)
        assertEquals(1L, a.ledger().keyGen())
    }

    @Test fun `only files that were checked are deleted`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val unrelated = drive.put("K-" + "0".repeat(32), ByteArray(10)) // another key id: never ours to remove
        now += hour
        assertEquals("OK", a.backUp().code)
        assertTrue(drive.files.values.any { it.id == unrelated.id })
    }

    // --- Key files under other key ids, floods, and the guards that cannot decide (pre-release hardening) ---

    /** A real key file of another key, planted under its own name with an old date (it costs a password check to rule out). */
    private fun plantForeignKey(age: Long = 500 * hour, sealed: Boolean = false) {
        val v = BackupVault.create()
        val file = v.createKeyFile("some other long password".toCharArray())
        drive.put("K-" + v.keyId.toHex(), file, modifiedAt = now - age)
        if (sealed) drive.put("A-" + v.keyId.toHex(), v.sealKeyFile(file, 1), modifiedAt = now - age)
        v.close()
    }

    @Test fun `keys planted under other key ids with old dates cannot make the right password fail on a new phone`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        repeat(5) { plantForeignKey() }
        repeat(5) { drive.put("K-" + "%032x".format(it + 1), ByteArray(keyFiles().first().bytes.size) { b -> (b * 7 + it).toByte() }, modifiedAt = now - 600 * hour) } // junk bytes
        drive.put("K-" + "f".repeat(32), keyFiles().first { it.name == "K-" + a.ledger().keyIdHex() }.bytes, modifiedAt = now - 700 * hour) // a copy under the wrong name
        val n1 = Phone("N1"); assertEquals(SetUpResult.DONE, n1.setUp())
        (Phone("N2").restoreList(oldPassword) as ListResult.Found).session.use { assertEquals(1, it.choices.size) }
        assertEquals("a wrong password is still a wrong password", RestoreFailure.WRONG_PASSWORD, (Phone("N3").restoreList("not the password at all") as ListResult.Failed).reason)
    }

    @Test fun `a phone that holds the key removes only provably junk key files of other names, never a well formed foreign one`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        // Well formed foreign key files: unsealed, sealed, young and old. None may be deleted (another phone's setup, a race, a legacy file).
        plantForeignKey(); plantForeignKey(sealed = true); plantForeignKey(age = 60_000L)
        val foreign = keyFiles().map { it.id }.toSet() - real.id
        // Provably junk: random bytes under a foreign name, and a real header under a name that is not its own key id.
        val junk1 = drive.put("K-" + "%032x".format(99), ByteArray(real.bytes.size) { (it * 13).toByte() }, modifiedAt = now - 500 * hour)
        val junk2 = drive.put("K-" + "e".repeat(32), real.bytes.copyOf(), modifiedAt = now - 500 * hour)
        val shortOne = drive.put("K-" + "d".repeat(32), ByteArray(10), modifiedAt = now - 500 * hour) // another size: left alone
        now += hour
        assertEquals("OK", a.backUp().code)
        val ids = drive.files.values.map { it.id }.toSet()
        assertTrue("the real key file stays", real.id in ids)
        assertTrue("every well formed foreign key file stays", ids.containsAll(foreign))
        assertFalse(junk1.id in ids); assertFalse(junk2.id in ids)
        assertTrue("a file of another size is not judged", shortOne.id in ids)
    }

    @Test fun `right size junk beyond the cap cannot crowd out the real key file, it is reported and nothing real is deleted`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        val random = java.util.Random(21)
        repeat(GoogleKeyFiles.LIMIT + 5) { drive.put("K-" + "%032x".format(1000 + it), ByteArray(real.bytes.size).also { b -> random.nextBytes(b) }, modifiedAt = now - 900 * hour) }
        val before = drive.files.values.map { it.id }.toSet()
        assertEquals(SetUpResult.KEY_FILES, Phone("N1").setUp())
        assertEquals(RestoreFailure.KEY_FILES, (Phone("N2").restoreList(oldPassword) as ListResult.Failed).reason)
        assertEquals("nothing was deleted by a new phone", before, drive.files.values.map { it.id }.toSet())
        assertTrue(real.id in drive.files.keys || drive.files.values.any { it.id == real.id })
    }

    /** A cheap well formed foreign key file: the real file's header with another key id (and the matching name). No password work needed. */
    private fun wellFormedForeign(real: ByteArray, n: Int, age: Long, sealed: Boolean = false): FakeDrive.Stored {
        val id = ByteArray(GoogleBackupFormat.KEY_ID_BYTES) { b -> (n shr (8 * (b % 4)) xor (b * 31 + 7)).toByte() }
        val bytes = real.copyOf().also { System.arraycopy(id, 0, it, 9, id.size) }
        check(BackupVault.keyFileKeyIdOrNull(bytes)!!.contentEquals(id))
        val file = drive.put("K-" + id.toHex(), bytes, modifiedAt = now - age)
        if (sealed) drive.put("A-" + id.toHex(), ByteArray(40) { 3 }, modifiedAt = now - age)
        return file
    }

    @Test fun `well formed unsealed foreign key files over the limit are cleared a week after this phone first saw them, backups resume, young and sealed ones stay, and the user is told meanwhile`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        // Drive's own times are whatever the planter set: some very old, some in the future. They decide nothing.
        val old = (1..400).map { wellFormedForeign(real.bytes, it, age = if (it % 2 == 0) 90 * 24 * hour else -30 * 24 * hour) }
        val sealed = (2001..2003).map { wellFormedForeign(real.bytes, it, age = 20 * 24 * hour, sealed = true) }
        assertEquals("a new phone is locked out, loudly", SetUpResult.KEY_FILES, Phone("N0").setUp())
        now += hour
        assertEquals("KEY_FILES", a.backUp().code)
        assertTrue("nothing is removed on first sight, whatever Drive says about their age", old.all { f -> drive.files.values.any { it.id == f.id } })
        now += 8 * 24 * hour
        val young = (1001..1005).map { wellFormedForeign(real.bytes, it, age = 0L) }
        val codes = ArrayList<String>()
        repeat(3) { codes += a.backUp().code; now += hour }
        assertEquals("told while over the limit, then resumed: $codes", listOf("KEY_FILES", "OK", "OK"), codes)
        assertEquals("a notice is due after three in a row", "KEY_FILES", BackupAlert.due(listOf("KEY_FILES", "KEY_FILES", "KEY_FILES").map { BackupRun(now, it) }, true, now, now, null))
        val ids = drive.files.values.map { it.id }.toSet()
        assertTrue("the real key file stays", real.id in ids)
        assertTrue("no old unsealed file is left", old.none { it.id in ids })
        assertTrue("files first seen a moment ago are untouched", young.all { it.id in ids })
        assertTrue("sealed foreign pairs untouched", sealed.all { it.id in ids } && drive.files.values.count { it.name.startsWith("A-") && it.bytes.size == 40 && it.bytes[0] == 3.toByte() } == 3)
        assertEquals("a new phone works again", SetUpResult.DONE, Phone("N1").setUp())
    }

    @Test fun `thirteen planted well formed key files lock a new phone out, the existing phone says so and clears them, and the right password then works`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        val planted = (1..13).map { wellFormedForeign(real.bytes, it, age = 0L) }
        assertEquals(SetUpResult.KEY_FILES, Phone("N0").setUp())
        now += hour
        assertEquals("the key holder notifies at the same threshold the new phone gives up at", "KEY_FILES", a.backUp().code)
        now += 8 * 24 * hour
        assertEquals("OK", a.backUp().code)
        assertTrue(planted.none { f -> drive.files.values.any { it.id == f.id } })
        assertEquals(SetUpResult.DONE, Phone("N1").setUp())
        (Phone("N2").restoreList(oldPassword) as ListResult.Found).session.use { assertTrue(it.choices.isNotEmpty()) }
    }

    @Test fun `a seal at the wrong size protects nothing, and a seal counts only at its exact size`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        val planted = (1..13).map { n -> wellFormedForeign(real.bytes, n, age = 0L).also { f -> drive.put("A-" + f.name.removePrefix("K-"), ByteArray(3), modifiedAt = now) } }
        now += hour; a.backUp()
        now += 8 * 24 * hour
        assertEquals("OK", a.backUp().code)
        assertTrue("planted keys with a 3 byte fake seal are cleared", planted.none { f -> drive.files.values.any { it.id == f.id } })
    }

    @Test fun `under the limit nothing well formed is touched whatever its age, and past the ceiling the run stops with the notice code`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        val few = (1..8).map { wellFormedForeign(real.bytes, it, age = 90 * 24 * hour) }
        now += 30 * 24 * hour
        assertEquals("OK", a.backUp().code)
        now += 30 * 24 * hour
        assertEquals("OK", a.backUp().code)
        assertTrue(few.all { f -> drive.files.values.any { it.id == f.id } })
        repeat(GoogleBackup.STRAY_CEILING) { wellFormedForeign(real.bytes, 10_000 + it, age = 90 * 24 * hour) }
        val before = drive.files.values.map { it.id }.toSet()
        now += hour
        assertEquals("KEY_FILES", a.backUp().code)
        assertEquals("nothing was deleted past the ceiling", before, drive.files.values.map { it.id }.toSet())
    }

    @Test fun `inspection judges only what it can prove`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val vault = a.vault()
        val ours = "K-" + a.ledger().keyIdHex(); val sealName = "A-" + a.ledger().keyIdHex()
        val real = keyFiles().single().bytes.copyOf()
        // A file under our name whose header names another key id is fake.
        val foreignHeader = real.copyOf().also { System.arraycopy(ByteArray(16) { 9 }, 0, it, 9, 16) }
        val fakeKey = drive.put(ours, foreignHeader)
        assertTrue(runBlocking { GoogleKeyFiles.inspect(drive, vault, runBlocking { drive.listFiles(null) }) }.fake.contains(fakeKey.id))
        // A seal that fits no examined key file is NOT called fake when not every key file could be examined.
        repeat(GoogleKeyFiles.LIMIT + 1) { drive.put(ours, real.copyOf().also { b -> b[100] = (b[100] + it + 1).toByte() }) }
        val odd = drive.put(sealName, ByteArray(40) { 5 })
        val result = runBlocking { GoogleKeyFiles.inspect(drive, vault, runBlocking { drive.listFiles(null) }) }
        assertTrue(result.incomplete); assertFalse("kept: a key file it did not look at might fit it", result.fake.contains(odd.id))
        vault.close()
    }

    @Test fun `a new phone ignores right size files whose header does not match their name, however many`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val real = keyFiles().single()
        repeat(15) { n -> drive.put("K-" + "%032x".format(500 + n), real.bytes.copyOf(), modifiedAt = now - 800 * hour) } // real header, wrong name, older than the real file
        repeat(15) { n -> drive.put("K-" + "%032x".format(900 + n), ByteArray(real.bytes.size) { b -> (b + n).toByte() }, modifiedAt = now - 900 * hour) }
        assertEquals(SetUpResult.DONE, Phone("N1").setUp())
        (Phone("N2").restoreList(oldPassword) as ListResult.Found).session.use { assertEquals(1, it.choices.size) }
    }

    @Test fun `more possible key files than can be tried fails closed with a notice code, and nothing is tried`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        repeat(GoogleKeyFiles.MAX_OPEN_TRIES + 2) { plantForeignKey() }
        assertEquals(SetUpResult.KEY_FILES, Phone("N1").setUp())
        assertEquals(RestoreFailure.KEY_FILES, (Phone("N2").restoreList(oldPassword) as ListResult.Failed).reason)
    }

    @Test fun `a flood of files under the key name stops runs with a code that notifies, and the fake ones are cleared a few runs later`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val name = "K-" + a.ledger().keyIdHex()
        val size = keyFiles().first().bytes.size
        val random = java.util.Random(11)
        repeat(GoogleKeyFiles.LIMIT + 1) { drive.put(name, ByteArray(size).also { random.nextBytes(it) }, modifiedAt = now - 400 * hour) }
        now += hour
        assertEquals(AdminResult.KEY_FILES, a.change(OldProof.ScreenLock))
        assertEquals("nothing was deleted by the refused change", GoogleKeyFiles.LIMIT + 2, keyFiles().size)
        assertEquals("KEY_FILES", a.backUp().code)
        assertEquals("a notice is due after three in a row", "KEY_FILES", BackupAlert.due(listOf("KEY_FILES", "KEY_FILES", "KEY_FILES").map { BackupRun(now, it) }, true, now, now, null))
        var codes = ArrayList<String>()
        repeat(4) { now += hour; codes += a.backUp().code }
        assertTrue("later runs make progress: $codes", codes.contains("OK"))
        assertEquals(1, keyFiles().size); assertTrue(opens(keyFiles().single(), oldPassword))
    }

    @Test fun `a flood that appears while a password change reads its own upload back withdraws the change and deletes nothing`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val name = "K-" + a.ledger().keyIdHex()
        val size = keyFiles().first().bytes.size
        val oldKey = keyFiles().single().bytes.copyOf()
        var planted = false
        var keyDownloads = 0
        drive.before = { op, n ->
            if (op == "download" && n?.startsWith("K-") == true && !planted && ++keyDownloads == 2) {
                planted = true
                val random = java.util.Random(5)
                repeat(GoogleKeyFiles.LIMIT + 5) { drive.put(name, ByteArray(size).also { random.nextBytes(it) }, modifiedAt = now - 300 * hour) }
            }
        }
        val result = a.change(OldProof.ScreenLock)
        drive.before = { _, _ -> }
        assertTrue("the guard after the upload ran", planted)
        assertEquals(AdminResult.KEY_FILES, result)
        assertTrue("the old key file was not deleted", keyFiles().any { it.bytes.contentEquals(oldKey) })
        assertEquals("the new pair was withdrawn: the phone still holds the old key", oldKey.toList(), a.ledger().keyFile()!!.toList())
        assertEquals(1L, a.ledger().keyGen())
    }

    @Test fun `when the seals cannot all be examined set up and restore decide nothing`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val sealName = "A-" + a.ledger().keyIdHex()
        repeat(GoogleKeyFiles.LIMIT + 5) { drive.put(sealName, ByteArray(40) { b -> (b + it).toByte() }, modifiedAt = now - 100 * hour) }
        val before = drive.files.values.map { it.id }.toSet()
        assertEquals(SetUpResult.SERVER, Phone("N1").setUp())
        assertEquals(RestoreFailure.SERVER, (Phone("N2").restoreList(oldPassword) as ListResult.Failed).reason)
        assertEquals("nothing was uploaded or deleted by them", before, drive.files.values.map { it.id }.toSet())
    }

    @Test fun `a seal is made from the master key, covers the generation and the file, and cannot be moved`() {
        val v = BackupVault.create(); val other = BackupVault.create()
        val file = v.createKeyFile(oldPassword.toCharArray())
        val seal = v.sealKeyFile(file, 3)
        assertEquals(3L, v.verifyKeyFile(file, seal))
        assertNull("another key", other.verifyKeyFile(file, seal))
        assertNull("another file", v.verifyKeyFile(file.copyOf().also { it[70] = (it[70] + 1).toByte() }, seal))
        assertNull("a higher generation claimed", v.verifyKeyFile(file, seal.copyOf().also { it[7] = 4 }))
        assertNull("wrong size", v.verifyKeyFile(file, seal.copyOf(39)))
        assertNull("zero generation", v.verifyKeyFile(file, ByteArray(40)))
    }

    @Test fun `two valid files of the same generation are decided the same way on every phone`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B"); b.setUp()
        val vault = a.vault()
        val x = vault.createKeyFile("password number one long".toCharArray()); val y = vault.createKeyFile("password number two long".toCharArray())
        val winner: ByteArray = if (GoogleKeyFiles.beats(2, x, 2, y)) x else y
        val loser: ByteArray = if (winner === x) y else x
        assertTrue(GoogleKeyFiles.beats(2, winner, 2, loser)); assertFalse(GoogleKeyFiles.beats(2, loser, 2, winner))
        assertTrue("a higher generation always wins", GoogleKeyFiles.beats(3, y, 2, x) && GoogleKeyFiles.beats(3, x, 2, y))
        drive.files.values.removeAll { it.name.startsWith("K-") || it.name.startsWith("A-") }
        val name = "K-" + a.ledger().keyIdHex()
        for (f in listOf(x, y)) drive.put(name, f)
        drive.put("A-" + a.ledger().keyIdHex(), vault.sealKeyFile(x, 2)); drive.put("A-" + a.ledger().keyIdHex(), vault.sealKeyFile(y, 2))
        now += hour
        assertEquals("OK", a.backUp().code); assertEquals("OK", b.backUp().code)
        assertArrayEquals(winner, a.ledger().keyFile()); assertArrayEquals("both phones took the same one", winner, b.ledger().keyFile())
        assertEquals(1, keyFiles().size); assertArrayEquals(winner, keyFiles().single().bytes)
        vault.close()
    }

    @Test fun `two phones changing the password at once end with one password in force and never the old one`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        val b = Phone("B"); assertEquals(SetUpResult.DONE, b.setUp()); b.backUp()
        var done = false
        var keyDownloads = 0
        var bResult: AdminResult? = null
        // While A reads back its new key file (its second key file download; the first is the check of what is in force), B's change runs completely.
        drive.before = { op, name -> if (op == "download" && name?.startsWith("K-") == true && !done && ++keyDownloads == 2) { done = true; bResult = b.change(OldProof.ScreenLock, "the other phone's new password") } }
        val aResult = a.change(OldProof.ScreenLock, newPassword)
        drive.before = { _, _ -> }
        assertEquals(AdminResult.DONE, bResult)
        assertEquals("A's change is withdrawn and A is told", AdminResult.SUPERSEDED, aResult)
        val key = keyFiles().single()
        assertTrue(opens(key, "the other phone's new password")); assertFalse(opens(key, oldPassword)); assertFalse(opens(key, newPassword))
        assertEquals(2, drive.files.values.count { it.name.startsWith("K-") || it.name.startsWith("A-") })
        assertEquals("OK", a.backUp().code)
        assertArrayEquals("A holds the winner", key.bytes, a.ledger().keyFile())
    }

    @Test fun `a retried Start over finishes, lifts the pause and backing up resumes under the new key`() {
        val a = Phone("A"); a.setUp(); a.backUp()
        drive.before = { op, name -> if (op == "delete" && name?.startsWith("K-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(AdminResult.NETWORK, runBlocking { a.admin.startOver(newPassword.toCharArray()) })
        drive.before = { _, _ -> }
        assertEquals("PAUSED", a.backUp().code)
        assertEquals(AdminResult.DONE, runBlocking { a.admin.startOver(newPassword.toCharArray()) })
        assertNull(a.ledger().paused())
        assertEquals("OK", a.backUp().code)
        assertTrue(opens(keyFiles().single(), newPassword))
        assertEquals("the old key id is gone from the account", 1, drive.files.values.map { it.name.removePrefix("K-").removePrefix("A-") }.filter { it == a.ledger().keyIdHex() }.distinct().size)
    }

    @Test fun `deleting stops the schedule first, and a failed deletion says backing up is paused`() {
        val a = Phone("A"); a.setUp(); a.backUp(); a.engine.setSchedule(ScheduleSettings(ScheduleSettings.DAILY))
        drive.before = { op, _ -> if (op == "delete") throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        assertEquals(AdminResult.SERVER, runBlocking { a.admin.deleteBackups() })
        assertEquals(ScheduleSettings.OFF, a.ledger().schedule().mode); assertEquals("delete", a.ledger().paused())
        assertEquals("PAUSED", a.backUp().code)
    }
}
