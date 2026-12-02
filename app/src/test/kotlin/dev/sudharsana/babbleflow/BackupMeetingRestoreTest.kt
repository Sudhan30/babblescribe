package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** A restore never makes a second note for a meeting: the backup's text joins the local meeting note as an older version. The file is untrusted input. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupMeetingRestoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private class Phone(val repo: TranscriptRepository, val db: NoteVersionDatabase, val versions: NoteVersions) {
        fun rows() = android.database.DatabaseUtils.queryNumEntries(db.readableDatabase, "versions").toInt()
    }
    private fun phone(): Phone {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(); val cipher = AesHistoryCipher { key }
        val db = NoteVersionDatabase(app, "bm-${UUID.randomUUID()}.db")
        val notes = TranscriptStore(TranscriptDatabase(app, "bmn-${UUID.randomUUID()}.db"), cipher)
        val versions = NoteVersions(db, cipher)
        return Phone(TranscriptRepository(app, notes, null, versions), db, versions)
    }
    @Before fun reset() { app.appPrefs().edit().clear().commit() }

    private val labelled = "Speaker A · 00:00:00\nhello all"
    private val plain = "hello all"
    private fun meeting(text: String, id: String = "m1", recordingId: String? = id, source: String = "meeting") =
        TranscriptEntry(id = id, createdAt = 1_700_000_000_000, text = text, original = text, source = source, recordingId = recordingId, provider = "Groq", model = "whisper-large-v3")
    private fun restore(p: Phone, vararg backup: TranscriptEntry) = runBlocking { p.repo.importBackup(backup.toList(), emptyMap()) }

    @Test fun `a pre speaker labels backup over a labelled meeting makes one note and one older version`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        val result = restore(p, meeting(plain))
        assertEquals(BackupImportResult(0, 1, 0), result)
        assertEquals("no restore copy", listOf("m1"), p.repo.entries().map { it.id })
        assertEquals("the current text stays current", labelled, p.repo.entry("m1")!!.text)
        val versions = p.repo.versionsOf("m1")
        assertEquals("this phone's own text is kept first, then the backup text", listOf(labelled, plain), versions.map { it.text })
        assertTrue(versions[0].baseline); assertEquals(VersionKind.TRANSCRIPTION, versions[0].kind)
    }

    @Test fun `restoring the same file twice adds no second version`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        restore(p, meeting(plain)); val rows = p.rows()
        restore(p, meeting(plain))
        assertEquals(2, p.repo.versionsOf("m1").size); assertEquals(rows, p.rows()); assertEquals(1, p.repo.entries().size)
    }

    @Test fun `a text the note already has as a version adds nothing`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(plain), p.repo.policy())); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        val before = p.repo.versionsOf("m1").map { it.id }
        restore(p, meeting(plain))
        assertEquals(before, p.repo.versionsOf("m1").map { it.id }); assertEquals(labelled, p.repo.entry("m1")!!.text)
    }

    @Test fun `an ordinary note that differs still gets a restore copy and no version`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting("mine", source = "studio", recordingId = "r1"), p.repo.policy()))
        val result = restore(p, meeting("theirs", source = "studio", recordingId = "r1"))
        assertEquals(BackupImportResult(1, 0, 1), result)
        assertEquals(2, p.repo.entries().size); assertTrue(p.repo.entries().any { it.id.startsWith("restore-") }); assertEquals(0, p.repo.versionsOf("m1").size)
    }

    @Test fun `a backup that calls an ordinary local note a meeting cannot add versions to it`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting("mine", source = "studio", recordingId = "m1"), p.repo.policy()))
        assertEquals(BackupImportResult(1, 0, 1), restore(p, meeting("crafted")))
        assertEquals(0, p.repo.versionsOf("m1").size); assertEquals("mine", p.repo.entry("m1")!!.text)
    }

    @Test fun `a meeting for other audio is not merged`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        assertEquals(BackupImportResult(1, 0, 1), restore(p, meeting(plain, recordingId = "other")))
        assertEquals(0, p.repo.versionsOf("m1").size)
    }

    @Test fun `a note at the version cap keeps every version and gains none`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting("v0"), p.repo.policy()))
        for (i in 1..NoteVersions.MAX_PER_NOTE + 3) assertTrue(p.repo.save(meeting("v$i"), p.repo.policy()))
        val before = p.repo.versionsOf("m1").map { it.id }; val current = p.repo.entry("m1")!!
        assertEquals(NoteVersions.MAX_PER_NOTE, before.size)
        restore(p, meeting(plain))
        assertEquals(before, p.repo.versionsOf("m1").map { it.id }); assertEquals(current, p.repo.entry("m1"))
    }

    @Test fun `a restore adds at most one version for the note and never changes its title, pin or active pointer`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy())); p.repo.pin("m1", true)
        val before = p.repo.entry("m1")!!
        restore(p, meeting(plain).copy(title = "Crafted", pinned = false))
        val after = p.repo.entry("m1")!!
        assertEquals(before.copy(), after); assertEquals(2, p.repo.versionsOf("m1").size)
    }

    @Test fun `text past the backup limit is rejected and nothing changes`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        assertThrows(Exception::class.java) { restore(p, meeting("x".repeat(100_001))) }
        assertEquals(0, p.repo.versionsOf("m1").size); assertEquals(1, p.repo.entries().size)
    }

    @Test fun `a speaker labelled meeting note survives a backup round trip and restores`() = runBlocking<Unit> {
        val source = phone(); assertTrue(source.repo.save(meeting(labelled).copy(speechMode = "meeting_speakers"), source.repo.policy()))
        val (notes, versions) = source.repo.backupData(true)
        val key = BackupRecoveryKey.generate()
        val back = BackupArchive.decrypt(BackupArchive.encrypt(BackupSnapshot(5, notes, versions = versions), key), key)
        val dest = phone()
        assertEquals(BackupImportResult(1, 0, 0), dest.repo.importBackup(back.entries, back.versions))
        assertEquals("meeting_speakers", dest.repo.entry("m1")!!.speechMode)
    }

    private fun backupVersion(id: String, text: String, kind: String = VersionKind.TRANSCRIPTION, at: Long = 0L) =
        NoteVersion(id, "m1", kind, raw = text, text = text, createdAt = at, speech = VersionSpeech(provider = "Crafted", model = "evil"))

    @Test fun `the versions a file carries for a merged meeting are not added, only its text`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        val carried = (1..6).map { backupVersion("00000000-0000-4000-8000-00000000000$it", "carried $it", at = 0L) }
        val result = runBlocking { p.repo.importBackup(listOf(meeting(plain)), mapOf("m1" to carried)) }
        assertEquals(0, result.meetingTextsNotAdded)
        val texts = p.repo.versionsOf("m1").map { it.text }
        assertEquals(listOf(labelled, plain), texts)
        assertTrue("nothing from the file's version list", texts.none { it.startsWith("carried") })
    }

    @Test fun `this phone's real text survives later edits after a merge, and the file's labels are not used`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        restore(p, meeting(plain).copy(provider = "Crafted", model = "evil"))
        val merged = p.repo.versionsOf("m1")
        assertTrue(merged.all { it.speech?.provider != "Crafted" && it.speech?.model != "evil" })
        assertTrue("the backup text is stamped now, not backdated", merged.last { it.text == plain }.createdAt >= merged.first { it.text == labelled }.createdAt)
        for (i in 1..NoteVersions.MAX_PER_NOTE + 4) assertTrue(p.repo.save(meeting("edit $i"), p.repo.policy(), VersionKind.EDIT))
        assertTrue("the phone's own text is still a version", p.repo.versionsOf("m1").any { it.text == labelled })
    }

    @Test fun `no room is said in the result and writes nothing`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting("v0"), p.repo.policy()))
        for (i in 1..NoteVersions.MAX_PER_NOTE + 2) assertTrue(p.repo.save(meeting("v$i"), p.repo.policy()))
        val result = restore(p, meeting(plain))
        assertEquals(1, result.meetingTextsNotAdded)
    }

    @Test fun `rows that cannot be read still count against the room`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        val epoch = p.repo.policy().epoch
        repeat(9) { n ->
            p.db.writableDatabase.insert("versions", null, android.content.ContentValues().apply {
                put("note_id", "m1"); put("id", "00000000-0000-4000-8000-00000000009$n"); put("epoch", epoch); put("created_at", 1L); put("payload", ByteArray(40))
            })
        }
        val rows = p.rows()
        assertEquals(1, restore(p, meeting(plain)).meetingTextsNotAdded)
        assertEquals("nothing was evicted or added", rows, p.rows())
    }

    @Test fun `a version store that cannot be read is reported, not hidden`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        p.db.writableDatabase.execSQL("ALTER TABLE versions RENAME TO versions_gone")
        val result = restore(p, meeting(plain))
        assertEquals(1, result.meetingTextsNotAdded); assertEquals(labelled, p.repo.entry("m1")!!.text); assertEquals(1, p.repo.entries().size)
    }

    @Test fun `a recording id outside the contract is refused`() {
        for (bad in listOf("x y", "a/b", "q".repeat(129), "")) assertThrows(Exception::class.java) {
            BackupArchive.validate(BackupSnapshot(5, listOf(meeting(plain, recordingId = bad))))
        }
        BackupArchive.validate(BackupSnapshot(5, listOf(meeting(plain, recordingId = "ok-1.2_3:4"))))
    }

    private val pinned = 1_800_000_000_000L
    private fun seedVersion(p: Phone, id: String, text: String, kind: String, at: Long) =
        p.versions.put(NoteVersion(id, "m1", kind, raw = text, text = text, createdAt = at), p.repo.policy().epoch.let { it }, setOf(id))

    @Test fun `with the clock pinned the backup text is stamped after the baseline, never tied`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        seedVersion(p, "00000000-0000-4000-8000-000000000001", "other", VersionKind.TRANSCRIPTION, 5)   // versions exist, none holds this phone's text
        p.repo.nowMs = { pinned }
        restore(p, meeting(plain))
        val list = p.repo.versionsOf("m1")
        val baseline = list.single { it.text == labelled }; val backup = list.single { it.text == plain }
        assertEquals(pinned, baseline.createdAt); assertTrue(backup.createdAt > baseline.createdAt)
        assertEquals("the user's own first recognition stays the oldest transcription", "other", list.first { it.kind == VersionKind.TRANSCRIPTION }.text)
    }

    @Test fun `when no version is a transcription the backup text still sorts after every row`() = runBlocking<Unit> {
        val p = phone(); assertTrue(p.repo.save(meeting(labelled), p.repo.policy()))
        seedVersion(p, "00000000-0000-4000-8000-000000000002", labelled, VersionKind.EDIT, pinned)   // holds this phone's text, stamped at the pinned time
        p.repo.nowMs = { pinned }
        restore(p, meeting(plain))
        val list = p.repo.versionsOf("m1")
        val backup = list.single { it.text == plain }
        assertTrue(list.filter { it !== backup }.all { it.createdAt < backup.createdAt }); assertEquals(VersionKind.EDIT, backup.kind)
    }
}
