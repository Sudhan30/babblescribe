package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** Title in Inter, optional back arrow, optional leading mark and trailing actions. A long title wraps to [titleMaxLines] lines. No fill, no shadow; a hairline shows while [LocalTopBarLift] says the page is scrolled. */
@Composable internal fun AppTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backDescription: String? = null,
    titleMaxLines: Int = 2,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    require(onBack == null || backDescription != null) { "A top bar with a back arrow needs its description" }
    val lifted = LocalTopBarLift.current?.lifted == true
    val hairline = MaterialTheme.colorScheme.outlineVariant
    // The hairline is drawn under the status bar padding too, so it spans the full bar. It appears and disappears with no animation.
    Row(
        modifier.fillMaxWidth()
            .semantics { this[TopBarLiftedKey] = lifted }
            .drawBehind { if (lifted) drawLine(hairline, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx()) }
            .statusBarsPadding().clearOfSideEdges().heightIn(min = 64.dp)
            .padding(start = if (onBack != null) Spacing.s8 else Spacing.gutter, end = Spacing.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, backDescription) }
            Spacer(Modifier.width(Spacing.s4))
        }
        if (leading != null) {
            leading()
            Spacer(Modifier.width(Spacing.s12))
        }
        Text(
            title, Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface,
            maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}
