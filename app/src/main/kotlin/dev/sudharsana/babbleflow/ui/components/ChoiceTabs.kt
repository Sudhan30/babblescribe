package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** A quiet single choice: plain words in a row, the chosen one inked with an accent underline. */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ChoiceTabs(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val accent = MaterialTheme.colorScheme.primary
    FlowRow(
        modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s24),
        verticalArrangement = Arrangement.spacedBy(Spacing.s4),
    ) {
        options.forEach { (value, label) ->
            val chosen = value == selected
            Box(
                Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                    .selectable(chosen, enabled = enabled, role = Role.Tab) { onSelect(value) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    Modifier
                        .drawBehind {
                            if (chosen) {
                                val y = size.height - 1.dp.toPx()
                                drawLine(accent, Offset(0f, y), Offset(size.width, y), 2.dp.toPx())
                            }
                        }
                        .padding(vertical = Spacing.s8),
                    style = MaterialTheme.typography.labelLarge,
                    // Disabled tabs share the app's one disabled colour; the chosen one still shows its underline, so the choice stays readable.
                    color = if (!enabled) disabledContentColor() else if (chosen) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (trailing != null) {
            Box(Modifier, contentAlignment = Alignment.CenterEnd) { trailing() }
        }
    }
}
