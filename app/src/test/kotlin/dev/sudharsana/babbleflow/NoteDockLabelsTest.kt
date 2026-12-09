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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.components.fitLabelSize
import dev.sudharsana.babbleflow.ui.components.fitsWithoutCutting
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChoiceTabs
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import dev.sudharsana.babbleflow.ui.theme.Spacing
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import kotlin.math.pow

/**
 * The note page dock (Copy, Share, Transcribe again, Tools): every label stays on one line where it fits, is never cut, and a disabled action and
 * disabled tabs wear the same colour as a disabled button.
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

    // ---- the one disabled colour ----

    private fun colorOf(text: String): Color {
        val node = compose.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
        val out = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(out)
        return out.single().layoutInput.style.color
    }

    @Test fun `a disabled dock action and disabled tabs wear the colour of a disabled button`() {
        var button = Color.Unspecified; var expected = Color.Unspecified; var ink = Color.Unspecified
        compose.setContent {
            BabbleFlowTheme(false) {
                expected = MaterialTheme.colorScheme.onSurfaceVariant; ink = MaterialTheme.colorScheme.onSurface
                Column {
                    PrimaryButton("Off button", {}, enabled = false)
                    ChoiceTabs(listOf("a" to "Chosen tab", "b" to "Other tab"), "a", {}, enabled = false)
                    ChoiceTabs(listOf("a" to "Live chosen", "b" to "Live other"), "a", {})
                    DockRows(listOf(DockItem(Icons.Rounded.Share, "Off dock", {}, "off-dock", enabled = false), DockItem(Icons.Rounded.Tune, "Live dock", {}, "live-dock")), false)
                    DockRows(listOf(DockItem(Icons.Rounded.Share, "Off icon", {}, "off-icon", enabled = false), DockItem(Icons.Rounded.Tune, "Live icon", {}, "live-icon")), true)
                }
            }
        }
        compose.waitForIdle()
        button = colorOf("Off button")
        assertEquals("the shared button's disabled content colour", expected, button)
        assertEquals("disabled dock label, same colour with no alpha", button, colorOf("Off dock"))
        assertEquals("disabled chosen tab", button, colorOf("Chosen tab"))
        assertEquals("disabled other tab", button, colorOf("Other tab"))
        // The enabled cases are unchanged: the chosen tab is inked, the others and the dock follow their own rules.
        assertEquals(ink, colorOf("Live chosen"))
        assertEquals(expected, colorOf("Live other"))
        assertEquals(ink, colorOf("Live dock"))
        // The icon takes the same colour: in the icon only form the cell holds nothing else, and some pixel of it is exactly that colour (the middle of
        // a solid stroke has no blending).
        fun pixels(tag: String) = compose.onNodeWithTag(tag).captureToImage().let { image -> IntArray(image.width * image.height).also { image.readPixels(it) } }
        assertTrue("disabled dock icon is drawn in the disabled colour", pixels("off-icon").any { it == expected.toArgb() })
        assertTrue("an enabled dock icon is not", pixels("live-icon").none { it == expected.toArgb() })
    }

    @Test fun `a chosen disabled tab keeps its underline and says it is selected`() {
        compose.setContent { BabbleFlowTheme(false) { ChoiceTabs(listOf("a" to "Chosen tab", "b" to "Other tab"), "a", {}, enabled = false, modifier = Modifier.padding(8.dp)) } }
        compose.waitForIdle()
        compose.onNodeWithText("Chosen tab").assertIsSelected()
        compose.onNodeWithText("Other tab").assertIsNotSelected()
        val chosen = compose.onNodeWithText("Chosen tab").captureToImage().let { image -> IntArray(image.width * image.height).also { image.readPixels(it) } }
        val other = compose.onNodeWithText("Other tab").captureToImage().let { image -> IntArray(image.width * image.height).also { image.readPixels(it) } }
        assertTrue("the chosen tab is underlined in the accent", chosen.any { it == LightColorScheme.primary.toArgb() })
        assertTrue("the other tab is not", other.none { it == LightColorScheme.primary.toArgb() })
    }

    // ---- contrast of the four tab cases and the dock, by the rules PaletteContrastTest uses (WCAG 4.5:1 for text) ----

    private fun channel(v: Float): Double = v.toDouble().let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    private fun luminance(c: Color) = 0.2126 * channel(c.red) + 0.7152 * channel(c.green) + 0.0722 * channel(c.blue)
    private fun ratio(a: Color, b: Color): Double = listOf(luminance(a), luminance(b)).sortedDescending().let { (hi, lo) -> (hi + 0.05) / (lo + 0.05) }

    @Test fun `every tab and dock colour reads at 4_5 to 1 on the page in both themes`() {
        for ((mode, scheme) in listOf("light" to LightColorScheme, "dark" to DarkColorScheme)) {
            val cases = mapOf(
                "chosen, enabled (ink)" to scheme.onSurface, "not chosen, enabled" to scheme.onSurfaceVariant,
                "chosen, disabled" to scheme.onSurfaceVariant, "not chosen, disabled" to scheme.onSurfaceVariant,
                "underline of a chosen tab" to scheme.primary,
            )
            for ((name, color) in cases) for ((surfaceName, surface) in listOf("surface" to scheme.surface, "background" to scheme.background)) {
                val r = ratio(color, surface)
                assertTrue("$mode $name on $surfaceName is %.2f, needs 4.5".format(r), r >= 4.5)
            }
        }
    }
}
