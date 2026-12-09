package dev.sudharsana.babbleflow

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure rules for the Notes list: which rows show, in what order, under which heading. No Android, no I/O.
 * The rows come from [NotesIndex]; this file only shapes them for the screen (notes-list.md, Part 3).
 */
internal object NotesRows {
    /**
     * The rows to draw. A row with a note always carries the note as [entries] holds it now, so a title, a pin or a delete shows at once
     * and never waits for the index's 500 ms rebuild. [indexed] adds what only the index knows: whether the audio is on disk, the meeting
     * record, and the rows without a note. While [indexed] is null (its first build has not finished) only note rows show, and a note
     * counts as having audio when it names a recording.
     */
    fun overlay(entries: List<TranscriptEntry>, indexed: List<NoteRow>?): List<NoteRow> {
        val known = indexed.orEmpty().filter { it.note != null }.associateBy { it.note!!.id }
        val noteRows = entries.map { entry ->
            val row = known[entry.id]
            val recordingId = if (indexed == null) entry.recordingId?.takeIf { it.isNotBlank() } else row?.recordingId
            NoteRow(
                key = row?.key ?: (NotesIndex.NOTE + entry.id), note = entry, recording = null, meeting = row?.meeting, state = null,
                sortTime = entry.createdAt, pinned = entry.pinned, recordingId = recordingId,
            )
        }
        // A take that a note names now is that note's row. The index may not have rebuilt yet (500 ms debounce, paused while recording), and
        // until it does it still lists the recording as audio only: without this the same meeting shows twice.
        val named = entries.flatMap { listOfNotNull(it.id, it.recordingId) }.toSet()
        val withoutWords = indexed.orEmpty().filter { it.note == null && (it.recordingId ?: it.recording?.id) !in named }
        return (noteRows + withoutWords).sortedWith(compareByDescending<NoteRow> { it.sortTime }.thenBy { it.key })
    }

    /**
     * The rows that match [search], pinned first and then newest first. A row without words has nothing to search, so it shows only
     * while the search box is empty. [chip] narrows the rows first; the chip and the search text both have to match.
     */
    fun filter(rows: List<NoteRow>, search: String, chip: NotesFilter = NotesFilter.ALL): List<NoteRow> {
        val matching = rows.filter { row ->
            val note = row.note
            when {
                !chip.matches(row) -> false
                search.isBlank() -> true
                note == null -> false
                else -> note.text.contains(search, true) || note.original.contains(search, true) || note.title.contains(search, true)
            }
        }
        return onePerMeeting(matching).sortedWith(compareByDescending<NoteRow> { it.pinned }.thenByDescending { it.sortTime }.thenBy { it.key })
    }

    /**
     * One row per meeting. A meeting is one note, written by the speaker pass with `id = recordingId`. Older data, or a note saved twice for the
     * same meeting audio, can hold several notes of source `meeting` that name one recording; the list shows one of them: the note named after the
     * recording, else a pinned one, else the newest. The others stay in the store untouched (nothing is deleted); they are only not listed again.
     * Notes of other sources that share a recording are real separate notes and all stay.
     */
    internal fun onePerMeeting(rows: List<NoteRow>): List<NoteRow> {
        fun meetingAudio(row: NoteRow): String? = row.note?.takeIf { it.source == "meeting" }?.recordingId?.takeIf { it.isNotBlank() }
        val keep = rows.mapNotNull { row -> meetingAudio(row)?.let { it to row } }.groupBy({ it.first }, { it.second })
            .mapValues { (audio, group) ->
                group.firstOrNull { it.note!!.id == audio }
                    ?: group.sortedWith(compareByDescending<NoteRow> { it.pinned }.thenByDescending { it.sortTime }.thenBy { it.key }).first()
            }
        return rows.filter { row -> meetingAudio(row)?.let { keep[it] === row } ?: true }
    }

    /** One heading and its rows. [pinned] is the labelled Pinned group; every other group is one day. */
    data class Group(val pinned: Boolean, val day: LocalDate?, val rows: List<NoteRow>)

    /** Pinned rows first as one group, then one group per day, newest day first. */
    fun group(rows: List<NoteRow>, zone: ZoneId = ZoneId.systemDefault()): List<Group> {
        val groups = mutableListOf<Group>()
        val pinned = rows.filter { it.pinned }
        if (pinned.isNotEmpty()) groups += Group(true, null, pinned)
        rows.filter { !it.pinned }
            .groupBy { Instant.ofEpochMilli(it.sortTime).atZone(zone).toLocalDate() }
            .forEach { (day, dayRows) -> groups += Group(false, day, dayRows) }
        return groups
    }

    /**
     * The identity of a row for the lazy list, which is not always [NoteRow.key]. The row key says how the index joined the row, so it changes when
     * the join lands (`note:<id>` becomes `take:<recording>` once the audio is matched) and again when a second note names the same recording.
     * Used as the list's item key that would dispose the row and draw a new one under the finger: a press is dropped, the scroll anchor can go and
     * the row animation restarts. A row with a note is therefore always `note:<id>`, which no join changes. A row without a note keeps its own key
     * (`take:<recording>`), which is unique per recording. The two prefixes cannot meet, and a heading key starts with `head:`. The test tags still
     * read [NoteRow.key], so they are unchanged.
     */
    fun identity(row: NoteRow): String = row.note?.let { NotesIndex.NOTE + it.id } ?: row.key

    /** One entry of the lazy list: a heading, or one row with its place in its card. */
    sealed interface Item {
        /** Unique across the list: a heading key starts with `head:`, a row key is [NotesRows.identity]. */
        val key: String
        data class Heading(val pinned: Boolean, val day: LocalDate?, val first: Boolean) : Item {
            override val key: String = if (pinned) "head:pinned" else "head:day:$day"
        }
        data class Line(val row: NoteRow, val first: Boolean, val last: Boolean) : Item {
            override val key: String get() = identity(row)
        }
    }

    /** The groups as a flat list: each heading, then its rows marked first or last so a card can be drawn one row at a time. */
    fun items(groups: List<Group>): List<Item> = buildList {
        groups.forEachIndexed { index, group ->
            add(Item.Heading(group.pinned, group.day, first = index == 0))
            group.rows.forEachIndexed { i, row -> add(Item.Line(row, first = i == 0, last = i == group.rows.lastIndex)) }
        }
    }

    /** The row a handoff id names. It matches a note id, a recording id or a row key, so the floating mic can name a take by either id. */
    fun find(rows: List<NoteRow>, id: String?): NoteRow? {
        if (id.isNullOrBlank()) return null
        return rows.firstOrNull { it.note?.id == id } ?: rows.firstOrNull { it.recordingId == id || it.key == id }
    }

    /** Whether a row can be pinned: a pin lives on the note, so a row without one cannot be. */
    fun canPin(row: NoteRow): Boolean = row.note != null
}

/** The quick filter chips under the Notes search field. One is lit at a time; [ALL] shows every row. */
internal enum class NotesFilter {
    ALL, PINNED, MEETINGS, SHARED;

    /** Whether [row] belongs under this chip. Meetings and shared audio read the note's own source, so no new data is stored. */
    fun matches(row: NoteRow): Boolean = when (this) {
        ALL -> true
        PINNED -> row.pinned
        MEETINGS -> row.meeting != null || row.note?.source == "meeting"
        SHARED -> row.note?.source.let { it == TranscriptSource.SHARED || it == TranscriptSource.SHARED_LOCAL }
    }

    companion object {
        /**
         * The chips to draw, in order. All always shows. Any other chip shows only when it would list at least one row, so a person cannot pick a
         * filter that opens an empty list, and Shared also needs [shareAudioEnabled]. The [chosen] chip always shows, even when its rows are gone,
         * so the selection stays visible and All stays one tap away. When All would be the only chip the list is empty: a single chip filters nothing.
         */
        fun shown(rows: List<NoteRow>, chosen: NotesFilter, shareAudioEnabled: Boolean): List<NotesFilter> {
            val chips = entries.filter { f ->
                f == ALL || f == chosen || ((f != SHARED || shareAudioEnabled) && NotesRows.filter(rows, "", f).isNotEmpty())
            }
            return if (chips.size > 1) chips else emptyList()
        }
    }
}

/** Whether the note route's id names something Notes can show. Kept pure so the decision is testable without a screen. */
internal object NoteRouteCheck {
    /**
     * True when [id] is not a saved note, not a row, and not a recording that a fresh build lists.
     * The index rows can be stale (rebuilds are debounced and pause while a take records), so a recording that is on disk but absent from
     * [rows] is never called missing on the strength of those rows: [refreshRows] builds again and the answer comes from its rows.
     * [refreshRows] returns null when it could not build (a take is recording, or the build failed); then nothing is reported missing.
     * [onDisk] reads storage, so the caller runs this off the main thread.
     */
    suspend fun isMissing(
        id: String, entries: List<TranscriptEntry>, rows: List<NoteRow>?,
        onDisk: (String) -> Boolean, refreshRows: suspend () -> List<NoteRow>?,
    ): Boolean {
        if (entries.any { it.id == id }) return false
        if (rows != null && NotesRows.find(rows, id) != null) return false
        if (!onDisk(id)) return true
        val fresh = refreshRows() ?: return false
        return NotesRows.find(fresh, id) == null
    }
}
