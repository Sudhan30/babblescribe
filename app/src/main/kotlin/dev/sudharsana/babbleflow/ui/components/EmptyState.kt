package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * A 48dp tonal medallion above the words. [icon] names the glyph (a neutral inbox by default); [tone] picks its container colours (the same
 * roles a [Section] badge uses) and defaults to the neutral quiet container. Pass `icon = null` for an error, which stays plain words. The
 * icon is decorative: the words say everything. [title] is optional and is a heading; [action] is usually a [PrimaryButton].
 */
@Composable internal fun EmptyState(
    message: String,
    modifier: Modifier = Modifier,
    title: String? = null,
    action: (@Composable () -> Unit)? = null,
    icon: ImageVector? = Icons.Rounded.Inbox,
    tone: SectionTone = SectionTone.NEUTRAL,
) {
    Column(modifier.fillMaxWidth().padding(vertical = Spacing.s24), verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
        if (icon != null) {
            val scheme = MaterialTheme.colorScheme
            val (fill, ink) = when (tone) {
                SectionTone.WRITING -> scheme.secondaryContainer to scheme.onSecondaryContainer
                SectionTone.INSIGHTS -> scheme.tertiaryContainer to scheme.onTertiaryContainer
                SectionTone.CAPTURE -> scheme.primaryContainer to scheme.onPrimaryContainer
                SectionTone.NEUTRAL -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
            }
            // The medallion sits 12dp above the words (the column's 8dp and 4dp more here).
            Box(Modifier.padding(bottom = Spacing.s4)) {
                Box(Modifier.testTag("empty-state-medallion").size(48.dp).clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp), tint = ink)
                }
            }
        }
        if (title != null) Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(message, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (action != null) {
            Column(Modifier.padding(top = Spacing.s8)) { action() }
        }
    }
}
