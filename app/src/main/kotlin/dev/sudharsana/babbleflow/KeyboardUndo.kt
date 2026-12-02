package dev.sudharsana.babbleflow

import android.view.inputmethod.InputConnection

/**
 * ADR-010 BW-008, voice keyboard path: Undo for the words the keyboard just inserted. Pure rules and one small state machine, no Android types,
 * so every table is testable on the JVM. The inserted words are held in memory only and are never logged, stored or shown.
 *
 * The principle: Undo exists only for an insertion the keyboard verified right after it happened (the selection moved to exactly the end of
 * the inserted words), and at the tap the text before the cursor is read back and must equal the inserted words exactly. Any doubt deletes nothing.
 */

/** The caret as `onUpdateSelection` last reported it. [composing] is true while the field holds a composing region. */
internal data class Caret(val start: Int, val end: Int, val composing: Boolean = false) {
    val collapsed get() = start >= 0 && start == end
}

/** The words just inserted, and where. [expiresAt] is the end of the Undo window. */
internal class InsertToken(val sessionId: String, val start: Int, val inserted: String, val ephemeral: Boolean, val expiresAt: Long, val generation: Long = 0L) {
    val length get() = inserted.length
    /** Never prints the words. */
    override fun toString() = "InsertToken(sessionId=$sessionId, start=$start, length=$length)"
}

/** What the host did when asked to remove the words. */
internal enum class UndoOutcome { DELETED, MISMATCH, REFUSED, NO_CONNECTION }

internal object KeyboardUndoRules {
    const val UNDO_MS = 6_000L
    /** After the commit, the caret must report the end of the inserted words within this time or no Undo is offered. */
    const val ARM_MS = 500L
    /** After the delete, the caret must report the start again within this time. */
    const val CONFIRM_MS = 500L
    /** Binder limits and app read caps make the read back unreliable past this. */
    const val MAX_UNITS = 8_000

    /**
     * Whether an insertion of [length] UTF-16 units may be undone later. Decided before the commit. A known, collapsed caret means the words
     * will be added, never replace a selection; a composing region would be replaced too.
     */
    fun mayArm(caret: Caret?, field: FieldPolicy, length: Int): Boolean =
        caret != null && caret.collapsed && !caret.composing && !field.password && !field.typeNull && length in 1..MAX_UNITS

    /** After the commit: the caret has moved to exactly the end of the inserted words, soon enough. */
    fun confirmsInsertion(start: Int, length: Int, newStart: Int, newEnd: Int, elapsedMs: Long) =
        newStart == start + length && newEnd == start + length && elapsedMs in 0..ARM_MS

    /** At the Undo tap: the text read before the cursor is the inserted words, exactly. The read text is not kept. */
    fun matches(read: CharSequence?, inserted: String) = read != null && read.length == inserted.length && read.toString() == inserted

    /** After the delete: the caret is back where the insertion began. */
    fun confirmsRemoval(start: Int, newStart: Int, newEnd: Int) = newStart == start && newEnd == start

    fun expired(now: Long, token: InsertToken) = now >= token.expiresAt

    /** At the tap: still the field the words went into, and the field is still live and not a password. */
    fun mayUndoHere(tokenGeneration: Long, currentGeneration: Long, inputActive: Boolean, field: FieldPolicy) =
        tokenGeneration == currentGeneration && inputActive && !field.password && !field.typeNull
}

/** What a selection update meant to the Undo state. */
internal enum class UndoEvent { NONE, ARMED, DROPPED, REMOVED_CONFIRMED, REMOVAL_UNCONFIRMED }

/**
 * One token at a time. States: nothing, an insertion waiting for its confirming caret update (pending), an armed token, and a removal waiting
 * for its confirming caret update. Every other event drops the token.
 */
internal class KeyboardUndo(private val clock: () -> Long) {
    private class Pending(val token: InsertToken, val since: Long)
    private var pending: Pending? = null
    private var armed: InsertToken? = null
    private var removing: Pair<InsertToken, Long>? = null

    val isLive get() = armed != null || pending != null || removing != null
    val isArmed get() = armed != null

    /** The token a tap may act on: armed and not expired. */
    fun token(): InsertToken? = armed?.takeUnless { KeyboardUndoRules.expired(clock(), it) }

    /** A commit just succeeded: wait for the caret to confirm it. Replaces any earlier token (a second insertion). */
    fun inserted(sessionId: String, start: Int, inserted: String, ephemeral: Boolean, generation: Long = 0L) {
        drop()
        pending = Pending(InsertToken(sessionId, start, inserted, ephemeral, 0L, generation), clock())
    }

    /** The caret moved. Anything but the expected move drops the token. */
    fun onSelection(newStart: Int, newEnd: Int): UndoEvent {
        removing?.let { (token, since) ->
            removing = null
            return if (KeyboardUndoRules.confirmsRemoval(token.start, newStart, newEnd) && clock() - since in 0..KeyboardUndoRules.CONFIRM_MS) UndoEvent.REMOVED_CONFIRMED else UndoEvent.REMOVAL_UNCONFIRMED
        }
        pending?.let { p ->
            pending = null
            val t = p.token
            if (!KeyboardUndoRules.confirmsInsertion(t.start, t.length, newStart, newEnd, clock() - p.since)) return UndoEvent.DROPPED
            armed = InsertToken(t.sessionId, t.start, t.inserted, t.ephemeral, clock() + KeyboardUndoRules.UNDO_MS, t.generation)
            return UndoEvent.ARMED
        }
        return if (armed != null) { armed = null; UndoEvent.DROPPED } else UndoEvent.NONE
    }

    /** The Undo tap is going to remove the words: the token is spent either way, and the removal waits for its caret update. */
    fun beginRemoval(): InsertToken? {
        val t = armed ?: return null
        if (KeyboardUndoRules.expired(clock(), t)) { armed = null; return null }
        armed = null
        removing = t to clock()
        return t
    }

    /** True when a token or a wait was live. */
    fun drop(): Boolean {
        val live = isLive
        pending = null; armed = null; removing = null
        return live
    }

    /** The confirming caret update did not come in time. Returns what was being waited for. */
    fun timedOut(): UndoEvent {
        val now = clock()
        pending?.let { if (now - it.since >= KeyboardUndoRules.ARM_MS) { pending = null; return UndoEvent.DROPPED } }
        removing?.let { (_, since) -> if (now - since >= KeyboardUndoRules.CONFIRM_MS) { removing = null; return UndoEvent.REMOVAL_UNCONFIRMED } }
        armed?.let { if (KeyboardUndoRules.expired(now, it)) { armed = null; return UndoEvent.DROPPED } }
        return UndoEvent.NONE
    }
    val waitingForRemoval get() = removing != null
}

/**
 * In one batch edit: read the text before the cursor up to the length of [inserted], and delete exactly that many units only when it equals
 * [inserted]. This is the only time the keyboard reads more than one character, and only on an Undo tap. The read text is compared and dropped
 * at once; it is never logged or kept.
 */
internal fun undoOnConnection(ic: InputConnection, inserted: String): UndoOutcome {
    ic.beginBatchEdit()
    try {
        if (!KeyboardUndoRules.matches(ic.getTextBeforeCursor(inserted.length, 0), inserted)) return UndoOutcome.MISMATCH
        return if (ic.deleteSurroundingText(inserted.length, 0)) UndoOutcome.DELETED else UndoOutcome.REFUSED
    } finally { ic.endBatchEdit() }
}
