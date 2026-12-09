package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The layout audit is only worth something if it can fail. Each test here builds a small screen with exactly one known layout fault and asserts that
 * [LayoutFindings] names it, and that a clean screen is named as clean.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LayoutFindingsGuardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun kinds(content: @Composable () -> Unit): Set<String> {
        compose.setContent { BabbleFlowTheme(false) { content() } }
        compose.waitForIdle()
        return LayoutFindings.collect(compose).map { it.kind }.toSet()
    }

    @Test fun `a clean screen has no findings`() {
        assertEquals(emptySet<String>(), kinds { Column { Text("Hello there"); Button({}) { Text("OK") } } })
    }

    @Test fun `a line limit that ellipsizes text is a cutoff`() {
        assertTrue("cutoff" in kinds { Box(Modifier.width(80.dp)) { Text("A sentence that cannot fit on one short line", maxLines = 1, overflow = TextOverflow.Ellipsis) } })
    }

    @Test fun `a root tag keeps the findings of the nodes outside it out`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column {
                    Box(Modifier.width(80.dp)) { Text("Behind: a sentence that cannot fit on one short line", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    Box(Modifier.testTag("popup-root")) { Text("Inside") }
                }
            }
        }
        compose.waitForIdle()
        assertTrue("the cut text is found without a scope", "cutoff" in LayoutFindings.collect(compose).map { it.kind })
        assertEquals(emptyList<LayoutFinding>(), LayoutFindings.collect(compose, "popup-root"))
    }

    @Test fun `a box shorter than its text is a height finding`() {
        assertTrue("height" in kinds { Box(Modifier.width(80.dp).height(12.dp)) { Text("Two lines of words that wrap in a narrow box") } })
    }

    @Test fun `a line wider than its box is a width finding`() {
        // Compose's Text keeps a line inside its box, so the wide line is made with the text measurer, which does not clamp a no wrap line to the box.
        val measurer = androidx.compose.ui.text.TextMeasurer(
            androidx.compose.ui.text.font.createFontFamilyResolver(compose.activity), androidx.compose.ui.unit.Density(2f), androidx.compose.ui.unit.LayoutDirection.Ltr,
        )
        val result = measurer.measure(
            "Unbreakable line", androidx.compose.ui.text.TextStyle(fontSize = androidx.compose.ui.unit.TextUnit(14f, androidx.compose.ui.unit.TextUnitType.Sp)),
            overflow = TextOverflow.Visible, softWrap = false, maxLines = 1, constraints = androidx.compose.ui.unit.Constraints(maxWidth = 60),
        )
        assertTrue("width" in LayoutFindings.textKinds(result))
    }

    @Test fun `a word broken across lines is a midword finding`() {
        assertTrue("midword" in kinds { Box(Modifier.width(40.dp)) { Text("Supercalifragilisticexpialidocious") } })
    }

    @Test fun `wrapping between words is not a midword finding`() {
        assertTrue("midword" !in kinds { Box(Modifier.width(80.dp)) { Text("Several short words that wrap between words") } })
    }

    @Test fun `Chinese and Japanese text may break between characters`() {
        assertTrue("midword" !in kinds { Box(Modifier.width(60.dp)) { Text("日本語のとても長い文章がここに入ります") } })
    }

    @Test fun `a button pushed off the right edge is an offscreen finding`() {
        assertTrue("offscreen" in kinds { Box(Modifier.offset(x = 290.dp)) { Button({}, Modifier.width(100.dp)) { Text("Save") } } })
    }

    @Test fun `a control in a row that scrolls sideways is not an offscreen finding`() {
        assertTrue("offscreen" !in kinds {
            Row(Modifier.horizontalScroll(rememberScrollState())) { repeat(6) { Button({}, Modifier.width(100.dp)) { Text("Item $it") } } }
        })
    }

    @Test fun `names do not depend on the clock`() {
        assertEquals(LayoutFindings.stable("Today 07:40 · 1:23"), LayoutFindings.stable("Yesterday 23:05 · 4:56"))
        assertEquals(LayoutFindings.stable("25 Nov · 06:40"), LayoutFindings.stable("3 Dec · 18:02"))
        assertEquals(LayoutFindings.stable("Wed, 25 Nov"), LayoutFindings.stable("Mon, 2 Mar"))
        assertEquals("Mon", LayoutFindings.stable("Mon"))
        assertEquals(LayoutFindings.stable("840 words"), LayoutFindings.stable("1.2k words"))
        assertEquals(LayoutFindings.stable("speech wait 2.3s"), LayoutFindings.stable("speech wait 12s"))
    }
}
