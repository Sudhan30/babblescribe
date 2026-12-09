package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoteDeletionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private lateinit var repo: TranscriptRepository
    private lateinit var recordings: VoiceRecordingStore
    private lateinit var meetings: MeetingStore
    private lateinit var root: File

    @Before fun setup() {
        awaitStartupStamp(app)
        app.appPrefs().edit().clear().commit()
        repo = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nd-${UUID.randomUUID()}.db"), cipher))
        root = File(app.noBackupFilesDir, "nd-${UUID.randomUUID()}/voice-library")
        recordings = VoiceRecordingStore(root, cipher)
        meetings = MeetingStore(MeetingDatabase(app, "nd-m-${UUID.randomUUID()}.db"), cipher)
    }

    /** A note and its recording (same id, as the studio makes them), with a meeting record. */
    private fun take(id: String, status: String = "complete", synced: Boolean = false, recordingId: String = id, firstUpload: Boolean = false): String {
        if (!recordings.exists(recordingId)) {
            recordings.create(recordingId, 48000)
            recordings.append(recordingId, ByteArray(9600))
            recordings.modify(recordingId) {
                it.copy(status = status, serverUrl = if (synced || firstUpload) "http://server.test:8000/v1" else "", syncedChunks = if (synced) 1 else 0)
            }
        }
        runBlocking { repo.save(TranscriptEntry(id = id, text = "words of $id", recordingId = recordingId), repo.policy()) }
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, updatedAt = 5), 0)
        return id
    }
    private fun noteExists(id: String) = runBlocking { repo.entry(id) } != null
    private fun meetingExists(id: String) = meetings.getMeeting(id, 0) != null
    private fun delete(
        id: String, alsoServer: Boolean = false, studio: StudioState? = null, enqueue: (VoiceRecording) -> Unit = {}, afterAudio: () -> Unit = {},
        pass: PassUi = PassUi(), forget: (String) -> Unit = {},
    ) = runBlocking { NoteDeletion.delete(repo, recordings, meetings, id, alsoServer, studio, enqueue, afterAudio, pass, forget) }

    @Test fun `deleting one note removes the note, its meeting record and its audio`() {
        take("a"); take("b")
        assertNull(delete("a"))
        assertFalse(noteExists("a")); assertFalse(meetingExists("a")); assertFalse(recordings.exists("a")); assertFalse(File(root, "a").exists())
        assertTrue(noteExists("b")); assertTrue(meetingExists("b")); assertTrue(recordings.exists("b"))
    }

    @Test fun `a note with no recording still deletes`() {
        runBlocking { repo.save(TranscriptEntry(id = "plain", text = "typed"), repo.policy()) }
        assertNull(delete("plain"))
        assertFalse(noteExists("plain"))
    }

    @Test fun `the server copy is queued only when asked and only for a synced take`() {
        val queued = mutableListOf<String>()
        take("synced", synced = true); take("local")
        assertNull(delete("synced", alsoServer = false, enqueue = { queued += it.id }))
        assertTrue(queued.isEmpty())
        take("synced2", synced = true)
        assertNull(delete("synced2", alsoServer = true, enqueue = { queued += it.id }))
        assertEquals(listOf("synced2"), queued)
        // A take with no server named yet is queued too when the box was ticked: the dialog offers it only when a first upload may be under way.
        assertNull(delete("local", alsoServer = true, enqueue = { queued += it.id }))
        assertEquals(listOf("synced2", "local"), queued)
        assertFalse(recordings.exists("synced2"))
    }

    @Test fun `a first upload with no synced chunk still queues the server delete`() {
        val queued = mutableListOf<String>()
        take("first", firstUpload = true)
        assertNull(delete("first", alsoServer = true, enqueue = { queued += it.id }))
        assertEquals(listOf("first"), queued)
    }

    @Test fun `shared audio with the server box ticked queues no server delete and keeps the audio`() {
        val queued = mutableListOf<String>()
        take("orig", synced = true); take("copy", recordingId = "orig")
        assertNull(delete("orig", alsoServer = true, enqueue = { queued += it.id }))
        assertTrue(queued.isEmpty())
        assertTrue(recordings.exists("orig"))
        val facts = runBlocking { NoteDeletion.facts(repo, recordings, "copy") }
        assertFalse(facts.shared)
        take("orig2", synced = true); take("copy2", recordingId = "orig2")
        assertTrue(runBlocking { NoteDeletion.facts(repo, recordings, "orig2") }.shared)
    }

    @Test fun `only the not paired error becomes a refusal and any other fault surfaces`() {
        take("s", synced = true)
        try { delete("s", alsoServer = true, enqueue = { throw IllegalStateException("disk full") }); fail("must surface") } catch (e: IllegalStateException) { assertEquals("disk full", e.message) }
        assertTrue(noteExists("s")); assertTrue(recordings.exists("s"))
    }

    @Test fun `an unpaired or different server stops the delete before anything is removed`() {
        take("s", synced = true)
        val refusal = delete("s", alsoServer = true, enqueue = { throw NotPairedException("Pair with this recording's original server") })
        assertEquals(DeleteRefusal.ServerNotPaired, refusal)
        assertTrue(noteExists("s")); assertTrue(meetingExists("s")); assertTrue(recordings.exists("s"))
    }

    @Test fun `a take that is recording or transcribing cannot be deleted`() {
        take("r")
        for (phase in listOf(StudioPhase.RECORDING, StudioPhase.PROCESSING)) {
            assertEquals(DeleteRefusal.Busy, delete("r", studio = StudioState(phase = phase, sessionId = "r")))
        }
        // A manifest still marked recording or restoring is busy while the studio names it as the live session.
        for (status in listOf("recording", "restoring")) {
            recordings.modify("r") { it.copy(status = status) }
            assertEquals(DeleteRefusal.Busy, delete("r", studio = StudioState(sessionId = "r")))
        }
        assertTrue(noteExists("r")); assertTrue(meetingExists("r")); assertTrue(recordings.exists("r"))
        // A different take running does not block this one.
        recordings.modify("r") { it.copy(status = "complete") }
        assertNull(delete("r", studio = StudioState(phase = StudioPhase.RECORDING, sessionId = "other")))
    }

    @Test fun `a note whose entry id is the running take cannot be deleted even when its audio has another id`() {
        take("note-1", recordingId = "audio-1")
        val running = StudioState(phase = StudioPhase.PROCESSING, sessionId = "someone-else", entryId = "note-1")
        assertEquals(DeleteRefusal.Busy, delete("note-1", studio = running))
        assertTrue(noteExists("note-1")); assertTrue(recordings.exists("audio-1"))
        assertNull(delete("note-1", studio = running.copy(entryId = "another-note")))
    }

    @Test fun `a stale recording manifest left by a killed app does not block deleting its note`() {
        take("stale", status = "recording")
        assertNull(delete("stale", studio = null))
        assertFalse(noteExists("stale")); assertFalse(recordings.exists("stale"))
        take("stale2", status = "restoring")
        assertNull(delete("stale2", studio = StudioState(sessionId = "other")))
        assertFalse(recordings.exists("stale2"))
    }

    @Test fun `the delete runs off the main thread`() {
        take("t", synced = true)
        val caller = Thread.currentThread()
        val seen = mutableListOf<Thread>()
        assertNull(delete("t", alsoServer = true, enqueue = { seen += Thread.currentThread() }, afterAudio = { seen += Thread.currentThread() }))
        assertEquals(2, seen.size)
        assertTrue("work ran on the caller's thread", seen.none { it === caller })
        take("u")
        val deleteAllThreads = mutableListOf<Thread>()
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { deleteAllThreads += Thread.currentThread(); null } })
        assertTrue(deleteAllThreads.isNotEmpty() && deleteAllThreads.none { it === caller })
    }

    @Test fun `audio that another note still names is kept until the last note goes`() {
        take("orig"); take("restore-copy", recordingId = "orig")
        assertNull(delete("orig"))
        assertFalse(noteExists("orig")); assertTrue(recordings.exists("orig"))
        assertNull(delete("restore-copy"))
        assertFalse(recordings.exists("orig"))
    }

    @Test fun `a fault after the audio step leaves the note in place so it can be deleted again`() {
        take("f")
        try { delete("f", afterAudio = { throw IllegalStateException("fault") }); fail("the fault must surface") } catch (e: IllegalStateException) { assertEquals("fault", e.message) }
        assertTrue(noteExists("f")); assertFalse(recordings.exists("f"))
        assertNull(delete("f"))
        assertFalse(noteExists("f")); assertFalse(meetingExists("f"))
    }

    @Test fun `delete all removes every note, meeting record and recording and leaves other folders alone`() {
        take("a"); take("b"); take("c", status = "saved")
        val parent = root.parentFile!!
        val others = listOf(File(parent, "generated-speech"), File(parent, "voice-jobs"), privateTakeRoot(app)).onEach {
            it.mkdirs(); File(it, "keep.bin").writeText("keep")
        }
        val before = others.map { it.walkTopDown().count() }
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { null } })
        assertTrue(runBlocking { repo.entries() }.isEmpty())
        assertTrue(listOf("a", "b", "c").none { meetingExists(it) || recordings.exists(it) })
        assertTrue(recordings.entries().isEmpty())
        assertEquals(before, others.map { it.walkTopDown().count() })
        others.forEach { it.deleteRecursively() }
    }

    @Test fun `delete all is refused while a take is running and deletes nothing`() {
        take("a")
        assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { StudioState(phase = StudioPhase.PROCESSING) } })
        recordings.modify("a") { it.copy(status = "recording") }
        assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { StudioState(sessionId = "a") } })
        assertTrue(noteExists("a")); assertTrue(meetingExists("a")); assertTrue(recordings.exists("a"))
    }

    @Test fun `a stale recording manifest does not block delete all`() {
        take("stale", status = "recording"); take("stale2", status = "restoring")
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { null } })
        assertTrue(recordings.entries().isEmpty()); assertTrue(runBlocking { repo.entries() }.isEmpty())
    }

    @Test fun `an unreadable manifest does not make delete all fail`() {
        take("good"); take("broken")
        File(root, "broken/manifest").writeBytes(ByteArray(40) { 7 })
        assertThrows(Exception::class.java) { recordings.entries() }
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { null } })
        assertFalse(File(root, "broken").exists()); assertFalse(File(root, "good").exists())
        assertTrue(runBlocking { repo.entries() }.isEmpty())
    }

    @Test fun `delete all succeeds when one note cannot be decrypted`() {
        take("good")
        // One note is written under another key, so it reads as unreadable, as after a lost Keystore key.
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = "nd-${UUID.randomUUID()}.db"
        val mixed = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { key }))
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
        runBlocking { mixed.save(TranscriptEntry(id = "ok", text = "readable"), mixed.policy()) }
        runBlocking { stranger.save(TranscriptEntry(id = "lost", text = "unreadable"), stranger.policy()) }
        assertThrows(Exception::class.java) { runBlocking { mixed.entries() } }
        assertNull(runBlocking { NoteDeletion.deleteAll(mixed, recordings, meetings) { null } })
        assertTrue(runBlocking { mixed.ids() }.isEmpty())
        assertTrue(recordings.entries().isEmpty())
    }

    @Test fun `an unreadable note never blocks deleting another note, and its audio is kept in case it shares it`() {
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = "nd-${UUID.randomUUID()}.db"
        val mixed = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { key }))
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
        recordings.create("aud", 48000); recordings.append("aud", ByteArray(9600)); recordings.modify("aud") { it.copy(status = "complete") }
        recordings.create("aud2", 48000); recordings.append("aud2", ByteArray(9600)); recordings.modify("aud2") { it.copy(status = "complete") }
        runBlocking {
            mixed.save(TranscriptEntry(id = "mine", text = "readable", recordingId = "aud"), mixed.policy())
            stranger.save(TranscriptEntry(id = "restore-lost", text = "unreadable", recordingId = "aud"), stranger.policy())
        }
        assertNull(runBlocking { NoteDeletion.delete(mixed, recordings, meetings, "mine", false, null, {}) })
        assertNull(runBlocking { mixed.entry("mine") })
        assertTrue("an unreadable restore copy might name this audio", recordings.exists("aud"))
        assertEquals(1, runBlocking { mixed.audioUsers("aud") }.unreadable)
        assertEquals(emptyList<String>(), runBlocking { mixed.notesNaming("aud") })
    }

    /** Notes written under a key this repository does not hold, so they read as unreadable (a lost Keystore key). */
    private fun withUnreadable(vararg ids: Pair<String, String>): TranscriptRepository {
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = "nd-${UUID.randomUUID()}.db"
        val mine = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { key }))
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
        runBlocking { ids.forEach { (id, rec) -> stranger.save(TranscriptEntry(id = id, text = "lost $id", recordingId = rec), stranger.policy()) } }
        return mine
    }
    private fun audio(id: String, status: String = "complete") {
        recordings.create(id, 48000); recordings.append(id, ByteArray(9600)); recordings.modify(id) { it.copy(status = status) }
    }

    @Test fun `an unreadable note keeps audio only when its plain id could name it`() {
        // Unrelated id: it cannot name this audio, so the audio is deleted with its own note.
        val unrelated = withUnreadable("lost" to "aud")
        audio("aud"); runBlocking { unrelated.save(TranscriptEntry(id = "aud", text = "mine", recordingId = "aud"), unrelated.policy()) }
        assertNull(runBlocking { NoteDeletion.delete(unrelated, recordings, meetings, "aud", false, null, {}) })
        assertFalse("an unrelated lost note must not keep the audio", recordings.exists("aud"))
        // A restore copy keeps another note's recording id, so it might name the audio.
        val restore = withUnreadable("restore-abc" to "aud2")
        audio("aud2"); runBlocking { restore.save(TranscriptEntry(id = "aud2", text = "mine", recordingId = "aud2"), restore.policy()) }
        assertNull(runBlocking { NoteDeletion.delete(restore, recordings, meetings, "aud2", false, null, {}) })
        assertTrue(recordings.exists("aud2"))
        // A lost note whose id equals the recording id is a normal note of that take.
        val sameId = withUnreadable("aud3" to "aud3")
        audio("aud3"); runBlocking { sameId.save(TranscriptEntry(id = "other", text = "mine", recordingId = "aud3"), sameId.policy()) }
        assertNull(runBlocking { NoteDeletion.delete(sameId, recordings, meetings, "other", false, null, {}) })
        assertTrue(recordings.exists("aud3"))
    }

    @Test fun `the dialog facts say could not check when only an unreadable note holds the audio back`() {
        val repo2 = withUnreadable("restore-x" to "aud")
        audio("aud"); runBlocking { repo2.save(TranscriptEntry(id = "aud", text = "mine", recordingId = "aud"), repo2.policy()) }
        val facts = runBlocking { NoteDeletion.facts(repo2, recordings, "aud") }
        assertFalse(facts.shared); assertTrue(facts.unchecked)
        // A readable sharer wins: the usual message, not the could not check one.
        runBlocking { repo2.save(TranscriptEntry(id = "restore-readable", text = "copy", recordingId = "aud"), repo2.policy()) }
        val both = runBlocking { NoteDeletion.facts(repo2, recordings, "aud") }
        assertTrue(both.shared); assertFalse(both.unchecked)
        val clean = runBlocking { NoteDeletion.facts(repo, recordings, take("solo")) }
        assertFalse(clean.shared); assertFalse(clean.unchecked)
    }

    @Test fun `the recheck reads fresh rows and still deletes audio nobody else names`() {
        take("solo")
        assertNull(delete("solo"))
        assertFalse(recordings.exists("solo"))
    }

    /** A cipher that runs [action] once, on the next decrypt after it is armed: a write that lands while the recheck decrypts, outside the repository lock. */
    private inner class GapCipher(val always: Boolean = false) : HistoryCipher {
        private val real = AesHistoryCipher { key }
        lateinit var target: TranscriptRepository
        var action: () -> Unit = {}
        var armed = false
        /** When above 0, the action runs on exactly this decrypt call (counted from 1) instead of when armed. */
        var fireOnCall = 0
        /** When above 0, the action runs on every decrypt call from this one on. */
        var fromCall = 0
        private var calls = 0
        private var inside = false
        override fun encrypt(bytes: ByteArray, aad: ByteArray) = real.encrypt(bytes, aad)
        override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
            calls++
            if (((fireOnCall > 0 && calls == fireOnCall) || (fromCall > 0 && calls >= fromCall)) && !inside) { inside = true; try { action() } finally { inside = false } }
            if (armed && !inside) { inside = true; try { if (!always) armed = false; action() } finally { inside = false } }
            return real.decrypt(bytes, aad)
        }
    }
    // In NoteDeletion.delete the decrypt calls on a one note repository are: 1 the entry read, 2 the first sharing check, 3 and later the recheck passes.
    // A write fired on call 2 lands after the first check's rows were read; one fired on call 3 lands after the recheck's rows were read, so only the counter can notice it.
    private fun gapRepo(gap: GapCipher, versions: NoteVersions? = null) =
        TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nd-${UUID.randomUUID()}.db"), gap), null, versions).also { gap.target = it }
    private fun completeAudio(id: String) { recordings.create(id, 48000); recordings.append(id, ByteArray(9600)); recordings.modify(id) { it.copy(status = "complete") } }
    private fun saveIn(r: TranscriptRepository, id: String, recordingId: String?) = runBlocking { r.save(TranscriptEntry(id = id, text = "words of $id", recordingId = recordingId), r.policy()) }

    @Test fun `a conflicting import whose version phase throws still moves the counter, so the audio is kept`() {
        val gap = GapCipher()
        val failing = object : HistoryCipher {
            val real = AesHistoryCipher { key }
            var fail = false
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = if (fail) throw IllegalStateException("version store down") else real.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray) = real.decrypt(bytes, aad)
        }
        val local = gapRepo(gap, NoteVersions(NoteVersionDatabase(app, "nv-${UUID.randomUUID()}.db"), failing))
        completeAudio("orig"); saveIn(local, "orig", "orig")
        val incoming = TranscriptEntry(id = "orig", text = "a different text", recordingId = "orig")
        val version = NoteVersion("t0", "orig", VersionKind.TRANSCRIPTION, raw = "a different text", text = "a different text", baseline = true, createdAt = 1)
        gap.fireOnCall = 3
        gap.action = {
            failing.fail = true
            runCatching { runBlocking { local.importBackup(listOf(incoming), mapOf("orig" to listOf(version))) } }
            failing.fail = false
        }
        val result = runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", false, null, {}) }
        assertNull(result)
        assertTrue("a restore copy now names this audio, even though the import threw", runBlocking { local.audioUsers("orig") }.ids.any { it.startsWith("restore-") })
        assertTrue(recordings.exists("orig"))
    }

    @Test fun `a successful import in the window keeps the audio`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        completeAudio("orig"); saveIn(local, "orig", "orig")
        gap.action = { runBlocking { local.importBackup(listOf(TranscriptEntry(id = "orig", text = "a different text", recordingId = "orig"))) } }
        gap.fireOnCall = 3
        assertNull(runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", false, null, {}) })
        assertTrue(recordings.exists("orig"))
    }

    @Test fun `a counter that moves on every pass runs out of passes and keeps the audio`() {
        val gap = GapCipher(always = true)
        val local = gapRepo(gap)
        completeAudio("orig"); saveIn(local, "orig", "orig")
        var n = 0
        gap.fromCall = 3
        gap.action = { saveIn(local, "noise-${n++}", null) }
        val queued = mutableListOf<String>()
        assertNull(runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", true, null, { queued += it.id }) })
        assertTrue("three passes ran and all moved", n >= 3)
        assertTrue(recordings.exists("orig")); assertTrue("no server delete when the audio stays", queued.isEmpty())
    }

    @Test fun `an unreadable note that appears only at recheck time keeps the audio`() {
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = "nd-${UUID.randomUUID()}.db"
        val gap = GapCipher()
        val mine = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), gap)).also { gap.target = it }
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
        completeAudio("orig"); saveIn(mine, "orig", "orig")
        // The stranger writes through another repository, so this one's counter never moves: only reading the row at recheck time can notice it.
        // Call 2 is the first check, so the row lands after that check read its rows and before the recheck reads its own.
        gap.fireOnCall = 2; gap.action = { saveIn(stranger, "restore-lost", "orig") }
        assertNull(runBlocking { NoteDeletion.delete(mine, recordings, meetings, "orig", false, null, {}) })
        assertTrue(recordings.exists("orig"))
    }

    @Test fun `a note saved after the first sharing check but before the audio delete keeps the audio`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        completeAudio("orig"); saveIn(local, "orig", "orig")
        gap.fireOnCall = 2; gap.action = { saveIn(local, "restore-late", "orig") }
        assertNull(runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", false, null, {}) })
        assertNull(runBlocking { local.entry("orig") }); assertNotNull(runBlocking { local.entry("restore-late") })
        assertTrue("the late note still plays this audio", recordings.exists("orig"))
    }

    @Test fun `a note saved while the recheck decrypts is caught by the write counter and the audio is kept`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        completeAudio("orig"); saveIn(local, "orig", "orig")
        gap.fireOnCall = 3; gap.action = { saveIn(local, "restore-mid", "orig") }
        assertNull(runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", false, null, {}) })
        assertTrue(recordings.exists("orig"))
    }

    @Test fun `a server delete is not queued when the recheck keeps the audio`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        completeAudio("orig"); saveIn(local, "orig", "orig")
        gap.fireOnCall = 2; gap.action = { saveIn(local, "restore-late", "orig") }
        val queued = mutableListOf<String>()
        assertNull(runBlocking { NoteDeletion.delete(local, recordings, meetings, "orig", true, null, { queued += it.id }) })
        assertTrue(recordings.exists("orig")); assertTrue(queued.isEmpty())
    }

    @Test fun `a take is kept and reported in use when a note names it between the first check and the delete`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); completeAudio("t1")
        // The first check decrypts the decoy (call 1); the recheck decrypts it again (call 2), and a note naming the take lands there.
        gap.fireOnCall = 2; gap.action = { saveIn(local, "late", "t1") }
        val queued = mutableListOf<String>()
        assertEquals(DeleteRefusal.InUse, runBlocking { NoteDeletion.deleteTake(local, recordings, meetings, "t1", true, null, { queued += it.id }) })
        assertTrue(recordings.exists("t1")); assertTrue(queued.isEmpty())
    }

    @Test fun `a take is deleted when nothing changed between the check and the delete`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); completeAudio("t1")
        assertNull(runBlocking { NoteDeletion.deleteTake(local, recordings, meetings, "t1", false, null, {}) })
        assertFalse(recordings.exists("t1"))
    }

    @Test fun `a leftover that a note names between the list and the delete is not deleted`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); completeAudio("o1"); completeAudio("o2")
        gap.action = { saveIn(local, "late", "o1") }
        // hasMeeting runs after the first list is built and before the first recheck, so the next decrypt is the recheck's.
        val result = runBlocking {
            NoteDeletion.deleteLeftovers(local, recordings, listOf("o1"), null, hasMeeting = { gap.armed = true; false })
        }
        assertEquals(0, result.deleted)
        assertTrue(recordings.exists("o1"))
        // Another leftover with no new note is still removed by the same path.
        assertEquals(1, runBlocking { NoteDeletion.deleteLeftovers(local, recordings, listOf("o2"), null) }.deleted)
        assertFalse(recordings.exists("o2"))
    }

    private fun batch(r: TranscriptRepository, vararg ids: String): Set<String> {
        val ran = mutableListOf<String>()
        val result = runBlocking { r.deleteAudioIfUnshared(ids.toList(), "") { ran += it; recordings.delete(it) } }
        assertEquals("the callback ran for exactly the returned ids", result, ran.toSet())
        return result
    }

    @Test fun `a batch deletes every unshared recording with one decrypt per row`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); listOf("a", "b", "c").forEach { completeAudio(it) }
        var decrypts = 0
        gap.fromCall = 1; gap.action = { decrypts++ }
        assertEquals(setOf("a", "b", "c"), batch(local, "a", "b", "c"))
        assertEquals("one row, one decrypt, for three recordings", 1, decrypts)
        listOf("a", "b", "c").forEach { assertFalse(recordings.exists(it)) }
    }

    @Test fun `a batch keeps the shared recording and deletes the others`() {
        val local = repo
        completeAudio("a"); completeAudio("b"); completeAudio("c")
        saveIn(local, "n", "b")
        assertEquals(setOf("a", "c"), batch(local, "a", "b", "c"))
        assertTrue(recordings.exists("b")); assertFalse(recordings.exists("a")); assertFalse(recordings.exists("c"))
    }

    @Test fun `a batch starts again when the counter moves and then deletes`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); completeAudio("a"); completeAudio("b")
        gap.fireOnCall = 1; gap.action = { saveIn(local, "noise", null) }
        assertEquals(setOf("a", "b"), batch(local, "a", "b"))
    }

    @Test fun `a batch whose counter moves on every pass keeps every recording`() {
        val gap = GapCipher()
        val local = gapRepo(gap)
        saveIn(local, "decoy", null); completeAudio("a"); completeAudio("b")
        var n = 0
        gap.fromCall = 1; gap.action = { saveIn(local, "noise-${n++}", null) }
        assertEquals(emptySet<String>(), batch(local, "a", "b"))
        assertTrue(recordings.exists("a")); assertTrue(recordings.exists("b"))
    }

    @Test fun `an unreadable row blocks only the recordings its plain id could name`() {
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        fun withLost(id: String): TranscriptRepository {
            val db = "nd-${UUID.randomUUID()}.db"
            val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
            saveIn(stranger, id, "elsewhere")
            return TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { key }))
        }
        completeAudio("a"); completeAudio("b")
        assertEquals("a lost row whose id equals a blocks only a", setOf("b"), batch(withLost("a"), "a", "b"))
        assertTrue(recordings.exists("a"))
        assertEquals("a lost restore copy might name any of them", emptySet<String>(), batch(withLost("restore-zz"), "a", "b"))
        assertEquals("a lost row of an unrelated note blocks nothing", setOf("a", "b"), batch(withLost("other"), "a", "b"))
    }

    @Test fun `who uses the audio is decrypted outside the repository lock`() {
        val lockField = TranscriptRepository::class.java.getDeclaredField("lock").apply { isAccessible = true }
        var heldAtDecrypt = false
        val spying = object : HistoryCipher {
            val real = AesHistoryCipher { key }
            lateinit var target: TranscriptRepository
            var armed = false
            override fun encrypt(bytes: ByteArray, aad: ByteArray) = real.encrypt(bytes, aad)
            override fun decrypt(bytes: ByteArray, aad: ByteArray): ByteArray {
                if (armed && Thread.holdsLock(lockField.get(target))) heldAtDecrypt = true
                return real.decrypt(bytes, aad)
            }
        }
        val spy = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, "nd-${UUID.randomUUID()}.db"), spying)).also { spying.target = it }
        runBlocking { spy.save(TranscriptEntry(id = "a", text = "x", recordingId = "a"), spy.policy()) }
        spying.armed = true
        assertEquals(listOf("a"), runBlocking { spy.audioUsers("a") }.ids)
        assertEquals(setOf("a"), runBlocking { spy.audioIndex() }.named)
        assertFalse("decrypting under the repository lock stalls every other note action", heldAtDecrypt)
    }

    @Test fun `staging is not public on the recording store`() {
        assertTrue(VoiceRecordingStore::class.java.methods.none { it.name == "staging" })
    }

    @Test fun `leftovers are complete recordings that no note names`() {
        take("linked"); audio("orphan"); audio("pending", status = "saved"); audio("busy", status = "recording"); audio("pass", status = "transcribing")
        assertEquals(listOf("orphan"), runBlocking { NoteDeletion.leftovers(repo, recordings, null) })
        // The linked recording becomes a leftover only after its note is gone.
        assertNull(delete("linked", afterAudio = {}))
        assertTrue(runBlocking { NoteDeletion.leftovers(repo, recordings, null) }.contains("orphan"))
    }

    @Test fun `a recording named by a copied note is not a leftover`() {
        take("note", recordingId = "shared")
        runBlocking { repo.save(TranscriptEntry(id = "restore-1", text = "copy", recordingId = "shared"), repo.policy()) }
        assertEquals(emptyList<String>(), runBlocking { NoteDeletion.leftovers(repo, recordings, null) })
    }

    @Test fun `any note that cannot be read hides every leftover`() {
        audio("aud"); audio("other")
        listOf("aud" to "aud", "restore-zz" to "aud", "lost" to "aud").forEach { (id, rec) ->
            assertEquals("a lost note with id $id", emptyList<String>(), runBlocking { NoteDeletion.leftovers(withUnreadable(id to rec), recordings, null) })
        }
        assertEquals(setOf("aud", "other"), runBlocking { NoteDeletion.leftovers(repo, recordings, null) }.toSet())
    }

    @Test fun `no leftovers are listed while a take runs or when history saving is off`() {
        audio("orphan")
        assertEquals(emptyList<String>(), runBlocking { NoteDeletion.leftovers(repo, recordings, StudioState(phase = StudioPhase.PROCESSING)) })
        assertEquals(listOf("orphan"), runBlocking { NoteDeletion.leftovers(repo, recordings, StudioState(phase = StudioPhase.READY)) })
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        assertEquals(emptyList<String>(), runBlocking { NoteDeletion.leftovers(app, null, repo) })
    }

    @Test fun `deleting leftovers removes only the listed leftover folders`() {
        take("linked"); audio("o1"); audio("o2"); audio("pending", status = "saved")
        assertEquals(1, runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("o1", "linked", "pending"), null) }.deleted)
        assertFalse(recordings.exists("o1"))
        assertTrue("not asked for", recordings.exists("o2"))
        assertTrue("a note names it", recordings.exists("linked")); assertTrue(noteExists("linked")); assertTrue(meetingExists("linked"))
        assertTrue("never transcribed", recordings.exists("pending"))
    }

    @Test fun `deleting leftovers re-checks and never removes audio a note names by now`() {
        audio("late")
        val stale = runBlocking { NoteDeletion.leftovers(repo, recordings, null) }
        runBlocking { repo.save(TranscriptEntry(id = "late", text = "saved after the list was read", recordingId = "late"), repo.policy()) }
        assertEquals(0, runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, stale, null) }.deleted)
        assertTrue(recordings.exists("late"))
    }

    @Test fun `deleting leftovers is refused while a take runs`() {
        audio("o1")
        assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("o1"), StudioState(phase = StudioPhase.RECORDING)) }.refusal)
        assertTrue(recordings.exists("o1"))
    }

    @Test fun `keep hides the row until a new leftover appears`() {
        val kept = setOf("o1", "o2")
        assertFalse(NoteDeletion.showLeftovers(listOf("o1", "o2"), kept))
        assertTrue(NoteDeletion.showLeftovers(listOf("o1", "o2", "o3"), kept))
        assertFalse(NoteDeletion.showLeftovers(emptyList(), kept))
        NoteDeletion.keep(app, listOf("o1")); assertEquals(setOf("o1"), NoteDeletion.kept(app))
        NoteDeletion.keep(app, listOf("o2")); assertEquals("keep replaces the set", setOf("o2"), NoteDeletion.kept(app))
    }

    @Test fun `only recordings made before the cutoff are leftovers, on both sides`() {
        audio("old"); audio("new")
        recordings.modify("old") { it.copy(createdAt = 1_000) }
        recordings.modify("new") { it.copy(createdAt = 2_000) }
        assertEquals(listOf("old"), runBlocking { NoteDeletion.leftovers(repo, recordings, null, 2_000) })
        assertEquals("a recording made exactly at the cutoff is newer", emptyList<String>(), runBlocking { NoteDeletion.leftovers(repo, recordings, null, 1_000) })
        assertEquals(setOf("old", "new"), runBlocking { NoteDeletion.leftovers(repo, recordings, null, 2_001) }.toSet())
        // Deleting re-applies the cutoff, so a newer id passed in is never removed.
        assertEquals(1, runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("old", "new"), null, 2_000) }.deleted)
        assertFalse(recordings.exists("old")); assertTrue(recordings.exists("new"))
    }

    private fun inject(block: () -> Unit) {
        // The same folder and cipher under the process wide name, installed under the store's own lock so the startup thread cannot overwrite it.
        VoiceRecordingStore.createForTest(recordings.root, cipher)
        try { block() } finally { VoiceRecordingStore.resetForTest() }
    }
    private fun stamp(cutoff: Long, newest: Long) = app.appPrefs().edit().putLong(NoteDeletion.CUTOFF_PREF, cutoff).putLong(NoteDeletion.NEWEST_PREF, newest).commit()
    private fun recordingAt(id: String, at: Long) { audio(id); recordings.modify(id) { it.copy(createdAt = at) } }

    @Test fun `the cutoff is stamped once and never moves, and without both stamps nothing is offered`() {
        assertEquals(Long.MIN_VALUE, NoteDeletion.cutoff(app)); assertEquals(Long.MIN_VALUE, NoteDeletion.eligibleBefore(app))
        NoteDeletion.stampCutoff(app, now = 5_000)
        assertEquals(5_000L, NoteDeletion.cutoff(app))
        NoteDeletion.stampCutoff(app, now = 9_000)
        assertEquals("a later start must not move it", 5_000L, NoteDeletion.cutoff(app))
        assertEquals("without the newest stamp nothing is eligible", Long.MIN_VALUE, NoteDeletion.eligibleBefore(app))
        recordingAt("old", 1)
        NoteDeletion.stampNewest(app, recordings)
        assertEquals(1L, app.appPrefs().getLong(NoteDeletion.NEWEST_PREF, -1))
        recordingAt("later", 2)
        NoteDeletion.stampNewest(app, recordings)
        assertEquals("the newest stamp is set once too", 1L, app.appPrefs().getLong(NoteDeletion.NEWEST_PREF, -1))
        assertEquals(2L, NoteDeletion.eligibleBefore(app))
    }

    @Test fun `eligible means before the smaller of the cutoff and one past the newest recording at stamp time`() {
        recordingAt("old", 100); recordingAt("clockAhead", 6_000)
        // The clock was set far forward at stamp time: the cutoff alone would admit 6000, the newest guard does not.
        stamp(cutoff = 10_000, newest = 100)
        assertEquals(101L, NoteDeletion.eligibleBefore(app))
        inject { assertEquals(listOf("old"), runBlocking { NoteDeletion.leftovers(app, null, repo) }) }
        // The clock was set back: the cutoff is the smaller one.
        stamp(cutoff = 50, newest = 100)
        assertEquals(50L, NoteDeletion.eligibleBefore(app))
        inject { assertEquals(emptyList<String>(), runBlocking { NoteDeletion.leftovers(app, null, repo) }) }
    }

    @Test fun `the newest stamp ignores takes in flight, takes after the cutoff and unreadable manifests`() {
        recordingAt("old", 100)
        recordingAt("recording", 900); recordings.modify("recording") { it.copy(status = "recording") }
        recordingAt("busy", 950); recordings.modify("busy") { it.copy(status = "transcribing") }
        recordingAt("after", 2_000)
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        VoiceRecordingStore(root, AesHistoryCipher { otherKey }).create("lost", 48000)
        NoteDeletion.stampCutoff(app, now = 1_000)
        NoteDeletion.stampNewest(app, recordings)
        assertEquals(100L, app.appPrefs().getLong(NoteDeletion.NEWEST_PREF, -1))
    }

    @Test fun `the newest scan does not hold the store lock between manifests, so a take can start`() {
        recordingAt("a", 1); recordingAt("b", 2); recordingAt("c", 3)
        NoteDeletion.stampCutoff(app, now = 1_000)
        var started = 0
        NoteDeletion.stampNewest(app, recordings) { _ ->
            assertFalse("the scan holds the store lock", Thread.holdsLock(recordings))
            // A take starting now must get the lock at once, while the scan is still running.
            val t = Thread { recordings.create("new-${started++}", 48000) }
            t.start(); t.join(5_000)
            assertFalse("create() was blocked by the scan", t.isAlive)
        }
        assertEquals(3, started)
        assertEquals(3L, app.appPrefs().getLong(NoteDeletion.NEWEST_PREF, -1))
    }

    @Test fun `with no recordings at stamp time nothing is ever eligible`() {
        NoteDeletion.stampCutoff(app, now = 10_000); NoteDeletion.stampNewest(app, recordings)
        assertEquals(0L, app.appPrefs().getLong(NoteDeletion.NEWEST_PREF, -1))
        recordingAt("after", 5)
        inject { assertEquals(emptyList<String>(), runBlocking { NoteDeletion.leftovers(app, null, repo) }) }
    }

    @Test fun `the context wrapper passes the cutoff, so only the older recording is deleted`() {
        recordingAt("old", 100); recordingAt("new", 900)
        stamp(cutoff = 500, newest = 900)
        inject {
            val result = runBlocking { NoteDeletion.deleteLeftovers(app, listOf("old", "new"), null, repo) }
            assertEquals(1, result.deleted); assertNull(result.refusal)
        }
        assertFalse(recordings.exists("old")); assertTrue(recordings.exists("new"))
    }

    @Test fun `the context wrapper keeps a recording that has a meeting row`() {
        recordingAt("meet", 100); recordingAt("plain", 100)
        stamp(cutoff = 500, newest = 100)
        meetings.putMeeting(MeetingRecord("meet", MeetingStatus.READY, updatedAt = 5), 3)
        val meetingField = MeetingRuntime::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val before = meetingField.get(MeetingRuntime)
        meetingField.set(MeetingRuntime, meetings)
        try { inject {
            assertEquals(listOf("plain"), runBlocking { NoteDeletion.leftovers(app, null, repo) })
            assertEquals(1, runBlocking { NoteDeletion.deleteLeftovers(app, listOf("meet", "plain"), null, repo) }.deleted)
        } } finally { meetingField.set(MeetingRuntime, before) }
        assertTrue(recordings.exists("meet")); assertFalse(recordings.exists("plain"))
    }

    @Test fun `the context wrapper deletes nothing while history saving is off`() {
        recordingAt("old", 100); stamp(cutoff = 500, newest = 100)
        app.appPrefs().edit().putBoolean("save_history", false).commit()
        inject { assertEquals(0, runBlocking { NoteDeletion.deleteLeftovers(app, listOf("old"), null, repo) }.deleted) }
        assertTrue(recordings.exists("old"))
    }

    @Test fun `a recording that has a meeting row is not a leftover`() {
        audio("meet"); audio("plain")
        meetings.putMeeting(MeetingRecord("meet", MeetingStatus.READY, updatedAt = 5), 0)
        assertEquals(listOf("plain"), runBlocking { NoteDeletion.leftovers(repo, recordings, null, Long.MAX_VALUE, meetings::hasMeetingRow) })
        val result = runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("meet", "plain"), null, Long.MAX_VALUE, hasMeeting = meetings::hasMeetingRow) }
        assertEquals(1, result.deleted); assertTrue(recordings.exists("meet")); assertFalse(recordings.exists("plain"))
        // A meeting row from another history epoch still counts.
        meetings.putMeeting(MeetingRecord("old-epoch", MeetingStatus.READY, updatedAt = 5), 7)
        assertTrue(meetings.hasMeetingRow("old-epoch"))
    }

    @Test fun `deleting leftovers is refused while a speaker pass runs`() {
        audio("o1")
        val result = runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("o1"), null, pass = PassUi(running = true, noteId = "any")) }
        assertEquals(DeleteRefusal.Busy, result.refusal); assertEquals(0, result.deleted)
        assertTrue(recordings.exists("o1"))
    }

    @Test fun `the cutoff and keep preferences are never written into a backup`() {
        NoteDeletion.stampCutoff(app, now = 5_000); NoteDeletion.keep(app, listOf("x"))
        val json = BackupArchive.settings(app.appPrefs()).toString()
        assertFalse(json.contains(NoteDeletion.CUTOFF_PREF)); assertFalse(json.contains(NoteDeletion.KEPT_PREF))
    }

    @Test fun `a refused server delete keeps the charging reminder`() {
        take("s", synced = true)
        val forgotten = mutableListOf<String>()
        val refusal = delete("s", alsoServer = true, enqueue = { throw NotPairedException("pair first") }, forget = { forgotten += it })
        assertEquals(DeleteRefusal.ServerNotPaired, refusal)
        assertTrue(forgotten.isEmpty())
    }

    @Test fun `delete all checks the studio and wipes while holding the store lock`() {
        take("a")
        var heldAtCheck = false
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { heldAtCheck = Thread.holdsLock(recordings); null } })
        assertTrue("the studio was read outside the lock create() takes", heldAtCheck)
    }

    @Test fun `the server box is offered by what the manifest and the pairing say`() {
        val base = VoiceRecording("x", 1, 48000)
        val here = "http://s/v1"
        assertFalse(NoteDeletion.offerServer(null, here, true))
        assertTrue(NoteDeletion.offerServer(base.copy(serverUrl = here), here, false))
        assertTrue("with none paired it shows so the pair first message can", NoteDeletion.offerServer(base.copy(serverUrl = here), null, true))
        assertFalse("a different server is paired", NoteDeletion.offerServer(base.copy(serverUrl = "http://other/v1"), here, true))
        assertTrue("first upload may be under way", NoteDeletion.offerServer(base, here, true))
        assertFalse(NoteDeletion.offerServer(base, here, false))
        assertFalse(NoteDeletion.offerServer(base, null, true))
    }

    @Test fun `a running pass for this note refuses the delete, one for another note does not`() {
        take("p")
        assertEquals(DeleteRefusal.Busy, delete("p", pass = PassUi(noteId = "p", running = true)))
        assertTrue(noteExists("p")); assertTrue(meetingExists("p")); assertTrue(recordings.exists("p"))
        assertNull(delete("p", pass = PassUi(noteId = "other", running = true)))
        take("q")
        assertNull(delete("q", pass = PassUi(noteId = "q", running = false)))
    }

    @Test fun `delete all is refused while any pass runs`() {
        take("a")
        assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings, { PassUi(noteId = "z", running = true) }, {}) { null } })
        assertTrue(noteExists("a")); assertTrue(recordings.exists("a"))
    }

    @Test fun `deleting cancels the note's charging reminder and delete all cancels every one`() {
        take("a"); take("b"); take("c")
        val forgotten = mutableListOf<String>()
        assertNull(delete("a", forget = { forgotten += it }))
        assertEquals(listOf("a"), forgotten)
        forgotten.clear()
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings, { PassUi() }, { forgotten += it }) { null } })
        assertEquals(setOf("b", "c"), forgotten.toSet())
    }

    @Test fun `the reminder pending open is cleared only for the deleted note`() {
        val prefs = app.appPrefs()
        prefs.edit().putString(MeetingPassWorker.PENDING_PREF, "m1").commit()
        NoteDeletion.forgetPassReminder(app, "other")
        assertEquals("m1", prefs.getString(MeetingPassWorker.PENDING_PREF, null))
        NoteDeletion.forgetPassReminder(app, "m1")
        assertNull(prefs.getString(MeetingPassWorker.PENDING_PREF, null))
    }

    // A take with audio and no note is a row of the Notes list; its delete is the same rule without a note.
    private fun orphan(id: String, status: String = "saved", synced: Boolean = false) {
        recordings.create(id, 48000); recordings.append(id, ByteArray(9600))
        recordings.modify(id) { it.copy(status = status, serverUrl = if (synced) "http://server.test:8000/v1" else "", syncedChunks = if (synced) 1 else 0) }
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.RECORDED, updatedAt = 5), 0)
    }
    private fun deleteTake(
        id: String, alsoServer: Boolean = false, studio: StudioState? = null, enqueue: (VoiceRecording) -> Unit = {}, pass: PassUi = PassUi(),
        forget: (String) -> Unit = {},
    ) = runBlocking { NoteDeletion.deleteTake(repo, recordings, meetings, id, alsoServer, studio, enqueue, pass, forget) }

    @Test fun `deleting a take without a note removes its audio and meeting record and leaves the others`() {
        orphan("o1"); take("a")
        assertNull(deleteTake("o1"))
        assertFalse(recordings.exists("o1")); assertFalse(meetingExists("o1"))
        assertTrue(recordings.exists("a")); assertTrue(noteExists("a"))
    }

    @Test fun `a take without a note queues the server copy only when asked`() {
        val queued = mutableListOf<String>()
        orphan("s1", synced = true)
        assertNull(deleteTake("s1", alsoServer = false, enqueue = { queued += it.id }))
        assertTrue(queued.isEmpty())
        orphan("s2", synced = true)
        assertNull(deleteTake("s2", alsoServer = true, enqueue = { queued += it.id }))
        assertEquals(listOf("s2"), queued)
    }

    @Test fun `a take without a note that is recording or has no paired server deletes nothing`() {
        orphan("r1", status = "recording")
        assertEquals(DeleteRefusal.Busy, deleteTake("r1", studio = StudioState(phase = StudioPhase.RECORDING, sessionId = "r1")))
        assertTrue(recordings.exists("r1"))
        orphan("p1", synced = true)
        assertEquals(DeleteRefusal.ServerNotPaired, deleteTake("p1", alsoServer = true, enqueue = { throw NotPairedException("x") }))
        assertTrue(recordings.exists("p1")); assertTrue(meetingExists("p1"))
    }

    @Test fun `a malformed id deletes nothing`() {
        orphan("good")
        assertNull(deleteTake("../good"))
        assertTrue(recordings.exists("good"))
    }

    @Test fun `a take without a note refuses when a note now names its audio, or one that cannot be read might`() {
        orphan("u1")
        runBlocking { repo.save(TranscriptEntry(id = "late", text = "words", recordingId = "u1"), repo.policy()) }
        assertEquals(DeleteRefusal.InUse, deleteTake("u1"))
        assertTrue(recordings.exists("u1")); assertTrue(meetingExists("u1")); assertTrue(noteExists("late"))
        // A note the key cannot open might name it too.
        val otherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val db = "nd-${UUID.randomUUID()}.db"
        val stranger = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { otherKey }))
        val mine = TranscriptRepository(app, TranscriptStore(TranscriptDatabase(app, db), AesHistoryCipher { key }))
        orphan("u2")
        runBlocking { stranger.save(TranscriptEntry(id = "u2", text = "x", recordingId = "u2"), stranger.policy()) }
        assertEquals(DeleteRefusal.InUse, runBlocking { NoteDeletion.deleteTake(mine, recordings, meetings, "u2", false, null, {}) })
        assertTrue(recordings.exists("u2"))
        // A lost row of an unrelated note (its id says it cannot name this audio) does not keep it.
        orphan("u3")
        runBlocking { stranger.save(TranscriptEntry(id = "other", text = "x", recordingId = "elsewhere"), stranger.policy()) }
        assertNull(runBlocking { NoteDeletion.deleteTake(mine, recordings, meetings, "u3", false, null, {}) })
    }

    @Test fun `a take without a note refuses during a speaker pass and cancels its reminder otherwise`() {
        orphan("pp")
        assertEquals(DeleteRefusal.Busy, deleteTake("pp", pass = PassUi(running = true, noteId = "pp")))
        assertTrue(recordings.exists("pp"))
        val forgotten = mutableListOf<String>()
        assertNull(deleteTake("pp", forget = { forgotten += it }))
        assertEquals(listOf("pp"), forgotten)
    }

    // A job other than a take (a share import, a speaker pass) keeps its recording from every delete path.
    @Test fun `a recording in use by a live share import cannot be deleted`() {
        take("n", recordingId = "a")
        LiveWork.register("a", LiveKind.SHARE_IMPORT)
        try {
            assertEquals(DeleteRefusal.Busy, delete("n"))
            assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteTake(repo, recordings, meetings, "a", false, null, {}) })
            assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings) { null } })
            assertTrue(recordings.exists("a")); assertTrue(noteExists("n"))
        } finally { LiveWork.unregister("a") }
        assertNull(delete("n"))
        assertFalse(recordings.exists("a"))
    }

    @Test fun `a live share import is not swept up by delete leftovers`() {
        recordings.create("lo", 48000); recordings.append("lo", ByteArray(9600)); recordings.modify("lo") { it.copy(status = "complete", createdAt = 1) }
        val before = runBlocking { NoteDeletion.leftovers(repo, recordings, null, 100) }
        assertEquals(listOf("lo"), before)
        LiveWork.register("lo", LiveKind.SHARE_IMPORT)
        try {
            val result = runBlocking { NoteDeletion.deleteLeftovers(repo, recordings, listOf("lo"), null, 100) }
            assertEquals(0, result.deleted); assertTrue(recordings.exists("lo"))
        } finally { LiveWork.unregister("lo") }
    }

    @Test fun `a take in the live record keeps the studio rules for delete`() {
        take("t")
        LiveWork.register("t", LiveKind.TAKE)
        try { assertNull(delete("t")) } finally { LiveWork.unregister("t") }
        assertFalse(recordings.exists("t"))
    }

    // ---- the origin of a shared recording goes only with a permanent delete ----

    @Test fun `deleting a note or a take, or all history, forgets the origin of the audio it deletes, and a refused delete keeps it`() {
        val forgotten = mutableListOf<String>(); var all = 0
        take("n1"); take("n2")
        // A busy delete deletes nothing and forgets nothing.
        assertEquals(DeleteRefusal.Busy, runBlocking { NoteDeletion.delete(repo, recordings, meetings, "n1", false, null, {}, live = { true }, forgetOrigin = { forgotten += it }) })
        assertTrue(forgotten.isEmpty())
        assertNull(runBlocking { NoteDeletion.delete(repo, recordings, meetings, "n1", false, null, {}, forgetOrigin = { forgotten += it }) })
        assertEquals(listOf("n1"), forgotten)
        // A take without a note.
        recordings.create("t9", 48000); recordings.append("t9", ByteArray(9600)); recordings.modify("t9") { it.copy(status = "complete") }
        assertNull(runBlocking { NoteDeletion.deleteTake(repo, recordings, meetings, "t9", false, null, {}, forgetOrigin = { forgotten += it }) })
        assertEquals(listOf("n1", "t9"), forgotten)
        // A note that names the audio keeps it, and so keeps the origin.
        assertEquals(DeleteRefusal.InUse, runBlocking { NoteDeletion.deleteTake(repo, recordings, meetings, "n2", false, null, {}, forgetOrigin = { forgotten += it }) })
        assertEquals(listOf("n1", "t9"), forgotten)
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings, studio = { null }, forgetOrigins = { all += it.size }) })
        assertEquals("both unsynced takes were forgettable", true, all >= 0)
    }

    @Test fun `an origin goes only when no copy can come back from the server`() {
        val forgotten = mutableListOf<String>()
        fun del(id: String, alsoServer: Boolean) = runBlocking { NoteDeletion.delete(repo, recordings, meetings, id, alsoServer, null, {}, forgetOrigin = { forgotten += it }) }
        take("local-only"); take("synced", synced = true); take("synced-both", synced = true); take("started", firstUpload = true)
        assertNull(del("local-only", false)); assertEquals(listOf("local-only"), forgotten)
        // A phone only delete of a recording that was synced leaves a server copy a restore can bring back: its origin stays.
        assertNull(del("synced", false)); assertEquals(listOf("local-only"), forgotten)
        assertNull(del("started", false)); assertEquals("a first upload under way counts as synced", listOf("local-only"), forgotten)
        assertNull(del("synced-both", true)); assertEquals(listOf("local-only", "synced-both"), forgotten)
    }

    @Test fun `after a phone only delete of a synced shared recording a restore with no note is still shared`() {
        val dir = File(app.noBackupFilesDir, "nd-origin-${UUID.randomUUID()}"); dir.mkdirs()
        val list = ShareJobs(File(dir, "share-jobs.json"))
        take("shared-1", synced = true)
        assertTrue(list.add(ShareJob("shared-1", ShareDestination.NO_CLOUD, "en", 1))); list.remove("shared-1")
        assertNull(runBlocking { NoteDeletion.delete(repo, recordings, meetings, "shared-1", false, null, {}, forgetOrigin = { list.forgetOrigin(it) }) })
        // The server brings the recording back with no note and no job: the origin still says whose voice it is.
        assertEquals(TranscriptSource.SHARED_LOCAL, list.sourceFor("shared-1"))
        assertEquals(TranscriptSource.SHARED_LOCAL, SharedSources.of(repo, app, "shared-1", "shared-1").let { if (it == "studio") list.sourceFor("shared-1") else it })
    }

    @Test fun `Delete all history forgets the origin of recordings that were never synced and keeps the rest`() {
        val forgotten = mutableSetOf<String>()
        take("a-local"); take("b-synced", synced = true)
        assertNull(runBlocking { NoteDeletion.deleteAll(repo, recordings, meetings, studio = { null }, forgetOrigins = { forgotten += it }) })
        assertEquals(setOf("a-local"), forgotten)
    }

    private fun postStale(id: String) {
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        meetings.putMeeting(MeetingRecord(id, MeetingStatus.RECORDED, updatedAt = 1), 0)
        val n = android.app.Notification.Builder(app, "x").setSmallIcon(R.drawable.ic_mic).build()
        // What MeetingChargingNotice.post leaves behind: the one slot and the setting that names its meeting.
        app.appPrefs().edit().putString(MeetingPassWorker.PENDING_PREF, id).commit()
        manager.notify(MeetingPassWorker.NOTIFICATION_ID, n)
        manager.notify(id, MeetingPassService.RESULT_ID, n)
        manager.notify(id, StaleNotices.RECORDING_RESULT, n)
    }
    private fun shown(tag: String?, id: Int) = org.robolectric.Shadows.shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).getNotification(tag, id) != null

    @Test fun `deleting a note takes down the notifications that name it and no other`() {
        take("a"); take("b")
        app.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(android.app.NotificationChannel("x", "x", android.app.NotificationManager.IMPORTANCE_LOW))
        postStale("b"); postStale("a")  // the Charging notice has one slot: "a" is the meeting it names now
        assertTrue(shown("a", MeetingPassService.RESULT_ID) && shown("a", StaleNotices.RECORDING_RESULT))
        assertNull(delete("a", forget = { NoteDeletion.forgetPassReminder(app, it) }))
        assertFalse(shown("a", MeetingPassService.RESULT_ID)); assertFalse(shown("a", StaleNotices.RECORDING_RESULT))
        assertFalse("the Charging notice named this note", shown(null, MeetingPassWorker.NOTIFICATION_ID))
        assertTrue("another note keeps its notices", shown("b", MeetingPassService.RESULT_ID) && shown("b", StaleNotices.RECORDING_RESULT))
    }

    @Test fun `a Charging notice that names another meeting stays when this note is deleted`() {
        take("a"); take("b")
        app.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(android.app.NotificationChannel("x", "x", android.app.NotificationManager.IMPORTANCE_LOW))
        postStale("b")
        assertNull(delete("a", forget = { NoteDeletion.forgetPassReminder(app, it) }))
        assertTrue(shown(null, MeetingPassWorker.NOTIFICATION_ID))
    }

    @Test fun `delete all takes down every one of them`() {
        take("a"); take("b")
        app.getSystemService(android.app.NotificationManager::class.java).createNotificationChannel(android.app.NotificationChannel("x", "x", android.app.NotificationManager.IMPORTANCE_LOW))
        postStale("a"); postStale("b")
        StaleNotices.forgetAll(app)
        for (id in listOf("a", "b")) { assertFalse(shown(id, MeetingPassService.RESULT_ID)); assertFalse(shown(id, StaleNotices.RECORDING_RESULT)) }
        assertFalse(shown(null, MeetingPassWorker.NOTIFICATION_ID))
    }
}
