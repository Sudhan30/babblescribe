package dev.sudharsana.babbleflow.ui.components

import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.R
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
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
 * One short sentence, then an optional "Learn more" that reveals the longer explanation in place.
 * Use it instead of a paragraph of help text.
 */
@Composable internal fun LearnMore(
    summary: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable(summary) { mutableStateOf(false) }
    val stateText = stringResource(if (open) R.string.state_expanded else R.string.state_collapsed)
    // Remove animations also stops the expand motion.
    val reduced = rememberReducedMotion()
    Column(modifier.fillMaxWidth().then(if (reduced) Modifier else Modifier.animateContentSize()), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
        Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            stringResource(if (open) R.string.learn_show_less else R.string.learn_more),
            Modifier.heightIn(min = 48.dp)
                .clickable(role = Role.Button) { open = !open }
                .semantics { stateDescription = stateText }
                .wrapContentHeight(Alignment.CenterVertically),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
        )
        if (open) {
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
