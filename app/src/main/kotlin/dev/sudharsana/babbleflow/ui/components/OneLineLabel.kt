package dev.sudharsana.babbleflow.ui.components

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * The font size for a short label that is never cut, shown with `maxLines = 2` in [maxWidthPx] pixels. In this order it picks:
 *
 *  1. the largest size from the size of [style] down to [min] (in 0.5sp steps) at which the whole label fits on one line;
 *  2. otherwise the largest size at which it fits on two lines without ending a line in the middle of a word, so it wraps at its normal size where it
 *     can (a word wider than the line would be broken mid word, which cuts it);
 *  3. otherwise [min].
 *
 * Unlike `TextAutoSize.StepBased` with `maxLines = 1`, it never shrinks a label that wraps well and never ends in an ellipsis. The size is worked out
 * with a [TextMeasurer] before the label is composed, so the row that holds it can read the label's real height (an auto sizing Text reports the
 * height of its largest size to a parent that asks for intrinsic heights).
 */
internal fun fitLabelSize(measurer: TextMeasurer, label: String, style: TextStyle, min: TextUnit, maxWidthPx: Int): TextUnit {
    fun layout(size: Float) = measurer.measure(label, style.copy(fontSize = size.sp), maxLines = 2, constraints = Constraints(maxWidth = maxWidthPx.coerceAtLeast(0)))
    val steps = generateSequence(style.fontSize.value) { it - STEP }.takeWhile { it >= min.value }.toList()
    steps.firstOrNull { size -> layout(size).lineCount == 1 }?.let { return it.sp }
    steps.firstOrNull { size -> layout(size).fitsWithoutCutting() }?.let { return it.sp }
    return min
}

private const val STEP = 0.5f

/** True when the label shows whole: no text is dropped past the last allowed line and no line ends in the middle of a word. */
internal fun TextLayoutResult.fitsWithoutCutting(): Boolean = !multiParagraph.didExceedMaxLines && !breaksAWord()

/** True when a line ends between two letters of one word. Ideographs and kana may break between any two characters, so they never count. */
private fun TextLayoutResult.breaksAWord(): Boolean {
    val text = layoutInput.text.text
    for (line in 0 until lineCount - 1) {
        val end = getLineEnd(line, visibleEnd = false)
        if (end in 1 until text.length && text[end - 1].isWordPart() && text[end].isWordPart()) return true
    }
    return false
}

private fun Char.isWordPart(): Boolean =
    isLetterOrDigit() && Character.UnicodeScript.of(code).let { it != Character.UnicodeScript.HAN && it != Character.UnicodeScript.HIRAGANA && it != Character.UnicodeScript.KATAKANA }
