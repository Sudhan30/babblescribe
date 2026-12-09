package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** How loud a [StatusBadge] is. The words and icon carry the meaning; the tone only sets the colours. */
internal enum class BadgeTone { NEUTRAL, ACCENT, PROBLEM }

/**
 * A small read only pill that shows a state (where a take goes, that a take is private). It never takes a tap; use [ActionChip] to do something and
 * [ChoiceChip] to pick. Give it words, and an [icon] when one helps: a tone is never the only signal. The icon is decorative (the text is read).
 * A caller adds a test tag or its own screen reader text through [modifier].
 */
@Composable internal fun StatusBadge(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, tone: BadgeTone = BadgeTone.NEUTRAL) {
    val (container, content) = tone.colors()
    Row(
        modifier.clip(RoundedCornerShape(50)).background(container).padding(horizontal = Spacing.s12, vertical = BadgeVerticalPadding),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(BadgeGap),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint = content)
        Text(text, style = MaterialTheme.typography.labelMedium, color = content)
    }
}

private val BadgeVerticalPadding = 6.dp
private val BadgeGap = 6.dp

@Composable private fun BadgeTone.colors(): Pair<Color, Color> = when (this) {
    BadgeTone.NEUTRAL -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    BadgeTone.ACCENT -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    BadgeTone.PROBLEM -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
}
