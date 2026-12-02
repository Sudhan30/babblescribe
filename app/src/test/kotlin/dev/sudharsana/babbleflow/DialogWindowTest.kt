package dev.sudharsana.babbleflow

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
}
