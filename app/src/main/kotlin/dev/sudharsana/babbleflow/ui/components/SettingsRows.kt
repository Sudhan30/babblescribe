package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.stateDescription
import dev.sudharsana.babbleflow.R
import androidx.compose.ui.platform.LocalContext
import dev.sudharsana.babbleflow.localProblem
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Scrolling page body with the editorial gutter and 32dp between sections. It tells the top bar when it has scrolled ([topBarLift]). */
@Composable internal fun SettingsColumn(content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    Column(
        Modifier.topBarLift(scroll).fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = Spacing.gutter).padding(top = Spacing.s16, bottom = Spacing.s32),
        verticalArrangement = Arrangement.spacedBy(Spacing.section),
        content = content,
    )
}

/** A [ListRow] that opens another screen or dialog: supporting line shows the current value, chevron on the right. */
@Composable internal fun NavRow(
    title: String,
    supporting: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    divider: Boolean = true,
    leading: (@Composable () -> Unit)? = null,
    /** Null for a row that opens another screen. True or false for a row that opens in place: the chevron turns down while it is open and the state is read out. */
    expanded: Boolean? = null,
) {
    val stateText = expanded?.let { stringResource(if (it) R.string.state_expanded else R.string.state_collapsed) }
    ListRow(
        title, if (stateText == null) modifier else modifier.semantics { stateDescription = stateText },
        supporting = supporting, leadingIcon = icon, leading = leading, onClick = onClick, divider = divider, supportingMaxLines = Int.MAX_VALUE,
        trailing = {
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp).rotate(if (expanded == true) 90f else 0f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}

/** A [ListRow] with a Switch. The whole row toggles, and it reads as one switch to screen readers. */
@Composable internal fun SwitchRow(
    title: String,
    supporting: String?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    divider: Boolean = true,
    enabled: Boolean = true,
) {
    ListRow(
        title,
        modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        supporting = supporting, divider = divider, supportingMaxLines = Int.MAX_VALUE,
        trailing = {
            Switch(checked, null, enabled = enabled, colors = appSwitchColors())
        },
    )
}

/** The high contrast switch colors every switch in the app shares, so a switch outside [SwitchRow] does not fall back to the default Material look. */
@Composable internal fun appSwitchColors(): SwitchColors = SwitchDefaults.colors(
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
    uncheckedBorderColor = MaterialTheme.colorScheme.outline,
)

internal enum class StatusKind { Neutral, Success, Problem }

/** One inline result line, announced politely. Replaces toasts and tinted banners for in-screen outcomes. */
@Composable internal fun InlineStatus(message: String, modifier: Modifier = Modifier, kind: StatusKind = StatusKind.Neutral) {
    if (message.isBlank()) return
    val icon = when (kind) {
        StatusKind.Success -> Icons.Rounded.CheckCircle
        StatusKind.Problem -> Icons.Rounded.ErrorOutline
        StatusKind.Neutral -> null
    }
    val tint = when (kind) {
        StatusKind.Success -> MaterialTheme.colorScheme.primary
        StatusKind.Problem -> MaterialTheme.colorScheme.error
        StatusKind.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(Spacing.s8),
        verticalAlignment = Alignment.Top,
    ) {
        if (icon != null) Icon(icon, null, Modifier.padding(top = 2.dp).size(18.dp), tint = tint)
        Text(
            if (kind == StatusKind.Problem) LocalContext.current.localProblem(message) else message,
            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = if (kind == StatusKind.Problem) tint else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** A row that shows or hides a group of rows beneath it, such as "Advanced network settings". */
@Composable internal fun DisclosureRow(title: String, expanded: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier, divider: Boolean = true) {
    val stateText = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    ListRow(
        title, modifier.semantics { stateDescription = stateText }, onClick = onToggle, divider = divider,
        trailing = {
            Icon(
                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null,
                Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    )
}
