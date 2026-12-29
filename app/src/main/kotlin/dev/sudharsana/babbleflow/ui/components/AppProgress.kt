package dev.sudharsana.babbleflow.ui.components

import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe

/** The app's progress bar while the amount is unknown: teal on a hairline track. */
@Composable internal fun AppProgress(modifier: Modifier = Modifier) {
    LinearProgressIndicator(modifier, color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline, gapSize = 0.dp)
}

/** The app's progress bar at a known amount from 0 to 1: the same colours, with no gap and no dot at the far end. */
@Composable internal fun AppProgress(progress: () -> Float, modifier: Modifier = Modifier) {
    LinearProgressIndicator(
        progress, modifier, color = MaterialTheme.colorScheme.primary, trackColor = BabbleScribe.colors.hairline,
        gapSize = 0.dp, drawStopIndicator = {},
    )
}
