package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import dev.sudharsana.babbleflow.ui.theme.Spacing
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

/**
 * A screen sized dialog. The window is edge to edge and the content applies the window insets itself
 * (a Scaffold with imePadding or safeDrawing), so the keyboard is handled once by one animated source.
 * Never bound its height from a view listener: that value moves with the keyboard and makes the window jump.
 */
@Composable internal fun FullScreenDialog(
    onDismiss: () -> Unit,
    /** Deletes or sends something, or holds a key or a consent ([CoveredTaps]). */
    protectTaps: Boolean = false,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOff),
    ) {
        // The window itself must be edge to edge, or the insets reach the content as zero and the dim shows.
        EdgeToEdgeDialogWindow(dimAmount = 0f, matchBarIcons = true)
        GuardDialogFromOverlays()
        val taps = rememberCoveredTaps(protectTaps)
        // Notices go to the root Scaffold, which sits in another window behind this one, so this window shows them itself.
        val notices = remember { SnackbarHostState() }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            // Landscape: clear of a display cutout and of a navigation bar at the side. The background still reaches the edges.
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).then(taps.filter)) {
                content()
                CoveredTapNotice(taps, Modifier.align(Alignment.Center).background(MaterialTheme.colorScheme.background).padding(Spacing.s24))
                NoticeHost(notices, Modifier.align(Alignment.BottomCenter).imePadding())
            }
        }
    }
}
