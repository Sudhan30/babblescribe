package dev.sudharsana.babbleflow

import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.sudharsana.babbleflow.ui.components.AppSheet
import dev.sudharsana.babbleflow.ui.components.Notices
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the shared sheet frame promises, one behaviour per test. The dismissal contract is in [AppSheetContractTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val density get() = compose.activity.resources.displayMetrics.density
    private val events = mutableListOf<String>()
    private fun bounds(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun settle() { compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle() }
    private fun sheetRoot() = compose.onNodeWithTag("sheet").fetchSemanticsNode().root as View

    @Test fun `a title is a heading and there is no back arrow unless a page asks for one`() {
        compose.setContent { BabbleFlowTheme { AppSheet({ events += "dismiss" }, Modifier.testTag("sheet"), title = "Pick one") { Text("Body") } } }
        settle()
        compose.onNode(hasText("Pick one") and SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Heading)).assertExists()
        compose.onAllNodesWithContentDescription("Back to the list").assertCountEquals(0)
    }

    @Test fun `a page shows a back arrow with the caller's description and the arrow goes back without closing`() {
        compose.setContent { BabbleFlowTheme { AppSheet({ events += "dismiss" }, Modifier.testTag("sheet"), onBack = { events += "back" }, backDescription = "Back to the list") { Text("Page two") } } }
        settle()
        compose.onNodeWithContentDescription("Back to the list").assertHasClickAction().performClick()
        assertEquals(listOf("back"), events)
    }

    @Test fun `system Back goes up one page first and only closes a sheet that has no page to go back to`() {
        var page by mutableStateOf(2)
        compose.setContent {
            BabbleFlowTheme {
                AppSheet({ events += "dismiss" }, Modifier.testTag("sheet"), onBack = if (page == 2) ({ events += "back"; page = 1 }) else null, backDescription = "Back") { Text("Page $page", Modifier.testTag("page")) }
            }
        }
        settle()
        fun systemBack() { val root = sheetRoot(); compose.runOnUiThread { root.findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }; settle() }
        systemBack()
        assertEquals("first Back goes to page one and does not close", listOf("back"), events)
        compose.onNodeWithTag("page").assertTextEquals("Page 1")
        systemBack()
        assertEquals("second Back, with no page left, closes", listOf("back", "dismiss"), events)
    }

    @Test fun `actions stay pinned and visible while a long body scrolls`() {
        compose.setContent {
            BabbleFlowTheme {
                AppSheet({}, Modifier.testTag("sheet"), actions = { TextButton({ events += "go" }, Modifier.testTag("go")) { Text("Go") } }) {
                    Column { repeat(60) { Text("Line $it", Modifier.testTag("line-$it")) } }
                }
            }
        }
        settle()
        val before = bounds("go")
        compose.onNodeWithTag("go").assertIsDisplayed()
        compose.onNodeWithTag("line-59").performScrollTo()
        settle()
        compose.onNodeWithTag("line-59").assertIsDisplayed()
        compose.onNodeWithTag("go").assertIsDisplayed()
        assertEquals("the pinned action did not move while the body scrolled", before, bounds("go"))
        compose.onNodeWithTag("go").performClick()
        assertEquals(listOf("go"), events)
    }

    @Test fun `a notice posted while the sheet is open shows inside the sheet`() {
        compose.setContent { BabbleFlowTheme { AppSheet({}, Modifier.testTag("sheet")) { Text("Body") } } }
        settle()
        compose.runOnUiThread { Notices.post(compose.activity, "Saved from the sheet") }
        compose.waitUntilIdling { compose.onAllNodesWithText("Saved from the sheet").fetchSemanticsNodes().isNotEmpty() }
        val root = sheetRoot()
        val notice = compose.onNodeWithText("Saved from the sheet").fetchSemanticsNode().root
        assertTrue("the notice belongs to the sheet's window, not the page behind it", notice === root || notice == root)
    }

    @Test fun `the sheet window is never secure, even when the host window is, so screenshots work`() {
        compose.runOnUiThread { compose.activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        compose.setContent { BabbleFlowTheme { AppSheet({}, Modifier.testTag("sheet")) { Text("Body") } } }
        settle()
        val params = sheetRoot().rootView.layoutParams as WindowManager.LayoutParams
        assertEquals("FLAG_SECURE must be off in the sheet window", 0, params.flags and WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---- insets: the keyboard is one source ----
    private fun insets(root: View, navigationDp: Int, keyboardDp: Int) = compose.runOnIdle {
        val builder = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, (navigationDp * density).toInt()))
            .setVisible(WindowInsetsCompat.Type.navigationBars(), true)
        if (keyboardDp > 0) builder.setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (keyboardDp * density).toInt()))
            .setVisible(WindowInsetsCompat.Type.ime(), true)
        ViewCompat.dispatchApplyWindowInsets(root, builder.build())
    }.also { compose.waitForIdle() }

    @Test fun `the actions clear the navigation bar and then sit exactly on the keyboard, padded once`() {
        compose.setContent {
            BabbleFlowTheme { AppSheet({}, Modifier.testTag("sheet"), actions = { TextButton({}, Modifier.testTag("go")) { Text("Go") } }) { Text("Body") } }
        }
        settle()
        val root = sheetRoot()
        insets(root, 0, 0); settle()
        // The button's own distance from the window bottom with no system bars: the sheet's padding under the actions.
        val gap = root.height - bounds("go").bottom
        insets(root, 24, 0); settle()
        assertEquals("with a navigation bar the actions end above it", root.height - 24 * density - gap, bounds("go").bottom, 2f)
        insets(root, 24, 280); settle()
        // The navigation bar lies inside the keyboard area. Padding by both would leave 24dp more above the keyboard.
        assertEquals("the actions end on the keyboard, padded once", root.height - 280 * density - gap, bounds("go").bottom, 2f)
    }

    /** Makes the host activity report a navigation bar of [dp] to code that asks for its root insets, as a phone with three button navigation does. */
    private fun hostNavigationBar(dp: Int) {
        val decor = compose.activity.window.decorView
        val bar = android.graphics.Insets.of(0, 0, 0, (dp * density).toInt())
        val insets = android.view.WindowInsets.Builder()
            .setInsets(android.view.WindowInsets.Type.navigationBars(), bar)
            .setInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars(), bar).build()
        compose.runOnUiThread {
            val root = decor.javaClass.getMethod("getViewRootImpl").invoke(decor)
            root.javaClass.getDeclaredField("mLastWindowInsets").apply { isAccessible = true }.set(root, insets)
        }
        assertEquals("the fake host inset is in place", (dp * density).toInt(), ViewCompat.getRootWindowInsets(decor)!!.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom)
    }

    @Test fun `a sheet window that reports no navigation bar is still padded by the host's, as a dialog is`() {
        hostNavigationBar(48)
        compose.setContent {
            BabbleFlowTheme { AppSheet({}, Modifier.testTag("sheet"), actions = { TextButton({}, Modifier.testTag("go")) { Text("Go") } }) { Text("Body") } }
        }
        settle()
        val root = sheetRoot()
        insets(root, 0, 0); settle()
        // The sheet window itself reports zero, like a Samsung with three button navigation, yet the buttons must stay clear of the 48dp bar.
        val bottom = bounds("go").bottom
        assertTrue("the actions end at $bottom, under the host's navigation bar (starts at ${root.height - 48 * density})", bottom <= root.height - 48 * density)
    }

    // ---- reduced motion ----
    /** The sheet's top edge after the first frames, and where it comes to rest, with the phone's animator duration scale at [scale]. */
    private fun slideIn(scale: Float): Pair<Float, Float> {
        android.provider.Settings.Global.putFloat(compose.activity.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, scale)
        compose.mainClock.autoAdvance = false
        compose.setContent { BabbleFlowTheme { AppSheet({}, Modifier.testTag("sheet")) { Text("Body", Modifier.testTag("body")) } } }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val early = bounds("body").top
        compose.mainClock.autoAdvance = true
        settle()
        return early to bounds("body").top
    }

    @Test fun `with animations on, the sheet is still sliding after the first frames`() {
        val (early, rest) = slideIn(1f)
        assertTrue("after 3 frames the sheet should still be moving: $early vs rest $rest", early > rest + 1f)
    }

    @Test fun `with Remove animations on, the sheet is in place after the first frames`() {
        val (early, rest) = slideIn(0f)
        assertEquals("with the animator scale at 0 the sheet appears at once", rest, early, 1f)
    }
}
