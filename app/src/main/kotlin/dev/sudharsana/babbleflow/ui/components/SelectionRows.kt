package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * One tick box and its label as ONE control. The whole row is the touch target and reads to a screen reader as a single checkbox
 * with its label and state: the box itself gets no click handler of its own. Pass a test tag or other modifiers in [modifier].
 * [labelGap] is the space between the box and the label; [textStyle] is the label's type role.
 */
@Composable internal fun CheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    minHeight: Dp = SELECTION_ROW_MIN_HEIGHT,
    labelGap: Dp = Spacing.s12,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = minHeight)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, null, enabled = enabled)
        Text(label, Modifier.padding(start = labelGap), style = textStyle)
    }
}

/**
 * One radio button and its label as ONE control, the same way as [CheckboxRow]: the whole row is selectable with the radio button
 * role and the selected state, and the button itself gets no click handler.
 */
@Composable internal fun RadioRow(
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    minHeight: Dp = SELECTION_ROW_MIN_HEIGHT,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = minHeight)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, null, enabled = enabled)
        Text(label, Modifier.padding(start = Spacing.s12), style = textStyle)
    }
}

private val SELECTION_ROW_MIN_HEIGHT = 48.dp
