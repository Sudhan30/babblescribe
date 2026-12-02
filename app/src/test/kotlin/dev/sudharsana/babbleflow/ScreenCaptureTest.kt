package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The capture helper must draw a pop-up over its screen. A capture of only the activity, or only the pop-up, fails here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenCaptureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show() = compose.setContent {
        Box(Modifier.fillMaxSize().background(Color(0xFFFF0000)))
        Dialog(onDismissRequest = {}) { Box(Modifier.size(120.dp).background(Color(0xFF0000FF))) }
    }

    @Test fun `a dialog is drawn over the screen under it, with the dim it asks for`() {
        show()
        ScreenCapture.settle(compose)
        val root = compose.activity.window.decorView
        assertEquals("the activity and the dialog are two windows", 2, ScreenCapture.windows(root).size)
        val image = ScreenCapture.bitmap(compose, root)
        try {
            val corner = image.getPixel(4, 4)
            val centre = image.getPixel(image.width / 2, image.height / 2)
            assertEquals("the pop-up is drawn at its place over the screen", 0xFF0000FF.toInt(), centre)
            val red = android.graphics.Color.red(corner)
            assertTrue("the screen under the pop-up is drawn, and dimmed behind it (red channel $red)", red in 30..230 && android.graphics.Color.blue(corner) == 0)
        } finally {
            image.recycle()
        }
    }

    @Test fun `capture settles the clock and writes a PNG`() {
        show()
        val file = ScreenCapture.capture(compose, compose.activity.window.decorView, File("../artifacts/ui-audit/capture-test/dialog.png"))
        assertTrue(file.length() > 500)
    }

    @Test fun `with no pop-up there is one window`() {
        compose.setContent { Box(Modifier.fillMaxSize().background(Color.White)) }
        ScreenCapture.settle(compose)
        assertEquals(1, ScreenCapture.windows(compose.activity.window.decorView).size)
    }
}
