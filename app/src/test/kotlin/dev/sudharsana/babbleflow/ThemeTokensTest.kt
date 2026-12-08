package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.CardRadius
import dev.sudharsana.babbleflow.ui.theme.CardShape
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Theme token cleanup: only the CAPS section label is tracked, mixed case labelSmall text is not, and the card radius is one token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemeTokensTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun `labelSmall has no tracking and a mixed case label using it is not spaced out`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                Column { Text("Not downloaded", style = MaterialTheme.typography.labelSmall) }
            }
        }
        assertEquals(0.sp, layoutOf("Not downloaded").layoutInput.style.letterSpacing)
    }

    @Test fun `the section label is still tracked and still capitals`() {
        compose.setContent { BabbleFlowTheme(false) { Section("Recent notes") { Text("row") } } }
        val label = layoutOf("RECENT NOTES")
        assertEquals(0.96.sp, label.layoutInput.style.letterSpacing)
    }

    @Test fun `one card radius feeds the medium shape and the card shape`() {
        assertEquals(14.dp, CardRadius)
        assertEquals(androidx.compose.foundation.shape.RoundedCornerShape(CardRadius), CardShape)
        compose.setContent {
            BabbleFlowTheme(false) {
                assertEquals(CardShape, MaterialTheme.shapes.medium)
            }
        }
    }

    // The bundled Inter ships 400, 500 and 600 only. Bold has no cut of its own, so it must draw exactly as SemiBold (no synthetic smear);
    // that is why LanguageToggle and the Insights day number say SemiBold.
    @Test fun `Bold draws the same as SemiBold in the bundled Inter`() {
        var weight by mutableStateOf(FontWeight.SemiBold)
        compose.setContent {
            BabbleFlowTheme(false) {
                Text("Deutsch 28", Modifier.testTag("w"), style = MaterialTheme.typography.labelLarge, fontWeight = weight)
            }
        }
        fun draw(w: FontWeight): List<Int> {
            weight = w
            compose.waitForIdle()
            val map = compose.onNodeWithTag("w").captureToImage().toPixelMap()
            return (0 until map.height).flatMap { y -> (0 until map.width).map { x -> map[x, y].hashCode() } }
        }
        val semi = draw(FontWeight.SemiBold)
        val bold = draw(FontWeight.Bold)
        val medium = draw(FontWeight.Medium)
        assertEquals("Medium must differ from SemiBold or this test cannot tell weights apart", false, medium == semi)
        assertEquals(semi, bold)
    }
}
