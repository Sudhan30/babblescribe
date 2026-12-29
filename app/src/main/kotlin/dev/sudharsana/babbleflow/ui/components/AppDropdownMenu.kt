package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe

/** The app's menu: 14dp corners, the surface fill, a hairline edge and a small shadow, with no tonal tint. */
@Composable internal fun AppDropdownMenu(
    expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded, onDismissRequest, modifier, shape = MaterialTheme.shapes.medium, containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp, shadowElevation = 3.dp, border = BorderStroke(1.dp, BabbleScribe.colors.hairline),
    ) {
        GuardMenuFromOverlays()
        content()
    }
}
