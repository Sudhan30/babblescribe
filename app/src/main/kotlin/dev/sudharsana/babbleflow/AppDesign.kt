package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.sudharsana.babbleflow.ui.theme.Spacing

// Shared text and column helpers still used by feature screens.

@Composable internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=Spacing.gutter,vertical=Spacing.s24),
        verticalArrangement=Arrangement.spacedBy(Spacing.s24),content=content)
}
@Composable internal fun MutedText(value: String, modifier: Modifier = Modifier) {
    Text(value,modifier,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
}
/** Deprecated: use ListRow with a Switch trailing. */
@Composable internal fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(Spacing.s16)) {
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(Spacing.s4)) {
            Text(title,style=MaterialTheme.typography.titleMedium);MutedText(subtitle)
        }
        Switch(checked,onChange,Modifier.semantics {contentDescription=title})
    }
}
