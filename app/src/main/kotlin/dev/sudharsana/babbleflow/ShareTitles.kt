package dev.sudharsana.babbleflow

import android.content.Context

/**
 * The title of a shared voice note: the fixed words and the exact length, such as "Shared voice note, 0:11". A shared note is someone else's voice, so
 * its title is never made from its words and never asks a cloud tool (design share-audio-in, section 5); the length is the one thing about the file that
 * tells two notes apart without reading them. Most shared notes are under a minute, so whole minutes made every title the same (W-007).
 */
internal object ShareTitles {
    fun title(c: Context, durationMs: Long): String = c.getString(R.string.share_import_note_title, clock(durationMs))

    /** `m:ss`, or `h:mm:ss` from one hour. Rounded up to the second, never below 0:01. */
    fun clock(durationMs: Long): String {
        val total = ((durationMs.coerceAtLeast(0) + 999) / 1000).coerceAtLeast(1)
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(java.util.Locale.ROOT, h, m, s) else "%d:%02d".format(java.util.Locale.ROOT, m, s)
    }
}

/**
 * Which speech steps a shared file last failed on, so the Speech flow can say "Key rejected last time" for them as it does after a dictation (W-013).
 * Kept in memory only: it holds a connection name and a failure kind, no key and no text, and a restart of the app forgets it. A step that produces words
 * again, or a newer dictation that tried it, makes the entry out of date.
 */
internal object ShareStepFailures {
    data class Entry(val profile: String, val model: String, val kind: String, val at: Long)

    @Volatile private var entries: List<Entry> = emptyList()
    @Volatile internal var now: () -> Long = { System.currentTimeMillis() }

    fun record(rows: List<SpeechStepRow>) {
        val failed = rows.filter { it.outcome == SpeechStepRow.FAILED && !it.failure.isNullOrBlank() }
        if (failed.isEmpty()) return
        val at = now()
        synchronized(this) {
            val keys = failed.map { it.profile to it.model }.toSet()
            entries = (entries.filter { (it.profile to it.model) !in keys } + failed.map { Entry(it.profile, it.model, it.failure!!, at) }).takeLast(MAX)
        }
    }

    fun clear(profile: String) { synchronized(this) { entries = entries.filter { it.profile != profile } } }

    fun all(): List<Entry> = entries

    internal fun reset() { synchronized(this) { entries = emptyList() } }

    private const val MAX = 16
}
