package dev.sudharsana.babbleflow

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.theme.Spacing

// Shared text and column helpers still used by feature screens.

@Composable internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=Spacing.gutter,vertical=Spacing.s24),
        verticalArrangement=Arrangement.spacedBy(Spacing.s24),content=content)
}
@Composable internal fun MutedText(value: String, modifier: Modifier = Modifier) {
    Text(value,modifier,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
}
