package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Keeps content clear of a display cutout and of a navigation bar at the side, as in landscape. Put it inside the background, which then still
 * reaches the edge. It adds nothing where a parent already did this.
 */
@Composable internal fun Modifier.clearOfSideEdges(): Modifier = windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
