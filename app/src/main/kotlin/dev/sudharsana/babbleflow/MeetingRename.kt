package dev.sudharsana.babbleflow

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Renaming one speaker of a meeting, for that meeting only. The name lives in the meeting record (`names`, keyed by pass and speaker key), so the
 * view, Copy and Share apply it at render time. The note's own text holds the speaker labels too (it is saved once, when the pass ends), so a
 * rename rewrites that text as well: Open as note, the Notes row and every backup then carry the name with no change to the backup format.
 */
internal object MeetingRename {
    /** The longest name the dialog accepts, in characters. */
    const val MAX_NAME = 40

    /** [typed] as the dialog stores it: trimmed and cut at [MAX_NAME] (never between the halves of a surrogate pair). Empty or invisible text is null, the default label. */
    fun clean(typed: String, default: String): String? {
        val trimmed = typed.trim().let { if (it.length > MAX_NAME) it.take(if (it[MAX_NAME - 1].isHighSurrogate()) MAX_NAME - 1 else MAX_NAME).trim() else it }
        // The field starts out holding the label that is shown. Saving it unchanged keeps the default (which follows the phone's language), not a copy of it.
        return trimmed.takeIf { !MeetingValidator.blankName(it) && it != default }
    }

    /** The text for the dialog's field, never longer than [MAX_NAME]. */
    fun capped(typed: String): String = if (typed.length <= MAX_NAME) typed else typed.take(if (typed[MAX_NAME - 1].isHighSurrogate()) MAX_NAME - 1 else MAX_NAME)

    /** The names after setting [key] of [passId] to [name] (null removes it). Names of passes that no longer exist are dropped, so the record never outgrows its bound. */
    fun names(old: Map<String, Map<String, String>>, livePasses: Set<String>, passId: String, key: String, name: String?): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, Map<String, String>>()
        for ((pass, m) in old) if (pass in livePasses && pass != passId) out[pass] = m
        val inner = LinkedHashMap(old[passId].orEmpty())
        if (name == null) inner.remove(key) else inner[key] = name
        if (inner.isNotEmpty()) out[passId] = inner
        return out
    }

    /** Saves the rename. Returns false, with nothing changed, when the meeting or pass is gone, the name breaks the store's contract, or the note cannot take the new text. */
    suspend fun apply(c: Context, noteId: String, passId: String, key: String, name: String?): Boolean = withContext(Dispatchers.IO) {
        val repo = TranscriptRepository.get(c)
        apply(MeetingRuntime.get(c), repo, repo.policy().epoch, noteId, passId, key, name, System.currentTimeMillis())
    }

    internal suspend fun apply(meetings: MeetingStore, repo: TranscriptRepository, epoch: Long, noteId: String, passId: String, key: String, name: String?, now: Long): Boolean {
        val record = meetings.getMeeting(noteId, epoch) ?: return false
        val pass = meetings.getPass(noteId, passId, epoch) ?: return false
        val live = meetings.listPasses(noteId, epoch).map { it.id }.toSet()
        val names = names(record.names, live, passId, key, name)
        // The note text follows only while the note still is the pass's own text: an edited note is the user's, and is never rewritten. A first pass has no version yet
        // (null on both sides: the note was never changed); any edit gives the note a version the pass does not name.
        val entry = repo.entry(noteId)?.takeIf { it.activeVersionId == pass.versionId }
        val rewritten = entry?.let { e ->
            val segments = MeetingViewModel.lines(pass).mapIndexed { i, line -> pass.segments[i].copy(key = line.key) }
            val label = { k: String -> names[passId]?.get(k) ?: MeetingNoteText.DEFAULT_LABEL(k) }
            // A longer name must not push the last turns out of the note: refuse instead of cutting words the note holds now.
            if (MeetingNoteText.kept(segments, label) < MeetingNoteText.kept(segments, { k -> record.names[passId]?.get(k) ?: MeetingNoteText.DEFAULT_LABEL(k) })) return false
            MeetingNoteText.build(segments, label)
        }
        if (meetings.putMeeting(record.copy(names = names, updatedAt = maxOf(now, record.updatedAt)), epoch) != MeetingWrite.Saved) return false
        if (entry != null && rewritten != null && rewritten != entry.text) {
            val saved = runCatching { repo.update(noteId, rewritten, entry.title, entry.pinned) }.getOrNull()
            if (saved == null) { meetings.putMeeting(record, epoch); return false }
            // The edit made a version; the pass follows it, so the view does not call the meeting edited.
            val version = saved.activeVersionId
            if (version != null && version != pass.versionId) meetings.putPass(noteId, pass.copy(versionId = version), epoch, emptySet(), evict = false)
        }
        return true
    }
}
