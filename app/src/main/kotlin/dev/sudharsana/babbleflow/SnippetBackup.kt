package dev.sudharsana.babbleflow

import android.content.Context
import java.util.UUID

/**
 * ADR-010 BW-006 H11: restoring a backup's snippets onto a phone that may already have some. Pure: no storage, nothing logged, and no text in any
 * message. The phone wins: a trigger it already has is kept as it is, and only the backup's other snippets are added, each held to the same rules as a save.
 */
internal object SnippetBackup {
    class Merged(val set: SnippetSet, val added: Int, val kept: Int, val refused: Int) {
        /** Whether the phone's file needs writing at all. A repeat restore changes nothing. */
        fun changes(local: SnippetSet) = set != local
    }

    /**
     * The phone's cue stays unless the phone has no snippets and still the default cue, then the backup's cue is taken when it is allowed here.
     * [command] is this phone's voice command phrase while voice commands are on.
     */
    fun merge(local: SnippetSet, incoming: SnippetSet, command: String?, now: Long, newId: () -> String = { UUID.randomUUID().toString() }): Merged {
        val adopt = local.items.isEmpty() && local.cue == SnippetPrefs.DEFAULT_CUE && incoming.cue != local.cue && SnippetRules.checkCue(incoming.cue, emptyList(), command).ok
        val cue = if (adopt) incoming.cue else local.cue
        val items = local.items.toMutableList()
        var added = 0; var kept = 0; var refused = 0
        for (candidate in incoming.items) {
            val words = SnippetRules.words(candidate.trigger)
            if (items.any { SnippetRules.words(it.trigger) == words }) { kept++; continue }
            val next = Snippet(newId(), candidate.trigger, candidate.expansion, now, now)
            val fits = SnippetRules.check(next, items, cue, command).ok && SnippetRules.encodedSize(SnippetSet(cue, items + next)) <= SnippetRules.FILE_MAX_BYTES
            if (fits) { items += next; added++ } else refused++
        }
        return Merged(SnippetSet(cue, items), added, kept, refused)
    }

    /** What restoring the snippets of a backup came to. No snippet text is in any of them. */
    sealed interface Outcome {
        /** The backup carries none. */
        object None : Outcome
        /** The backup had a snippets object that failed validation and was dropped. */
        object Dropped : Outcome
        /** The phone's own snippets file cannot be read; it was left as it is. */
        object Unreadable : Outcome
        /** The merge failed (storage, or the phone's rules changed under it). */
        object Failed : Outcome
        class Done(val merged: Merged) : Outcome
    }

    /**
     * Merges the snippets a backup carries into the store (the phone wins a clash) and says what happened. [store] and [command] are read inside
     * the error handling: a snippet store that cannot be opened is [Outcome.Failed], never an exception that would cost the rest of a restore its
     * result. Call it off the main thread.
     */
    fun restoreInto(store: () -> SnippetStore, snapshot: BackupSnapshot, command: () -> String?, now: Long = System.currentTimeMillis()): Outcome {
        if (snapshot.snippetsDropped) return Outcome.Dropped
        val incoming = snapshot.snippets ?: return Outcome.None
        return try {
            val target = store()
            val load = target.load()
            if (load.unreadable) return Outcome.Unreadable
            val phrase = command()
            val merged = merge(load.set, incoming, phrase, now)
            if (merged.changes(load.set)) target.save(merged.set, phrase)
            Outcome.Done(merged)
        } catch (e: Exception) {
            Outcome.Failed
        }
    }

    /** The sentence for the file backup screen ("this file"). Empty when the backup had no snippets. */
    fun fileLine(c: Context, o: Outcome): String = when (o) {
        Outcome.None -> ""
        Outcome.Dropped, Outcome.Failed -> c.getString(R.string.lo_snip_file_failed)
        Outcome.Unreadable -> c.getString(R.string.lo_snip_file_unreadable)
        is Outcome.Done -> describe(c, o.merged)
    }

    /** The phrase for the Google restore summary ("this backup"), without a final period. Empty when the backup had no snippets. */
    fun googleLine(c: Context, o: Outcome): String = when (o) {
        Outcome.None -> ""
        Outcome.Dropped, Outcome.Failed -> c.getString(R.string.lo_snip_google_failed)
        Outcome.Unreadable -> c.getString(R.string.lo_snip_google_unreadable)
        is Outcome.Done -> describe(c, o.merged)
    }

    fun describe(c: Context, m: Merged): String {
        val parts = mutableListOf<String>()
        parts += c.resources.getQuantityString(R.plurals.lo_snip_added, m.added, m.added)
        if (m.kept > 0) parts += c.getString(R.string.lo_snip_kept, m.kept)
        if (m.refused > 0) parts += c.getString(R.string.lo_snip_not_restored, m.refused)
        return parts.joinToString(" · ")
    }
}
