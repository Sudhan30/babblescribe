package dev.sudharsana.babbleflow

// Versions written in the same millisecond are listed in the order of their random ids (NoteVersions.list). A test names a version by what it is,
// never by where it happens to be in the list.

/** The version [note] shows now. */
internal fun List<NoteVersion>.inUse(note: TranscriptEntry) = single { it.id == note.activeVersionId }

/** A date for a note that is older than anything a test writes, so the baseline, which carries the note's own date, is listed first. */
internal fun anHourAgo() = System.currentTimeMillis() - 3_600_000L

/** Moves every stored version of a note a minute back, so the next one written is newer than all of them: the app merges an edit only into the newest. */
internal fun NoteVersions.moveBack(noteId: String, epoch: Long) =
    list(noteId, epoch).forEach { put(it.copy(createdAt = it.createdAt - 60_000L), epoch, setOf(it.id)) }
