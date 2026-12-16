package dev.sudharsana.babbleflow

import android.view.View
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult

/** One thing wrong with the layout of the screen that is up now. [text] is the words of the node, cut to 60 characters. */
internal data class LayoutFinding(val kind: String, val text: String) {
    fun key(route: String) = "$route|$kind|$text"
}

/**
 * What the layout audit looks for on the screen that is up now, across every open window (a dialog or a sheet is its own window, and Compose's test
 * tree includes it):
 *
 * * `cutoff`: a text that ran out of its line limit and was ellipsized or cut;
 * * `height`: a text whose paragraph is taller than the box it was given, so the last line is clipped;
 * * `width`: a line of text wider than its box;
 * * `midword`: a line that breaks inside a word (the box was narrower than the word). Chinese, Japanese and Korean text breaks between characters by rule
 *   and is not flagged;
 * * `offscreen`: a control that sticks out of the left or right edge of its window, outside a row that scrolls sideways.
 */
internal object LayoutFindings {
    /**
     * Only the nodes at or under a node tagged [rootTag], when it is given. A pop-up is audited alone this way: the screen behind it is a window of the same
     * tree and is already audited under its own surface name, so without the scope its findings would be reported a second time under the pop-up's name.
     */
    fun collect(rule: ComposeTestRule, rootTag: String? = null): List<LayoutFinding> {
        val found = linkedSetOf<LayoutFinding>()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().filter { within(it, rootTag) }.forEach { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val label = words(node)
            layouts.forEach { r -> textKinds(r).forEach { found += LayoutFinding(it, label) } }
        }
        rule.onAllNodes(hasClickAction() or isToggleable(), useUnmergedTree = false).fetchSemanticsNodes().filter { within(it, rootTag) }.forEach { node ->
            if (pushedOffTheSide(node)) found += LayoutFinding("offscreen", words(node).ifBlank { "(control without words)" })
        }
        return found.toList()
    }

    /** True when [rootTag] is null, or when [node] is a node with that test tag or sits under one. */
    internal fun within(node: SemanticsNode, rootTag: String?): Boolean {
        if (rootTag == null) return true
        var up: SemanticsNode? = node
        while (up != null) { if (up.config.getOrNull(SemanticsProperties.TestTag) == rootTag) return true; up = up.parent }
        return false
    }

    internal fun textKinds(r: TextLayoutResult): List<String> {
        val kinds = mutableListOf<String>()
        val paragraph = r.multiParagraph
        if (paragraph.didExceedMaxLines) kinds += "cutoff"
        if (paragraph.height > r.size.height + 1) kinds += "height"
        if ((0 until r.lineCount).any { r.getLineRight(it) - r.getLineLeft(it) > r.size.width + 1 }) kinds += "width"
        val text = r.layoutInput.text.text
        if ((0 until r.lineCount - 1).any { line ->
                val end = r.getLineEnd(line)
                end in 1 until text.length && breaksInsideWord(text[end - 1], text[end])
            }
        ) kinds += "midword"
        return kinds
    }

    private fun breaksInsideWord(before: Char, after: Char) =
        before.isLetterOrDigit() && after.isLetterOrDigit() && !isCjk(before) && !isCjk(after)

    private fun isCjk(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> true
        else -> false
    }

    private fun pushedOffTheSide(node: SemanticsNode): Boolean {
        val window = (node.root as? View)?.width ?: return false
        var up: SemanticsNode? = node.parent
        while (up != null) {
            if (up.config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange) != null) return false
            up = up.parent
        }
        val b = node.boundsInRoot
        return b.width > 0f && (b.left < -1f || b.right > window + 1f)
    }

    internal fun words(node: SemanticsNode): String {
        val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
        val described = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
        return stable(text ?: described ?: "").take(60)
    }

    private val monthOrWeekday = Regex("""\b(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\b|\b(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)(?=,)""")

    /**
     * The words of a node with everything that depends on the clock replaced, so the same problem has the same name on any day and at any hour:
     * numbers (with a decimal part or a trailing k), "Today" and "Yesterday", month names and a weekday before a comma. The fixture notes are made "now minus some hours", so their dates move.
     */
    internal fun stable(raw: String): String = raw.replace('\n', ' ').replace(monthOrWeekday, "DATE").replace(Regex("""\b(?:Today|Yesterday)\b"""), "DAY").replace(Regex("""\d+(?:[.,]\d+)?k?"""), "#")
}
