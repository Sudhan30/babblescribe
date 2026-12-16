package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Text
import dev.sudharsana.babbleflow.ui.components.TextAction
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * At 2.0 font scale a wrapped TextAction label must keep the ink at its left edge: the pill shape used to clip it (design review D-001).
 *
 * The ink is compared with the same label on a plain rectangle, drawn in the same window with the same font, and not with a fixed pixel count. A fixed
 * count depends on how the text wraps, and that depends on which Inter variable font the process drew with. A test class that ran earlier at a
 * configuration font scale of 2 (`SectionActionStackTest`) can leave a tighter Inter behind, most likely through Compose's typeface cache, which lives for
 * the whole test process. The label then wraps to three lines and not four, and the same unclipped label shows 1500 ink pixels where a clean process
 * shows 1929. Both pictures show the full left edge. Against its own reference the label shows the same ink in either state, and a pill still shows about half of it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextActionClipTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(scale: Float, width: Int) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, scale)) {
                BabbleFlowTheme(false) {
                    Column {
                        Box(Modifier.background(Color.White).width(width.dp)) {
                            TextAction({}, Modifier.testTag("action")) { Text("Open microphone permissions") }
                        }
                        // The reference: the same button with the same padding on a rectangle, which clips nothing.
                        Box(Modifier.background(Color.White).width(width.dp)) {
                            TextButton(
                                {}, Modifier.testTag("reference").heightIn(min = 48.dp), shape = RectangleShape,
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 12.dp),
                            ) { Text("Open microphone permissions") }
                        }
                    }
                }
            }
        }
    }

    /** Count of pixels that are not the white background inside the left [stripPx] columns of the node tagged [tag]. */
    private fun leftInk(tag: String, stripPx: Int): Int {
        val img = compose.onNodeWithTag(tag).captureToImage()
        val px = IntArray(img.width * img.height).also { img.readPixels(it) }
        var n = 0
        for (y in 0 until img.height) for (x in 0 until minOf(stripPx, img.width)) if (px[y * img.width + x] != Color.White.toArgb()) n++
        return n
    }

    @Test fun `a wrapped label at 2x keeps its left edge ink and the touch target stays 48dp`() {
        show(2f, 150)
        compose.onNodeWithTag("action").assertHeightIsAtLeast(48.dp)
        val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val strip = (6 * density).toInt()
        val reference = leftInk("reference", strip)
        val ink = leftInk("action", strip)
        assertTrue("the reference label drew no ink at its left edge, so the picture proves nothing (was $reference)", reference > 0)
        assertTrue("left edge ink survived the shape (was $ink of $reference on a rectangle)", ink >= reference * KEEP)
    }

    private companion object {
        /** The label's own shape may cost a little of the corner. The pill kept 1056 of 1929 (55%); the small rounded rectangle keeps all of it. */
        const val KEEP = 0.88
    }
}
