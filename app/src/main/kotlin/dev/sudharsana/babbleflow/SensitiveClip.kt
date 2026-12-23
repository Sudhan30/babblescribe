package dev.sudharsana.babbleflow

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/**
 * Copies a secret to the clipboard marked sensitive (Android hides it from previews and suggestions) and takes it back after [CLEAR_AFTER_MS].
 * The clip is cleared only if it is still ours, found by its label, so something the user copied meanwhile is left alone. The timer lives in
 * this process: if the process dies first, the sensitive mark is what protects the clip.
 *
 * **Android 10 and later let only the app in front read the clipboard**, so the timer may fire while the app is in the background and find
 * nothing it can read. A clip we copied therefore stays on a pending list until it is cleared, found to be someone else's, and
 * [clearPending] is called when the app comes back to the front (once the minute is up) and when the password dialog closes (at once).
 * The device check for this is in docs/RELEASING.md.
 */
internal object SensitiveClip {
    const val CLEAR_AFTER_MS = 60_000L
    const val PASSWORD_LABEL = "BabbleScribe backup password"

    /** Labels of clips we put on the clipboard and have not seen cleared, with the time they were copied. */
    private val pending = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The number of the newest copy under each label: only its timer clears it, so an older timer never cuts a newer copy short. */
    private val newest = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val copies = java.util.concurrent.atomic.AtomicLong()

    fun copy(context: Context, label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text).apply {
            description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        })
        pending[label] = System.currentTimeMillis()
        val app = context.applicationContext
        val copy = copies.incrementAndGet()
        newest[label] = copy
        Handler(Looper.getMainLooper()).postDelayed({ if (newest[label] == copy) clearIfStillOurs(app, label) }, CLEAR_AFTER_MS)
    }

    /**
     * True when the clipboard still held a clip with [label] and it was cleared. When the clipboard cannot be read (the app is in the background
     * on Android 10 or later, or it is empty) nothing is cleared and the clip stays pending. A readable clip with another label is not ours:
     * it is left alone and no longer pending.
     */
    fun clearIfStillOurs(context: Context, label: String): Boolean {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val description = describe(clipboard) ?: return false
        if (description.label?.toString() != label) {
            pending.remove(label)
            return false
        }
        clipboard.clearPrimaryClip()
        pending.remove(label)
        return true
    }

    /**
     * Tries again for every clip still pending: [onlyExpired] limits it to the ones copied more than [CLEAR_AFTER_MS] ago (the app came back to
     * the front), otherwise all of them (the dialog closed). Returns true if any was cleared.
     */
    fun clearPending(context: Context, onlyExpired: Boolean): Boolean {
        val now = System.currentTimeMillis()
        var cleared = false
        for ((label, at) in pending.entries.toList()) {
            if (onlyExpired && now - at < CLEAR_AFTER_MS) continue
            if (clearIfStillOurs(context, label)) cleared = true
        }
        return cleared
    }

    /**
     * The timestamp of whatever is on the clipboard now, read from its description only (no Android notice, and never the text), or null when it
     * cannot be read or is empty. The editor remembers this after a paste, so [clearIfUnchanged] can tell the pasted clip from a newer one.
     */
    fun currentTimestamp(context: Context): Long? {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return describe(clipboard)?.timestamp
    }

    /**
     * Clears the clipboard only if its item still has [timestamp], so a key pasted into the editor does not stay on the clipboard but something the
     * user copied since is left alone. Reads only the clip description. Returns true if it cleared. A null [timestamp] or an unreadable clipboard
     * clears nothing. The app never puts a key on the clipboard, so this is the only thing it does to a key's clip.
     */
    fun clearIfUnchanged(context: Context, timestamp: Long?): Boolean {
        if (timestamp == null) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val description = describe(clipboard) ?: return false
        if (description.timestamp != timestamp) return false
        clipboard.clearPrimaryClip()
        return true
    }

    /** How the clipboard's description is read; replaced in tests to model a clipboard the app may not read (background, Android 10+). */
    @androidx.annotation.VisibleForTesting internal var describe: (ClipboardManager) -> android.content.ClipDescription? = { it.primaryClipDescription }

    internal fun pendingLabels(): Set<String> = pending.keys.toSet()
}
