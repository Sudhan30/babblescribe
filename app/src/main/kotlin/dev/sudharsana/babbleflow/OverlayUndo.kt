package dev.sudharsana.babbleflow

import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import java.security.MessageDigest

/**
 * ADR-010 BW-008, floating mic path: Undo for the words the overlay just pasted into another app's field. Pure rules, a one-token state machine
 * and a thin node seam, so every check runs against fake nodes. It adds no event type, flag or capability: it only reads the node the overlay
 * already holds and performs `ACTION_SET_TEXT` and `ACTION_SET_SELECTION`, which the insertion path already uses.
 *
 * The principle: Undo exists only for an insertion verified right after it happened (the field is exactly what the insertion should have made),
 * and at the tap the field is checked again, in order. Any doubt changes nothing. The token keeps a SHA-256 of the field text it expects, never the
 * text; the field text read before and after is dropped as soon as it is hashed or compared.
 */

/** What one read of a field shows. [text] is empty while the field shows its hint, so a hint is never mistaken for words. */
internal data class NodeView(
    val text: String, val hint: Boolean, val password: Boolean, val inputType: Int, val selStart: Int, val selEnd: Int,
    /** Styled text, links, chips or a web view: setting or cutting text there could lose more than the words, so Undo is never offered. */
    val rich: Boolean = false,
)

/** The few things Undo needs from an accessibility node. The real one wraps [AccessibilityNodeInfo]; tests use fakes. */
internal interface UndoNode {
    fun refresh(): Boolean
    fun view(): NodeView
    val windowId: Int
    fun sameAs(other: UndoNode): Boolean
    /** `ACTION_SET_TEXT`: the whole text of a plain field. Undo uses it only on a field verified plain, with the exact text re-checked just before. */
    fun setText(text: String): Boolean
    fun setSelection(start: Int, end: Int): Boolean
    fun copy(): UndoNode
    fun recycle()
}

/** Where the user is now, read at the Undo tap. */
internal interface UndoEnv {
    fun activeWindowId(): Int?
    fun focusedInput(): UndoNode?
}

/** What an insertion should have made of the field: only the caret, the words and a hash. */
internal class Expectation(val start: Int, val inserted: String, val hash: ByteArray, private val lead: Int = 0) {
    val length get() = inserted.length
    /** The dictated words, without the joining space in front of [inserted]. */
    val words get() = inserted.substring(lead)
    /** Never prints the words or the hash. */
    override fun toString() = "Expectation(start=$start, length=$length)"
}

internal class OverlayToken(
    val expectation: Expectation, val windowId: Int, val generation: Long, val privateTake: Boolean, val expiresAt: Long, val node: UndoNode,
) {
    val start get() = expectation.start
    val inserted get() = expectation.inserted
    val words get() = expectation.words
    override fun toString() = "OverlayToken(start=$start, length=${expectation.length}, windowId=$windowId, generation=$generation)"
}

internal enum class OverlayUndoResult { REMOVED, NO_TOKEN, EXPIRED, RICH, GENERATION_CHANGED, WINDOW_CHANGED, FOCUS_CHANGED, REFRESH_FAILED, PASSWORD, HINT, TEXT_CHANGED, CURSOR_MOVED, EDIT_REFUSED, UNCONFIRMED }

internal enum class VerifyStep { ARMED, RETRY, FAILED }

internal object OverlayUndoRules {
    const val UNDO_MS = 6_000L
    /** Binder limits and app read caps make the check unreliable past this. */
    const val MAX_UNITS = 8_000
    /** The field is refreshed at these delays after the paste before Undo is armed or refused. */
    val VERIFY_DELAYS_MS = longArrayOf(0L, 150L, 400L)

    fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    /** Password by flag or by input type: both refuse, since an app may mark only one. */
    fun passwordLike(v: NodeView) = v.password || FieldPolicy.from(v.inputType, 0, null).password

    /**
     * Decided before the paste, from the field as it is. A known, collapsed caret means the words are added and replace nothing; a hint counts
     * as an empty field with the caret at 0. The text read here is hashed into the expectation and not kept.
     */
    fun prepare(v: NodeView, inserted: String, lead: Int = 0): Expectation? {
        if (inserted.isEmpty() || inserted.length > MAX_UNITS || passwordLike(v) || v.rich) return null
        val s = if (v.hint && v.selStart < 0 && v.selEnd < 0) 0 else v.selStart
        val e = if (v.hint && v.selStart < 0 && v.selEnd < 0) 0 else v.selEnd
        if (s < 0 || s != e || s > v.text.length) return null
        val expected = v.text.substring(0, s) + inserted + v.text.substring(s)
        return Expectation(s, inserted, sha256(expected), lead)
    }

    /** After the paste: the field is exactly what the insertion should have made, and the caret is at the end of the words. */
    fun confirms(e: Expectation, v: NodeView): Boolean =
        !passwordLike(v) && !v.hint && !v.rich && v.selStart == e.start + e.length && v.selEnd == e.start + e.length && MessageDigest.isEqual(sha256(v.text), e.hash)
}

/** One token at a time. A new take, the next insertion, any window or focus change, screen off and expiry drop it. */
internal class OverlayUndo(private val clock: () -> Long) {
    private class Pending(val expectation: Expectation, val windowId: Int, val generation: Long, val privateTake: Boolean, val node: UndoNode) { var attempts = 0 }
    private var pending: Pending? = null
    private var armed: OverlayToken? = null

    val isLive get() = pending != null || armed != null
    val isPending get() = pending != null

    /** The token a tap may act on: armed and not expired. */
    fun token(): OverlayToken? = armed?.takeUnless { clock() >= it.expiresAt }

    /** Takes ownership of [node] (a copy of the target). Any earlier token is dropped first: a second insertion replaces it. */
    fun begin(expectation: Expectation, node: UndoNode, windowId: Int, generation: Long, privateTake: Boolean) {
        drop()
        pending = Pending(expectation, windowId, generation, privateTake, node)
    }

    /** One refresh of the field after the paste. The caller waits [OverlayUndoRules.VERIFY_DELAYS_MS] between calls. */
    fun verifyStep(): VerifyStep {
        val p = pending ?: return VerifyStep.FAILED
        val ok = p.node.refresh() && OverlayUndoRules.confirms(p.expectation, p.node.view())
        if (ok) {
            pending = null
            armed = OverlayToken(p.expectation, p.windowId, p.generation, p.privateTake, clock() + OverlayUndoRules.UNDO_MS, p.node)
            return VerifyStep.ARMED
        }
        p.attempts++
        if (p.attempts >= OverlayUndoRules.VERIFY_DELAYS_MS.size) { drop(); return VerifyStep.FAILED }
        return VerifyStep.RETRY
    }

    fun drop(): Boolean {
        val live = isLive
        pending?.node?.recycle(); armed?.node?.recycle()
        pending = null; armed = null
        return live
    }

    /** Drops the token when its time is up. */
    fun expireIfDue(): Boolean {
        val a = armed ?: return false
        if (clock() < a.expiresAt) return false
        drop(); return true
    }

    /** True while the user is still in the field the words went into. Read by the poller and by window events. */
    fun stillHere(env: UndoEnv): Boolean {
        val t = armed ?: return true
        if (env.activeWindowId() != t.windowId) return false
        val focus = env.focusedInput() ?: return false
        return try { focus.sameAs(t.node) } finally { focus.recycle() }
    }

    /**
     * The Undo tap. All checks, in order: the token is live (an expired one is reported as expired) and for this field generation; the active window
     * matches; the focused input is the token's node; the node refreshes; not a password; not rich text or a web view; not showing a hint; the text hashes
     * to what the insertion made; the inserted range is exactly the words; the caret is at the end of them. Just before the edit the field is read once more
     * and every one of those facts must still hold. Then one `ACTION_SET_TEXT` with the words removed (only on a field verified plain, so nothing but
     * characters can be lost) and one `ACTION_SET_SELECTION` to where the words began, and the field is read again: it must be exactly what removing the
     * words makes. Nothing else is read or written. No retry and no second edit; the token is spent whatever happens.
     */
    fun undo(env: UndoEnv, generation: Long): OverlayUndoResult {
        val held = armed
        if (held != null && clock() >= held.expiresAt) { drop(); return OverlayUndoResult.EXPIRED }
        val t = token() ?: run { drop(); return OverlayUndoResult.NO_TOKEN }
        armed = null   // spent from here on, whatever the outcome
        try {
            if (t.generation != generation) return OverlayUndoResult.GENERATION_CHANGED
            if (env.activeWindowId() != t.windowId) return OverlayUndoResult.WINDOW_CHANGED
            val focus = env.focusedInput() ?: return OverlayUndoResult.FOCUS_CHANGED
            val same = try { focus.sameAs(t.node) } finally { focus.recycle() }
            if (!same) return OverlayUndoResult.FOCUS_CHANGED
            if (!t.node.refresh()) return OverlayUndoResult.REFRESH_FAILED
            val v = t.node.view()
            if (OverlayUndoRules.passwordLike(v)) return OverlayUndoResult.PASSWORD
            if (v.rich) return OverlayUndoResult.RICH
            if (v.hint) return OverlayUndoResult.HINT
            val e = t.expectation
            if (!MessageDigest.isEqual(OverlayUndoRules.sha256(v.text), e.hash)) return OverlayUndoResult.TEXT_CHANGED
            if (e.start + e.length > v.text.length || v.text.substring(e.start, e.start + e.length) != e.inserted) return OverlayUndoResult.TEXT_CHANGED
            if (v.selStart != e.start + e.length || v.selEnd != e.start + e.length) return OverlayUndoResult.CURSOR_MOVED
            val end = e.start + e.length
            val removed = v.text.removeRange(e.start, end)
            // The last look, right before the edit: the same field, still plain, with the same text and the caret still at the end of the words.
            if (!t.node.refresh()) return OverlayUndoResult.REFRESH_FAILED
            val last = t.node.view()
            if (last.rich || last.hint || OverlayUndoRules.passwordLike(last)) return OverlayUndoResult.TEXT_CHANGED
            if (!MessageDigest.isEqual(OverlayUndoRules.sha256(last.text), e.hash) || last.selStart != end || last.selEnd != end) return OverlayUndoResult.TEXT_CHANGED
            if (!t.node.setText(removed)) return OverlayUndoResult.EDIT_REFUSED
            t.node.setSelection(e.start, e.start)
            if (!t.node.refresh()) return OverlayUndoResult.UNCONFIRMED
            return if (t.node.view().text == removed) OverlayUndoResult.REMOVED else OverlayUndoResult.UNCONFIRMED
        } finally { t.node.recycle() }
    }
}

/** The real node behind [UndoNode]. */
internal class AccessibilityUndoNode(private val node: AccessibilityNodeInfo) : UndoNode {
    override fun refresh() = node.refresh()
    override fun view(): NodeView {
        val hint = node.isShowingHintText
        return NodeView(if (hint) "" else node.text?.toString().orEmpty(), hint, node.isPassword, node.inputType, node.textSelectionStart, node.textSelectionEnd,
            rich = isRich(node))
    }
    override val windowId get() = node.windowId
    override fun sameAs(other: UndoNode) = other is AccessibilityUndoNode && node == other.node
    override fun setText(text: String) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_TEXT,
        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
    )
    override fun setSelection(start: Int, end: Int) = node.performAction(
        AccessibilityNodeInfo.ACTION_SET_SELECTION,
        Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        },
    )
    override fun copy(): UndoNode = AccessibilityUndoNode(AccessibilityNodeInfo.obtain(node))
    override fun recycle() { runCatching { node.recycle() } }
}

/**
 * Fields Undo must not rewrite, because `ACTION_SET_TEXT` could lose something the plain text does not show:
 * - web content: Chrome and WebView report a focused web field (rich editors included) as a plain `EditText` and expose no spans, so the signs are the
 *   HTML navigation actions, the Chrome extras and a WebView or Chromium ancestor;
 * - styled text, links, images and other visual spans (spell check, suggestion and easy-edit markers are not visual and do not count);
 * - U+FFFC, the placeholder under inline images. App-defined spans (custom emoji, stickers, mention chips) never cross the accessibility boundary,
 *   so a custom mention chip cannot be seen: it arrives as plain text and Undo cannot tell;
 * - a single-line field whose text holds a line break, since the node text is the displayed form and Undo would flatten it.
 */
internal fun isRich(node: AccessibilityNodeInfo): Boolean {
    if (isWebNode(node)) return true
    val raw = node.text ?: return false
    // U+FEFF: a single-line field shows "\r" as U+FEFF and "\n" as a space, so a line break there is only visible as U+FEFF. A line break shown as a
    // space cannot be told from a space, which stays a known limit.
    if (raw.contains('\uFFFC') || raw.contains('\uFEFF')) return true
    val type = node.inputType
    if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && type and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0 &&
        raw.any { it == '\n' || it == '\r' }) return true
    val text = raw as? android.text.Spanned ?: return false
    return text.getSpans(0, text.length, Any::class.java).any { span ->
        span !is android.text.style.SuggestionSpan && span !is android.text.style.LocaleSpan && span.javaClass.simpleName !in NON_VISUAL_SPANS &&   // hidden or newer than minSdk: matched by name
            span !is android.text.style.EasyEditSpan &&
            (span is android.text.ParcelableSpan || span is android.text.style.ClickableSpan || span is android.text.style.ReplacementSpan || span is android.text.style.ImageSpan)
    }
}

private val NON_VISUAL_SPANS = setOf("SpellCheckSpan", "SuggestionRangeSpan")
private const val MAX_ANCESTORS = 64

/** Any failure while looking counts as web: Undo refuses rather than crash the service. [parentOf] is a seam for tests. */
internal fun isWebNode(node: AccessibilityNodeInfo, parentOf: (AccessibilityNodeInfo) -> AccessibilityNodeInfo? = { it.parent }): Boolean = try {
    webSigns(node, parentOf)
} catch (e: Exception) {
    true
}

private fun webSigns(node: AccessibilityNodeInfo, parentOf: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): Boolean {
    if (isWebClass(node.className)) return true
    if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT || it.id == AccessibilityNodeInfo.ACTION_PREVIOUS_HTML_ELEMENT }) return true
    // Chrome sets "AccessibilityNodeInfo.chromeRole"; Firefox (GeckoView) uses "AccessibilityNodeInfo.gecko..." keys.
    if (node.extras?.keySet()?.any { it.startsWith("AccessibilityNodeInfo.chrome") || it.startsWith("AccessibilityNodeInfo.gecko") } == true) return true
    var current: AccessibilityNodeInfo? = parentOf(node)
    var depth = 0
    while (current != null && depth < MAX_ANCESTORS) {
        val web = isWebClass(current.className)
        val next = if (web) null else parentOf(current)
        @Suppress("DEPRECATION") runCatching { current?.recycle() }
        if (web) return true
        current = next; depth++
    }
    @Suppress("DEPRECATION") runCatching { current?.recycle() }
    return false
}

private fun isWebClass(name: CharSequence?): Boolean {
    val n = name?.toString() ?: return false
    return n.contains("WebView") || n.startsWith("org.chromium.") || n.startsWith("org.mozilla.geckoview")
}
