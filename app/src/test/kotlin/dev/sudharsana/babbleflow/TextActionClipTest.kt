package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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

/** At 2.0 font scale a wrapped TextAction label must keep the ink at its left edge: the pill shape used to clip it (design review D-001). */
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
                    Box(Modifier.background(Color.White).width(width.dp)) {
                        TextAction({}, Modifier.testTag("action")) { Text("Open microphone permissions") }
                    }
                }
            }
        }
    }

    /** Count of pixels that are not the white background inside the left [stripPx] columns. */
    private fun leftInk(stripPx: Int): Int {
        val img = compose.onNodeWithTag("action").captureToImage()
        val px = IntArray(img.width * img.height).also { img.readPixels(it) }
        var n = 0
        for (y in 0 until img.height) for (x in 0 until minOf(stripPx, img.width)) if (px[y * img.width + x] != Color.White.toArgb()) n++
        return n
    }

    @Test fun `a wrapped label at 2x keeps its left edge ink and the touch target stays 48dp`() {
        show(2f, 150)
        compose.onNodeWithTag("action").assertHeightIsAtLeast(48.dp)
        val density = RuntimeEnvironment.getApplication().resources.displayMetrics.density
        val ink = leftInk((6 * density).toInt())
        assertTrue("left edge ink survived the shape (was $ink)", ink >= INK_FLOOR)
    }

    private companion object { /** Measured 1929 with the small rounded rectangle and 1056 with the pill. */
        const val INK_FLOOR = 1700 }
}
