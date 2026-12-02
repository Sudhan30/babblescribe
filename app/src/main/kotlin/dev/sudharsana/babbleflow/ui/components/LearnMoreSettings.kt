package dev.sudharsana.babbleflow.ui.components

import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.R
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.rememberReducedMotion
import dev.sudharsana.babbleflow.ui.theme.Spacing

/**
 * A collapsed "Learn more" line that expands in place. Keeps long explanations out of the way: the screen shows
 * one short sentence, and the detail sits behind this. [label] is also the accessible name ("Having trouble?").
 */
@Composable internal fun LearnMoreSettings(
    modifier: Modifier = Modifier,
    label: String? = null,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shown = label ?: stringResource(R.string.learn_more)
    var expanded by rememberSaveable(shown) { mutableStateOf(initiallyExpanded) }
    val stateText = stringResource(if (expanded) R.string.state_expanded else R.string.state_collapsed)
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = stateText },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s4),
        ) {
            Text(shown, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Icon(
                if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null,
                Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary,
            )
        }
        // Remove animations: show or hide at once instead of animating the size.
        val reduced = rememberReducedMotion()
        AnimatedVisibility(
            expanded,
            enter = if (reduced) EnterTransition.None else fadeIn() + expandVertically(),
            exit = if (reduced) ExitTransition.None else fadeOut() + shrinkVertically(),
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom = Spacing.s8), verticalArrangement = Arrangement.spacedBy(Spacing.s8), content = content)
        }
    }
}

/** The common case: the expanded part is one block of muted text. */
@Composable internal fun LearnMoreSettings(text: String, modifier: Modifier = Modifier, label: String? = null) {
    LearnMoreSettings(modifier, label) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
