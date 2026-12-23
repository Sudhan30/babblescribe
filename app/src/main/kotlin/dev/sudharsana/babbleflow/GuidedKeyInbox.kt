package dev.sudharsana.babbleflow

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Where a key selected on a provider's page waits for the connection editor (guided connect design, section 5). It lives in memory only and is never
 * written to disk, saved state, a log or the clipboard. The editor [take]s the text once; taking it clears it. [BrowserPanel.endSession] clears it too.
 */
internal object GuidedKeyInbox {
    /** A waiting text and where it came from. A plain class, so no toString ever prints the text. */
    class Waiting(val text: String, val fromSignIn: Boolean)

    @Volatile private var signInText: String? = null
    private val waiting = MutableStateFlow<String?>(null)

    /** The text waiting for an editor, or null. The editor watches this and calls [take]. */
    val pending: StateFlow<String?> get() = waiting

    /** Leaves [text] for the editor. A newer selection replaces an older one. [fromSignIn] marks a key that Sign in with OpenRouter made. */
    @Synchronized fun put(text: String, fromSignIn: Boolean = false) {
        signInText = if (fromSignIn) text else null
        waiting.value = text
    }

    /** Returns the waiting text with its source and clears it, so a second call gets null. */
    @Synchronized fun takeWaiting(): Waiting? {
        val fromSignIn = signInText
        signInText = null
        return waiting.getAndUpdate { null }?.let { Waiting(it, it == fromSignIn) }
    }

    /** Returns the waiting text and clears it, so a second call gets null. */
    fun take(): String? = takeWaiting()?.text

    /** Drops anything waiting. */
    @Synchronized fun clear() {
        signInText = null
        waiting.value = null
    }
}
