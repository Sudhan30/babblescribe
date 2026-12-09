package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A section's action drops under its heading at large text only when the caller asks for it, so Home, Speech jobs and Studio keep their layout. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SectionActionStackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(stack: Boolean) = compose.setContent {
        BabbleFlowTheme(false) {
            Section("Heading", stackActionAtLargeText = stack, action = { Text("Act", androidx.compose.ui.Modifier.testTag("act")) }) {
                Text("Body", androidx.compose.ui.Modifier.testTag("body"))
            }
        }
    }

    private fun actionBelowHeading(): Boolean {
        val action = compose.onNodeWithTag("act").getUnclippedBoundsInRoot()
        // Beside the heading, the action sits inside the 40dp heading row; stacked, its row starts below that row.
        return action.top.value >= 39.5f
    }

    @Config(fontScale = 2f)
    @Test fun optInStacksTheActionAtLargeText() {
        show(true)
        assertTrue("The action should sit under the heading", actionBelowHeading())
    }

    @Config(fontScale = 2f)
    @Test fun defaultKeepsTheActionBesideTheHeadingAtLargeText() {
        show(false)
        assertTrue("The action should stay in the heading row", !actionBelowHeading())
    }

    @Config(fontScale = 1f)
    @Test fun optInKeepsTheActionBesideTheHeadingAtNormalText() {
        show(true)
        assertTrue("The action should stay in the heading row", !actionBelowHeading())
    }
}
