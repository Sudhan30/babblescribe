package dev.sudharsana.babbleflow

import android.content.pm.PackageManager
import android.graphics.Color
import java.io.File
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.AppDropdownMenu
import dev.sudharsana.babbleflow.ui.components.AdaptiveAlertDialog
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.Composable
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.Box
import android.view.Window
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

    /** A phone grants this at install; the test runtime has to be told. */
    private fun grant() = shadowOf(compose.activity.application).grantPermissions("android.permission.HIDE_OVERLAY_WINDOWS")

    private fun hidesOverlays(window: Window): Boolean {
        val params = WindowManager.LayoutParams::class.java
        val flags = params.getDeclaredField("privateFlags").apply { isAccessible = true }.getInt(window.attributes)
        val hide = params.getDeclaredField("SYSTEM_FLAG_HIDE_NON_SYSTEM_OVERLAY_WINDOWS").apply { isAccessible = true }.getInt(null)
        return flags and hide != 0
    }

    private fun tap(root: View, at: Offset, flags: Int) {
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
            val where = MotionEvent.PointerCoords().apply { x = at.x; y = at.y; pressure = 1f; size = 1f }
            val event = MotionEvent.obtain(down, down, action, 1, arrayOf(pointer), arrayOf(where), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
            compose.runOnUiThread { root.dispatchTouchEvent(event) }
            event.recycle()
        }
        compose.waitForIdle()
    }

    /** A covered tap on [label] does nothing, and the same tap uncovered counts. */
    private fun assertCoveredTapDropped(root: View, label: String, count: () -> Int) {
        val at = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.center
        tap(root, at, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        assertEquals(0, count())
        tap(root, at, 0)
        assertEquals("the same tap counts when nothing covers it", 1, count())
    }

    /** Shows [content], which holds a button named OK, and checks the window it really is in: its own, hiding overlays, dropping covered taps. */
    private fun assertGuarded(content: @Composable (ok: @Composable () -> Unit) -> Unit) {
        grant()
        var confirmed = 0
        var view: View? = null
        compose.setContent {
            BabbleFlowTheme(false) { content { view = LocalView.current; TextButton({ confirmed++ }) { Text("OK") } } }
        }
        compose.waitForIdle()
        val window = generateSequence(view!!.parent) { it.parent }.filterIsInstance<DialogWindowProvider>().first().window
        assertNotSame(compose.activity.window, window)
        assertSame("the guarded window holds the button", window.decorView, view!!.rootView)
        assertTrue(window.decorView.filterTouchesWhenObscured)
        assertTrue(hidesOverlays(window))
        val inWindow = IntArray(2).also { view!!.getLocationInWindow(it) }
        val at = compose.onNodeWithText("OK").fetchSemanticsNode().boundsInRoot.center + Offset(inWindow[0].toFloat(), inWindow[1].toFloat())
        tap(window.decorView, at, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
        assertEquals(0, confirmed)
        tap(window.decorView, at, 0)
        assertEquals("the same tap counts when nothing covers it", 1, confirmed)
    }

    @Test fun `a dialog is guarded from other apps windows`() = assertGuarded { ok -> AdaptiveAlertDialog({}, confirmButton = ok) }

    @Test fun `a full screen dialog is guarded from other apps windows`() = assertGuarded { ok -> FullScreenDialog({}) { ok() } }

    @Test fun `a bottom sheet is guarded from other apps windows`() = assertGuarded { ok -> AppSheet({}) { ok() } }

    @Test fun `a menu is guarded from other apps windows while it is open`() {
        grant()
        var chosen = 0
        var open by mutableStateOf(true)
        var view: View? = null
        compose.setContent {
            BabbleFlowTheme(false) {
                Box { AppDropdownMenu(open, {}) { view = LocalView.current; DropdownMenuItem({ Text("Remove") }, { chosen++ }) } }
            }
        }
        compose.waitForIdle()
        assertTrue(view!!.rootView.filterTouchesWhenObscured)
        assertNotSame(compose.activity.window.decorView, view!!.rootView)
        assertTrue(hidesOverlays(compose.activity.window))
        assertCoveredTapDropped(view!!.rootView, "Remove") { chosen }
        open = false
        compose.waitForIdle()
        assertFalse(hidesOverlays(compose.activity.window))
    }

    /** A window opened outside the shared parts would have no guard. */
    @Test fun `every dialog sheet and menu comes from a shared part that guards it`() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val opens = Regex("""(?<![\w.])(Dialog|AlertDialog|BasicAlertDialog|ModalBottomSheet|Popup|DropdownMenu|ExposedDropdownMenu|DatePickerDialog)\s*[({]|AlertDialog\.Builder|PopupWindow\(|PopupMenu\(""")
        val shared = mapOf("QuietDialog.kt" to "GuardDialogFromOverlays()", "FullScreenDialog.kt" to "GuardDialogFromOverlays()",
            "AppSheet.kt" to "GuardDialogFromOverlays()", "AppDropdownMenu.kt" to "GuardMenuFromOverlays()")
        val found = root.walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readLines().any { !it.trimStart().startsWith("*") && !it.trimStart().startsWith("//") && opens.containsMatchIn(it) } }
            .associate { it.name to it.readText() }
        assertEquals(shared.keys, found.keys)
        for ((name, guard) in shared) assertTrue(name, found.getValue(name).contains("    $guard\n"))
    }

    @Test fun `the app may hide other apps windows`() {
        val app = compose.activity
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("android.permission.HIDE_OVERLAY_WINDOWS" in asked)
    }
}
