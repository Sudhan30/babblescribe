package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/** Recordings in Google backups (ADR-008 G7): streamed, resumable, incremental, in slices, and only when the user chose them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupRecordingsTest {
    private val hour = 3_600_000L
    private val mib = 1024 * 1024
    private var now = 1_700_000_000_000L
    private val drive = FakeDrive { now }
    private val keystore = FakeKeystore()
    private val memory = BackupIndexTest.MemoryStore()
    private val authorizer = GrantingAuthorizer()
    private val source = RecordingSource()
    private val password = "correct horse battery staple".toCharArray()
    private lateinit var index: BackupIndex
    private lateinit var link: GoogleAccountLink

    private fun engine(slice: Long = GoogleBackup.SLICE_MS, with: BackupSource = source) =
        GoogleBackup(index, link, with, { drive }, "Test phone", "1.2.3", { now }, SecureRandom(), Mutex(), sliceMillis = slice)

    @Before fun setUp() {
        index = BackupIndex(memory, { keystore.cipher() }, { keystore.delete() }, { now })
        link = GoogleAccountLink(authorizer, index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = Mutex())
        assertTrue(index.connect("me@example.com", "me@example.com"))
        assertEquals(SetUpResult.DONE, runBlocking { engine().setUp(password.copyOf(), true, true) })
    }

    private fun recordingsOn(on: Boolean = true) = BackupLedger(index).setComponents(true, true, on)
    private fun run(e: GoogleBackup = engine()): RunResult = runBlocking { e.run() }
    private fun vault() = BackupVault.fromMasterKey(BackupLedger(index).masterKey()!!)
    private fun manifests(): List<JSONObject> {
        val v = vault()
        return drive.files.values.filter { it.name.startsWith("M-") }.map { JSONObject(String(v.openManifest(it.name, it.bytes))) }.sortedBy { it.getLong("seq") }
    }
    private fun latestRecordings() = manifests().last().optJSONArray("recordings")
    private fun frames(component: Int, name: String): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        vault().openBlob(component, name, ByteArrayInputStream(drive.files.values.first { it.name == name }.bytes), out)
        val got = LinkedHashMap<String, ByteArray>()
        val reader = RecordingFrames.Reader(Regex(".*"), 100_000) { n, d -> got[n] = d.copyOf() }
        reader.write(out.toByteArray(), 0, out.size()); reader.finish()
        return got
    }
    private fun blobCount() = drive.names("B-").size
    @Suppress("FunctionName")
    private fun BLOB_FOR_TEST(rec: BackupRecording): String {
        val digest = MessageDigest.getInstance("SHA-256").digest("recording|${rec.id}|${rec.createdAt}|${rec.sampleRate}|${rec.chunks}|${rec.frames}".toByteArray()).toHex()
        return "B-" + vault().blobName(BackupLedger(index).deviceId()!!, GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, digest)
    }
    private fun starts(name: String) = drive.log.count { it == "start:$name" }

    // --- The user's choice ---

    @Test fun `recordings are off until the user turns them on, and then the source is not even asked`() {
        source.recordings = listOf(FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 3)))
        assertFalse(BackupLedger(index).includeRecordings())
        assertEquals("OK", run().code)
        assertEquals(0, source.asked)
        assertNull(latestRecordings())
        assertEquals("only the notes and the settings", 2, blobCount())
        assertEquals(0, source.recordings.filterIsInstance<FakeBackupRecording>().sumOf { it.segmentReads + it.detailsOpens })
    }

    @Test fun `turning recordings on uploads an audio blob and a details blob for each, listed in the sealed manifest`() {
        recordingsOn()
        val a = FakeBackupRecording("recording-identifier-one", FakeBackupRecording.pcm(1, 3), listOf("manifest" to "{\"id\":\"recording-identifier-one\"}".toByteArray(), "text-0" to "hello-unique-phrase வணக்கம்".toByteArray()))
        val b = FakeBackupRecording("recording-identifier-two", FakeBackupRecording.pcm(2, 2, 3000), createdAt = 1_700_000_100_000L)
        source.recordings = listOf(a, b)
        val result = run()
        assertEquals("OK", result.code)
        assertEquals(0, result.skipped); assertEquals(0, result.remaining)
        assertEquals(2 + 2 * 2, blobCount())
        val list = latestRecordings()!!
        assertEquals(2, list.length())
        for ((i, rec) in listOf(a, b).withIndex()) {
            val entry = list.getJSONObject(i)
            assertEquals(rec.id, entry.getString("id")); assertEquals(rec.chunks, entry.getInt("chunks")); assertEquals(rec.frames, entry.getLong("frames"))
            val audio = entry.getJSONObject("audio")
            assertEquals(RecordingFrames.audioSize(rec.chunks, rec.frames), audio.getLong("plain_size"))
            assertEquals(SealedStream.sealedSize(audio.getLong("plain_size")), audio.getLong("sealed_size"))
            assertEquals("the blob on Drive has the declared size", audio.getLong("sealed_size"), drive.files.values.first { it.name == audio.getString("blob") }.bytes.size.toLong())
            val got = frames(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, audio.getString("blob"))
            assertEquals((0 until rec.chunks).map { "audio-$it" }, got.keys.toList())
            rec.segments.forEachIndexed { k, s -> assertArrayEquals(s, got["audio-$k"]) }
            assertEquals(audio.getString("plain_sha256").length, 64)
            val details = frames(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, entry.getJSONObject("details").getString("blob"))
            assertEquals(rec.details.map { it.first }, details.keys.toList())
        }
        // Names reveal nothing: no id, no word of the details, no audio bytes appear in anything Drive holds.
        val everything = drive.files.values.joinToString("") { String(it.bytes, Charsets.ISO_8859_1) }
        assertFalse(everything.contains("recording-identifier")); assertFalse(everything.contains("hello-unique-phrase"))
        assertTrue(drive.files.values.all { it.name.matches(Regex("(K|A|M|B)-[0-9a-f]{32}")) })
    }

    @Test fun `turning recordings off leaves them out of the next manifest`() {
        recordingsOn(); source.recordings = listOf(FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 2)))
        assertEquals("OK", run().code); assertEquals(1, latestRecordings()!!.length())
        recordingsOn(false); source.asked = 0
        assertEquals("OK", run().code)
        assertNull(latestRecordings()); assertEquals(0, source.asked)
    }

    private fun holding(rec: FakeBackupRecording) = object : BackupRecording by rec { override val held = true }

    @Test fun `a held recording is skipped, and the copy already backed up stays through every later backup`() {
        recordingsOn()
        val rec = FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 2)); source.recordings = listOf(rec)
        assertEquals("OK", run().code)
        val first = latestRecordings()!!.getJSONObject(0).toString()
        val opens = rec.audioOpens + rec.detailsOpens
        source.recordings = listOf(holding(rec), holding(FakeBackupRecording("never", FakeBackupRecording.pcm(2, 2))))
        repeat(GoogleBackup.KEEP_MANIFESTS + 1) {
            now += 25 * hour
            val result = run()
            assertEquals("OK", result.code); assertEquals(2, result.skipped)
        }
        assertEquals("nothing of a held recording is read", opens, rec.audioOpens + rec.detailsOpens)
        val list = latestRecordings()!!
        assertEquals(1, list.length()); assertEquals(first, list.getJSONObject(0).toString())
        for (kind in listOf("audio", "details")) assertTrue(list.getJSONObject(0).getJSONObject(kind).getString("blob") in drive.names("B-"))
        assertEquals("a recording never backed up stays out", 2 + 2, blobCount())
    }

    // --- Incremental ---

    @Test fun `an unchanged recording is not read again and not uploaded again`() {
        recordingsOn()
        val rec = FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 6, 100_000))
        source.recordings = listOf(rec)
        assertEquals("OK", run().code)
        val readsAfterFirst = rec.segmentReads; val opensAfterFirst = rec.audioOpens
        assertEquals("once to fix the plan, once to seal", 2 * rec.chunks, readsAfterFirst)
        now += hour; drive.log.clear()
        val second = run()
        assertEquals("OK", second.code)
        assertEquals("not one segment was read", readsAfterFirst, rec.segmentReads); assertEquals(opensAfterFirst, rec.audioOpens)
        assertEquals(listOf(true), drive.uploads().map { it.startsWith("M-") }.distinct())
        assertEquals("only the manifest was uploaded", 1, drive.uploads().size)
        assertEquals(1, latestRecordings()!!.length())
        assertEquals("the new manifest names the same blobs", manifests()[0].getJSONArray("recordings").toString(), manifests()[1].getJSONArray("recordings").toString())
    }

    @Test fun `a changed transcript uploads only the details blob`() {
        recordingsOn()
        val rec = FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 3), listOf("manifest" to "{}".toByteArray(), "text-0" to "one".toByteArray()))
        source.recordings = listOf(rec)
        assertEquals("OK", run().code)
        val first = latestRecordings()!!.getJSONObject(0)
        val reads = rec.segmentReads
        rec.details = rec.details + ("text-1" to "two".toByteArray()); now += hour
        assertEquals("OK", run().code)
        val second = latestRecordings()!!.getJSONObject(0)
        assertEquals(first.getJSONObject("audio").getString("blob"), second.getJSONObject("audio").getString("blob"))
        assertNotEquals(first.getJSONObject("details").getString("blob"), second.getJSONObject("details").getString("blob"))
        assertEquals(reads, rec.segmentReads)
        assertEquals(setOf("text-0", "text-1", "manifest"), frames(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, second.getJSONObject("details").getString("blob")).keys)
    }

    @Test fun `with the real library an unchanged recording decrypts no audio the second time`() {
        val kit = LibraryKit(RuntimeEnvironment.getApplication())
        kit.add("rec-a", FakeBackupRecording.pcm(1, 4, 5000)); kit.add("rec-b", FakeBackupRecording.pcm(2, 3, 5000))
        recordingsOn()
        val e = engine(with = kit.source())
        assertEquals("OK", run(e).code)
        assertTrue("the first backup read every segment", kit.cipher.count("audio-") >= 7)
        kit.cipher.clear(); now += hour
        assertEquals("OK", run(e).code)
        assertEquals("the second backup decrypted no audio at all", 0, kit.cipher.count("audio-"))
        assertTrue("it did read the small details to name them", kit.cipher.count("text-") > 0)
        // One new recording: only its audio is read.
        kit.add("rec-c", FakeBackupRecording.pcm(3, 2, 5000)); kit.cipher.clear(); now += hour
        assertEquals("OK", run(e).code)
        assertEquals("two to plan, two to seal", 4, kit.cipher.count("audio-"))
        assertEquals(3, latestRecordings()!!.length())
        kit.delete()
    }

    // --- Resuming ---

    private fun bigRecording(id: String = "big", chunks: Int = 5, size: Int = 400 * 1024) = FakeBackupRecording(id, FakeBackupRecording.pcm(7, chunks, size))

    /** What an uninterrupted upload of the planned blob would contain: the session in the index fixes the salt. */
    private fun expectedBlob(rec: FakeBackupRecording, session: SavedSession): ByteArray {
        val v = vault()
        val plan = UploadPlan(ResumeToken(session.salt, session.paddedSha256.hexToBytes(), session.paddedSize, session.component, session.name), session.chunkHashes)
        return v.sealedInput(session.component, session.name, { rec.audio() }, plan).use { it.readBytes() }
    }

    @Test fun `a connection lost in the middle of a blob resumes from the saved plan and ends byte for byte as an uninterrupted upload`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        val first = run()
        assertEquals("NETWORK", first.code)
        val session = BackupLedger(index).session()!!
        assertNotNull("the plan and the session are kept", session.uri); assertTrue(session.chunkHashes.isNotEmpty())
        assertEquals(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, session.component)
        // The process dies: a new engine, the same index.
        now += 60_000
        val second = run(engine())
        assertEquals("OK", second.code)
        assertEquals("one session for the audio blob across both runs", 1, starts(session.name))
        val stored = drive.files.values.first { it.name == session.name }.bytes
        assertArrayEquals("the same bytes as an uninterrupted upload under the same salt", expectedBlob(rec, session), stored)
        assertNull("the session is cleared when the blob commits", BackupLedger(index).session())
        val record = BackupLedger(index).blob(session.name)!!
        assertEquals(MessageDigest.getInstance("MD5").digest(stored).toHex(), record.md5)
        assertEquals(1, latestRecordings()!!.length())
        // And it opens with the vault and gives the segments back.
        val got = frames(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, session.name)
        rec.segments.forEachIndexed { k, s -> assertArrayEquals(s, got["audio-$k"]) }
    }

    @Test fun `a recording that changed after the plan is never sealed under the old salt`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        assertEquals("NETWORK", run().code)
        val session = BackupLedger(index).session()!!
        val sentBefore = drive.files.size
        // The change is in the second chunk, which has not fully gone yet; the first chunk went already.
        rec.segments = rec.segments.mapIndexed { i, s -> if (i == 4) s.copyOf().also { it[10] = (it[10] + 1).toByte() } else s }
        now += 60_000
        val second = run()
        assertEquals("the run itself succeeds", "OK", second.code)
        assertEquals("the recording is left out and counted", 1, second.skipped)
        assertNull("no recording in the manifest", latestRecordings())
        assertTrue("no audio blob exists on Drive", drive.files.values.none { it.name == session.name })
        assertEquals("only the manifest was added", sentBefore + 1, drive.files.size)
        assertNull("the plan that met other data is discarded", BackupLedger(index).session())
        // The next run plans again with a new salt and completes.
        now += 60_000
        assertEquals("OK", run().code)
        assertEquals(1, latestRecordings()!!.length())
        val salt = drive.files.values.first { it.name == latestRecordings()!!.getJSONObject(0).getJSONObject("audio").getString("blob") }.bytes.copyOfRange(26, 58)
        assertFalse("a fresh salt", salt.contentEquals(session.salt))
    }

    @Test fun `a recording that changed in the part already sent is caught when the whole blob is checked`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        assertEquals("NETWORK", run().code)
        val session = BackupLedger(index).session()!!
        rec.segments = rec.segments.mapIndexed { i, s -> if (i == 0) s.copyOf().also { it[10] = (it[10] + 1).toByte() } else s }
        now += 60_000
        val second = run()
        assertEquals("OK", second.code); assertEquals(1, second.skipped)
        assertTrue("the blob that could not be proved is deleted again", drive.files.values.none { it.name == session.name })
        assertNull(latestRecordings())
        assertNull(BackupLedger(index).blob(session.name))
    }

    @Test fun `a session older than six days is abandoned and the blob is planned afresh`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        assertEquals("NETWORK", run().code)
        val old = BackupLedger(index).session()!!
        now += 7 * 24 * hour
        assertEquals("OK", run().code)
        assertEquals("a second session was started", 2, starts(old.name))
    }

    @Test fun `Drive forgetting the session restarts the blob once`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        assertEquals("NETWORK", run().code)
        val name = BackupLedger(index).session()!!.name
        // Drive lost the session (the fake's sessions live in the instance; a new drive object knows none).
        val fresh = FakeDrive { now }
        drive.files.values.forEach { fresh.put(it.name, it.bytes, it.modifiedAt) }
        val engine = GoogleBackup(index, link, source, { fresh }, "Test phone", "1.2.3", { now }, SecureRandom(), Mutex())
        assertEquals("OK", run(engine).code)
        assertEquals(1, fresh.log.count { it == "start:$name" })
        assertEquals("a manifest was written to the new drive", 1, fresh.names("M-").size)
        assertEquals(4, fresh.names("B-").size)
    }

    @Test fun `the parts of one run continue one stream, so the recording is read twice however many parts it takes`() {
        recordingsOn()
        val rec = FakeBackupRecording("many-parts", FakeBackupRecording.pcm(4, 24, 100_000)); source.recordings = listOf(rec)
        drive.partBytes = 64 * 1024 // about forty parts for the audio
        assertEquals("OK", run().code)
        assertEquals("once to plan and once to seal, not once per part", 2 * rec.chunks, rec.segmentReads)
        assertEquals(1, rec.audioOpens - 1) // the plan pass opened it once more
    }

    private fun detailsChangeAt(triggerOp: String, whenReady: () -> Boolean) {
        recordingsOn()
        val rec = FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 2), listOf("manifest" to "{}".toByteArray(), "text-0" to "one".toByteArray()))
        source.recordings = listOf(rec)
        var changed = false
        drive.before = { op, _ ->
            if (op == triggerOp && !changed && whenReady()) { changed = true; rec.details = rec.details + ("text-1" to "two".toByteArray()) }
        }
        val first = run()
        assertEquals("OK", first.code); assertTrue(changed)
        assertEquals("the recording is left out of this backup", 1, first.skipped)
        assertNull(latestRecordings())
        for (f in drive.files.values.filter { it.name.startsWith("B-") }) {
            assertNotEquals("no details blob exists under a name that is not its hash", GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, f.bytes[25].toInt())
        }
        drive.before = { _, _ -> }
        now += hour
        assertEquals("OK", run().code)
        assertEquals(1, latestRecordings()!!.length())
        assertEquals(setOf("manifest", "text-0", "text-1"), frames(GoogleBackupFormat.COMPONENT_RECORDING_DETAILS, latestRecordings()!!.getJSONObject(0).getJSONObject("details").getString("blob")).keys)
    }

    @Test fun `details that change between naming and planning are left for the next run, never stored under a name that is not their hash`() =
        // The first blob to start is the notes: the details have been named but not yet read for their plan.
        detailsChangeAt("start") { drive.names("B-").isEmpty() }

    @Test fun `details that change after they were planned are caught by the chunk check`() =
        // The first streamed blob starts after the notes and settings are in: its plan has been made.
        detailsChangeAt("start") { drive.names("B-").size == 2 }

    @Test fun `a note that changes between slices does not throw away a big recording's progress`() {
        recordingsOn()
        val rec = bigRecording(); source.recordings = listOf(rec)
        drive.breakUploadAfter = 1_300_000
        assertEquals("NETWORK", run().code)
        val session = BackupLedger(index).session()!!
        // The note changes: its blob is a different upload, in its own slot.
        source.notes = "notes, edited"
        now += 60_000
        assertEquals("OK", run().code)
        assertEquals("the recording's upload was continued, not started again", 1, starts(session.name))
        assertArrayEquals(expectedBlob(rec, session), drive.files.values.first { it.name == session.name }.bytes)
        assertTrue(BackupLedger(index).sessions().isEmpty())
    }

    @Test fun `audio that is not the size its counts say is left out and counted`() {
        recordingsOn()
        val real = FakeBackupRecording("liar", FakeBackupRecording.pcm(1, 3))
        val liar = object : BackupRecording by real { override val frames: Long get() = real.frames + 100 }
        source.recordings = listOf(liar, FakeBackupRecording("honest", FakeBackupRecording.pcm(2, 2)))
        val result = run()
        assertEquals("OK", result.code); assertEquals(1, result.skipped)
        assertEquals(listOf("honest"), (0 until latestRecordings()!!.length()).map { latestRecordings()!!.getJSONObject(it).getString("id") })
        assertNull(BackupLedger(index).session())
    }

    // --- Quota, damage and unreadable recordings ---

    @Test fun `the quota is checked for the whole upload before the first byte of any blob leaves`() {
        recordingsOn(); source.recordings = listOf(bigRecording())
        drive.limit = 1_000_000; drive.usage = 0
        val result = run()
        assertEquals("QUOTA", result.code)
        assertTrue("nothing was started", drive.log.none { it.startsWith("start:") })
        assertNull(BackupLedger(index).session())
        drive.limit = 100_000_000
        assertEquals("OK", run().code)
    }

    @Test fun `a recording that cannot be read is left out and counted, and the others are backed up`() {
        recordingsOn()
        val bad = FakeBackupRecording("bad", FakeBackupRecording.pcm(1, 3)).also { it.onSegment = { i -> if (i == 1) throw IOException("a segment is damaged") } }
        val good = FakeBackupRecording("good", FakeBackupRecording.pcm(2, 2))
        source.recordings = listOf(bad, good)
        val result = run()
        assertEquals("OK", result.code)
        assertEquals(1, result.skipped)
        assertEquals(listOf("good"), (0 until latestRecordings()!!.length()).map { latestRecordings()!!.getJSONObject(it).getString("id") })
        assertNull("no stale plan is kept", BackupLedger(index).session())
    }

    @Test fun `a recording whose details cannot be read is left out before anything is uploaded for it`() {
        recordingsOn()
        val bad = object : BackupRecording by FakeBackupRecording("bad", FakeBackupRecording.pcm(1, 2)) {
            override fun details() = throw IOException("manifest unreadable")
        }
        source.recordings = listOf(bad, FakeBackupRecording("good", FakeBackupRecording.pcm(2, 2)))
        val result = run()
        assertEquals("OK", result.code); assertEquals(1, result.skipped)
        assertEquals(2 + 2, blobCount())
    }

    @Test fun `Drive keeping other bytes than were sent is an error and the blob is deleted`() {
        recordingsOn(); val rec = bigRecording(chunks = 2); source.recordings = listOf(rec)
        // Plan the recording to learn the audio blob's name, then have Drive report a wrong checksum for it.
        val ledger = BackupLedger(index)
        val name = BLOB_FOR_TEST(rec)
        drive.corruptNames += name
        val result = run()
        assertEquals("SERVER", result.code)
        assertNull(ledger.session()); assertNull(ledger.blob(name))
        assertTrue("the blob that did not match was deleted", drive.files.values.none { it.name == name })
        assertTrue("no manifest was written", drive.names("M-").isEmpty())
    }

    @Test fun `more recordings than a manifest can list is a clear error before anything is uploaded`() {
        recordingsOn()
        source.recordings = (0..GoogleBackup.MAX_RECORDINGS).map { FakeBackupRecording("r$it", listOf(ByteArray(2))) }
        assertEquals("TOO_LARGE", run().code)
        assertTrue(drive.log.none { it.startsWith("start:") })
        assertNull(BackupLedger(index).session())
    }

    @Test fun `the longest possible entries of the most recordings a backup lists fit the manifest limit`() {
        val worstBlob = GoogleBackup.ManifestBlob("B-" + "f".repeat(32), 17_179_869_184L, "f".repeat(64), 17_179_869_184L + 1_000_000)
        val entry = GoogleBackup.recordingEntry("x".repeat(128), 4_102_444_800_000L, 48000, 20_000, 960_000_000L, worstBlob, worstBlob)
        val total = (0 until GoogleBackup.MAX_RECORDINGS).sumOf { entry.toString().length + 1 }
        assertTrue("$total bytes of entries", total + 1000 < GoogleBackupFormat.MAX_MANIFEST_BYTES)
        // A manifest of that size seals and opens.
        val array = org.json.JSONArray().also { list -> repeat(GoogleBackup.MAX_RECORDINGS) { list.put(entry) } }
        val json = JSONObject().put("v", 1).put("recordings", array).toString().toByteArray()
        val v = BackupVault.create()
        assertArrayEquals(json, v.openManifest("M-x", v.sealManifest("M-x", json)))
        v.close()
    }

    @Test fun `many recordings in one backup are all listed`() {
        recordingsOn()
        source.recordings = (0 until 25).map { FakeBackupRecording("rec-$it", listOf(ByteArray(2) { b -> (b + it).toByte() }), createdAt = 1_700_000_000_000L + it) }
        assertEquals("OK", run().code)
        assertEquals(25, latestRecordings()!!.length())
        assertEquals(2 + 50, blobCount())
    }

    // --- Slices ---

    /** 30 seconds of fake time per part sent, parts of 1 MiB. */
    private fun slowDrive() { drive.partBytes = mib; drive.afterPart = { now += 30_000 } }

    @Test fun `a run that is out of time commits what is complete and the next run continues, never reading a finished recording again`() {
        recordingsOn(); slowDrive()
        val small = FakeBackupRecording("small", FakeBackupRecording.pcm(1, 2, 100_000), createdAt = 1_700_000_300_000L)
        val big = FakeBackupRecording("big", FakeBackupRecording.pcm(2, 120, 500_000), createdAt = 1_700_000_200_000L)
        val last = FakeBackupRecording("last", FakeBackupRecording.pcm(3, 3, 100_000), createdAt = 1_700_000_100_000L)
        source.recordings = listOf(small, big, last)
        val slice = 5 * 60_000L
        val codes = ArrayList<String>()
        var smallReads = -1
        var guard = 0
        while (guard++ < 40) {
            val result = run(engine(slice)); codes += result.code
            if (smallReads < 0 && small.segmentReads > 0) smallReads = small.segmentReads
            if (result.code == "OK") break
            assertEquals("CONTINUE", result.code)
            assertTrue(result.remaining > 0)
            assertEquals(result.remaining, BackupLedger(index).recordingsLeft())
        }
        assertEquals("OK", codes.last())
        assertTrue("several slices were needed: $codes", codes.count { it == "CONTINUE" } >= 3)
        assertEquals("the small recording was read twice (plan, seal) and never again", smallReads, small.segmentReads)
        assertEquals(3, latestRecordings()!!.length())
        assertEquals(0, BackupLedger(index).recordingsLeft())
        assertNull(BackupLedger(index).session())
        val big80 = frames(GoogleBackupFormat.COMPONENT_RECORDING_AUDIO, (0 until 3).map { latestRecordings()!!.getJSONObject(it) }.first { it.getString("id") == "big" }.getJSONObject("audio").getString("blob"))
        big.segments.forEachIndexed { k, s -> assertArrayEquals(s, big80["audio-$k"]) }
    }

    @Test fun `a run that finishes no blob commits nothing new and keeps its place`() {
        recordingsOn(); slowDrive()
        source.recordings = listOf(FakeBackupRecording("big", FakeBackupRecording.pcm(2, 60, 500_000)))
        val slice = 4 * 30_000L
        val first = run(engine(slice))
        assertEquals("CONTINUE", first.code)
        val manifestsAfterFirst = drive.names("M-").size
        val second = run(engine(slice))
        assertEquals("CONTINUE", second.code)
        assertEquals("no manifest was written for a slice that only moved a blob along", manifestsAfterFirst, drive.names("M-").size)
        assertEquals(1, BackupLedger(index).recordingsLeft())
        assertNull("the manifest of the first run has no recording yet", latestRecordings())
        var guard = 0
        while (guard++ < 60) { if (run(engine(slice)).code == "OK") break }
        assertTrue(guard < 60)
        assertEquals(1, latestRecordings()!!.length())
        assertEquals("one session for the whole blob", 1, starts(latestRecordings()!!.getJSONObject(0).getJSONObject("audio").getString("blob")))
    }

    @Test fun `even a run with no time left sends one part, so a slow network still makes progress`() {
        recordingsOn(); slowDrive()
        source.recordings = listOf(FakeBackupRecording("r", FakeBackupRecording.pcm(2, 8, 500_000)))
        val first = run(engine(0))
        assertEquals("CONTINUE", first.code)
        assertEquals("out of time after the first part: the audio is not even read for a plan", 0, (source.recordings[0] as FakeBackupRecording).audioOpens)
        assertNull(BackupLedger(index).session())
        var runs = 1
        while (runs++ < 40) { if (run(engine(0)).code == "OK") break }
        assertTrue("finished in $runs runs", runs < 40)
        assertEquals(1, latestRecordings()!!.length())
    }

    @Test fun `the saved session is the blob in flight, and it goes first even when a newer recording appears`() {
        recordingsOn(); slowDrive()
        val old = FakeBackupRecording("old", FakeBackupRecording.pcm(2, 30, 500_000), createdAt = 1_700_000_000_000L)
        source.recordings = listOf(old)
        assertEquals("CONTINUE", run(engine(5 * 30_000L)).code)
        val name = BackupLedger(index).session()!!.name
        val fresh = FakeBackupRecording("fresh", FakeBackupRecording.pcm(5, 30, 500_000), createdAt = 1_700_999_000_000L)
        source.recordings = listOf(fresh, old)
        var guard = 0
        while (guard++ < 80) { if (run(engine(5 * 30_000L)).code == "OK") break }
        assertTrue(guard < 80)
        assertEquals("the blob that was in flight never restarted", 1, starts(name))
        assertEquals(2, latestRecordings()!!.length())
    }

    // --- Retention and clean up ---

    @Test fun `blobs of recordings in a kept manifest survive clean up, and go when no manifest names them`() {
        recordingsOn()
        source.recordings = listOf(FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 2)))
        assertEquals("OK", run().code)
        val names = (0 until 1).flatMap { listOf(latestRecordings()!!.getJSONObject(0).getJSONObject("audio").getString("blob"), latestRecordings()!!.getJSONObject(0).getJSONObject("details").getString("blob")) }
        now += 3 * 24 * hour
        assertEquals("OK", run().code)
        assertTrue("two days later they are still referenced", names.all { n -> drive.files.values.any { it.name == n } })
        recordingsOn(false)
        repeat(3) { now += 3 * 24 * hour; assertEquals("OK", run().code) }
        assertTrue("three backups later no manifest names them and they are old: they are deleted", names.none { n -> drive.files.values.any { it.name == n } })
        assertNull(BackupLedger(index).blob(names[0]))
    }

    @Test fun `a blob of an older recording that vanished from Drive is uploaded again`() {
        recordingsOn()
        val rec = FakeBackupRecording("r1", FakeBackupRecording.pcm(1, 2)); source.recordings = listOf(rec)
        assertEquals("OK", run().code)
        val audioName = latestRecordings()!!.getJSONObject(0).getJSONObject("audio").getString("blob")
        drive.files.values.removeAll { it.name == audioName }
        now += hour
        assertEquals("OK", run().code)
        assertTrue(drive.files.values.any { it.name == audioName })
        assertEquals("read again for the new copy", 4 * rec.chunks, rec.segmentReads)
    }
}
