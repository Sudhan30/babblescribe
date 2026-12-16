package dev.sudharsana.babbleflow.ui.components

import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * The one chip for picking from a short set (pick one, or switch one on). [SettingsChooser], the Insights filters and the Notes filters all use it.
 * Selected is a tinted fill and a primary border; unselected keeps the outline, so the state never rests on colour alone. FilterChip keeps the 48 dp
 * target and tells the screen reader the chip is selected. A caller tags it through [modifier] (`Modifier.testTag(...)`).
 * Use [ActionChip] to do something and [StatusBadge] to show a state.
 */
@Composable internal fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelLarge) },
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true, selected = selected,
            borderColor = MaterialTheme.colorScheme.outline,
            selectedBorderColor = MaterialTheme.colorScheme.primary,
        ),
    )
}
