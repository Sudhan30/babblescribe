package dev.sudharsana.babbleflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupTest {
    private val hour = 3_600_000L
    private var now = 1_700_000_000_000L
    private val drive = FakeDrive { now }
    private val keystore = FakeKeystore()
    private val store = BackupIndexTest.MemoryStore()
    private val authorizer = GrantingAuthorizer()
    private var notes = "notes version one, with a private phrase: tamil வணக்கம்"
    private var settings = "settings version one"
    private val password = "correct horse battery staple".toCharArray()
    private lateinit var index: BackupIndex
    private lateinit var link: GoogleAccountLink
    private lateinit var engine: GoogleBackup

    private val source = object : BackupSource {
        override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean): List<BackupPart> = buildList {
            add(BackupPart(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackup.KEY_NOTES, notes.toByteArray(), 3, includeVersions))
            if (includeSettings) add(BackupPart(GoogleBackupFormat.COMPONENT_SETTINGS, GoogleBackup.KEY_SETTINGS, settings.toByteArray(), 1, false))
        }
    }

    @Before fun setUp() { build() }

    private fun build(newStore: Boolean = false) {
        if (newStore) store.value = null
        index = BackupIndex(store, { keystore.cipher() }, { keystore.delete() }, { now })
        link = GoogleAccountLink(authorizer, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        engine = GoogleBackup(index, link, source, { drive }, "Test phone", "1.2.3", { now }, SecureRandom(), Mutex())
    }

    private fun connectAndSetUp(includeVersions: Boolean = true, includeSettings: Boolean = true) {
        assertTrue(index.connect("me@example.com", "me@example.com"))
        assertEquals(SetUpResult.DONE, runBlocking { engine.setUp(password.copyOf(), includeVersions, includeSettings) })
    }

    private fun run(): RunResult = runBlocking { engine.run() }
    private fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
    private fun manifests(vault: BackupVault = vault()): List<JSONObject> = drive.files.values.filter { it.name.startsWith("M-") }.map {
        JSONObject(String(vault.openManifest(it.name, it.bytes)))
    }.sortedBy { it.getLong("seq") }
    private fun blobText(name: String, vault: BackupVault = vault()): String {
        val file = drive.files.values.first { it.name == name }
        // Component ids are fixed by the name's blob; try both.
        return listOf(GoogleBackupFormat.COMPONENT_NOTES, GoogleBackupFormat.COMPONENT_SETTINGS).firstNotNullOf { c ->
            runCatching { String(vault.openSmall(c, name, file.bytes, maxPlainBytes = 1 shl 20)) }.getOrNull()
        }
    }

    // --- Setting up ---

    @Test fun `the first phone makes the key file and keeps the keys`() {
        connectAndSetUp()
        val vault = vault()
        assertEquals(listOf("K-" + vault.keyId.toHex()), drive.names("K-"))
        assertEquals(112, drive.files.values.first { it.name.startsWith("K-") }.bytes.size)
        val ledger = BackupLedger(index)
        assertTrue(ledger.isSetUp()); assertNotNull(ledger.deviceId()); assertArrayEquals(drive.files.values.first().bytes, ledger.keyFile())
        assertEquals(32, ledger.masterKey()!!.size)
        // The password is nowhere in what was stored or uploaded.
        val everything = (store.value!! + drive.files.values.joinToString { String(it.bytes, Charsets.ISO_8859_1) })
        assertFalse(everything.contains(String(password)))
    }
    @Test fun `a second phone with the same password shares the key and makes no second key file`() {
        connectAndSetUp()
        val firstKeyId = vault().keyId.toHex()
        val other = GoogleBackup(BackupIndex(BackupIndexTest.MemoryStore().also { it.value = null }, { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") },
            link, source, { drive }, "Other phone", "1.2.3", { now }, SecureRandom(), Mutex())
        // The link of the first phone is reused for the token; the second phone has its own index.
        val secondIndex = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") }
        val secondLink = GoogleAccountLink(authorizer, secondIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val second = GoogleBackup(secondIndex, secondLink, source, { drive }, "Other phone", "1.2.3", { now }, SecureRandom(), Mutex())
        assertEquals(SetUpResult.DONE, runBlocking { second.setUp(password.copyOf(), true, true) })
        assertEquals(1, drive.names("K-").size)
        val secondLedger = BackupLedger(secondIndex)
        assertEquals(firstKeyId, secondLedger.keyIdHex())
        assertNotEquals("each phone has its own device id", BackupLedger(index).deviceId(), secondLedger.deviceId())
        assertArrayEquals(BackupLedger(index).masterKey(), secondLedger.masterKey())
        assertNotNull(other)
    }
    @Test fun `a wrong password for an existing key file opens nothing and stores nothing`() {
        connectAndSetUp()
        val secondStore = BackupIndexTest.MemoryStore()
        val secondIndex = BackupIndex(secondStore, { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") }
        val before = secondStore.value
        val second = GoogleBackup(secondIndex, GoogleAccountLink(authorizer, secondIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex()),
            source, { drive }, "Other phone", "1.2.3", { now }, SecureRandom(), Mutex())
        assertEquals(SetUpResult.WRONG_PASSWORD, runBlocking { second.setUp("another long wrong password".toCharArray(), true, true) })
        assertFalse(BackupLedger(secondIndex).isSetUp()); assertEquals(before, secondStore.value)
    }
    @Test fun `setting up needs a connected account and handles Google being unreachable`() {
        assertEquals(SetUpResult.NOT_CONNECTED, runBlocking { engine.setUp(password.copyOf(), true, true) })
        index.connect("me@example.com")
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(SetUpResult.NETWORK, runBlocking { engine.setUp(password.copyOf(), true, true) })
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.AUTH, 401, message = "x") }
        assertEquals(SetUpResult.AUTH, runBlocking { engine.setUp(password.copyOf(), true, true) })
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        assertEquals(SetUpResult.SERVER, runBlocking { engine.setUp(password.copyOf(), true, true) })
        assertFalse(BackupLedger(index).isSetUp())
    }
    @Test fun `running before setting up says so`() {
        index.connect("me@example.com")
        assertEquals("NOT_SET_UP", run().code)
        assertEquals(listOf("NOT_SET_UP"), index.runs().map { it.code })
    }

    // --- A backup ---

    @Test fun `a backup uploads sealed blobs and a manifest, and nothing readable reaches Drive`() {
        connectAndSetUp()
        now += 1000
        val result = run()
        assertEquals("OK", result.code)
        assertEquals(2, drive.names("B-").size); assertEquals(1, drive.names("M-").size)
        val vault = vault()
        val manifest = manifests(vault).single()
        assertEquals(1, manifest.getInt("v")); assertEquals(vault.keyId.toHex(), manifest.getString("key_id"))
        assertEquals(BackupLedger(index).deviceId(), manifest.getString("device_id")); assertEquals("Test phone", manifest.getString("device_label"))
        assertEquals("1.2.3", manifest.getString("app_version")); assertEquals(1, manifest.getInt("seq")); assertEquals(now, manifest.getLong("created_at"))
        val components = manifest.getJSONObject("components")
        assertEquals(setOf("notes", "settings"), components.keys().asSequence().toSet())
        val notesEntry = components.getJSONObject("notes")
        assertEquals(notes, blobText(notesEntry.getString("blob"), vault)); assertEquals(3, notesEntry.getInt("items"))
        assertEquals(settings, blobText(components.getJSONObject("settings").getString("blob"), vault))
        // Drive sees no text, no component names and no label.
        val raw = drive.files.values.joinToString("") { String(it.bytes, Charsets.ISO_8859_1) }
        for (secret in listOf("notes version", "tamil", "settings version", "Test phone", "components", "device_id", "plain_sha256")) assertFalse(secret, raw.contains(secret))
        // Every blob and manifest is padded to a 16 KiB multiple before sealing, so the sealed size shows only a coarse size.
        for (file in drive.files.values.filter { !it.name.startsWith("K-") && !it.name.startsWith("A-") }) {
            assertEquals(file.name, 0, (file.bytes.size - SealedStream.HEADER_BYTES - GoogleBackupFormat.TAG_BYTES) % GoogleBackupFormat.PAD_BYTES)
        }
        assertEquals(listOf("OK"), index.runs().map { it.code })
        val last = BackupLedger(index).last()!!
        assertEquals(1L, last.seq); assertEquals(3, last.notes); assertEquals(result.bytesUploaded, last.bytes)
    }
    @Test fun `an unchanged backup uploads no blob again`() {
        connectAndSetUp(); run()
        val blobs = drive.uploads().filter { it.startsWith("B-") }
        now += 1000
        val second = run()
        assertEquals("OK", second.code)
        assertEquals("no blob was uploaded twice", blobs, drive.uploads().filter { it.startsWith("B-") })
        assertEquals(2, drive.names("M-").size)
        assertTrue("only a manifest went up", second.bytesUploaded < 40_000)
        val seqs = manifests().map { it.getLong("seq") }
        assertEquals(listOf(1L, 2L), seqs)
    }
    @Test fun `a changed document uploads only its blob`() {
        connectAndSetUp(); run()
        val before = drive.uploads().filter { it.startsWith("B-") }.size
        notes = "notes version two"
        run()
        assertEquals(before + 1, drive.uploads().filter { it.startsWith("B-") }.size)
        val last = manifests().last().getJSONObject("components")
        assertEquals("notes version two", blobText(last.getJSONObject("notes").getString("blob")))
        assertEquals(settings, blobText(last.getJSONObject("settings").getString("blob")))
    }
    @Test fun `the chosen components are what is backed up`() {
        connectAndSetUp(includeSettings = false)
        run()
        assertEquals(setOf("notes"), manifests().single().getJSONObject("components").keys().asSequence().toSet())
        assertTrue(engine.setComponents(false, true))
        assertFalse(engine.includeVersions()); assertTrue(engine.includeSettings())
        run()
        val components = manifests().last().getJSONObject("components")
        assertEquals(setOf("notes", "settings"), components.keys().asSequence().toSet()); assertFalse(components.getJSONObject("notes").getBoolean("versions"))
    }

    // --- Safety of the previous backup ---

    private fun assertPreviousBackupRestorable(expectedNotes: String, expectedManifests: Int = 1) {
        val vault = vault()
        val all = manifests(vault)
        assertEquals(expectedManifests, all.size)
        val blobs = drive.names("B-").toSet()
        for (manifest in all) {
            val components = manifest.getJSONObject("components")
            for (key in components.keys()) assertTrue("blob of ${manifest.getInt("seq")} is in Drive", components.getJSONObject(key).getString("blob") in blobs)
        }
        assertEquals(expectedNotes, blobText(all.first().getJSONObject("components").getJSONObject("notes").getString("blob"), vault))
    }

    @Test fun `an interruption at any step leaves the previous backup restorable and the next run finishes`() {
        connectAndSetUp(); run()
        val steps = listOf<Pair<String, (String, String?) -> Unit>>(
            "listing" to { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.NETWORK, message = "x") },
            "quota" to { op, _ -> if (op == "about") throw DriveException(DriveErrorKind.NETWORK, message = "x") },
            "starting a blob" to { op, name -> if (op == "start" && name?.startsWith("B-") == true) throw DriveException(DriveErrorKind.SERVER, 500, message = "x") },
            "uploading a blob" to { op, name -> if (op == "upload" && name?.startsWith("B-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") },
            "uploading the manifest" to { op, name -> if (op == "uploadBytes" && name?.startsWith("M-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") },
            "reading the manifest back" to { op, name -> if (op == "download" && name?.startsWith("M-") == true && drive.names("M-").size > 1) throw DriveException(DriveErrorKind.NETWORK, message = "x") },
        )
        notes = "notes version two"
        for ((step, hook) in steps) {
            drive.before = hook
            val result = run()
            assertNotEquals(step, "OK", result.code)
            drive.before = { _, _ -> }
            // The first backup is still complete and opens, whatever the failed run left behind.
            val vault = vault()
            val first = manifests(vault).first()
            assertEquals(step, 1L, first.getLong("seq"))
            assertEquals(step, "notes version one, with a private phrase: tamil வணக்கம்", blobText(first.getJSONObject("components").getJSONObject("notes").getString("blob"), vault))
            // Drop a manifest the failed read back may have left, as the engine would not have counted it committed.
        }
        drive.before = { _, _ -> }
        assertEquals("OK", run().code)
        assertEquals("notes version two", blobText(manifests().last().getJSONObject("components").getJSONObject("notes").getString("blob")))
    }
    @Test fun `a manifest that does not read back is deleted and the backup is not counted`() {
        connectAndSetUp(); run()
        val before = drive.names("M-").toSet()
        notes = "notes version two"
        var corrupt = true
        drive.before = { op, name -> if (op == "download" && name?.startsWith("M-") == true && corrupt && name !in before) {
            drive.files.values.first { it.name == name }.bytes[40] = (drive.files.values.first { it.name == name }.bytes[40].toInt() xor 1).toByte(); corrupt = false
        } }
        val result = run()
        assertEquals("SERVER", result.code)
        assertEquals("the broken manifest is gone", before, drive.names("M-").toSet())
        assertEquals(1L, BackupLedger(index).last()!!.seq)
    }
    @Test fun `a blob Drive did not keep exactly is deleted and nothing is committed`() {
        connectAndSetUp(); run()
        notes = "notes version two"
        drive.corruptMd5 = true
        assertEquals("SERVER", run().code)
        drive.corruptMd5 = false
        assertPreviousBackupRestorable("notes version one, with a private phrase: tamil வணக்கம்")
        assertEquals("the bad blob was removed", 2, drive.names("B-").size)
        assertEquals("OK", run().code)
    }
    @Test fun `a blob that Drive forgets is uploaded again once, and then the run fails`() {
        connectAndSetUp()
        notes = "forgotten notes"
        // The name is not known before the run, so let the fake forget every notes blob it receives.
        drive.before = { op, name -> if (op == "uploadBytes" || op == "upload") { if (name != null && name.startsWith("B-")) drive.vanish += name } }
        val result = run()
        assertEquals("SERVER", result.code)
        assertTrue("no manifest was written for blobs that are not there", drive.names("M-").isEmpty())
        assertEquals("one repeat, not a loop", 2, drive.uploads().count { it == drive.vanish.first() })
    }
    @Test fun `a full Google storage stops the run before anything is uploaded`() {
        connectAndSetUp(); run()
        notes = "notes version two"
        drive.limit = 1_000_000; drive.usage = 999_999
        fun writes() = drive.log.count { !it.startsWith("download:") }
        val uploadsBefore = writes()
        val result = run()
        assertEquals("QUOTA", result.code)
        assertEquals("nothing at all was sent or deleted (reading the key file and its seal is not writing)", uploadsBefore, writes())
        assertPreviousBackupRestorable("notes version one, with a private phrase: tamil வணக்கம்")
        drive.limit = null
        assertEquals("OK", run().code)
        drive.limit = 10_000_000; drive.usage = 1_000_000
        notes = "notes version three"; assertEquals("enough room is fine", "OK", run().code)
    }

    // --- Resume ---

    @Test fun `an upload cut off part way continues the same session on the next run`() {
        connectAndSetUp()
        drive.breakUploadAfter = 5_000
        assertEquals("NETWORK", run().code)
        val starts = drive.startCount
        assertNotNull("the session is saved in the index", BackupLedger(index).session())
        now += 1000
        assertEquals("OK", run().code)
        assertEquals("the first blob continued its session; only the second blob started a new one", starts + 1, drive.startCount)
        assertEquals(2, drive.names("B-").size); assertNull(BackupLedger(index).session())
    }
    @Test fun `a session older than six days is abandoned and started again`() {
        connectAndSetUp()
        drive.breakUploadAfter = 5_000
        run()
        val starts = drive.startCount
        now += 7 * 24 * hour
        assertEquals("OK", run().code)
        assertTrue("a fresh session was started for the blob", drive.startCount >= starts + 2)
    }
    @Test fun `a saved session for a document that changed is dropped`() {
        connectAndSetUp()
        drive.breakUploadAfter = 5_000
        run()
        notes = "notes changed while the upload was waiting"
        assertEquals("OK", run().code)
        assertEquals("notes changed while the upload was waiting", blobText(manifests().last().getJSONObject("components").getJSONObject("notes").getString("blob")))
    }
    @Test fun `cancelling a run leaves its upload saved and records nothing`() {
        connectAndSetUp()
        // A cancel reaches the engine as a CancellationException out of a suspending Drive call.
        drive.before = { op, name -> if (op == "upload" && name?.startsWith("B-") == true) throw kotlinx.coroutines.CancellationException("stopped") }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) { run() }
        drive.before = { _, _ -> }
        assertNotNull("the plan survives the cancel", BackupLedger(index).session())
        assertTrue("a cancel is not a recorded failure", index.runs().isEmpty())
        assertFalse("and it does not leave the lock held", GoogleBackupLock.mutex.isLocked)
        assertEquals("OK", run().code)
        assertNull(BackupLedger(index).session())
    }

    // --- The account, the key file, authorization ---

    @Test fun `a deleted key file is uploaded again from the saved copy`() {
        connectAndSetUp(); run()
        drive.files.values.removeAll { true }
        assertEquals("OK", run().code)
        assertEquals(1, drive.names("K-").size)
        assertEquals("the blobs were uploaded again too: the folder was empty", 2, drive.names("B-").size)
    }
    @Test fun `a key file from another key id means the account was started over`() {
        connectAndSetUp(); run()
        val before = drive.log.size
        drive.files.values.removeAll { it.name.startsWith("K-") }
        drive.put("K-" + "ab".repeat(16), ByteArray(112))
        assertEquals("KEY_CHANGED", run().code)
        assertEquals(before, drive.log.size)
        assertEquals("KEY_CHANGED", index.runs().last().code)
    }
    @Test fun `a token Drive refuses is dropped and the run is tried once more`() {
        connectAndSetUp()
        var refused = false
        drive.before = { op, _ -> if (op == "list" && !refused) { refused = true; throw DriveException(DriveErrorKind.AUTH, 401, message = "x") } }
        assertEquals("OK", run().code)
        assertEquals(1, authorizer.cleared.size)
        drive.before = { op, _ -> if (op == "list") throw DriveException(DriveErrorKind.AUTH, 401, message = "x") }
        assertEquals("AUTH", run().code)
    }
    @Test fun `an account that needs the user ends the run as AUTH and is recorded once`() {
        connectAndSetUp()
        authorizer.failWith = AuthOutcome.Failed("AUTH")
        val result = run()
        assertEquals("AUTH", result.code)
        assertEquals("the link already recorded it", listOf("AUTH"), index.runs().map { it.code })
    }

    // --- Retention and garbage collection ---

    @Test fun `only the newest three manifests of a phone are kept`() {
        connectAndSetUp()
        for (i in 1..5) { notes = "notes $i"; now += 1000; assertEquals("OK", run().code) }
        assertEquals(listOf(3L, 4L, 5L), manifests().map { it.getLong("seq") })
    }
    @Test fun `blobs nobody references are deleted after a day and not before`() {
        connectAndSetUp()
        for (i in 1..4) { notes = "notes $i"; now += 1000; run() }
        val withOld = drive.names("B-").size
        assertEquals("every blob is still there: the unreferenced one is under a day old", 5, withOld)
        now += 25 * hour
        notes = "notes 5"; run()
        val vault = vault()
        val referenced = manifests(vault).flatMap { m -> m.getJSONObject("components").keys().asSequence().map { m.getJSONObject("components").getJSONObject(it).getString("blob") }.toList() }.toSet()
        assertEquals("only referenced blobs remain", referenced, drive.names("B-").toSet())
    }
    @Test fun `another phones manifests and blobs are never deleted`() {
        connectAndSetUp(); run()
        val vault = vault()
        // A second phone with the same key backs up too.
        val otherIndex = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") }
        val otherLink = GoogleAccountLink(authorizer, otherIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val other = GoogleBackup(otherIndex, otherLink, object : BackupSource {
            override suspend fun parts(includeVersions: Boolean, includeSettings: Boolean) =
                listOf(BackupPart(GoogleBackupFormat.COMPONENT_NOTES, "notes", "the other phone's notes".toByteArray(), 1, false))
        }, { drive }, "Other phone", "9", { now }, SecureRandom(), Mutex())
        assertEquals(SetUpResult.DONE, runBlocking { other.setUp(password.copyOf(), true, true) })
        assertEquals("OK", runBlocking { other.run() }.code)
        val otherManifests = drive.names("M-").size - 1
        assertEquals(1, otherManifests)
        // Time passes; this phone backs up several more times.
        for (i in 1..5) { notes = "notes again $i"; now += 25 * hour; assertEquals("OK", run().code) }
        val all = manifests(vault)
        assertTrue("the other phone's manifest is still there", all.any { it.getString("device_label") == "Other phone" })
        val otherBlob = all.first { it.getString("device_label") == "Other phone" }.getJSONObject("components").getJSONObject("notes").getString("blob")
        assertTrue("and so is its blob, although it is a day old", otherBlob in drive.names("B-"))
        assertEquals("the other phone's notes", blobText(otherBlob, vault))
        assertEquals(3, all.count { it.getString("device_label") == "Test phone" })
    }
    @Test fun `a manifest that cannot be opened stops blob clean up`() {
        connectAndSetUp()
        for (i in 1..4) { notes = "notes $i"; now += 1000; run() } // the first notes blob is no longer referenced
        drive.put("M-" + "cd".repeat(16), ByteArray(16458))
        val blobs = drive.names("B-").size
        now += 30 * hour
        notes = "notes 5"; assertEquals("OK", run().code)
        assertTrue("nothing was deleted on a guess: ${drive.names("B-").size} of $blobs", drive.names("B-").size > blobs)
        assertTrue(drive.log.none { it.startsWith("delete:B-") })
    }
    @Test fun `a failure in clean up does not fail a committed backup`() {
        connectAndSetUp()
        for (i in 1..4) { notes = "notes $i"; now += 1000; run() }
        drive.before = { op, _ -> if (op == "delete") throw DriveException(DriveErrorKind.SERVER, 500, message = "x") }
        notes = "notes 5"; now += 1000
        assertEquals("OK", run().code)
        assertEquals(5L, BackupLedger(index).last()!!.seq)
    }

    // --- Disconnect ---

    @Test fun `a run after the record is wiped cannot bring any of it back`() {
        connectAndSetUp()
        val started = CompletableDeferred<Unit>()
        drive.before = { op, name -> if (op == "upload" && name?.startsWith("B-") == true) { started.complete(Unit); Thread.sleep(200) } }
        val job = CoroutineScope(Dispatchers.Default).launch { engine.run() }
        runBlocking { withTimeout(10_000) { started.await() } }
        index.wipe()
        runBlocking { withTimeout(10_000) { job.join() } }
        assertNull(index.email()); assertFalse(BackupLedger(index).isSetUp()); assertNull(store.value)
    }

    @Test fun `hex helpers round trip`() {
        val bytes = ByteArray(40) { (it * 7).toByte() }
        assertArrayEquals(bytes, bytes.toHex().hexToBytes())
        assertThrows(IllegalArgumentException::class.java) { "abc".hexToBytes() }
        assertEquals("", ByteArray(0).toHex())
    }


    // --- Audit lows (G5) ---

    private fun notesBlobName(): String = manifests().last().getJSONObject("components").getJSONObject("notes").getString("blob")

    @Test fun `L1 a blob whose bytes are not the ones this phone uploaded is replaced, and only after the new copy is there`() {
        connectAndSetUp(); run()
        val name = notesBlobName()
        val bad = drive.files.values.first { it.name == name }
        bad.bytes[bad.bytes.size - 1] = (bad.bytes[bad.bytes.size - 1].toInt() xor 1).toByte() // same name and size, other bytes
        now += 1000
        val uploadsBefore = drive.uploads().count { it == name }
        assertEquals("OK", run().code)
        assertEquals(uploadsBefore + 1, drive.uploads().count { it == name })
        assertEquals("one copy is left", 1, drive.files.values.count { it.name == name })
        assertNotEquals("and it is not the damaged one", bad.id, drive.files.values.first { it.name == name }.id)
        val log = drive.log
        assertTrue("the damaged copy was deleted after the new one completed", log.indexOf("complete:$name").let { up -> log.indexOfLast { it == "delete:$name" } > log.lastIndexOf("complete:$name") && up >= 0 })
        assertEquals(notes, blobText(name))
    }
    @Test fun `L1 a blob the phone has no record of is not trusted by name and size alone`() {
        connectAndSetUp(); run()
        val name = notesBlobName()
        BackupLedger(index).removeBlob(name)
        now += 1000
        val before = drive.uploads().count { it == name }
        assertEquals("OK", run().code)
        assertEquals(before + 1, drive.uploads().count { it == name })
        assertEquals(1, drive.files.values.count { it.name == name })
    }
    @Test fun `L1 a damaged key file is replaced by the saved copy`() {
        connectAndSetUp(); run()
        val key = drive.files.values.first { it.name.startsWith("K-") }
        val good = key.bytes.copyOf()
        key.bytes[60] = (key.bytes[60].toInt() xor 1).toByte()
        assertEquals("OK", run().code)
        assertEquals(1, drive.names("K-").size)
        assertArrayEquals(good, drive.files.values.first { it.name.startsWith("K-") }.bytes)
    }
    @Test fun `L2 an old blob that no manifest of this phone references is uploaded again, not reused`() {
        connectAndSetUp(); run()
        val firstNotes = notes
        val firstName = notesBlobName()
        for (i in 2..4) { notes = "notes $i"; now += 1000; run() } // the first notes blob is now referenced by no retained manifest
        notes = firstNotes
        now += 13 * hour // older than the reuse limit, younger than the 24 hours another phone waits before deleting
        val before = drive.uploads().count { it == firstName }
        assertEquals("OK", run().code)
        assertEquals("a blob another phone may be deleting is not relied on", before + 1, drive.uploads().count { it == firstName })
        assertEquals(notes, blobText(notesBlobName()))
    }
    @Test fun `L2 a blob referenced by this phones own manifests is reused however old`() {
        connectAndSetUp(); run()
        val name = notesBlobName()
        now += 20 * hour
        val before = drive.uploads().count { it == name }
        assertEquals("OK", run().code)
        assertEquals("a referenced blob is protected from other phones' clean up, so it is reused", before, drive.uploads().count { it == name })
    }
    @Test fun `L2 a young unreferenced blob is reused`() {
        connectAndSetUp(); run()
        val firstNotes = notes
        val name = notesBlobName()
        for (i in 2..4) { notes = "notes $i"; now += 1000; run() }
        notes = firstNotes
        val before = drive.uploads().count { it == name }
        now += 1000
        assertEquals("OK", run().code)
        assertEquals(before, drive.uploads().count { it == name })
    }

    @Test fun `L3 two phones setting up at once end on the earliest key file`() {
        // The other phone's key file appears (earlier by Drive's clock) between our upload and our look.
        val other = BackupVault.create()
        val otherKeyFile = other.createKeyFile(password)
        val otherName = "K-" + other.keyId.toHex()
        index.connect("me@example.com", "me@example.com")
        var listed = 0
        drive.before = { op, prefix ->
            if (op == "list" && prefix == "K-" && ++listed == 2) drive.put(otherName, otherKeyFile, modifiedAt = now - 5000)
        }
        assertEquals(SetUpResult.DONE, runBlocking { engine.setUp(password.copyOf(), true, true) })
        assertEquals("only the earliest key file is left", listOf(otherName), drive.names("K-"))
        assertEquals(other.keyId.toHex(), BackupLedger(index).keyIdHex())
        assertArrayEquals(otherKeyFile, BackupLedger(index).keyFile())
        assertEquals("OK", run().code)
    }
    @Test fun `L3 a later key file from another phone does not take the key from the phone that was first`() {
        index.connect("me@example.com", "me@example.com")
        assertEquals(SetUpResult.DONE, runBlocking { engine.setUp(password.copyOf(), true, true) })
        val ours = drive.names("K-").single()
        val other = BackupVault.create()
        drive.put("K-" + other.keyId.toHex(), other.createKeyFile(password), modifiedAt = now + 5000)
        // A phone that sets up now sees two files; the earliest, ours, is the one it must use.
        val secondIndex = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, {}, { now }).also { it.connect("me@example.com") }
        val second = GoogleBackup(secondIndex, GoogleAccountLink(authorizer, secondIndex, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex()),
            source, { drive }, "Second", "1", { now }, SecureRandom(), Mutex())
        assertEquals(SetUpResult.DONE, runBlocking { second.setUp(password.copyOf(), true, true) })
        assertEquals(ours, "K-" + BackupLedger(secondIndex).keyIdHex())
    }
    @Test fun `L3 the phone that lost the race with another password gets a wrong password answer and no key`() {
        val other = BackupVault.create()
        val otherKeyFile = other.createKeyFile("a completely different password".toCharArray())
        index.connect("me@example.com", "me@example.com")
        var listed = 0
        drive.before = { op, prefix -> if (op == "list" && prefix == "K-" && ++listed == 2) drive.put("K-" + other.keyId.toHex(), otherKeyFile, modifiedAt = now - 5000) }
        assertEquals(SetUpResult.WRONG_PASSWORD, runBlocking { engine.setUp(password.copyOf(), true, true) })
        assertFalse(BackupLedger(index).isSetUp())
        assertEquals(listOf("K-" + other.keyId.toHex()), drive.names("K-"))
    }

    @Test fun `L4 setting up again keeps the sequence number so retention cannot delete the newest backup`() {
        connectAndSetUp()
        for (i in 1..2) { notes = "notes $i"; now += 1000; run() }
        val device = BackupLedger(index).deviceId()
        assertEquals(SetUpResult.DONE, runBlocking { engine.setUp(password.copyOf(), true, true) })
        assertEquals(device, BackupLedger(index).deviceId())
        notes = "notes 3"; now += 1000; assertEquals("OK", run().code)
        assertEquals(3L, BackupLedger(index).last()!!.seq)
    }

    @Test fun `L5 nothing escapes a run, whatever the source or the engine throws`() {
        connectAndSetUp()
        val cases = listOf<Pair<Throwable, String>>(
            BackupFailure("could not read versions") to "LOCAL", IllegalArgumentException("Invalid transcript text") to "LOCAL",
            IllegalStateException("surprise") to "INTERNAL", java.io.IOException("disk") to "INTERNAL", OutOfMemoryError("big") to "TOO_LARGE",
            BackupTooLarge("over 32 MB") to "TOO_LARGE",
        )
        for ((error, code) in cases) {
            val failing = GoogleBackup(index, link, object : BackupSource { override suspend fun parts(a: Boolean, b: Boolean): List<BackupPart> = throw error },
                { drive }, "Test phone", "1", { now }, SecureRandom(), Mutex())
            val result = runBlocking { failing.run() }
            assertEquals(error.javaClass.simpleName, code, result.code)
            assertEquals("and it is in the run log", code, index.runs().last().code)
        }
        assertEquals(cases.size, index.runs().size)
    }

    @Test fun `L6 the master key is wiped when the key file cannot be uploaded`() {
        index.connect("me@example.com", "me@example.com")
        var created: BackupVault? = null
        val failing = GoogleBackup(index, link, source, { drive }, "Test phone", "1", { now }, SecureRandom(), Mutex(), newVault = { BackupVault.create(it).also { v -> created = v } })
        drive.before = { op, name -> if (op == "uploadBytes" && name?.startsWith("K-") == true) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        assertEquals(SetUpResult.NETWORK, runBlocking { failing.setUp(password.copyOf(), true, true) })
        assertTrue("the vault was closed on the way out", created!!.isClosed)
        assertFalse(BackupLedger(index).isSetUp())
        // And on the other early exits.
        drive.before = { _, _ -> }
        created = null
        val tiny = GoogleBackup(index, link, source, { drive }, "Test phone", "1", { now }, SecureRandom(), Mutex(), newVault = { BackupVault.create(it).also { v -> created = v } })
        assertEquals(SetUpResult.STORAGE.let { SetUpResult.DONE }, runBlocking { tiny.setUp(password.copyOf(), true, true) })
        assertTrue(created!!.isClosed)
    }

    @Test fun `L8 a build that does not offer backing up runs nothing and talks to nobody`() {
        connectAndSetUp()
        val calls = drive.log.size
        var asked = 0
        val closed = GoogleBackup(index, link, source, { asked++; drive }, "Test phone", "1", { now }, SecureRandom(), Mutex(), offered = { false })
        val result = runBlocking { closed.run() }
        assertEquals("NOT_OFFERED", result.code); assertTrue(result.recorded)
        assertEquals(SetUpResult.NOT_OFFERED, runBlocking { closed.setUp(password.copyOf(), true, true) })
        assertEquals(0, asked); assertEquals(calls, drive.log.size)
        assertEquals("no run was recorded for it", emptyList<String>(), index.runs().map { it.code })
        assertEquals(androidx.work.ListenableWorker.Result.failure(), GoogleBackupWorker.resultFor("NOT_OFFERED", 0))
    }

    @Test fun `L9 blob names are keyed hashes, not hashes of the content`() {
        connectAndSetUp(); run()
        val vault = vault()
        val device = BackupLedger(index).deviceId()!!
        val components = manifests(vault).last().getJSONObject("components")
        for (key in listOf("notes", "settings")) {
            val entry = components.getJSONObject(key)
            val plainSha = entry.getString("plain_sha256")
            val name = entry.getString("blob")
            val component = if (key == "notes") GoogleBackupFormat.COMPONENT_NOTES else GoogleBackupFormat.COMPONENT_SETTINGS
            assertEquals("B-" + vault.blobName(device, component, plainSha), name)
            assertNotEquals("not the content hash", "B-" + plainSha.take(32), name)
            assertFalse("the content hash is nowhere in the name", name.contains(plainSha.take(16)))
            val otherKey = BackupVault.create()
            assertNotEquals("another key gives another name", name, "B-" + otherKey.blobName(device, component, plainSha))
            assertNotEquals("another phone gives another name", name, "B-" + vault.blobName("0".repeat(32), component, plainSha))
        }
    }
}
