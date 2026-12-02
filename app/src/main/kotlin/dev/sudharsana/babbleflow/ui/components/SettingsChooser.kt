package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * One choice in a [SettingsChooser]. [value] is what gets stored and never changes with the phone's language; [label] is what the
 * user reads. Keep the two apart: a label is wording, a value is data.
 */
internal data class ChooserOption(val value: String, val label: String, val tag: String? = null)

/**
 * The one chip row for a short, single choice on a Settings page (Appearance, Keyboard position). Chips wrap onto a second line at
 * large text or in a long language instead of clipping. Reports [ChooserOption.value] through [onSelect], never the label.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun SettingsChooser(
    options: List<ChooserOption>,
    selected: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier.padding(vertical = Spacing.s12),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s8),
        verticalArrangement = Arrangement.spacedBy(Spacing.s8),
    ) {
        options.forEach { option ->
            val isSelected = selected == option.value
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(option.value) },
                label = { Text(option.label, style = MaterialTheme.typography.labelLarge) },
                modifier = if (option.tag != null) Modifier.testTag(option.tag) else Modifier,
                shape = MaterialTheme.shapes.small,
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = true, selected = isSelected,
                    borderColor = MaterialTheme.colorScheme.outline,
                    selectedBorderColor = MaterialTheme.colorScheme.primary,
                ),
            )
        }
    }
}
