package dev.sudharsana.babbleflow.ui.components

import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.Spacing
import dev.sudharsana.babbleflow.ui.theme.tabular

/**
 * One step of an ordered checklist. Numbers are meaningful here because the order matters. A finished step shows a
 * filled check; an open step shows its number. [content] holds the step's single action.
 */
@Composable internal fun SetupStep(
    number: Int,
    title: String,
    supporting: String,
    done: Boolean,
    modifier: Modifier = Modifier,
    divider: Boolean = true,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val hairline = BabbleScribe.colors.hairline
    val scheme = MaterialTheme.colorScheme
    val stateText = stringResource(if (done) R.string.step_state_done else R.string.step_state_not_done)
    Row(
        modifier.fillMaxWidth()
            .drawBehind { if (divider) drawLine(hairline, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1.dp.toPx()) }
            .padding(vertical = Spacing.s16),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s16),
    ) {
        StepMarker(number, done)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.s4)) {
            Text(
                title, Modifier.semantics { stateDescription = stateText },
                style = MaterialTheme.typography.titleMedium, color = scheme.onSurface,
            )
            Text(supporting, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            if (content != null) Column(Modifier.padding(top = Spacing.s8), content = content)
        }
    }
}

/** The 32dp circle that leads a step: a filled check when [done], else the step's number in an outlined ring. Shared by [SetupStep] and the flow rows. */
@Composable internal fun StepMarker(number: Int, done: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier.size(32.dp)
            .then(if (done) Modifier.background(scheme.primary, CircleShape) else Modifier.border(BorderStroke(1.dp, scheme.outline), CircleShape)),
        contentAlignment = Alignment.Center,
    ) {
        if (done) Icon(Icons.Rounded.Check, null, Modifier.size(18.dp), tint = scheme.onPrimary)
        else Text(number.toString(), style = MaterialTheme.typography.labelLarge.tabular(), color = scheme.onSurfaceVariant)
    }
}
