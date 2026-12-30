package dev.sudharsana.babbleflow

import android.content.Intent
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.core.graphics.Insets
import androidx.core.view.DisplayCutoutCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.sudharsana.babbleflow.ui.components.FullScreenDialog
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every Android version draws behind the system bars, with bar icons that follow the app's theme and nothing under a cutout or a side bar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EdgeToEdgeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun setup() { runCatching { androidx.work.WorkManager.initialize(RuntimeEnvironment.getApplication(), androidx.work.Configuration.Builder().build()) } }

    private fun appearance(value: String) = RuntimeEnvironment.getApplication().appPrefs().edit().putString("appearance", value).commit()

    private fun assertBehindBars(activity: android.app.Activity) {
        val window = activity.window
        assertEquals(Color.TRANSPARENT, window.statusBarColor)
        assertEquals(Color.TRANSPARENT, window.navigationBarColor)
        assertEquals(WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, window.attributes.layoutInDisplayCutoutMode)
    }

    private fun lightIcons(activity: android.app.Activity): Pair<Boolean, Boolean> =
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).let { it.isAppearanceLightStatusBars to it.isAppearanceLightNavigationBars }

    private fun mainActivity() {
        appearance("Light")
        Robolectric.buildActivity(MainActivity::class.java).create().use { controller ->
            val activity = controller.get()
            assertBehindBars(activity)
            assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                activity.window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        }
    }

    @Test @Config(sdk = [30]) fun `android 11 the main screen draws behind the bars`() = mainActivity()

    @Test fun `android 14 the main screen draws behind the bars`() = mainActivity()

    /** A plain activity's resources follow the phone, so the icons must be taken from the app's own choice. */
    private fun dictionaryIcons(appearance: String, expected: Boolean) {
        appearance(appearance)
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "word")
        Robolectric.buildActivity(AddToDictionaryActivity::class.java, intent).create().use { controller ->
            assertBehindBars(controller.get())
            assertEquals(expected to expected, lightIcons(controller.get()))
        }
    }

    @Test fun `a dark app on a light phone has light bar icons`() = dictionaryIcons("Dark", false)

    @Test @Config(qualifiers = "+night") fun `a light app on a dark phone has dark bar icons`() = dictionaryIcons("Light", true)

    private fun sideInsets(root: View, leftDp: Int, rightDp: Int) = compose.runOnIdle {
        val density = compose.activity.resources.displayMetrics.density
        val insets = WindowInsetsCompat.Builder()
            .setDisplayCutout(DisplayCutoutCompat(android.graphics.Rect((leftDp * density).toInt(), 0, 0, 0), listOf(android.graphics.Rect(0, 100, (leftDp * density).toInt(), 200))))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, (rightDp * density).toInt(), 0))
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, insets)
    }.also { compose.waitForIdle() }

    /** The main screen on [route] with a cutout on the left and the navigation buttons on the right. */
    private fun mainScreen(route: String): Pair<View, Float> {
        val app = compose.activity
        app.appPrefs().edit().clear().putString(FirstRun.KEY, "phone").commit()
        compose.runOnUiThread { app.drawBehindSystemBars() }
        compose.setContent { BabbleFlowApp(app, route) }
        compose.waitForIdle()
        val root = app.window.decorView
        sideInsets(root, 40, 48)
        return root to app.resources.displayMetrics.density
    }

    @Test fun `the main screen clears a side cutout and a side navigation bar exactly once`() {
        val (root, density) = mainScreen(Routes.SETTINGS)
        val frame = compose.onNodeWithTag("app-content-frame", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(40 * density, frame.left, 1f)
        assertEquals(root.width - 48 * density, frame.right, 1f)
    }

    /** Material pads the bottom bar and the page frame itself. This guards that they stay clear; the top bar test below is the one our padding decides. */
    @Test fun `the bottom bar clears a side cutout and a side navigation bar`() {
        val (root, density) = mainScreen(Routes.HOME)
        // The merged node is the whole tab, which starts at the bar's edge. The label alone sits well inside it either way.
        fun tab(text: Int) = compose.onNodeWithText(compose.activity.getString(text)).fetchSemanticsNode().boundsInRoot
        assertTrue("first tab ${tab(R.string.bar_home)}", tab(R.string.bar_home).left >= 40 * density - 1)
        assertTrue("last tab ${tab(R.string.bar_settings)}", tab(R.string.bar_settings).right <= root.width - 48 * density + 1)
    }

    @Test fun `the top bar clears a side cutout`() {
        val (_, density) = mainScreen(Routes.LICENCES)
        val prefix = compose.activity.getString(R.string.routes_back_to, "")
        val bounds = compose.onNodeWithContentDescription(prefix, substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue("back button $bounds", bounds.left >= 40 * density - 1)
    }

    @Test fun `a full screen dialog clears a side cutout and a side navigation bar`() {
        compose.setContent { BabbleFlowTheme(false) { FullScreenDialog({}) { Box(Modifier.fillMaxSize().testTag("page")) } } }
        compose.waitForIdle()
        val root = compose.onNode(isDialog()).fetchSemanticsNode().root as View
        sideInsets(root, 40, 48)
        val density = compose.activity.resources.displayMetrics.density
        val page = compose.onNodeWithTag("page", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(40 * density, page.left, 1f)
        assertEquals(root.width - 48 * density, page.right, 1f)
    }

    /** Whether the theme paints each bar (status, navigation) in the page colour while the app starts. */
    private fun startBarsArePaper(): List<Boolean> {
        val app = RuntimeEnvironment.getApplication()
        val themed = ContextThemeWrapper(app, R.style.Theme_BabbleScribe_Launch)
        return listOf(android.R.attr.statusBarColor, android.R.attr.navigationBarColor).map { attribute ->
            val values = themed.obtainStyledAttributes(intArrayOf(attribute))
            try { values.getColor(0, Color.MAGENTA) == app.getColor(R.color.bf_background) } finally { values.recycle() }
        }
    }

    @Test @Config(sdk = [30]) fun `android 11 starts with paper bars`() = assertEquals(listOf(true, true), startBarsArePaper())

    @Test @Config(qualifiers = "+night") fun `android 14 starts dark with dark bars`() = assertEquals(listOf(true, true), startBarsArePaper())

    @Test @Config(sdk = [35]) fun `android 15 themes name no bar colour of their own`() = assertEquals(listOf(false, false), startBarsArePaper())
}
