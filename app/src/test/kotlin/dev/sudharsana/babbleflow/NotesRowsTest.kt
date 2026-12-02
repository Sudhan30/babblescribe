package dev.sudharsana.babbleflow

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** The pure shaping of the Notes list: which rows show, in what order, under which heading (notes-list.md, Part 3). */
class NotesRowsTest {
    private fun note(id: String, at: Long = 1_000, recordingId: String? = null, pinned: Boolean = false, text: String = "words of $id") =
        TranscriptEntry(id = id, createdAt = at, text = text, recordingId = recordingId, pinned = pinned)
    private fun rec(id: String, status: String = "saved", at: Long = 500) = VoiceRecording(id, at, 16000, status = status)
    private fun audioOnly(id: String, at: Long = 500, state: RowState = RowState.NOT_TRANSCRIBED) =
        NoteRow(NotesIndex.TAKE + id, null, rec(id, at = at), null, state, at, false)
    private fun indexed(notes: List<TranscriptEntry>, recs: List<VoiceRecording> = emptyList(), meetings: Map<String, MeetingRecord> = emptyMap()) =
        NotesIndex.build(notes, recs.map { it.id }, { id -> recs.firstOrNull { it.id == id } }, meetings)

    @Test fun `a note shows as the entries list has it now, not as the index last saw it`() {
        val before = note("n1", recordingId = "r1", pinned = false)
        val rows = indexed(listOf(before), listOf(rec("r1")))
        val after = before.copy(pinned = true, title = "Edited")
        val shown = NotesRows.overlay(listOf(after), rows).single()
        assertTrue(shown.pinned);assertEquals("Edited", shown.note?.title)
        assertEquals("the join's key and audio flag are kept", "take:r1", shown.key);assertTrue(shown.hasAudio)
    }
    @Test fun `a note deleted since the index built is gone at once`() {
        val rows = indexed(listOf(note("n1"), note("n2", at = 2_000)))
        assertEquals(listOf("n2"), NotesRows.overlay(listOf(note("n2", at = 2_000)), rows).map { it.note?.id })
    }
    @Test fun `a note saved since the index built shows as a plain note row until the next build`() {
        val shown = NotesRows.overlay(listOf(note("n9", recordingId = "r9")), indexed(emptyList())).single()
        assertEquals("note:n9", shown.key);assertFalse(shown.hasAudio)
    }
    @Test fun `before the first build only notes show and a note that names a recording counts as having audio`() {
        val rows = NotesRows.overlay(listOf(note("n1", recordingId = "r1"), note("n2")), null)
        assertEquals(2, rows.size)
        assertTrue(rows.first { it.note?.id == "n1" }.hasAudio);assertFalse(rows.first { it.note?.id == "n2" }.hasAudio)
    }
    @Test fun `a take without a note comes from the index and sorts with the notes by time`() {
        val entries = listOf(note("old", at = 100), note("new", at = 900))
        val rows = NotesRows.overlay(entries, indexed(entries, listOf(rec("r1", at = 500))))
        assertEquals(listOf("new", "take:r1", "old"), rows.map { it.note?.id ?: it.key })
    }
    @Test fun `a row without a note never matches a search and shows when the search is empty`() {
        val rows = listOf(audioOnly("r1")) + NotesRows.overlay(listOf(note("n1", text = "dentist reminder")), null)
        assertEquals(2, NotesRows.filter(rows, "").size)
        assertEquals(listOf("n1"), NotesRows.filter(rows, "DENTIST").map { it.note?.id })
        assertTrue(NotesRows.filter(rows, "nothing like this").isEmpty())
    }
    @Test fun `a search matches the title and the original words`() {
        val n = TranscriptEntry(id = "t", text = "polished", original = "raw spoken words", title = "Roadmap")
        val rows = NotesRows.overlay(listOf(n), null)
        assertEquals(1, NotesRows.filter(rows, "roadmap").size);assertEquals(1, NotesRows.filter(rows, "spoken").size)
    }
    @Test fun `pinned notes come first then newest`() {
        val rows = NotesRows.overlay(listOf(note("old", 1_000), note("new", 3_000), note("pin", 2_000, pinned = true)), null)
        assertEquals(listOf("pin", "new", "old"), NotesRows.filter(rows, "").map { it.note!!.id })
    }
    @Test fun `pinned is one labelled group then one group per day`() {
        val zone = ZoneId.of("UTC")
        val day = 86_400_000L
        val rows = NotesRows.overlay(listOf(note("a", 3 * day + 5), note("b", 3 * day + 1), note("c", day), note("p", 2 * day, pinned = true)), null)
        val groups = NotesRows.group(NotesRows.filter(rows, ""), zone)
        assertEquals(listOf(true, false, false), groups.map { it.pinned })
        assertNull(groups[0].day);assertEquals(listOf("p"), groups[0].rows.map { it.note!!.id })
        assertEquals(LocalDate.of(1970, 1, 4), groups[1].day);assertEquals(listOf("a", "b"), groups[1].rows.map { it.note!!.id })
        assertEquals(LocalDate.of(1970, 1, 2), groups[2].day)
    }
    @Test fun `a row without a note cannot be pinned and is never in the Pinned group`() {
        assertFalse(NotesRows.canPin(audioOnly("r1")))
        assertTrue(NotesRows.canPin(NotesRows.overlay(listOf(note("n1")), null).single()))
        assertTrue(NotesRows.group(listOf(audioOnly("r1"))).none { it.pinned })
    }
    @Test fun `a handoff id finds a row by note id, recording id or key`() {
        val rows = NotesRows.overlay(listOf(note("n1", recordingId = "r1")), indexed(listOf(note("n1", recordingId = "r1")), listOf(rec("r1")))) + audioOnly("r2")
        assertEquals("n1", NotesRows.find(rows, "n1")?.note?.id)
        assertEquals("a take with a note is found by its recording id", "n1", NotesRows.find(rows, "r1")?.note?.id)
        assertEquals("a take without a note is found by its recording id", "take:r2", NotesRows.find(rows, "r2")?.key)
        assertEquals("take:r2", NotesRows.find(rows, "take:r2")?.key)
        assertNull(NotesRows.find(rows, "nobody"));assertNull(NotesRows.find(rows, ""));assertNull(NotesRows.find(rows, null))
    }
    @Test fun `every state has a label and only two have an action`() {
        for (s in RowState.entries) assertNotEquals(0, rowStateLabelRes(s))
        assertNotNull(rowActionLabelRes(RowState.NOT_TRANSCRIBED));assertNotNull(rowActionLabelRes(RowState.INTERRUPTED))
        assertNull(rowActionLabelRes(RowState.WORKING))
        assertNotEquals(rowActionLabelRes(RowState.NOT_TRANSCRIBED), rowActionLabelRes(RowState.INTERRUPTED))
    }

    @Test fun `the flat list has one unique key per item, headings and rows alike`() {
        val day = 86_400_000L
        val notes = listOf(
            note("p1", at = 9 * day, pinned = true), note("n1", at = 9 * day + 5), note("n2", at = 8 * day, recordingId = "r2"),
            note("n3", at = 8 * day + 9, recordingId = "shared"), note("n4", at = 7 * day, recordingId = "shared"),
        )
        val recs = listOf(rec("r2"), rec("shared"), rec("only", at = 6 * day), rec("other", at = 6 * day + 1, status = "interrupted"))
        val rows = NotesRows.filter(NotesRows.overlay(notes, indexed(notes, recs)), "")
        val items = NotesRows.items(NotesRows.group(rows, ZoneId.of("UTC")))
        val keys = items.map { it.key }
        assertEquals("every key is unique", keys.size, keys.toSet().size)
        assertEquals(rows.size, items.count { it is NotesRows.Item.Line })
        assertTrue("audio only rows key by their take", "take:only" in keys && "take:other" in keys && "take:r2" in keys)
        assertTrue("a shared recording keys each note by its own id", "note:n3" in keys && "note:n4" in keys)
        assertEquals("head:pinned", keys.first())
        assertTrue(items.filterIsInstance<NotesRows.Item.Heading>().let { it.first().first && it.drop(1).none { h -> h.first } })
    }
    @Test fun `each group marks its first and last row so a card can be drawn per row`() {
        val rows = listOf(note("a", 3_000), note("b", 2_000), note("c", 1_000)).map {
            NoteRow(NotesIndex.NOTE + it.id, it, null, null, null, it.createdAt, false, null)
        }
        val lines = NotesRows.items(NotesRows.group(rows, ZoneId.of("UTC"))).filterIsInstance<NotesRows.Item.Line>()
        assertEquals(listOf(true, false, false), lines.map { it.first })
        assertEquals(listOf(false, false, true), lines.map { it.last })
        val alone = NotesRows.items(NotesRows.group(rows.take(1), ZoneId.of("UTC"))).filterIsInstance<NotesRows.Item.Line>().single()
        assertTrue(alone.first && alone.last)
    }
    @Test fun `nothing to show gives no items`() { assertTrue(NotesRows.items(emptyList()).isEmpty()) }

    // ---- one row per meeting (G-001) ----
    private fun meetingNote(id: String, recordingId: String? = "m1", at: Long = 1_000) =
        TranscriptEntry(id = id, createdAt = at, text = "Speaker A · 00:00:00\nhello", source = "meeting", recordingId = recordingId)
    private val m1 = MeetingRecord("m1", MeetingStatus.READY, 1)

    @Test fun `a take that a note now names never also shows as a row without words`() {
        // The index was built before the speaker pass saved the note: it still lists the recording as audio only.
        val stale = indexed(emptyList(), listOf(rec("m1", status = "complete")), mapOf("m1" to m1))
        assertEquals(listOf("take:m1"), stale.map { it.key })
        val shown = NotesRows.overlay(listOf(meetingNote("m1")), stale)
        assertEquals("one meeting, one row", 1, shown.size)
        assertNotNull(shown.single().note)
    }
    @Test fun `older data with several notes for one meeting lists one row and keeps every note`() {
        val entries = listOf(meetingNote("m1", at = 1_000), meetingNote("copy-a", at = 2_000), meetingNote("copy-b", at = 3_000))
        val rows = NotesRows.overlay(entries, indexed(entries, listOf(rec("m1")), mapOf("m1" to m1)))
        assertEquals("nothing is dropped from the data the screen reads", 3, rows.size)
        val listed = NotesRows.filter(rows, "")
        assertEquals(listOf("m1"), listed.map { it.note!!.id })
    }
    @Test fun `with no note named after the meeting the newest meeting note represents it`() {
        val entries = listOf(meetingNote("a", at = 1_000), meetingNote("b", at = 3_000))
        val listed = NotesRows.filter(NotesRows.overlay(entries, indexed(entries, listOf(rec("m1")), mapOf("m1" to m1))), "")
        assertEquals(listOf("b"), listed.map { it.note!!.id })
    }
    @Test fun `ordinary notes that share one recording both stay listed`() {
        val entries = listOf(note("a", 1_000, recordingId = "r1"), note("b", 2_000, recordingId = "r1"))
        assertEquals(2, NotesRows.filter(NotesRows.overlay(entries, indexed(entries, listOf(rec("r1")))), "").size)
    }
    @Test fun `two different meetings stay two rows`() {
        val entries = listOf(meetingNote("m1", "m1", 1_000), meetingNote("m2", "m2", 2_000))
        val meetings = mapOf("m1" to m1, "m2" to m1.copy(noteId = "m2"))
        assertEquals(2, NotesRows.filter(NotesRows.overlay(entries, indexed(entries, listOf(rec("m1"), rec("m2")), meetings)), "").size)
    }

    private fun rowOf(n: TranscriptEntry, meeting: MeetingRecord? = null) = NoteRow("note:" + n.id, n, null, meeting, null, n.createdAt, n.pinned)
    private fun entry(id: String, source: String, pinned: Boolean = false, text: String = "words of $id") =
        TranscriptEntry(id = id, createdAt = 1_000, text = text, source = source, pinned = pinned)

    @Test fun `each chip keeps only its own rows and All keeps everything`() {
        val rows = listOf(
            rowOf(entry("a", "studio")), rowOf(entry("p", "studio", pinned = true)), rowOf(entry("m", "meeting")),
            rowOf(entry("s", TranscriptSource.SHARED)), rowOf(entry("l", TranscriptSource.SHARED_LOCAL)),
        )
        fun ids(chip: NotesFilter) = NotesRows.filter(rows, "", chip).map { it.note!!.id }.toSet()
        assertEquals(setOf("a", "p", "m", "s", "l"), ids(NotesFilter.ALL))
        assertEquals(setOf("p"), ids(NotesFilter.PINNED))
        assertEquals(setOf("m"), ids(NotesFilter.MEETINGS))
        assertEquals(setOf("s", "l"), ids(NotesFilter.SHARED))
    }
    @Test fun `a chip and the search text both have to match`() {
        val rows = listOf(rowOf(entry("s1", TranscriptSource.SHARED, text = "grocery clip")), rowOf(entry("s2", TranscriptSource.SHARED, text = "other")), rowOf(entry("a", "studio", text = "grocery")))
        assertEquals(listOf("s1"), NotesRows.filter(rows, "grocery", NotesFilter.SHARED).map { it.note!!.id })
    }
    @Test fun `an audio only row is only under All, and a row with a meeting record counts as a meeting`() {
        val audio = audioOnly("r1")
        assertEquals(listOf(audio), NotesRows.filter(listOf(audio), "", NotesFilter.ALL))
        listOf(NotesFilter.PINNED, NotesFilter.MEETINGS, NotesFilter.SHARED).forEach { assertTrue(NotesRows.filter(listOf(audio), "", it).isEmpty()) }
    }
}
