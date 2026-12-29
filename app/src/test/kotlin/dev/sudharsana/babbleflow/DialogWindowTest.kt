package dev.sudharsana.babbleflow

import android.content.pm.PackageManager
import android.graphics.Color
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.components.QuietDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A dialog window must be a real edge to edge window, or its content sees zero system bar insets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DialogWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun dialogWindow() = ((compose.onNode(isDialog()).fetchSemanticsNode().root as View).parent as DialogWindowProvider).window

    /** Robolectric may report the resolved screen size instead of MATCH_PARENT. Either means full screen. */
    private fun assertFills(a: WindowManager.LayoutParams) {
        val screen = compose.activity.resources.displayMetrics
        assertTrue("width ${a.width}", a.width == ViewGroup.LayoutParams.MATCH_PARENT || a.width == screen.widthPixels)
        assertTrue("height ${a.height}", a.height == ViewGroup.LayoutParams.MATCH_PARENT || a.height == screen.heightPixels)
    }

    /**
     * The keyboard must reach Compose only as insets: the window neither pans nor is left unspecified. Compose 1.12
     * itself picks ADJUST_NOTHING on API 31 and newer (ADJUST_RESIZE below) when decorFitsSystemWindows is false, and
     * its choice can land after ours, so either value keeps the invariant.
     */
    private fun assertKeyboardOnlyAsInsets(softInputMode: Int) {
        val adjust = softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        assertTrue(
            "adjust mode $adjust",
            adjust == WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE || adjust == WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING,
        )
    }

    @Test fun `the full screen dialog window covers the screen with no dim and transparent bars`() {
        compose.setContent { BabbleFlowTheme(false) { FullScreenDialog({}) { Text("note") } } }
        compose.waitForIdle()
        val window = dialogWindow()
        assertFills(window.attributes)
        assertEquals(0, window.attributes.fitInsetsTypes)
        assertEquals(0, window.attributes.fitInsetsSides)
        assertKeyboardOnlyAsInsets(window.attributes.softInputMode)
        assertEquals(0f, window.attributes.dimAmount, 0f)
        assertEquals(Color.TRANSPARENT, window.statusBarColor)
        assertEquals(Color.TRANSPARENT, window.navigationBarColor)
        assertFalse(window.isNavigationBarContrastEnforced)
        // Without this flag the system ignores the window's bar icon request (white icons on a light page).
        assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS != 0)
        // A light theme background means dark icons.
        assertTrue(WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars)
    }

    @Test fun `the bar icons follow a dark theme`() {
        compose.setContent { BabbleFlowTheme(true) { FullScreenDialog({}) { Text("note") } } }
        compose.waitForIdle()
        val window = dialogWindow()
        assertFalse(WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars)
    }

    @Test fun `the quiet dialog is edge to edge but keeps its dim`() {
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Title", {}, "OK", {}) { Text("body") } } }
        compose.waitForIdle()
        val window = dialogWindow()
        assertFills(window.attributes)
        assertEquals(0, window.attributes.fitInsetsTypes)
        assertKeyboardOnlyAsInsets(window.attributes.softInputMode)
        assertTrue("the backdrop dim must stay", window.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0)
        assertTrue(window.attributes.dimAmount > 0f)
        assertEquals(Color.TRANSPARENT, window.navigationBarColor)
    }

    @Test fun `a dialog keeps other apps windows off itself`() {
        // A phone grants this at install; the test runtime has to be told.
        shadowOf(compose.activity.application).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Title", {}, "OK", {}) { Text("body") } } }
        compose.waitForIdle()
        val window = dialogWindow()
        assertTrue(window.decorView.filterTouchesWhenObscured)
        val params = WindowManager.LayoutParams::class.java
        val flags = params.getDeclaredField("privateFlags").apply { isAccessible = true }.getInt(window.attributes)
        val hide = params.getDeclaredField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").apply { isAccessible = true }.getInt(null)
        assertTrue(flags and hide != 0)
    }

    @Test fun `a tap through a covering window does not confirm`() {
        var confirmed = 0
        compose.setContent { BabbleFlowTheme(false) { QuietDialog("Title", {}, "OK", { confirmed++ }) { Text("body") } } }
        compose.waitForIdle()
        val at = compose.onNodeWithText("OK").fetchSemanticsNode().boundsInWindow.center
        val decor = dialogWindow().decorView
        fun tap(flags: Int) {
            val down = SystemClock.uptimeMillis()
            for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                val where = MotionEvent.PointerCoords().apply { x = at.x; y = at.y; pressure = 1f; size = 1f }
                val event = MotionEvent.obtain(down, down, action, 1, arrayOf(pointer), arrayOf(where), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
                compose.runOnUiThread { decor.dispatchTouchEvent(event) }
                event.recycle()
            }
            compose.waitForIdle()
        }
        tap(MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        assertEquals(0, confirmed)
        tap(0)
        assertEquals("the same tap counts when nothing covers it", 1, confirmed)
    }

    @Test fun `the app may hide other apps windows`() {
        val app = compose.activity
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("android.permission.HIDE_OVERLAY_WINDOWS" in asked)
    }
}
