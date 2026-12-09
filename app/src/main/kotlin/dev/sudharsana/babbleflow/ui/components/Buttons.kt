package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * The one look of "not available now" for text and icons: the secondary ink, with no extra alpha, so it keeps the 4.5:1 contrast the palette is tested for.
 * The shared buttons (PrimaryButton, SecondaryButton, ActionChip), the note dock and ChoiceTabs use this; they are told apart when disabled by this colour and by their missing click, not by fading. Plain Material text buttons elsewhere keep their default look for now.
 */
@Composable internal fun disabledContentColor(): Color = MaterialTheme.colorScheme.onSurfaceVariant

@Composable private fun ButtonLabel(text: String, icon: ImageVector?) {
    if (icon != null) {
        Icon(icon, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
    }
    Text(text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
}

/** The single accent action on a screen. Filled, 48dp, no elevation. */
@Composable internal fun PrimaryButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, icon: ImageVector? = null,
) {
    Button(
        onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh, disabledContentColor = disabledContentColor(),
        ),
        elevation = null,
    ) { ButtonLabel(text, icon) }
}

/** Hairline outline, ink text. For the second action next to a [PrimaryButton]. */
@Composable internal fun SecondaryButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, icon: ImageVector? = null,
) {
    OutlinedButton(
        onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.outlineVariant),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface, disabledContentColor = disabledContentColor()),
    ) { ButtonLabel(text, icon) }
}

/**
 * A chip that runs one action. Enabled chips use the same outline as [SecondaryButton] and ink text, so an unselected
 * chip never reads as disabled. Disabled chips keep muted but readable text (at least 4.5:1) with the faint hairline outline.
 */
@Composable internal fun ActionChip(
    onClick: () -> Unit, label: @Composable () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
) {
    AssistChip(
        onClick, label, modifier, enabled = enabled,
        colors = AssistChipDefaults.assistChipColors(
            labelColor = MaterialTheme.colorScheme.onSurface, disabledLabelColor = disabledContentColor(),
        ),
        border = AssistChipDefaults.assistChipBorder(
            enabled, borderColor = MaterialTheme.colorScheme.outline, disabledBorderColor = MaterialTheme.colorScheme.outlineVariant,
        ),
    )
}
