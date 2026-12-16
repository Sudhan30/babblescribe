package dev.sudharsana.babbleflow

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.components.DockItem
import dev.sudharsana.babbleflow.ui.components.DockRows
import dev.sudharsana.babbleflow.ui.components.fitLabelSize
import dev.sudharsana.babbleflow.ui.components.fitsWithoutCutting
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.Spacing
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * The note page dock (Copy, Share, Transcribe again, Tools): every label stays on one line where it fits, is never cut, and the dock order mirrors in a right to left layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteDockLabelsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = compose.activity

    private val tags = listOf("dock-copy" to R.string.note_copy, "dock-share" to R.string.note_share, "transcribe-again" to R.string.note_transcribe_again, "dock-tools" to R.string.note_tools)
    private val icons = listOf(Icons.Rounded.ContentCopy, Icons.Rounded.Share, Icons.Rounded.GraphicEq, Icons.Rounded.Tune)

    private fun label(tag: String, language: String): String {
        val c = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
        return app.createConfigurationContext(c).getString(tags.first { it.first == tag }.second)
    }

    private class Case(val language: String, val widthDp: Int, val fontScale: Float)

    private var width by mutableIntStateOf(360)
    private var fontScale by mutableFloatStateOf(1f)
    private var language by mutableStateOf("en")
    private var enabled by mutableStateOf(true)
    private var compact by mutableStateOf(false)

    private fun showDock() {
        compose.setContent {
            BabbleFlowTheme(false) {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                    Column(Modifier.width(width.dp).padding(horizontal = Spacing.s8)) {
                        DockRows(tags.mapIndexed { i, (tag, _) -> DockItem(icons[i], label(tag, language), {}, tag, enabled = enabled) }, compact)
                    }
                }
            }
        }
    }

    private fun layoutOf(tag: String): TextLayoutResult {
        val node = compose.onNode(hasText(label(tag, language)) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNode()
        val out = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.single()
    }

    private fun describe(tag: String) = layoutOf(tag).let { "${it.layoutInput.text.text} lines=${it.lineCount} overflow=${it.hasVisualOverflow} font=${it.layoutInput.style.fontSize} box=${it.size} content=${it.multiParagraph.width}x${it.multiParagraph.height} cell=${compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.size}" }

    private fun assertDockFits(case: Case) {
        language = case.language; width = case.widthDp; fontScale = case.fontScale
        compose.waitForIdle()
        val where = "${case.language} at ${case.widthDp}dp, font scale ${case.fontScale}"
        for ((tag, _) in tags) {
            val l = layoutOf(tag)
            // Not hasVisualOverflow: a centred label is laid out at the width of its cell and shown narrower, which that flag reads as overflow.
            assertFalse("$where: text dropped past the last line: ${describe(tag)}", l.multiParagraph.didExceedMaxLines)
            assertFalse("$where: the label is taller than its cell: ${describe(tag)}", l.didOverflowHeight)
            assertTrue("$where: more than two lines: ${describe(tag)}", l.lineCount <= 2)
            for (line in 0 until l.lineCount) {
                val lineWidth = l.getLineRight(line) - l.getLineLeft(line)
                assertTrue("$where: a line is wider than its room ($lineWidth > ${l.layoutInput.constraints.maxWidth}): ${describe(tag)}", lineWidth <= l.layoutInput.constraints.maxWidth + 0.5f)
            }
            // A word that does not fit its line is broken in the middle (the line ends inside it): that cuts the word even though nothing overflows.
            // Japanese and Chinese have no spaces, so a line may end after any character there.
            if (case.language != "ja" && case.language != "zh-CN") {
                val text = l.layoutInput.text.text
                for (line in 0 until l.lineCount - 1) {
                    val end = l.getLineEnd(line, visibleEnd = false)
                    assertTrue("$where: a word is broken across lines: ${describe(tag)}", end >= text.length || text[end - 1] == ' ' || text[end] == ' ')
                }
            }
        }
        val heights = tags.map { compose.onNodeWithTag(it.first).fetchSemanticsNode().boundsInRoot.height }
        assertTrue("$where: dock actions differ in height $heights", heights.max() - heights.min() < 1f)
        for ((tag, _) in tags) {
            val b = compose.onNodeWithTag(tag).fetchSemanticsNode().touchBoundsInRoot
            assertTrue("$where: $tag is under 48dp (${b.height}px high)", b.height >= 48 * app.resources.displayMetrics.density)
        }
    }

    private fun matrix(language: String) {
        showDock()
        for (w in listOf(320, 360, 411)) for (fs in listOf(1.0f, 1.3f, 2.0f)) assertDockFits(Case(language, w, fs))
    }

    @Test fun `en labels are never cut`() = matrix("en")
    @Test fun `es labels are never cut`() = matrix("es")
    @Test fun `fr labels are never cut`() = matrix("fr")
    @Test fun `it labels are never cut`() = matrix("it")
    @Test fun `ja labels are never cut`() = matrix("ja")
    @Test fun `pt-BR labels are never cut`() = matrix("pt-BR")
    @Test fun `ru labels are never cut`() = matrix("ru")
    @Test fun `tr labels are never cut`() = matrix("tr")
    @Test fun `zh-CN labels are never cut`() = matrix("zh-CN")

    @Test fun `in English at 360dp and normal text every dock label is on exactly one line`() {
        showDock()
        width = 360; fontScale = 1f; language = "en"
        compose.waitForIdle()
        for ((tag, _) in tags) assertEquals("${describe(tag)}", 1, layoutOf(tag).lineCount)
        // One line high, not two: the shrunk label does not leave a second line of room under it.
        val heights = tags.map { compose.onNodeWithTag(it.first).fetchSemanticsNode().boundsInRoot.height }
        assertTrue("dock actions are one line high $heights", heights.all { it <= 57 * app.resources.displayMetrics.density })
    }

    @Test fun `the icon only form keeps the 48dp target and the same height`() {
        showDock()
        compact = true; width = 320; fontScale = 2f
        compose.waitForIdle()
        val heights = tags.map { compose.onNodeWithTag(it.first).fetchSemanticsNode().touchBoundsInRoot.height }
        assertTrue("icon only actions differ in height $heights", heights.max() - heights.min() < 1f)
        assertTrue("icon only actions under 48dp $heights", heights.min() >= 48 * app.resources.displayMetrics.density)
    }

    // ---- the size a label is given ----

    private val smallest = BAR_LABEL_MIN_SP.sp

    @Test fun `a label gets the largest size that keeps it whole, one line first, then two lines at the largest size that breaks no word`() {
        lateinit var measurer: TextMeasurer
        var style = androidx.compose.ui.text.TextStyle.Default
        compose.setContent { BabbleFlowTheme(false) { measurer = rememberTextMeasurer(); style = MaterialTheme.typography.labelMedium } }
        compose.waitForIdle()
        val max = style.fontSize.value
        fun laid(label: String, size: Float, widthPx: Int) = measurer.measure(label, style.copy(fontSize = size.sp), maxLines = 2, constraints = Constraints(maxWidth = widthPx))
        var oneLine = 0; var twoLines = 0; var smaller = 0
        for (language in listOf("en", "es", "fr", "it", "ja", "pt-BR", "ru", "tr", "zh-CN")) for ((tag, _) in tags) for (widthPx in 60..400 step 4) {
            val label = label(tag, language)
            val picked = fitLabelSize(measurer, label, style, smallest, widthPx).value
            assertTrue("$label at $widthPx: $picked is out of range", picked >= smallest.value && picked <= max)
            val steps = generateSequence(max) { it - 0.5f }.takeWhile { it >= smallest.value }.toList()
            val oneLineSizes = steps.filter { laid(label, it, widthPx).lineCount == 1 }
            if (oneLineSizes.isNotEmpty()) {
                assertEquals("$label at $widthPx: the largest size that fits one line", oneLineSizes.first(), picked, 0.01f); oneLine++
            } else {
                val whole = steps.filter { laid(label, it, widthPx).fitsWithoutCutting() }
                if (whole.isNotEmpty()) {
                    assertEquals("$label at $widthPx: the largest size that wraps without cutting a word", whole.first(), picked, 0.01f)
                    twoLines++; if (picked < max) smaller++
                } else assertEquals("$label at $widthPx: nothing fits, so the smallest size", smallest.value, picked, 0.01f)
            }
        }
        // The sweep must reach each of the three outcomes, or it proves nothing about them.
        assertTrue("one line outcomes: $oneLine", oneLine > 50); assertTrue("two line outcomes: $twoLines", twoLines > 50); assertTrue("two lines below the normal size: $smaller", smaller > 5)
    }

    // ---- right to left ----

    private fun showDockIn(layoutDirection: LayoutDirection) {
        compose.setContent {
            BabbleFlowTheme(false) {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalLayoutDirection provides layoutDirection, LocalDensity provides Density(d.density, fontScale)) {
                    Column(Modifier.width(width.dp)) { DockRows(tags.mapIndexed { i, (tag, _) -> DockItem(icons[i], label(tag, "en"), {}, tag) }, false) }
                }
            }
        }
    }

    private fun box(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun assertOrder(direction: LayoutDirection, twoRows: Boolean) {
        showDockIn(direction)
        compose.waitForIdle()
        val where = "$direction, ${if (twoRows) "two rows" else "one row"}"
        val (copy, share, again, tools) = tags.map { box(it.first) }
        // Cells in the first row. In two rows form the first row holds Copy and Share, the second Transcribe again and Tools.
        if (twoRows) assertTrue("$where: the second row is under the first", again.top > copy.top && tools.top > share.top)
        else assertTrue("$where: all four share one row", listOf(copy, share, again, tools).all { it.top == copy.top })
        val first = copy; val second = share
        val rowStart = if (twoRows) listOf(copy, share) else listOf(copy, share, again, tools)
        if (direction == LayoutDirection.Ltr) {
            assertTrue("$where: Copy sits at the left edge $first", first.left < 1f)
            assertTrue("$where: the next action is to the right of Copy", second.left > first.left)
            assertTrue("$where: the last cell of the first row ends at the right edge", rowStart.last().right > width * app.resources.displayMetrics.density - 1f)
            if (!twoRows) assertTrue("$where: Tools is the rightmost", tools.left > again.left)
        } else {
            val widthPx = width * app.resources.displayMetrics.density
            assertTrue("$where: Copy sits at the right edge $first", first.right > widthPx - 1f)
            assertTrue("$where: the next action is to the left of Copy", second.right < first.right)
            assertTrue("$where: the last cell of the first row ends at the left edge", rowStart.last().left < 1f)
            if (!twoRows) assertTrue("$where: Tools is the leftmost", tools.left < again.left && tools.left < 1f)
            else assertTrue("$where: Tools is under Share, at the left", tools.left < 1f && again.right > widthPx - 1f)
        }
    }

    @Test fun `left to right, one row, Copy is at the left and Tools at the right`() { width = 360; fontScale = 1f; assertOrder(LayoutDirection.Ltr, twoRows = false) }
    @Test fun `right to left, one row, Copy is at the right and Tools at the left`() { width = 360; fontScale = 1f; assertOrder(LayoutDirection.Rtl, twoRows = false) }
    @Test fun `left to right, two rows, Copy is at the left of the first row`() { width = 360; fontScale = 2f; assertOrder(LayoutDirection.Ltr, twoRows = true) }
    @Test fun `right to left, two rows, Copy is at the right of the first row and Tools at the left of the second`() { width = 360; fontScale = 2f; assertOrder(LayoutDirection.Rtl, twoRows = true) }
}
