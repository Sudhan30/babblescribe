package dev.sudharsana.babbleflow

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.AppDropdownMenu
import dev.sudharsana.babbleflow.ui.components.AppProgress
import dev.sudharsana.babbleflow.ui.components.AppSlider
import dev.sudharsana.babbleflow.ui.components.QuietButton
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import dev.sudharsana.babbleflow.ui.theme.DarkColorScheme
import dev.sudharsana.babbleflow.ui.theme.DarkExtras
import dev.sudharsana.babbleflow.ui.theme.LightColorScheme
import dev.sudharsana.babbleflow.ui.theme.LightExtras
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shared slider, progress bar, menu, second button and quiet button: their shape and colours, their state, what a screen reader hears and their touch size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SharedControlsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val density get() = compose.activity.resources.displayMetrics.density
    private var value by mutableFloatStateOf(0f)

    private fun show(dark: Boolean = false, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            BabbleFlowTheme(dark) { Box(Modifier.width(300.dp).background(MaterialTheme.colorScheme.surface).padding(8.dp)) { content() } }
        }
        compose.waitForIdle()
    }

    /** The colour of every pixel of [tag], read once. */
    private fun colours(tag: String) = compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun slider(dark: Boolean = false, steps: Int = 3) = show(dark) {
        AppSlider(value, { value = it }, 0f..100f, Modifier.testTag("slider").semantics { stateDescription = "spoken $value" }, steps)
    }

    @Test fun `the slider keeps a 48dp touch height, its range, steps and spoken value`() {
        value = 25f
        slider()
        val node = compose.onNodeWithTag("slider").fetchSemanticsNode()
        assertEquals(48f, node.size.height / density, 0.5f)
        assertEquals(ProgressBarRangeInfo(25f, 0f..100f, 3), node.config[SemanticsProperties.ProgressBarRangeInfo])
        assertEquals("spoken 25.0", node.config[SemanticsProperties.StateDescription])
        compose.onNodeWithTag("slider").performSemanticsAction(SemanticsActions.SetProgress) { it(75f) }
        compose.waitForIdle()
        assertEquals(75f, value, 0.01f)
        assertEquals(75f, compose.onNodeWithTag("slider").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0.01f)
    }

    @Test fun `a touch at the top edge of the slider still moves it`() {
        slider(steps = 0)
        compose.onNodeWithTag("slider").performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.75f, 2f)) }
        compose.waitForIdle()
        assertTrue("value $value", value in 65f..85f)
    }

    private fun focusRing(dark: Boolean) {
        val scheme = if (dark) DarkColorScheme else LightColorScheme
        value = 50f
        slider(dark)
        // Just outside the thumb, 13dp above and below its centre.
        fun aroundThumb(): List<Int> {
            val map = colours("slider")
            return listOf(-13, 13).map { map[map.width / 2, map.height / 2 + (it * density).toInt()].toArgb() }
        }
        val width = compose.onNodeWithTag("slider").fetchSemanticsNode().size.width
        assertEquals("no ring until focused", List(2) { scheme.surface.toArgb() }, aroundThumb())
        compose.onNodeWithTag("slider").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.waitForIdle()
        compose.onNodeWithTag("slider").assertIsFocused()
        assertEquals("ring when focused", List(2) { scheme.onSurface.toArgb() }, aroundThumb())
        assertEquals("the ring takes no room", width, compose.onNodeWithTag("slider").fetchSemanticsNode().size.width)
    }

    @Test fun `a focused slider has a ring around its thumb, in light`() = focusRing(false)
    @Test fun `a focused slider has a ring around its thumb, in dark`() = focusRing(true)

    private fun drawsTrackAndThumb(dark: Boolean) {
        val scheme = if (dark) DarkColorScheme else LightColorScheme
        value = 50f
        slider(dark, steps = 3)
        val map = colours("slider")
        val middle = map.height / 2
        fun at(dp: Float) = map[(dp * density).toInt(), middle].toArgb()
        val width = map.width / density
        assertEquals("teal before the thumb", scheme.primary.toArgb(), at(width * 0.25f))
        // Every point after the thumb, the step positions included, is one outline colour: no dots and no gap.
        val end = (map.width / 2 + (11 * density).toInt() until map.width).first { map[it, middle].toArgb() == scheme.surface.toArgb() } - 1
        assertTrue("the track runs on to near the far end", end > map.width - 24 * density)
        for (x in (map.width / 2 + (11 * density).toInt())..(end - (3 * density).toInt())) {
            assertEquals("outline at x=$x", scheme.outline.toArgb(), map[x, middle].toArgb())
        }
        // The thumb is a 20dp circle: teal 9dp above its centre, and not teal 12dp above.
        assertEquals(scheme.primary.toArgb(), map[map.width / 2, middle - (9 * density).toInt()].toArgb())
        assertEquals(scheme.surface.toArgb(), map[map.width / 2, middle - (12 * density).toInt()].toArgb())
        // The track is 4dp high.
        val quarter = (map.width * 0.25f).toInt()
        val drawn = (0 until map.height).count { map[quarter, it].toArgb() == scheme.primary.toArgb() }
        assertEquals(4f, drawn / density, 1f)
    }

    @Test fun `the slider draws a plain 4dp track and a round thumb in light`() = drawsTrackAndThumb(false)
    @Test fun `the slider draws a plain 4dp track and a round thumb in dark`() = drawsTrackAndThumb(true)

    private fun progress(dark: Boolean) {
        val scheme = if (dark) DarkColorScheme else LightColorScheme
        val track = (if (dark) DarkExtras else LightExtras).hairline.toArgb()
        show(dark) {
            Column {
                AppProgress({ 0.5f }, Modifier.fillMaxWidth().testTag("fixed"))
                AppProgress(Modifier.fillMaxWidth().testTag("running"))
            }
        }
        val map = colours("fixed")
        val y = map.height / 2
        assertEquals(scheme.primary.toArgb(), map[map.width / 4, y].toArgb())
        assertEquals("the track starts right after the bar", track, map[map.width / 2 + (4 * density).toInt(), y].toArgb())
        // No stop dot: the far end is track colour, not the bar's.
        for (x in map.width - (10 * density).toInt() until map.width - (2 * density).toInt()) assertEquals("x=$x", track, map[x, y].toArgb())
        assertEquals(0.5f, compose.onNodeWithTag("fixed").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
        assertEquals(ProgressBarRangeInfo.Indeterminate, compose.onNodeWithTag("running").fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo])
    }

    @Test fun `progress bars are teal on a hairline with no stop dot, and keep their spoken progress, in light`() = progress(false)
    @Test fun `progress bars are teal on a hairline with no stop dot, and keep their spoken progress, in dark`() = progress(true)

    private fun menu(dark: Boolean) {
        val scheme = if (dark) DarkColorScheme else LightColorScheme
        val hairline = (if (dark) DarkExtras else LightExtras).hairline.toArgb()
        var picked = 0
        var dismissed = 0
        show(dark) { AppDropdownMenu(true, { dismissed++ }) { DropdownMenuItem({ Text("Delete") }, { picked++ }, Modifier.testTag("item")) } }
        val node = compose.onNodeWithTag("item").fetchSemanticsNode()
        assertTrue(node.size.height / density >= 48f)
        compose.onNodeWithTag("item").performClick()
        assertEquals(1, picked)
        // The menu is its own window. Along its middle row the first solid pixel is the edge, and a few dp further in is the fill.
        val popup = ScreenCapture.windows(compose.activity.window.decorView).last()
        compose.runOnUiThread {
            val image = android.graphics.Bitmap.createBitmap(popup.width, popup.height, android.graphics.Bitmap.Config.ARGB_8888)
            popup.draw(android.graphics.Canvas(image))
            val y = image.height / 2
            val edge = (0 until image.width).first { image.getPixel(it, y) ushr 24 == 0xFF }
            assertEquals("edge", hairline, image.getPixel(edge, y))
            assertEquals("fill", scheme.surface.toArgb(), image.getPixel(edge + (6 * density).toInt(), y))
            image.recycle()
        }
        assertEquals(0, dismissed)
        compose.runOnUiThread {
            popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
            popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        }
        compose.waitForIdle()
        assertEquals("back asks to dismiss", 1, dismissed)
    }

    @Test fun `a menu has 48dp rows, the surface fill and a hairline edge, and back dismisses it, in light`() = menu(false)
    @Test fun `a menu has 48dp rows, the surface fill and a hairline edge, and back dismisses it, in dark`() = menu(true)

    @Test fun `the quiet button is a 48dp button with no fill and no outline`() {
        var taps = 0
        show { QuietButton("Cancel", { taps++ }, Modifier.fillMaxWidth().testTag("quiet")) }
        val node = compose.onNodeWithTag("quiet").fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height / density >= 48f)
        val map = colours("quiet")
        val surface = LightColorScheme.surface.toArgb()
        val inked = (0 until map.width).flatMap { x -> (0 until map.height).map { y -> x to y } }.filter { (x, y) -> map[x, y].toArgb() != surface }
        // Only the word is drawn: nothing near either end or the top and bottom edges.
        assertTrue("the word is drawn", inked.isNotEmpty())
        assertTrue(inked.all { (x, y) -> x > map.width / 4 && x < map.width * 3 / 4 && y > 4 * density && y < map.height - 4 * density })
        compose.onNodeWithTag("quiet").performClick()
        assertEquals(1, taps)
    }

    private fun secondButton(dark: Boolean) {
        val scheme = if (dark) DarkColorScheme else LightColorScheme
        var enabled by mutableStateOf(true)
        var taps = 0
        show(dark) { SecondaryButton("Cancel", { taps++ }, Modifier.fillMaxWidth().testTag("second"), enabled = enabled) }
        val node = compose.onNodeWithTag("second").fetchSemanticsNode()
        assertEquals(Role.Button, node.config[SemanticsProperties.Role])
        assertTrue(node.size.height / density >= 48f)
        // Left of the word: the outermost pixel of the middle row is the edge, and a few dp in is the fill.
        fun edgeAndFill(): Pair<Int, Int> {
            val map = colours("second")
            val y = map.height / 2
            val first = (0 until map.width).first { map[it, y].toArgb() != scheme.surface.toArgb() }
            return map[first, y].toArgb() to map[first + (8 * density).toInt(), y].toArgb()
        }
        assertEquals(scheme.outline.toArgb() to scheme.primaryContainer.toArgb(), edgeAndFill())
        compose.onNodeWithTag("second").performClick()
        assertEquals(1, taps)
        enabled = false
        compose.waitForIdle()
        assertEquals(scheme.surfaceContainerHigh.toArgb() to scheme.surfaceContainerHigh.toArgb(), edgeAndFill())
        compose.onNodeWithTag("second").assertIsNotEnabled()
    }

    @Test fun `the second button is a soft fill with an edge, and loses the edge when off, in light`() = secondButton(false)
    @Test fun `the second button is a soft fill with an edge, and loses the edge when off, in dark`() = secondButton(true)

    @Test fun `the player has a 48dp tonal play button, 12dp before a 48dp slider`() {
        val key = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = VoiceRecordingStore.createForTest(java.io.File(compose.activity.cacheDir, "player-${java.util.UUID.randomUUID()}"), AesHistoryCipher { key })
        try {
            store.create("take", 16000); store.append("take", ByteArray(32000))
            show { RecordingPlayer(store, store.get("take")) }
            val button = compose.onNodeWithContentDescription("Play audio").fetchSemanticsNode()
            assertEquals(48f, button.size.width / density, 0.5f)
            assertEquals(48f, button.size.height / density, 0.5f)
            val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).fetchSemanticsNode()
            assertEquals(48f, slider.size.height / density, 0.5f)
            // Material widens a slider's semantics bounds by 10dp at each end, so its own box starts 10dp after them.
            assertEquals(12f, (slider.boundsInRoot.left - button.boundsInRoot.right) / density + 10f, 0.5f)
            val image = compose.onNodeWithContentDescription("Play audio").captureToImage().toPixelMap()
            // Inside the circle, left of the icon: the soft teal fill.
            assertEquals(LightColorScheme.primaryContainer.toArgb(), image[(6 * density).toInt(), image.height / 2].toArgb())
        } finally {
            VoiceRecordingStore.resetForTest()
        }
    }

    @Test fun `the Cancel of a picker sheet is a full width quiet button under Save`() {
        val c = compose.activity
        c.appPrefs().edit().clear().commit()
        var closed = 0
        compose.setContent { BabbleFlowTheme(false) { PreferencesDialog(c, c.appPrefs(), "bubble") { closed++ } } }
        compose.waitForIdle()
        val cancel = compose.onNodeWithText("Cancel")
        val save = compose.onNodeWithText("Save").fetchSemanticsNode()
        val node = cancel.fetchSemanticsNode()
        assertEquals(save.size.width, node.size.width)
        assertTrue(node.size.height / density >= 48f)
        assertTrue(node.boundsInRoot.top >= save.boundsInRoot.bottom)
        // No outline: the left end of the button is one plain colour from top to bottom.
        val image = cancel.captureToImage().toPixelMap()
        val plain = (0 until (24 * density).toInt()).flatMap { x -> (0 until image.height).map { y -> image[x, y].toArgb() } }.toSet()
        assertEquals("colours at the left end of Cancel", 1, plain.size)
        cancel.performClick()
        compose.waitForIdle()
        assertEquals(1, closed)
    }
}
