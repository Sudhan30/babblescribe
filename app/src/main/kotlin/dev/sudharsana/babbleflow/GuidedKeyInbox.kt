package dev.sudharsana.babbleflow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Where a key selected on a provider's page waits for the connection editor (guided connect design, section 5). It lives in memory only and is never
 * written to disk, saved state, a log or the clipboard. The editor [take]s the text once; taking it clears it. [BrowserPanel.endSession] clears it too.
 */
internal object GuidedKeyInbox {
    private val waiting = MutableStateFlow<String?>(null)

    /** The text waiting for an editor, or null. The editor watches this and calls [take]. */
    val pending: StateFlow<String?> get() = waiting

    /** Leaves [text] for the editor. A newer selection replaces an older one. */
    fun put(text: String) { waiting.value = text }

    /** Returns the waiting text and clears it, so a second call gets null. */
    fun take(): String? = waiting.getAndUpdate { null }

    /** Drops anything waiting. */
    fun clear() { waiting.value = null }
}
