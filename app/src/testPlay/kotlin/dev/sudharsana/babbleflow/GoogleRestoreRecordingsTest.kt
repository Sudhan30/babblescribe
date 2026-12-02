package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

/** Restoring recordings from a Google backup (ADR-008 G7): staged, validated, one at a time; the phone's own copy always wins. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleRestoreRecordingsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private var now = 1_700_000_000_000L
    private val drive = FakeDrive { now }
    private val auth = GrantingAuthorizer()
    private val password = "correct horse battery staple".toCharArray()
    private val random = SecureRandom()

    private inner class Phone(val label: String) {
        val kit = LibraryKit(app)
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now }).also { it.connect("me@example.com", "me@example.com") }
        val link = GoogleAccountLink(auth, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        val scratch = File(app.cacheDir, "scratch-${label.hashCode()}-${System.nanoTime()}")
        val target = KitTarget(kit, scratch)
        fun engine() = GoogleBackup(index, link, kit.source(), { drive }, label, "1", { now }, random, Mutex())
        fun setUp() = runBlocking { engine().setUp(password.copyOf(), true, true) }
        fun backUp(): RunResult = runBlocking { engine().run() }
        fun restorer() = GoogleRestore(index, link, { drive }, target, { true }, Mutex())
        fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
        fun list(): BackupSession = (runBlocking { restorer().list(password.copyOf()) } as ListResult.Found).session
        fun scratchLeft() = scratch.listFiles().orEmpty().size
    }

    @Before fun reset() { app.appPrefs().edit().clear().commit() }

    private fun seg(seed: Int, count: Int, size: Int = 3000) = FakeBackupRecording.pcm(seed, count, size)

    /** Phone A with three recordings backed up (recordings on), and a new phone B that has the password. */
    private fun scenario(): Pair<Phone, Phone> {
        val a = Phone("Pixel A"); assertEquals(SetUpResult.DONE, a.setUp())
        BackupLedger(a.index).setComponents(true, true, true)
        a.kit.add("rec-one", seg(1, 4), texts = 3, createdAt = 1_700_000_001_000L)
        a.kit.add("rec-two", seg(2, 2, 5000), texts = 1, createdAt = 1_700_000_002_000L)
        a.kit.add("rec-three", seg(3, 3), texts = 2, createdAt = 1_700_000_003_000L, rate = 16000)
        // One with cleaned text parts.
        val revision = "ab".repeat(32)
        a.kit.store.clean("rec-one", revision, 0, "A polished first part.")
        a.kit.store.clean("rec-one", revision, 1, "A polished second part.")
        a.kit.store.update(a.kit.store.get("rec-one").copy(cleanupOutcome = "cleaned", cleanupRevision = revision, cleanupParts = 2, cleanupModel = "m"))
        now += 1000
        assertEquals("OK", a.backUp().code)
        return a to Phone("New phone")
    }

    private fun restoreAll(b: Phone, session: BackupSession = b.list(), recordings: Boolean = true): RestoreResult =
        runBlocking { b.restorer().restore(session, session.choices.first(), notes = false, settings = false, recordings = recordings) }
    private fun summary(r: RestoreResult) = (r as RestoreResult.Done).summary
    private fun recordingBlobs() = drive.files.values.filter { f -> f.name.startsWith("B-") }.map { it.name }

    @Test fun `a new phone gets the recordings back, audio and text and cleaned parts, as saved recordings`() {
        val (a, b) = scenario()
        val session = b.list()
        assertEquals(3, session.choices.first().recordings.size)
        assertEquals(a.kit.store.entries().sumOf { it.chunks }, session.choices.first().recordings.sumOf { it.chunks })
        val result = summary(restoreAll(b, session))
        assertEquals(3, result.recordingsAdded); assertEquals(0, result.recordingsSkipped); assertEquals(0, result.recordingsFailed)
        for (id in listOf("rec-one", "rec-two", "rec-three")) {
            val from = a.kit.store.get(id); val to = b.kit.store.get(id)
            assertEquals(from.createdAt, to.createdAt); assertEquals(from.sampleRate, to.sampleRate); assertEquals(from.chunks, to.chunks)
            assertEquals(from.frames, to.frames); assertEquals(from.transcriptChunks, to.transcriptChunks); assertEquals(from.cleanupOutcome, to.cleanupOutcome)
            assertEquals("saved", to.status); assertEquals("", to.serverUrl)
            assertEquals(a.kit.dump(id) - "manifest", b.kit.dump(id) - "manifest")
            assertEquals(a.kit.store.pcm(from).map { it.toList() }.toList(), b.kit.store.pcm(to).map { it.toList() }.toList())
        }
        assertEquals("A polished second part.", b.kit.store.clean("rec-one", "ab".repeat(32), 1))
        assertEquals(0, b.target.leftoverStaging().size); assertEquals("scratch files are deleted", 0, b.scratchLeft())
        // The audio can be exported as a WAV, which only works for a complete recording.
        val wav = java.io.ByteArrayOutputStream(); b.kit.store.exportWav("rec-two", wav)
        assertEquals(44 + 2 * 5000, wav.size())
        session.close()
    }

    @Test fun `restoring again adds nothing and downloads no recording blob`() {
        val (_, b) = scenario()
        val first = b.list(); assertEquals(3, summary(restoreAll(b, first)).recordingsAdded); first.close()
        val second = b.list()
        drive.log.clear()
        val again = summary(restoreAll(b, second))
        assertEquals(0, again.recordingsAdded); assertEquals(3, again.recordingsSkipped)
        assertTrue("nothing was downloaded", drive.log.none { it.startsWith("download:") })
        second.close()
    }

    @Test fun `a recording the phone already has is skipped without a download and the other ones come`() {
        val (a, b) = scenario()
        b.kit.add("rec-two", seg(2, 2, 5000), texts = 1, createdAt = 1_700_000_002_000L)
        val before = b.kit.dump("rec-two")
        val session = b.list()
        drive.log.clear()
        val result = summary(restoreAll(b, session))
        assertEquals(2, result.recordingsAdded); assertEquals(1, result.recordingsSkipped)
        assertEquals(before, b.kit.dump("rec-two"))
        assertTrue("its blobs were not downloaded", drive.log.none { it == "download:" + blobNameOf(a, "rec-two", "audio") || it == "download:" + blobNameOf(a, "rec-two", "details") })
        session.close()
    }

    private fun blobNameOf(a: Phone, id: String, kind: String): String {
        val manifest = JSONObject(String(a.vault().openManifest(BackupLedger(a.index).last()!!.manifest, drive.files.values.first { it.name == BackupLedger(a.index).last()!!.manifest }.bytes)))
        val list = manifest.getJSONArray("recordings")
        return (0 until list.length()).map { list.getJSONObject(it) }.first { it.getString("id") == id }.getJSONObject(kind).getString("blob")
    }

    @Test fun `a different recording with the same id keeps the phone's copy untouched and is counted`() {
        val (_, b) = scenario()
        b.kit.add("rec-one", seg(9, 2), texts = 1, createdAt = 1_650_000_000_000L)
        val before = b.kit.dump("rec-one")
        val session = b.list()
        drive.log.clear()
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsConflicts); assertEquals(2, result.recordingsAdded)
        assertEquals("the local copy is exactly as it was", before, b.kit.dump("rec-one"))
        assertEquals(1_650_000_000_000L, b.kit.store.get("rec-one").createdAt)
        assertEquals(0, b.target.leftoverStaging().size)
        session.close()
    }

    @Test fun `a blob that was altered on Drive is refused and leaves nothing behind, while the others restore`() {
        val (a, b) = scenario()
        val name = blobNameOf(a, "rec-one", "audio")
        val file = drive.files.values.first { it.name == name }
        file.bytes = file.bytes.copyOf().also { it[file.bytes.size / 2] = (it[file.bytes.size / 2] + 1).toByte() }
        val session = b.list()
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsFailed); assertEquals(2, result.recordingsAdded)
        assertFalse("nothing of the altered recording exists", b.kit.store.exists("rec-one"))
        assertEquals(0, b.target.leftoverStaging().size); assertEquals(0, b.scratchLeft())
        session.close()
    }

    @Test fun `a cut blob and a missing blob fail one recording each`() {
        val (a, b) = scenario()
        val cut = drive.files.values.first { it.name == blobNameOf(a, "rec-one", "audio") }
        cut.bytes = cut.bytes.copyOf(cut.bytes.size - 1000)
        drive.files.values.removeAll { it.name == blobNameOf(a, "rec-two", "details") }
        val session = b.list()
        val result = summary(restoreAll(b, session))
        assertEquals(2, result.recordingsFailed); assertEquals(1, result.recordingsAdded)
        assertEquals(listOf("rec-three"), b.kit.store.entries().map { it.id })
        session.close()
    }

    @Test fun `a download that breaks continues by range and the recording arrives whole`() {
        val (_, b) = scenario()
        val session = b.list()
        drive.ranges.clear()
        drive.breakDownloadAfter = 40
        val result = summary(restoreAll(b, session))
        assertEquals(3, result.recordingsAdded)
        assertTrue("a later request started at the byte after the break", drive.ranges.any { it != null && it.first == 40L })
        assertEquals(0, b.scratchLeft())
        session.close()
    }

    @Test fun `losing the connection part way keeps what arrived and the next restore finishes the rest`() {
        val (_, b) = scenario()
        val session = b.list()
        var seen = 0
        drive.before = { op, _ -> if (op == "download" && ++seen == 3) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        val stopped = summary(restoreAll(b, session))
        assertEquals("the result says what arrived and why it stopped", RestoreFailure.NETWORK, stopped.stoppedBy)
        val arrived = b.kit.store.entries().map { it.id }
        assertEquals(arrived.size, stopped.recordingsAdded)
        assertTrue("some recording arrived whole before the break", arrived.isNotEmpty() && arrived.size < 3)
        assertEquals(0, b.target.leftoverStaging().size); assertEquals(0, b.scratchLeft())
        drive.before = { _, _ -> }
        val second = b.list()
        val result = summary(restoreAll(b, second))
        assertEquals(3 - arrived.size, result.recordingsAdded); assertEquals(arrived.size, result.recordingsSkipped)
        assertEquals(3, b.kit.store.entries().size)
        session.close(); second.close()
    }

    @Test fun `recordings only, notes only, and neither`() {
        val (_, b) = scenario()
        val session = b.list()
        val none = runBlocking { b.restorer().restore(session, session.choices.first(), notes = false, settings = false, recordings = false) }
        assertEquals(RestoreFailure.STALE, (none as RestoreResult.Failed).reason)
        val notes = summary(runBlocking { b.restorer().restore(session, session.choices.first(), notes = true, settings = false, recordings = false) })
        assertEquals(0, notes.recordingsAdded); assertTrue(b.kit.store.entries().isEmpty())
        assertEquals(1, b.target.notes.size)
        val only = summary(restoreAll(b, session))
        assertEquals(3, only.recordingsAdded); assertEquals("notes were not touched by a recordings only restore", 1, b.target.notes.size)
        session.close()
    }

    // --- A manifest is untrusted ---

    /** Replaces the newest manifest on Drive with [edit] applied to its JSON, sealed again under the same name and key. */
    private fun rewriteManifest(a: Phone, edit: (JSONObject) -> Unit) {
        val name = BackupLedger(a.index).last()!!.manifest
        val file = drive.files.values.first { it.name == name }
        val v = a.vault()
        val json = JSONObject(String(v.openManifest(name, file.bytes)))
        edit(json)
        file.bytes = v.sealManifest(name, json.toString().toByteArray(), random)
        v.close()
    }
    private fun entries(json: JSONObject) = json.getJSONArray("recordings")

    @Test fun `an entry outside the limits is ignored and counted, the good ones stay, and a manifest of the wrong shape is skipped`() {
        val (a, b) = scenario()
        rewriteManifest(a) { m ->
            val list = entries(m)
            val good = list.getJSONObject(0)
            fun copy(change: (JSONObject) -> Unit) = JSONObject(good.toString()).also(change).also { list.put(it) }
            copy { it.put("id", "../x") }
            copy { it.put("id", "rec-bad-chunks").put("chunks", 0) }
            copy { it.put("id", "rec-bad-rate").put("sample_rate", 12345) }
            copy { it.put("id", "rec-bad-plain").getJSONObject("audio").put("plain_size", 1) }
            copy { it.put("id", "rec-bad-sealed").getJSONObject("details").put("sealed_size", 1) }
            copy { it.put("id", "rec-bad-blob").getJSONObject("audio").put("blob", "B-zz") }
            copy { it.put("id", "rec-bad-sha").getJSONObject("audio").put("plain_sha256", "00") }
            copy { it.put("id", "rec-bad-frames").put("frames", 0) }
            copy { it.put("id", "rec-huge").put("chunks", 20_000).put("frames", 900_000_000L) } // more audio than a blob can hold
            copy { it.put("id", good.getString("id")) } // a second entry for the same id
        }
        val session = b.list()
        val choice = session.choices.first()
        assertEquals(3, choice.recordings.size); assertEquals(10, choice.recordingsLeftOut)
        assertEquals(3, summary(restoreAll(b, session)).recordingsAdded)
        session.close()
        rewriteManifest(a) { it.put("recordings", "none") }
        val broken = b.list()
        assertTrue("the manifest is skipped and counted", broken.choices.isEmpty()); assertEquals(1, broken.skipped)
        broken.close()
    }

    @Test fun `a hash in the manifest that is not the hash of the authentic blob is refused`() {
        val (a, b) = scenario()
        rewriteManifest(a) { m -> (0 until entries(m).length()).map { entries(m).getJSONObject(it) }.first { it.getString("id") == "rec-one" }.getJSONObject("details").put("plain_sha256", "0".repeat(64)) }
        val session = b.list()
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsFailed); assertEquals(2, result.recordingsAdded)
        assertFalse(b.kit.store.exists("rec-one")); assertEquals(0, b.target.leftoverStaging().size)
        session.close()
    }

    @Test fun `a manifest that declares less plain data than the authentic blob holds is refused`() {
        val (a, b) = scenario()
        rewriteManifest(a) { m ->
            val e = (0 until entries(m).length()).map { entries(m).getJSONObject(it) }.first { it.getString("id") == "rec-one" }.getJSONObject("details")
            val smaller = e.getLong("plain_size") - 5
            e.put("plain_size", smaller).put("sealed_size", SealedStream.sealedSize(smaller))
        }
        val session = b.list()
        // The blob on Drive is longer than the entry says, so the file of that size is not there at all.
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsFailed); assertEquals(2, result.recordingsAdded)
        session.close()
    }

    @Test fun `an entry that disagrees with the recording inside its blobs is refused`() {
        val (a, b) = scenario()
        rewriteManifest(a) { m -> entries(m).let { list -> (0 until list.length()).map { list.getJSONObject(it) }.first { it.getString("id") == "rec-two" }.put("created_at", 1_699_999_999_000L) } }
        val session = b.list()
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsFailed); assertEquals(2, result.recordingsAdded)
        assertFalse(b.kit.store.exists("rec-two"))
        session.close()
    }

    /** Seals [plain] as blob [name] of [component] and puts it on Drive; returns the manifest entry part for it. */
    private fun planted(a: Phone, component: Int, name: String, plain: ByteArray): JSONObject {
        val v = a.vault()
        val plan = v.planUpload(component, name, ByteArrayInputStream(plain), random)
        val sealed = v.sealedInput(component, name, { ByteArrayInputStream(plain) }, plan).use { it.readBytes() }
        drive.put(name, sealed)
        v.close()
        return JSONObject().put("blob", name).put("plain_size", plain.size).put("plain_sha256", MessageDigest.getInstance("SHA-256").digest(plain).toHex()).put("sealed_size", sealed.size)
    }

    private fun frame(name: String, data: ByteArray) = RecordingFrames.encode(listOf(name to data.copyOf()).iterator()).use { it.readBytes() }

    @Test fun `frames that carry the wrong member names or are not frames at all are refused though they are authentic`() {
        val (a, b) = scenario()
        val expected = RecordingFrames.audioSize(1, 5) // what the entry's counts imply: 23 bytes
        assertEquals(23L, expected)
        val details = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-" + "2".repeat(32), frame("manifest", """{"id":"evil"}""".toByteArray()))
        // 23 authentic bytes that are a text member, not a segment; and 23 authentic bytes that are no frame.
        val textMember = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-" + "1".repeat(32), frame("text-0", ByteArray(11)))
        val notFrames = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-" + "3".repeat(32), ByteArray(23))
        val outOfRange = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-" + "6".repeat(32), frame("audio-7", ByteArray(10)))
        fun entry(id: String, audio: JSONObject) = JSONObject().put("id", id).put("created_at", 1_700_000_000_000L).put("sample_rate", 48000).put("chunks", 1).put("frames", 5)
            .put("audio", audio).put("details", details)
        assertEquals(expected, 23L)
        rewriteManifest(a) { m ->
            entries(m).put(entry("evil-one", textMember)).put(entry("evil-two", notFrames)).put(entry("evil-three", outOfRange))
        }
        val session = b.list()
        assertEquals("the sizes agree with the counts, so the entries are accepted and their content decides", 0, session.choices.first().recordingsLeftOut)
        val result = summary(restoreAll(b, session))
        assertEquals(3, result.recordingsFailed); assertEquals(3, result.recordingsAdded)
        for (id in listOf("evil-one", "evil-two", "evil-three")) assertFalse(b.kit.store.exists(id))
        assertEquals(0, b.target.leftoverStaging().size); assertEquals(0, b.scratchLeft())
        session.close()
    }

    @Test fun `a recording whose segments do not add up to its frames is refused by the library checks`() {
        val (a, b) = scenario()
        val oneSegment = frame("audio-0", ByteArray(10)) // 5 frames of audio
        val audio = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, "B-" + "4".repeat(32), oneSegment)
        val manifestText = JSONObject().put("id", "short").put("created_at", 1_700_000_000_000L).put("sample_rate", 48000).put("chunks", 1).put("frames", 999)
            .put("peak", 0).put("status", "saved").put("synced_chunks", 0).put("transcript_chunks", 0).put("original_words", 0).put("server_url", "").put("message", "")
            .put("cleanup_revision", "").put("cleanup_parts", 0).put("cleanup_outcome", "none").put("cleanup_model", "").toString()
        val details = planted(a, GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, "B-" + "5".repeat(32), frame("manifest", manifestText.toByteArray()))
        // The entry says 999 frames; the plain size matches that claim only if the audio really were 999 frames, so it is dropped at parsing.
        // Say 5 frames in the entry and 999 in the staged manifest instead: the library check (frames add up) and the entry check both refuse.
        rewriteManifest(a) { m ->
            val e = JSONObject().put("id", "short").put("created_at", 1_700_000_000_000L).put("sample_rate", 48000).put("chunks", 1).put("frames", 5)
                .put("audio", audio).put("details", details)
            entries(m).put(e)
        }
        val session = b.list()
        val result = summary(restoreAll(b, session))
        assertEquals(1, result.recordingsFailed)
        assertFalse(b.kit.store.exists("short"))
        session.close()
    }

    @Test fun `nothing is downloaded beyond the declared size`() {
        val (a, b) = scenario()
        val name = blobNameOf(a, "rec-two", "audio")
        val file = drive.files.values.first { it.name == name }
        val session = b.list()
        file.bytes = file.bytes + ByteArray(10) // Drive now holds more than the manifest declares
        drive.lastDownloadLimit = null
        val result = summary(restoreAll(b, session))
        assertEquals("a file of another size than declared is not the blob", 1, result.recordingsFailed)
        assertFalse(b.kit.store.exists("rec-two"))
        session.close()
    }

    @Test fun `every blob download is limited to its declared size plus four kilobytes`() {
        val (_, b) = scenario()
        val session = b.list()
        drive.downloadLimits.clear()
        restoreAll(b, session)
        val allowed = session.choices.first().recordings.flatMap { listOf(it.audio.sealedSize + 4096, it.details.sealedSize + 4096) }.toSet()
        assertEquals(6, drive.downloadLimits.size)
        assertTrue("limits ${drive.downloadLimits} against $allowed", drive.downloadLimits.all { it in allowed })
        session.close()
    }

    @Test fun `a build that does not offer restoring writes no recording`() {
        val (_, b) = scenario()
        val session = b.list()
        val closed = GoogleRestore(b.index, b.link, { drive }, b.target, { false }, Mutex())
        val r = runBlocking { closed.restore(session, session.choices.first(), notes = false, settings = false, recordings = true) }
        assertEquals(RestoreFailure.NOT_OFFERED, (r as RestoreResult.Failed).reason)
        assertTrue(b.kit.store.entries().isEmpty())
        session.close()
    }

    @Test fun `the JSON array helper is not confused by an empty recordings list`() {
        val (a, b) = scenario()
        rewriteManifest(a) { it.put("recordings", JSONArray()) }
        val session = b.list()
        assertTrue(session.choices.first().recordings.isEmpty())
        assertNotNull(session.choices.first().notes)
        session.close()
    }

    @Test fun `a connection lost before anything arrived is a failure, not a partial restore`() {
        val (_, b) = scenario()
        val session = b.list()
        drive.before = { op, _ -> if (op == "download") throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        val result = restoreAll(b, session)
        assertEquals(RestoreFailure.NETWORK, (result as RestoreResult.Failed).reason)
        assertTrue(b.kit.store.entries().isEmpty())
        session.close()
    }

    @Test fun `with notes already restored a lost connection reports a partial restore`() {
        val (_, b) = scenario()
        val session = b.list()
        val recordingBlobs = session.choices.first().recordings.flatMap { listOf(it.audio.blob, it.details.blob) }.toSet()
        drive.before = { op, name -> if (op == "download" && name in recordingBlobs) throw DriveException(DriveErrorKind.NETWORK, message = "x") }
        val result = runBlocking { b.restorer().restore(session, session.choices.first(), notes = true, settings = false, recordings = true) }
        val summary = summary(result)
        assertEquals(RestoreFailure.NETWORK, summary.stoppedBy); assertEquals(0, summary.recordingsAdded); assertEquals(1, b.target.notes.size)
        session.close()
    }

    @Test fun `a recording that needs more space than the phone has is left and counted, without a download`() {
        val (a, b) = scenario()
        b.target.free = 10L * 1024 * 1024 // less than the margin alone
        val session = b.list()
        drive.log.clear()
        val result = summary(restoreAll(b, session))
        assertEquals(3, result.recordingsNoSpace); assertEquals(0, result.recordingsAdded)
        assertTrue(drive.log.none { it.startsWith("download:") })
        assertTrue(b.kit.store.entries().isEmpty())
        // With room it restores.
        b.target.free = Long.MAX_VALUE
        assertEquals(3, summary(restoreAll(b, session)).recordingsAdded)
        session.close()
    }

    @Test fun `the space needed is about twice the recording plus a margin`() {
        val (_, b) = scenario()
        val session = b.list()
        val needs = session.choices.first().recordings.map { 2 * it.audio.sealedSize + it.details.sealedSize + 64L * 1024 * 1024 }
        b.target.free = needs.max() - 1
        val result = summary(restoreAll(b, session))
        assertEquals("only the biggest is one byte short", 1, result.recordingsNoSpace); assertEquals(needs.size - 1, result.recordingsAdded)
        session.close()
    }

    @Test fun `scratch files an interrupted restore left are removed, and nothing else`() {
        val dir = File(app.cacheDir, "leftovers-${System.nanoTime()}").apply { mkdirs() }
        File(dir, "gdbk-123.part").writeText("x"); File(dir, "gdbk-9.part").writeText("y"); File(dir, "other.part").writeText("z"); File(dir, "gdbk-notes.txt").writeText("w")
        File(dir, "gdbk-dir.part").mkdirs()
        RepositoryRestoreTarget.deleteLeftoverScratch(dir)
        assertEquals(setOf("other.part", "gdbk-notes.txt", "gdbk-dir.part"), dir.list()!!.toSet())
        RepositoryRestoreTarget.deleteLeftoverScratch(File(dir, "missing"))
    }

    // --- Wi-Fi drops mid restore (G8 audit L6) ---

    private fun restoreWith(b: Phone, session: BackupSession, allowMobile: Boolean, notes: Boolean = false) =
        runBlocking { b.restorer().restore(session, session.choices.first(), notes = notes, settings = false, recordings = true, allowMobileData = allowMobile) }

    @Test fun `when the phone moves to mobile data mid restore and that was not agreed, the restore pauses with what arrived`() {
        val (_, b) = scenario()
        val session = b.list()
        b.target.metered = { b.kit.store.entries().size >= 1 } // Wi-Fi until the first recording is in
        val result = restoreWith(b, session, allowMobile = false, notes = true)
        val summary = summary(result)
        assertEquals(RestoreFailure.METERED, summary.stoppedBy); assertEquals(1, summary.recordingsAdded)
        assertEquals(1, b.kit.store.entries().size)
        // Back on Wi-Fi it continues and skips what arrived.
        b.target.metered = { false }
        val again = summary(restoreWith(b, session, allowMobile = false))
        assertNull(again.stoppedBy); assertEquals(2, again.recordingsAdded); assertEquals(1, again.recordingsSkipped)
        session.close()
    }

    @Test fun `mobile data that the user agreed to does not pause the restore`() {
        val (_, b) = scenario()
        val session = b.list()
        b.target.metered = { true }
        val summary = summary(restoreWith(b, session, allowMobile = true))
        assertNull(summary.stoppedBy); assertEquals(3, summary.recordingsAdded)
        session.close()
    }

    @Test fun `on mobile data from the start without agreement nothing is downloaded and it is a failure when nothing else was restored`() {
        val (_, b) = scenario()
        val session = b.list()
        b.target.metered = { true }
        drive.log.clear()
        val result = restoreWith(b, session, allowMobile = false)
        assertEquals(RestoreFailure.METERED, (result as RestoreResult.Failed).reason)
        assertTrue(drive.log.none { it.startsWith("download:") }); assertTrue(b.kit.store.entries().isEmpty())
        session.close()
    }
}
