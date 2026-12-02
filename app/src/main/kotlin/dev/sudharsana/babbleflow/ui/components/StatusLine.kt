package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

internal class StatusSegment(val text: String, val onClick: (() -> Unit)? = null)

/** One muted line of facts, "A · B · C". Segments with an [StatusSegment.onClick] open their setting. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun StatusLine(segments: List<StatusSegment>, modifier: Modifier = Modifier) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    FlowRow(modifier) {
        segments.forEachIndexed { index, segment ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                val tap = segment.onClick
                Text(
                    segment.text,
                    // A tappable segment is a full 48dp target (the text alone is about 37dp tall); a plain one keeps the old padding.
                    Modifier.then(if (tap != null) Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = tap).wrapContentHeight(Alignment.CenterVertically) else Modifier.padding(vertical = 8.dp)),
                    style = MaterialTheme.typography.bodyMedium, color = muted,
                )
                if (index < segments.lastIndex) {
                    // The dot is only a visual separator: a screen reader must not say "middle dot".
                    Text(SEPARATOR_DOT, Modifier.padding(horizontal = 8.dp).clearAndSetSemantics { }, style = MaterialTheme.typography.bodyMedium, color = muted)
                }
            }
        }
    }
}

/** A visual separator only; it carries no words. */
private const val SEPARATOR_DOT = "\u00B7"
