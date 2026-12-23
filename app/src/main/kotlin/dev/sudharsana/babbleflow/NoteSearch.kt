package dev.sudharsana.babbleflow

/** Where a search matched a note. [start] until [end] index into that field's own text, so a caller can show why the note is listed. */
internal data class NoteMatch(val field: Field, val start: Int, val end: Int) {
    enum class Field { TITLE, TEXT, ORIGINAL }
}

/** The one rule for what the Notes search matches. Pure. */
internal object NoteSearch {
    /** What is searched for: [search] without the spaces around it, which a keyboard suggestion adds. */
    fun query(search: String): String = search.trim()

    /** The first place [search] occurs in [note], looking at the title, then the text, then the original words. A blank search matches nothing. */
    fun find(note: TranscriptEntry, search: String): NoteMatch? {
        val query = query(search)
        if (query.isEmpty()) return null
        fun match(field: NoteMatch.Field, text: String): NoteMatch? {
            val at = text.indexOf(query, ignoreCase = true)
            return if (at < 0) null else NoteMatch(field, at, at + query.length)
        }
        return match(NoteMatch.Field.TITLE, note.title) ?: match(NoteMatch.Field.TEXT, note.text) ?: match(NoteMatch.Field.ORIGINAL, note.original)
    }
}
