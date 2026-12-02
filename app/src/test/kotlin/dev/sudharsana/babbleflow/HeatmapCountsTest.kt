package dev.sudharsana.babbleflow

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The "When you speak" grid labels every cell that has words, in a readable colour, without clipping. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeatmapCountsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val heatmap = InsightHeatmap(
        List(7) { d -> List(InsightHeatmap.BLOCKS) { b -> if ((d + b) % 3 == 0) 0L else ((d + 1) * (b + 1) * 5L) } }
            .mapIndexed { d, row -> if (d == 5) row.mapIndexed { b, v -> if (b == 1) 1_240L else if (b == 2) 25_000L else if (b == 3) 7L else v } else row },
    )

    private fun show(dark: Boolean, fontScale: Float) {
        compose.setContent {
            BabbleFlowTheme(dark) {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                        HeatmapSection(heatmap)
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun tagExists(tag: String) = compose.onAllNodesWithTagCount(tag) > 0
    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodesWithTag(tag).fetchSemanticsNodes().size

    @Test fun everyNonEmptyCellShowsItsCountAndEmptyCellsShowNone() {
        show(dark = false, fontScale = 1f)
        var labelled = 0
        for (d in 0 until 7) for (b in 0 until InsightHeatmap.BLOCKS) {
            val words = heatmap.cells[d][b]
            if (words > 0) {
                labelled++
                val node = compose.onNodeWithTag("insight-heat-count-$d-$b", useUnmergedTree = true).fetchSemanticsNode()
                val text = node.config.getOrNull(SemanticsProperties.Text)!!.joinToString { it.text }
                assertEquals("cell $d,$b", dev.sudharsana.babbleflow.ui.components.axisCount(words), text)
            } else {
                assertFalse("empty cell $d,$b must stay blank", tagExists("insight-heat-count-$d-$b"))
            }
            // The spoken description still names day, block and words.
            compose.onNodeWithTag("insight-heat-$d-$b").assertContentDescriptionEquals(
                "${InsightHeatmap.dayName(d)}, ${InsightHeatmap.blockRange(compose.activity, b)}, ${count(words)} words",
            )
        }
        assertTrue("fixture must have both kinds of cell", labelled in 1 until 42)
        // Compact forms.
        val shown = (0 until 7).flatMap { d -> (0 until 6).map { b -> d to b } }.filter { (d, b) -> heatmap.cells[d][b] > 0 }.map { (d, b) ->
            compose.onNodeWithTag("insight-heat-count-$d-$b", useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.first().text
        }
        assertTrue(shown.containsAll(listOf("7", "1.2k", "25k")))
    }

    @Test fun summarySentenceAndSelectionStayAndLegendMentionsEveryCell() {
        show(dark = false, fontScale = 1f)
        compose.onNodeWithTag("insight-heatmap-summary").assertExists()
        compose.onNodeWithText("Darker cells mean more words", substring = true).assertExists()
        compose.onNodeWithText("every coloured cell shows its word count", substring = true).assertExists()
    }

    @Test fun countsFitTheirCellsAtFontScale13On360dpLight() = fits(false)
    @Test fun countsFitTheirCellsAtFontScale13On360dpDark() = fits(true)

    private fun fits(dark: Boolean) {
        run {
            show(dark, 1.3f)
            for (d in 0 until 7) for (b in 0 until InsightHeatmap.BLOCKS) {
                if (heatmap.cells[d][b] <= 0) continue
                val cell = compose.onNodeWithTag("insight-heat-$d-$b").fetchSemanticsNode().boundsInRoot
                val textNode = compose.onNodeWithTag("insight-heat-count-$d-$b", useUnmergedTree = true).fetchSemanticsNode()
                val layouts = mutableListOf<TextLayoutResult>()
                textNode.config.getOrNull(SemanticsActions.GetTextLayoutResult)!!.action!!.invoke(layouts)
                val layout = layouts.single()
                assertFalse("vertical overflow in $d,$b h=${layout.didOverflowHeight} size=${layout.size} cell=$cell text=${textNode.boundsInRoot}", layout.didOverflowHeight)
                assertEquals("one line in $d,$b", 1, layout.lineCount)
                val t = textNode.boundsInRoot
                assertTrue("text $t inside cell $cell at $d,$b", t.left >= cell.left - 0.5f && t.right <= cell.right + 0.5f && t.top >= cell.top - 0.5f && t.bottom <= cell.bottom + 0.5f)
                assertTrue("cell wide enough", t.width < cell.width)
            }
        }
    }

    @Test fun textColourKeepsAaOnEveryBandInBothThemes() {
        for ((name, scheme) in listOf("light" to LightColorScheme, "dark" to DarkColorScheme)) {
            for ((band, alpha) in listOf(1 to .22f, 2 to .42f, 3 to .68f, 4 to .95f)) {
                val fill = scheme.primary.copy(alpha = alpha).compositeOver(scheme.background)
                val pick = readableOn(fill, listOf(scheme.onSurface, scheme.onPrimary, Color.Black, Color.White))
                assertTrue("$name band $band contrast ${contrastRatio(pick, fill)}", contrastRatio(pick, fill) >= 4.5)
            }
        }
    }

    @Test fun readableOnPicksTheLegibleSideAndTheCheckCanFail() {
        assertEquals(Color.White, readableOn(Color(0xFF101010), listOf(Color.Black, Color.White)))
        assertEquals(Color.Black, readableOn(Color(0xFFF0F0F0), listOf(Color.Black, Color.White)))
        // A wrong pick must fail the AA bar: black on near black.
        assertTrue(contrastRatio(Color.Black, Color(0xFF101010)) < 4.5)
    }

    private fun shoot(dark: Boolean, scale: Float) {
        show(dark, scale)
        val bmp = compose.onRoot().captureToImage().asAndroidBitmap()
        val out = File("../artifacts/screenshots").apply { mkdirs() }
        File(out, "heatmap-${if (dark) "dark" else "light"}-${if (scale == 1f) "1.0" else "1.3"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun screenshotLight10() = shoot(false, 1f)
    @Test fun screenshotDark10() = shoot(true, 1f)
    @Test fun screenshotLight13() = shoot(false, 1.3f)
    @Test fun screenshotDark13() = shoot(true, 1.3f)
}
