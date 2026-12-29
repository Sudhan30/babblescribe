package dev.sudharsana.babbleflow.ui.components
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.ui.platform.testTag

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import dev.sudharsana.babbleflow.ui.rememberReducedMotion
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * The one bottom sheet of the app. It carries the fixes the dialog frame ([QuietDialog]) already has:
 *
 * * **One keyboard source.** The sheet pads its content by the window insets once (the navigation bar, or the keyboard when it is up). Material's
 *   sheet already rises above the keyboard and consumes that inset, so the keyboard term below can never add a second lift. Do not add
 *   `imePadding` or read the keyboard height inside.
 * * **Samsung three button navigation.** Some phones hand a sheet window zero navigation bar inset while it still reaches under the buttons. The
 *   inset is the larger of the window's and the host activity's ([dialogNavigationBarsInsets]), as for dialogs.
 * * **Actions stay visible.** [actions] sit under the body and never scroll; the [content] above them scrolls when it is taller than the window
 *   (turn that off with [scrollBody] for a body that is a lazy list with its own bounded height).
 * * **Screenshots allowed.** The sheet window is never `FLAG_SECURE`; the owner allows screenshots throughout the app.
 * * **Pages.** Pass [onBack] to show an in-sheet back arrow (described by [backDescription], which the caller supplies in the phone's language)
 *   and to make the system Back go to the previous page instead of closing the sheet.
 * * **Its own notices.** A sheet is a separate window, so it hosts its own [NoticeHost]; a notice posted while it is open shows inside it.
 * * **Reduced motion.** The slide is the standard Material one. With Remove animations on ([rememberReducedMotion]) the sheet starts already open, so
 *   it does not slide in; Compose's own motion scale, which follows the same setting (scale 0), also makes the slide out finish at once.
 *
 * **[onDismiss] only closes the sheet.** A swipe down, a tap on the scrim and Back all call it. It must never confirm, send or start work; give
 * every such action its own visible button in [actions] or [content]. `AppSheetContractTest` opens every sheet in the app and checks this.
 *
 * Let long text use the sheet's own scroll, not a fixed height. [title] is a heading when given; sheets that draw their own heading leave it null.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AppSheet(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    onBack: (() -> Unit)? = null,
    backDescription: String? = null,
    scrollBody: Boolean = true,
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    /** Deletes or sends something, or holds a key or a consent ([CoveredTaps]). */
    protectTaps: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    require(onBack == null || backDescription != null) { "A sheet page with a back arrow needs its description" }
    val notices = remember { SnackbarHostState() }
    val density = LocalDensity.current
    val sheetState = if (rememberReducedMotion()) {
        // Same thresholds as rememberModalBottomSheetState, but opened from the start: no slide in under Remove animations.
        remember { SheetState(true, { with(density) { 56.dp.toPx() } }, { with(density) { 125.dp.toPx() } }, SheetValue.Expanded) }
    } else rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // The window's horizontal safe area keeps landscape cut-outs clear. The keyboard term only matters if the sheet itself has not consumed it.
    val insets = dialogNavigationBarsInsets().union(WindowInsets.ime).union(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = modifier,
        sheetState = sheetState,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOff),
    ) {
        GuardDialogFromOverlays()
        val taps = rememberCoveredTaps(protectTaps)
        // Declared inside the sheet content so it takes precedence over the sheet's own handler: Back goes up one page first.
        if (onBack != null) BackHandler(onBack = onBack)
        Box(Modifier.fillMaxWidth().windowInsetsPadding(insets).then(taps.filter)) {
            Column(Modifier.fillMaxWidth()) {
                if (onBack != null || title != null) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .padding(start = if (onBack != null) Spacing.s8 else Spacing.gutter, end = Spacing.gutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onBack != null) {
                            IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, backDescription) }
                        }
                        if (title != null) {
                            Text(
                                title, Modifier.weight(1f).semantics { heading() },
                                style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                val bodyScroll = rememberScrollState()
                Box(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    Column(
                        Modifier.fillMaxWidth()
                            .then(if (scrollBody) Modifier.verticalScroll(bodyScroll) else Modifier)
                            .padding(horizontal = Spacing.gutter)
                            .padding(bottom = if (actions == null) Spacing.s24 else Spacing.s8),
                        verticalArrangement = Arrangement.spacedBy(Spacing.s12),
                        content = content,
                    )
                    // A row cut by the sheet's edge says there is more: a short fade into the sheet color while the body can still scroll down.
                    if (scrollBody && bodyScroll.canScrollForward) {
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(32.dp).testTag("sheet-scroll-cue")
                                .background(Brush.verticalGradient(listOf(Color.Transparent, BottomSheetDefaults.ContainerColor))),
                        )
                    }
                }
                CoveredTapNotice(taps, Modifier.padding(horizontal = Spacing.gutter).padding(bottom = Spacing.s8))
                if (actions != null) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = Spacing.gutter).padding(bottom = Spacing.s24),
                        verticalArrangement = Arrangement.spacedBy(Spacing.s8),
                        content = actions,
                    )
                }
            }
            NoticeHost(notices, Modifier.align(Alignment.BottomCenter))
        }
    }
}
