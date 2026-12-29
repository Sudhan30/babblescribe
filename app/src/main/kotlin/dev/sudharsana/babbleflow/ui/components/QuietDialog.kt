package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.ui.window.DialogProperties
import dev.sudharsana.babbleflow.R
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** One bounded dialog frame. Headings and long content scroll; actions stay in the visible window. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun DialogFrame(
    onDismiss: () -> Unit,
    modifier: Modifier,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOff),
    protectTaps: Boolean,
    actions: @Composable FlowRowScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        dismissOnBackPress = properties.dismissOnBackPress,
        dismissOnClickOutside = properties.dismissOnClickOutside,
        securePolicy = SecureFlagPolicy.SecureOff,
        usePlatformDefaultWidth = false,
        // The window fills the screen and the content pads itself by the window insets, so the keyboard
        // is one animated source. Do not size a dialog from a view listener: it moves with the keyboard.
        decorFitsSystemWindows = false,
    )) {
        // Same window setup as FullScreenDialog so safeDrawingPadding sees real insets. The dim stays.
        EdgeToEdgeDialogWindow(dimAmount = null, matchBarIcons = false)
        GuardDialogFromOverlays()
        val taps = rememberCoveredTaps(protectTaps)
        val dismissOutside = properties.dismissOnClickOutside
        Box(
            Modifier.fillMaxSize()
                .pointerInput(dismissOutside) { detectTapGestures { if (dismissOutside) onDismiss() } }
                .safeDrawingPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier.widthIn(max = 560.dp).fillMaxWidth()
                    .padding(horizontal = Spacing.s24, vertical = Spacing.s24)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .then(taps.filter),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
            ) {
                var scrollTogether by remember { mutableStateOf(false) }
                val density = LocalDensity.current
                // Stable limit: the screen minus the system bars, never the keyboard, so opening the
                // keyboard cannot flip the layout.
                val bars = with(density) { (WindowInsets.systemBars.getTop(density) + WindowInsets.systemBars.getBottom(density)).toDp() }
                val available = (LocalConfiguration.current.screenHeightDp.dp - bars - Spacing.s24 * 2).coerceAtLeast(0.dp)
                val actionLimit = with(density) { ((available - Spacing.s24 * 2).coerceAtLeast(0.dp) / 2).toPx() }
                if (scrollTogether) {
                    // Long destination names can make the actions taller than the window.
                    // In that case the entire dialog scrolls, so no part of the label is lost.
                    Column(Modifier.padding(Spacing.s24).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s12), content = body)
                        CoveredTapNotice(taps)
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s8, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(Spacing.s8), content = actions)
                    }
                } else Column(Modifier.padding(Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s12)) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(Spacing.s12), content = body,
                    )
                    CoveredTapNotice(taps)
                    FlowRow(
                        Modifier.fillMaxWidth().onSizeChanged { if (it.height > actionLimit) scrollTogether = true },
                        horizontalArrangement = Arrangement.spacedBy(Spacing.s8, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(Spacing.s8), content = actions,
                    )
                }
            }
        }
    }
}

/** A null dismiss label hides the dismiss button. Back and outside taps use onDismiss, and are off while [dismissEnabled] is false. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun QuietDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    dismissLabel: String? = stringResource(R.string.cancel),
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    onDismissClick: () -> Unit = onDismiss,
    /** Deletes or sends something, or holds a key or a consent ([CoveredTaps]). */
    protectTaps: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Back and an outside tap follow dismissEnabled, so a dialog that is busy cannot be closed (and its form wiped) from under the work.
    DialogFrame(onDismiss, modifier, DialogProperties(dismissOnBackPress = dismissEnabled, dismissOnClickOutside = dismissEnabled, usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOff), protectTaps, actions = {
        if (dismissLabel != null) TextButton(onDismissClick, Modifier.heightIn(min = 48.dp), enabled = dismissEnabled) { Text(dismissLabel, style = MaterialTheme.typography.labelLarge) }
        TextButton(onConfirm, Modifier.heightIn(min = 48.dp), enabled = confirmEnabled) { Text(confirmLabel, style = MaterialTheme.typography.labelLarge) }
    }) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

/** Slot equivalent for existing confirmation and result-review dialogs, using the same bounded frame. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun AdaptiveAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOff),
    protectTaps: Boolean = false,
) {
    DialogFrame(onDismissRequest, modifier, properties, protectTaps, actions = { dismissButton?.invoke(); confirmButton() }) {
        title?.let { ProvideTextStyle(MaterialTheme.typography.titleLarge) { it() } }
        text?.let { ProvideTextStyle(MaterialTheme.typography.bodyMedium) { it() } }
    }
}
