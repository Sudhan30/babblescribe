package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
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

/** The sweep is only worth something if it can fail: a 40dp control must be named, a 48dp one and a Material icon button must not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TouchTargetSweepGuardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun small(content: @Composable () -> Unit): List<String> {
        compose.setContent { BabbleFlowTheme(false) { content() } }
        compose.waitForIdle()
        return TouchTargets.small(compose, compose.activity.resources.displayMetrics.density).map { it.first }
    }

    @Test fun `a 40dp clickable is named`() {
        assertEquals(listOf("Small one"), small { Box(Modifier.size(40.dp).clickable {}) { Text("Small one") } })
    }

    @Test fun `a 48dp clickable and a Material icon button are not named`() {
        assertEquals(emptyList<String>(), small {
            Column {
                Box(Modifier.size(48.dp).clickable {}) { Text("Big enough") }
                IconButton({}) { Icon(Icons.Rounded.Close, "Close") }
                Switch(true, {})
            }
        })
    }

    @Test fun `Compose widens the touch bounds of a small clickable to 48dp, which is why the sweep measures layout bounds`() {
        compose.setContent { BabbleFlowTheme(false) { Box(Modifier.size(40.dp).testTag("small").clickable {}) { Text("x") } } }
        compose.waitForIdle()
        val node = compose.onNodeWithTag("small").fetchSemanticsNode()
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("layout bounds are 40dp", node.boundsInRoot.width / density < 48f)
        assertTrue("touch bounds are widened to 48dp", node.touchBoundsInRoot.width / density >= 47.5f)
    }

    @Test fun `a normal 32dp control and a node that only says Drag handle are still caught`() {
        assertEquals(listOf("Drag handle", "Narrow"), small {
            Column {
                Box(Modifier.size(width = 32.dp, height = 48.dp).clickable {}) { Text("Narrow") }
                Box(Modifier.size(width = 32.dp, height = 48.dp).semantics { contentDescription = "Drag handle" }.clickable {}) {}
            }
        }.sorted().let { it })
    }

    @Test fun `the Material sheet drag handle is left out of the sweep`() {
        compose.setContent {
            BabbleFlowTheme(false) {
                @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
                androidx.compose.material3.ModalBottomSheet({}, sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) { Text("Body") }
            }
        }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(1000); compose.waitForIdle()
        val all = compose.onAllNodes(androidx.compose.ui.test.hasClickAction(), useUnmergedTree = false).fetchSemanticsNodes()
        val density = compose.activity.resources.displayMetrics.density
        assertTrue("the sheet really draws a handle under 48dp wide", all.any { it.layoutInfo.width / density < 48f })
        assertEquals(emptyList<String>(), TouchTargets.small(compose, density).map { it.first })
    }
}
