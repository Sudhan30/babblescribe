package dev.sudharsana.babbleflow.ui.components

import android.graphics.Color
import java.util.WeakHashMap
import dev.sudharsana.babbleflow.R
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.material3.Text
import android.view.MotionEvent
import android.os.Build
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

/**
 * Makes a Compose dialog window a true edge to edge window. By default a dialog window is sized and inset by
 * the system, so the navigation bar insets reach Compose as zero and the status bar area shows the dim.
 * With this the window covers the whole screen and Compose receives the real system bar and keyboard insets.
 *
 * [dimAmount] is the backdrop dim (null keeps the dialog's own). [lightBarIcons] picks dark icons on light
 * system bars (null leaves the icons alone). Never size anything here from a view listener.
 */
internal fun applyEdgeToEdgeWindow(window: Window, dimAmount: Float?, lightBarIcons: Boolean?) {
    window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    // minSdk is 30, so the fit insets attributes always exist.
    val attributes = window.attributes
    attributes.fitInsetsTypes = 0
    attributes.fitInsetsSides = 0
    window.attributes = attributes
    // Only deliver the keyboard as insets. An unspecified adjust mode lets Android pan the window while
    // imePadding also moves the content, a double movement. Keep the state bits as they are.
    window.setSoftInputMode(
        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or (window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE),
    )
    // Without this flag the system ignores the window's bar icon request, so a full screen dialog keeps the
    // icon colour of the dim behind it (white on a light page).
    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
    if (dimAmount != null) window.setDimAmount(dimAmount)
    @Suppress("DEPRECATION")
    window.statusBarColor = Color.TRANSPARENT
    @Suppress("DEPRECATION")
    window.navigationBarColor = Color.TRANSPARENT
    window.isNavigationBarContrastEnforced = false
    if (lightBarIcons != null) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBarIcons
        controller.isAppearanceLightNavigationBars = lightBarIcons
    }
}

/** Call inside a Compose `Dialog` content. Re-applies when the theme flips so the bar icons stay readable. */
@Composable internal fun EdgeToEdgeDialogWindow(dimAmount: Float?, matchBarIcons: Boolean) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val lightBackground = MaterialTheme.colorScheme.background.luminance() > 0.5f
    if (window != null) SideEffect { applyEdgeToEdgeWindow(window, dimAmount, if (matchBarIcons) lightBackground else null) }
}

/**
 * No other app may draw over a dialog or bottom sheet that holds this (Android 12 and newer), and a tap that arrives through a window covering
 * it is dropped. Accessibility overlays, the floating mic among them, are not in the group the system hides. Older Android can not hide other
 * windows, and a screen dimmer counts as covering, so there only the windows that ask drop taps, and they say so ([CoveredTaps]).
 * Call inside the content of a Compose `Dialog` or `ModalBottomSheet`.
 */
@Composable internal fun GuardDialogFromOverlays() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    SideEffect {
        if (Build.VERSION.SDK_INT >= 31) {
            // The decor view sees every touch before the Compose view does, which does not run this filter itself.
            window.decorView.filterTouchesWhenObscured = true
            window.hideOtherAppsWindows(true)
        }
    }
}

/**
 * The same for a menu. A menu is a popup with no window object of its own, so its root view drops covered taps and the screen it opened from
 * asks for other apps' windows to stay hidden while any menu is up. Call inside the menu's content.
 */
@Composable internal fun GuardMenuFromOverlays() {
    val view = LocalView.current
    val host = LocalContext.current.hostActivity()?.window
    DisposableEffect(view, host) {
        if (Build.VERSION.SDK_INT >= 31) view.rootView.filterTouchesWhenObscured = true
        host?.holdOtherAppsWindowsHidden(1)
        onDispose { host?.holdOtherAppsWindowsHidden(-1) }
    }
}

/** How many open menus ask each screen to keep other windows hidden. Main thread only. */
private val menusOpen = WeakHashMap<Window, Int>()

private fun Window.holdOtherAppsWindowsHidden(change: Int) {
    val count = (menusOpen[this] ?: 0) + change
    menusOpen[this] = count
    hideOtherAppsWindows(count > 0)
}

private fun Window.hideOtherAppsWindows(hide: Boolean) {
    // Throws where the permission is not granted: the window then still opens, with the tap filter only.
    if (Build.VERSION.SDK_INT >= 31) runCatching { setHideOverlayWindows(hide) }
}

/**
 * Before Android 12, for a window that deletes or sends something, or holds a key or a consent: a tap that arrives through another app's window
 * does nothing, and [CoveredTapNotice] says why. Put [filter] on the root of the window's content. Elsewhere it changes nothing.
 */
internal class CoveredTaps(private val active: Boolean) {
    var blocked by mutableStateOf(false)
        private set

    @OptIn(ExperimentalComposeUiApi::class)
    val filter: Modifier
        get() = if (!active) Modifier else Modifier.pointerInteropFilter { event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) blocked = event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0
            blocked
        }
}

@Composable internal fun rememberCoveredTaps(protect: Boolean): CoveredTaps =
    remember(protect) { CoveredTaps(protect && Build.VERSION.SDK_INT < 31) }

@Composable internal fun CoveredTapNotice(taps: CoveredTaps, modifier: Modifier = Modifier) {
    if (!taps.blocked) return
    Text(
        stringResource(R.string.covered_tap_blocked), modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("covered-tap-notice"),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
    )
}

private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}

/**
 * Pads a dialog's bottom bar clear of the navigation bar. The dialog's own navigation bar inset is the first source.
 * Some phones (a Samsung with three button navigation) hand a dialog window zero there while the window still reaches
 * under the buttons, so the bar is also padded by the host activity's navigation bar height, which does not change with
 * the keyboard. The larger of the two wins, so a correct dialog is never padded twice, and the keyboard (which covers
 * the navigation bar) removes the padding through [WindowInsets.ime]. If both sources are wrong the bar only gains a gap.
 */
@Composable internal fun Modifier.dialogNavigationBarsPadding(): Modifier = windowInsetsPadding(dialogNavigationBarsInsets())

/** The insets behind [dialogNavigationBarsPadding]: the dialog's navigation bar inset or the host's, whichever is larger. */
@Composable internal fun dialogNavigationBarsInsets(): WindowInsets {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val host = remember(context, configuration) {
        val bottom = context.hostActivity()?.window?.decorView
            ?.let { ViewCompat.getRootWindowInsets(it)?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())?.bottom }
            ?: 0
        WindowInsets(bottom = bottom)
    }
    return WindowInsets.navigationBars.union(host.exclude(WindowInsets.ime))
}
