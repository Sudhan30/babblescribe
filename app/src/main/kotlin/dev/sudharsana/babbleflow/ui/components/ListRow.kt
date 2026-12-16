package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * One list line: optional leading icon, title, supporting text, trailing content. 56dp minimum (64dp with
 * supporting text), ripple when [onClick] is set, hairline underneath.
 */
@Composable internal fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    leadingIcon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    divider: Boolean = true,
    titleMaxLines: Int = Int.MAX_VALUE,
    supportingMaxLines: Int = 1,
    titleStyle: TextStyle = MaterialTheme.typography.bodyLarge,
    supportingStyle: TextStyle = MaterialTheme.typography.bodySmall,
    trailingBelow: Boolean = false,
    /** What a screen reader says the tap does, for a row that opens something. */
    onClickLabel: String? = null,
    /** A custom leading slot, such as a tone badge. Wins over [leadingIcon] when both are set. */
    leading: (@Composable () -> Unit)? = null,
    /** A small line between the title and the supporting text, for a row whose trailing label has no room beside a long name at large text. */
    belowTitle: (@Composable () -> Unit)? = null,
) {
    val hairline = BabbleScribe.colors.hairline
    val inset = LocalCardInset.current
    val rowModifier = Modifier.fillMaxWidth().bleed(inset).then(modifier)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick) else Modifier)
            .drawBehind { if (divider) drawLine(hairline, Offset(inset.toPx(), size.height - 0.5f), Offset(size.width - inset.toPx(), size.height - 0.5f), 1.dp.toPx()) }
            .heightIn(min = if (supporting != null) 64.dp else 56.dp)
            .padding(horizontal = inset, vertical = Spacing.s12)
    val labels: @Composable RowScope.() -> Unit = {
        if (leading != null) {
            leading()
        } else if (leadingIcon != null) {
            Icon(leadingIcon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = titleStyle, color = MaterialTheme.colorScheme.onSurface, maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
            belowTitle?.invoke()
            if (supporting != null) {
                Text(supporting, style = supportingStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = supportingMaxLines, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (trailingBelow) {
        Column(rowModifier, verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s16), content = labels)
            androidx.compose.foundation.layout.Box(Modifier.align(Alignment.End)) { trailing?.invoke() }
        }
    } else Row(rowModifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s16)) {
        labels()
        trailing?.invoke()
    }

}
