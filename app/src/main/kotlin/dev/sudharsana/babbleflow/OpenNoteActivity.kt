package dev.sudharsana.babbleflow

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Where the ready notice of a shared voice note leads: it opens that note. It is not exported, so only BabbleScribe's own notification can start it and
 * the note id it carries is the app's own. `MainActivity` is exported and never reads a note id (see `MainActivityRoutingTest`); this hands the id to
 * [OpenNote] in the process and then opens Notes, which opens the note once. A bad id opens Notes only.
 */
class OpenNoteActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val note = runCatching { intent.getStringExtra(EXTRA_NOTE) }.getOrNull()?.takeIf { ID.matches(it) }
        val recorder = note != null && recorderHolds(note, runCatching { intent.getBooleanExtra(EXTRA_RETRY, false) }.getOrDefault(false))
        if (!recorder) note?.let { OpenNote.request(it) }
        if (runCatching { intent.getBooleanExtra(EXTRA_LIST, false) }.getOrDefault(false)) OpenNote.requestList()
        startActivity(Intent(this, MainActivity::class.java).putExtra("screen", if (recorder) Routes.STUDIO else Routes.HISTORY).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    /**
     * Whether the notice leads to the Recorder while it still holds that take: for edits typed there and not saved, which the note page would not
     * show, and, for a notice that asked for Retry polishing ([retry]), for that retry, which exists only there. Read at the tap.
     */
    private fun recorderHolds(note: String, retry: Boolean): Boolean {
        val state = RecordingRuntime.peek()?.state?.value ?: return false
        return state.entryId == note && (state.draftDirty || retry && (state.cleanupRetry || state.phase == StudioPhase.PROCESSING))
    }

    companion object {
        const val EXTRA_NOTE = "note"
        /** Polishing failed for this take: lead to the Recorder if it still holds it. */
        const val EXTRA_RETRY = "retry_polishing"
        /** Open the Notes list itself, even over an open note. Used by the failure notice of a shared file. */
        const val EXTRA_LIST = "list"
        private val ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
