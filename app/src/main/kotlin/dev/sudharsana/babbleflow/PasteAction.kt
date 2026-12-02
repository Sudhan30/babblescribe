package dev.sudharsana.babbleflow

import java.util.Locale

/** One way to put text into another app's field, in the order to try it. */
internal sealed interface PasteStep {
    /** The standard [android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE]. */
    data object Standard : PasteStep

    /** Our own text set at the selection: no app side effects. */
    data object SetText : PasteStep

    /** An app's own action whose label is exactly "paste". */
    data class Custom(val id: Int) : PasteStep
}

/** [safety] Framework action ids are never an app's own action, whatever its
 * label says: the legacy ids are single bits up to 1 shl 21 (ACTION_SET_TEXT,
 * ACTION_CUT...), and android.R.id actions sit in package 0x01 (0x0102xxxx).
 * App ids carry their own package byte (0x7f and up), so only those pass. */
private fun isAppOwnActionId(id: Int): Boolean = (id ushr 24) !in 0..1

/** [safety] Orders the attempts for a field: the standard paste, then our own
 * set text, and only then an app's custom action, and only when its id is the
 * app's own and its label, trimmed and case folded, is exactly "paste". "Paste
 * and go" or "Paste and send" could do something the user did not ask for in
 * another app, and a framework action an app relabels "Paste" could empty the
 * field or overwrite the clipboard. [customActions] are (id, label) pairs. */
internal fun pasteStepsFor(customActions: List<Pair<Int, CharSequence?>>): List<PasteStep> =
    listOf(PasteStep.Standard, PasteStep.SetText) + customActions
        .filter { (id, label) ->
            isAppOwnActionId(id) && label?.toString()?.trim()?.lowercase(Locale.ROOT) == "paste"
        }
        .map { (id, _) -> PasteStep.Custom(id) }
