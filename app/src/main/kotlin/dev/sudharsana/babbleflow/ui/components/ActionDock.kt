package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.BAR_LABEL_MIN_SP
import dev.sudharsana.babbleflow.ui.theme.Spacing

/** One action in a bottom action bar (the note page and the Meeting view). [tag] is its test tag. */
internal class DockItem(val icon: ImageVector, val label: String, val onClick: () -> Unit, val tag: String, val enabled: Boolean = true)

/**
 * The dock's actions, every one the same height. They share one row while each label shows whole at the smallest size its row allows, and take two
 * rows of two when one cannot (a large font, a narrow phone, a long word) rather than cut a word. [compact] shows icons alone (the keyboard is up).
 */
@Composable internal fun DockRows(actions: List<DockItem>, compact: Boolean) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val largeText = LocalDensity.current.fontScale > 1.3f
    // Every cell takes the height of the tallest one, in one row or two. The label sizes are worked out here (see fitLabelSize) so a cell's height is
    // known before it is measured, and the cells are measured once, at that height.
    SubcomposeLayout { constraints ->
        val width = constraints.maxWidth
        val padding = 2 * Spacing.s4.roundToPx()
        fun sizes(perRow: Int) = actions.map { fitLabelSize(measurer, it.label, style, BAR_LABEL_MIN_SP.sp, width / perRow - padding) }
        // All in one row when every label shows whole at its smallest size (or the keyboard is up and only icons show); otherwise two to a row.
        val inOneRow = compact || (!largeText && actions.all {
            measurer.measure(it.label, style.copy(fontSize = BAR_LABEL_MIN_SP.sp), maxLines = 2, constraints = Constraints(maxWidth = (width / actions.size - padding).coerceAtLeast(0))).fitsWithoutCutting()
        })
        val perRow = if (inOneRow) actions.size else 2
        val labelSizes = if (compact) actions.map { style.fontSize } else sizes(perRow)
        val cells = subcompose(Unit) {
            actions.forEachIndexed { i, a -> DockAction(a.icon, a.label, a.onClick, Modifier.testTag(a.tag), a.enabled, compact, labelSizes[i]) }
        }
        val height = cells.maxOfOrNull { it.minIntrinsicHeight(width / perRow) } ?: 0
        val rows = (cells.size + perRow - 1) / perRow
        val placed = cells.mapIndexed { i, cell ->
            val column = i % perRow
            val left = width * column / perRow
            Triple(cell.measure(Constraints.fixed(width * (column + 1) / perRow - left, height)), left, (i / perRow) * height)
        }
        layout(width, height * rows) { placed.forEach { (p, x, y) -> p.placeRelative(x, y) } }
    }
}

/**
 * One dock action: an icon over a label, at least 48dp tall. The label is shown at [labelSize] (see [fitLabelSize]): on one line where it fits, at its
 * normal size on two lines where it does not, and never cut. [compact] shows the icon alone, named for TalkBack.
 */
@Composable private fun DockAction(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, compact: Boolean, labelSize: TextUnit) {
    val tint = MaterialTheme.colorScheme.onSurface.let { if (enabled) it else it.copy(alpha = 0.38f) }
    Column(
        modifier.fillMaxHeight().heightIn(min = if (compact) 48.dp else 56.dp).clip(MaterialTheme.shapes.medium)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = Spacing.s4, vertical = if (compact) Spacing.s12 else Spacing.s8),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, if (compact) label else null, Modifier.size(24.dp), tint = tint)
        if (!compact) Text(label, style = MaterialTheme.typography.labelMedium.copy(fontSize = labelSize), color = tint, textAlign = TextAlign.Center, maxLines = 2)
    }
}
