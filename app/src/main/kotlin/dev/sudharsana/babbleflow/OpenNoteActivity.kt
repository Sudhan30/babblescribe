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
        runCatching { intent.getStringExtra(EXTRA_NOTE) }.getOrNull()?.takeIf { ID.matches(it) }?.let { OpenNote.request(it) }
        if (runCatching { intent.getBooleanExtra(EXTRA_LIST, false) }.getOrDefault(false)) OpenNote.requestList()
        startActivity(Intent(this, MainActivity::class.java).putExtra("screen", Routes.HISTORY).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
    }

    companion object {
        const val EXTRA_NOTE = "note"
        /** Open the Notes list itself, even over an open note. Used by the failure notice of a shared file. */
        const val EXTRA_LIST = "list"
        private val ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
