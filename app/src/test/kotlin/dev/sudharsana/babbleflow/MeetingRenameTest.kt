package dev.sudharsana.babbleflow

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import javax.crypto.KeyGenerator

/** Renaming a meeting speaker: the stored names, the note text that follows them, and what backup and restore do with that text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeetingRenameTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesHistoryCipher { key }
    private val meetingDb = "ren-${UUID.randomUUID()}.db"
    private lateinit var repo: TranscriptRepository
    private lateinit var meetings: MeetingStore
    private val segments = listOf(
        SpeakerSegment("A", 0, 5_000, "Hello all."), SpeakerSegment("B", 6_000, 9_000, "Hi there."), SpeakerSegment("A", 10_000, 12_000, "Shall we start?"),
    )

    @Before fun setup() {
        app.appPrefs().edit().clear().commit()
        repo = newRepo(); meetings = MeetingStore(MeetingDatabase(app, meetingDb), cipher)
    }

    private fun newRepo(): TranscriptRepository {
        val notes = TranscriptStore(TranscriptDatabase(app, "ren-n-${UUID.randomUUID()}.db"), cipher)
        return TranscriptRepository(app, notes, null, NoteVersions(NoteVersionDatabase(app, "ren-v-${UUID.randomUUID()}.db"), cipher))
    }

    /** A finished meeting the way the pass saves it: the note text with default labels, a pass that belongs to the note's version, a ready record. */
    private fun seed(segs: List<SpeakerSegment> = segments, id: String = "m1"): String = runBlocking {
        val text = MeetingNoteText.build(segs)
        assertTrue(repo.save(TranscriptEntry(id = id, createdAt = 1_700_000_000_000, text = text, original = text, source = "meeting", recordingId = id, speechMode = "meeting_speakers"), repo.policy()))
        val epoch = repo.policy().epoch
        val pass = SpeakerPass("p1", 1, repo.entry(id)!!.activeVersionId, PassMode.PHONE_WORDS, speakers = listOf(SpeakerInfo("A", "s0", 7_000), SpeakerInfo("B", "s1", 3_000)), segments = segs)
        assertEquals(MeetingWrite.Saved, meetings.putPass(id, pass, epoch, emptySet()))
        assertEquals(MeetingWrite.Saved, meetings.putMeeting(MeetingRecord(id, MeetingStatus.READY, 5), epoch))
        id
    }

    private fun rename(key: String, name: String?, id: String = "m1") =
        runBlocking { MeetingRename.apply(meetings, repo, repo.policy().epoch, id, "p1", key, name, 10) }
    private fun names(id: String = "m1") = meetings.getMeeting(id, runBlocking { repo.policy() }.epoch)!!.names
    private fun noteText(id: String = "m1") = runBlocking { repo.entry(id)!!.text }

    // ---- what the dialog stores ----
    @Test fun `the typed name is trimmed, cut at 40 characters and empty means the default`() {
        assertEquals("Priya", MeetingRename.clean("  Priya \n", "Speaker A"))
        assertEquals("a".repeat(40), MeetingRename.clean("a".repeat(55), "Speaker A"))
        assertNull(MeetingRename.clean("", "Speaker A")); assertNull(MeetingRename.clean("   ", "Speaker A"))
        assertNull("invisible text is empty", MeetingRename.clean("\u3164\u2800", "Speaker A"))
        assertNull("saving the shown default unchanged keeps the localized default", MeetingRename.clean("Speaker A", "Speaker A"))
        assertEquals("a surrogate pair is never split", "a".repeat(39), MeetingRename.clean("a".repeat(39) + "😀", "Speaker A"))
        assertEquals(40, MeetingRename.capped("b".repeat(80)).length)
    }

    // ---- storage and the note text ----
    @Test fun `a rename is stored with the meeting and rewrites every turn of that speaker in the note`() {
        seed()
        assertTrue(rename("A", "Priya"))
        assertEquals(mapOf("p1" to mapOf("A" to "Priya")), names())
        assertEquals(
            "Priya · 00:00:00\nHello all.\n\nSpeaker B · 00:00:06\nHi there.\n\nPriya · 00:00:10\nShall we start?", noteText(),
        )
        val entry = runBlocking { repo.entry("m1")!! }
        val pass = meetings.getPass("m1", "p1", runBlocking { repo.policy() }.epoch)!!
        assertEquals("the pass follows the note's new version, so the view does not call the meeting edited", entry.activeVersionId, pass.versionId)
        assertFalse(MeetingViewModel.editedSince(listOf(pass), entry.activeVersionId, entry.text, meetings.getMeeting("m1", runBlocking { repo.policy() }.epoch)))
        assertTrue("the old text stays as a version", runBlocking { repo.versionsOf("m1") }.any { it.text == MeetingNoteText.build(segments) })
    }

    @Test fun `a second rename keeps the first and an empty name goes back to the default label`() {
        seed()
        assertTrue(rename("A", "Priya")); assertTrue(rename("B", "Sam"))
        assertEquals(mapOf("A" to "Priya", "B" to "Sam"), names().getValue("p1"))
        assertTrue(rename("A", null))
        assertEquals(mapOf("B" to "Sam"), names().getValue("p1"))
        assertTrue(noteText().startsWith("Speaker A · 00:00:00\nHello all.\n\nSam · 00:00:06"))
        assertTrue(rename("B", null))
        assertTrue("no names left means no entry", names().isEmpty())
        assertEquals("back to the text the pass saved", MeetingNoteText.build(segments), noteText())
    }

    @Test fun `names stay on their own meeting`() {
        seed(id = "m1"); seed(id = "m2")
        assertTrue(rename("A", "Priya", "m1"))
        assertTrue(names("m2").isEmpty()); assertTrue(noteText("m2").startsWith("Speaker A"))
    }

    @Test fun `a note the user edited keeps their text, and the name still shows in the view`() {
        seed()
        runBlocking { repo.update("m1", "my own notes", "", false) }
        assertTrue(rename("A", "Priya"))
        assertEquals("my own notes", noteText()); assertEquals("Priya", names().getValue("p1")["A"])
    }

    @Test fun `an edit saved into the rename's own version is noticed, and the next rename keeps it`() {
        seed()
        assertTrue(rename("A", "Priya"))
        val renamed = runBlocking { repo.entry("m1")!! }
        val corrected = renamed.text.replace("Hi there.", "Hi Theo.")
        runBlocking { repo.update("m1", corrected, "", false) }
        val entry = runBlocking { repo.entry("m1")!! }
        assertEquals("the precondition: the edit updated the version in place", renamed.activeVersionId, entry.activeVersionId)
        val epoch = runBlocking { repo.policy() }.epoch
        val pass = meetings.getPass("m1", "p1", epoch)!!
        assertTrue(MeetingViewModel.editedSince(listOf(pass), entry.activeVersionId, entry.text, meetings.getMeeting("m1", epoch)))
        assertTrue(rename("A", "Ann"))
        assertEquals(corrected, noteText()); assertEquals("Ann", names().getValue("p1")["A"])
    }

    @Test fun `a name that would push turns out of the note is refused and nothing changes`() {
        val long = List(150) { SpeakerSegment(if (it % 2 == 0) "A" else "B", it * 1_000L, it * 1_000L + 900, "x".repeat(1_000)) }
        seed(long)
        val before = noteText()
        val longName = { k: String -> if (k == "A") "N".repeat(40) else "Speaker B" }
        assertTrue("the precondition: the long name really would cut turns", MeetingNoteText.kept(long, longName) < MeetingNoteText.kept(long))
        assertFalse(rename("A", "N".repeat(40)))
        assertEquals(before, noteText()); assertTrue(names().isEmpty())
    }

    @Test fun `names of passes that are gone are dropped so the record stays inside its bound`() {
        val old = (1..MeetingValidator.MAX_PASSES_NAMED).associate { "gone$it" to mapOf("A" to "X") }
        assertEquals(mapOf("p1" to mapOf("A" to "Priya")), MeetingRename.names(old, setOf("p1"), "p1", "A", "Priya"))
    }

    @Test fun `names survive a process restart`() {
        seed(); assertTrue(rename("A", "Priya"))
        val epoch = runBlocking { repo.policy() }.epoch
        val reopened = MeetingStore(MeetingDatabase(app, meetingDb), cipher)
        assertEquals(mapOf("p1" to mapOf("A" to "Priya")), reopened.getMeeting("m1", epoch)!!.names)
    }

    // ---- Copy and Share text ----
    @Test fun `Copy and Share text use the names and default labels stay localized`() {
        seed(); assertTrue(rename("A", "Priya"))
        val record = meetings.getMeeting("m1", runBlocking { repo.policy() }.epoch)
        val pass = meetings.getPass("m1", "p1", runBlocking { repo.policy() }.epoch)!!
        val text = MeetingViewModel.text(pass) { MeetingViewModel.name(record, pass, it) ?: defaultLabel(app, it) }
        assertTrue(text.startsWith("Priya · 00:00:00\nHello all.")); assertTrue(text.contains("Speaker B · 00:00:06")); assertFalse(text.contains("Speaker A"))
    }

    // ---- backup and restore: the names travel in the note text, so the file format is unchanged ----
    @Test fun `a backup round trip carries the names`() {
        seed(); assertTrue(rename("A", "Priya"))
        val entry = runBlocking { repo.entry("m1")!! }
        val doc = BackupArchive.encodeDocument(BackupSnapshot(1_700_000_000_100, listOf(entry)))
        // No new field anywhere: a renamed note is written with the same keys as a note that never had a name, so an older app reads it as any other note.
        fun noteKeys(bytes: ByteArray) = JSONObject(String(bytes)).getJSONArray("transcripts").getJSONObject(0).keys().asSequence().toSet()
        val plain = entry.copy(text = "t", original = "t")
        assertEquals(noteKeys(BackupArchive.encodeDocument(BackupSnapshot(1_700_000_000_100, listOf(plain)))), noteKeys(doc))
        val restored = BackupArchive.parseDocument(doc).entries.single()
        assertTrue(restored.text.startsWith("Priya · 00:00:00\nHello all."))
        val fresh = newRepo()
        runBlocking { fresh.importBackup(listOf(restored), emptyMap()) }
        assertEquals(restored.text, runBlocking { fresh.entry("m1")!!.text })
    }

    @Test fun `a backup made before names existed restores as it always did`() {
        val oldText = MeetingNoteText.build(segments)
        val old = TranscriptEntry(id = "m9", createdAt = 1_700_000_000_000, text = oldText, original = oldText, source = "meeting", recordingId = "m9")
        val parsed = BackupArchive.parseDocument(BackupArchive.encodeDocument(BackupSnapshot(1_700_000_000_100, listOf(old)))).entries.single()
        val fresh = newRepo()
        assertEquals(BackupImportResult(1, 0, 0), runBlocking { fresh.importBackup(listOf(parsed), emptyMap()) })
        assertEquals(oldText, runBlocking { fresh.entry("m9")!!.text })
    }

    @Test fun `restoring a named backup over the same meeting keeps this phone's text and adds the named text as one version`() {
        seed()
        val named = MeetingNoteText.build(segments) { if (it == "A") "Priya" else "Speaker B" }
        val incoming = TranscriptEntry(id = "m1", createdAt = 1_700_000_000_000, text = named, original = named, source = "meeting", recordingId = "m1")
        runBlocking { repo.importBackup(listOf(incoming), emptyMap()) }
        assertEquals("one note, never two", 1, runBlocking { repo.entries() }.size)
        assertEquals("this phone's text stays current", MeetingNoteText.build(segments), noteText())
        assertEquals(1, runBlocking { repo.versionsOf("m1") }.count { it.text == named })
    }
}
