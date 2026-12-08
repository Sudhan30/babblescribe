package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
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
}
