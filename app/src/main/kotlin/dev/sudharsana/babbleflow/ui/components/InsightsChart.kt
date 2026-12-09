package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.tabular
import java.text.NumberFormat
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** One bar: its [value], the short [axisLabel] under it, and whether it lies in the future. */
internal class ChartBar(val value: Long, val axisLabel: String, val upcoming: Boolean = false)

private val plainCount: NumberFormat = NumberFormat.getIntegerInstance()

/** 1,240 stays 1,240 on the selected bar; the y axis shortens large values so the gutter stays narrow. */
internal fun axisCount(value: Long): String = when {
    value >= 1_000_000_000_000_000 -> String.format(java.util.Locale.getDefault(), "%.1e", value.toDouble())
    value >= 1_000_000_000_000 -> String.format(java.util.Locale.getDefault(), "%.1fT", value / 1_000_000_000_000.0).replace(".0T", "T")
    value >= 1_000_000_000 -> String.format(java.util.Locale.getDefault(), "%.1fB", value / 1_000_000_000.0).replace(".0B", "B")
    value >= 1_000_000 -> String.format(java.util.Locale.getDefault(), "%.1fM", value / 1_000_000.0).replace(".0M", "M")
    value >= 10_000 -> "${value / 1000}k"
    value >= 1_000 -> String.format(java.util.Locale.getDefault(), "%.1fk", value / 1000.0).replace(".0k", "k")
    else -> value.toString()
}

internal fun axisCount(value: Double): String =
    if (!value.isFinite()) value.toString() else if (value >= 1_000_000_000_000_000.0)
        String.format(java.util.Locale.getDefault(), "%.1e", value) else axisCount(Math.round(value))

/** The smallest height of [InsightsChart] and the line chart, at normal text size. The plot itself then keeps `168dp - label space`. */
internal val INSIGHTS_CANVAS_MIN_HEIGHT = 168.dp

/** Room for the labels at normal text size on the bar chart: the value label and its gap above (14dp + 6dp), the axis labels (14dp) and the 8dp gap. */
private val CHART_LABEL_SPACE = 42.dp

/**
 * The height of a chart canvas: [INSIGHTS_CANVAS_MIN_HEIGHT] plus whatever the measured labels need beyond [baseline], the label space at normal text
 * size. Larger text makes the labels taller, so the canvas grows with them and the plot keeps its height. The extra is whole dp, so the rounding of
 * a measured 14sp label at normal size never moves the canvas by a pixel.
 */
internal fun insightsCanvasHeight(labelSpacePx: Float, baseline: androidx.compose.ui.unit.Dp, density: androidx.compose.ui.unit.Density): androidx.compose.ui.unit.Dp =
    with(density) { INSIGHTS_CANVAS_MIN_HEIGHT + (labelSpacePx.toDp() - baseline).value.toInt().coerceAtLeast(0).dp }

/** A label wider than its plot still gets a valid drawing origin. */
internal fun chartLabelX(centre: Float, labelWidth: Float, plotStart: Float, canvasWidth: Float): Float {
    val right = (canvasWidth - labelWidth).coerceAtLeast(0f)
    val left = plotStart.coerceIn(0f, right)
    return (centre - labelWidth / 2).coerceIn(left, right)
}

/**
 * Activity bars on the editorial palette: accent bars, a faint hairline grid, muted axis labels.
 * The [selected] bar is drawn in full accent with its value above it, the peak is a shade lighter, the rest are
 * quieter. The y axis is labelled only at 0 and at the peak, which the bars actually reach. X labels thin out
 * automatically so they never touch.
 */
@Composable internal fun InsightsChart(
    bars: List<ChartBar>,
    selected: Int,
    onSelect: (Int) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
) {
    if (bars.isEmpty()) return
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val hairline = BabbleScribe.colors.hairline
    val outline = MaterialTheme.colorScheme.outline
    val base = MaterialTheme.typography.bodySmall
    val labelStyle = remember(base, muted) { base.copy(fontSize = 11.sp, lineHeight = 14.sp, color = muted).tabular() }

    val peak = bars.maxOf { it.value }
    val peakIndex = bars.indexOfLast { it.value == peak && peak > 0 }
    val xLabels = remember(bars, labelStyle) { bars.map { measurer.measure(it.axisLabel, labelStyle) } }
    val topLabel = remember(peak, labelStyle) { measurer.measure(axisCount(peak), labelStyle) }
    val zeroLabel = remember(labelStyle) { measurer.measure("0", labelStyle) }
    val selectedValue = bars[selected.coerceIn(bars.indices)].value
    val valueLabel = remember(selectedValue, labelStyle) {
        measurer.measure(plainCount.format(selectedValue), labelStyle.copy(color = accent))
    }

    val compactValueLabel = remember(selectedValue, labelStyle) { measurer.measure(axisCount(selectedValue), labelStyle.copy(color = accent)) }
    val gutter = with(density) { (max(topLabel.size.width, zeroLabel.size.width) + 10.dp.toPx()) }
    val topPad = with(density) { valueLabel.size.height + 6.dp.toPx() }
    val axisGap = with(density) { 8.dp.toPx() }
    val canvasHeight = insightsCanvasHeight(topPad + xLabels.maxOf { it.size.height } + axisGap, CHART_LABEL_SPACE, density)

    Canvas(
        modifier.fillMaxWidth().height(canvasHeight)
            .semantics { contentDescription = description }
            .pointerInput(bars.size, gutter) {
                detectTapGestures { tap ->
                    val step = (size.width - gutter) / bars.size
                    onSelect(((tap.x - gutter) / step).toInt().coerceIn(bars.indices))
                }
            },
    ) {
        val xAxisHeight = xLabels.maxOf { it.size.height }
        val plotTop = topPad
        val plotBottom = size.height - xAxisHeight - axisGap
        val plotHeight = plotBottom - plotTop
        if (size.width <= gutter || plotHeight <= 0f) return@Canvas
        val step = (size.width - gutter) / bars.size
        val hairlineWidth = 1.dp.toPx()

        // Grid: top, middle and baseline. Only the top and baseline carry a value.
        listOf(0f, .5f, 1f).forEach { fraction ->
            val y = plotBottom - plotHeight * fraction
            val color = if (fraction == 0f) outline else hairline
            drawLine(color, Offset(gutter, y), Offset(size.width, y), hairlineWidth)
        }
        if (peak > 0) drawLabel(topLabel, gutter - 10.dp.toPx() - topLabel.size.width, plotTop - topLabel.size.height / 2f, muted)
        drawLabel(zeroLabel, gutter - 10.dp.toPx() - zeroLabel.size.width, plotBottom - zeroLabel.size.height / 2f, muted)

        // Bars.
        val barWidth = min(28.dp.toPx(), step * .62f)
        bars.forEachIndexed { index, bar ->
            val left = gutter + index * step + (step - barWidth) / 2
            val height = if (peak > 0 && bar.value > 0) max(2.dp.toPx(), plotHeight * bar.value / peak) else 2.dp.toPx()
            val color = when {
                bar.value == 0L || bar.upcoming -> outline.copy(alpha = if (bar.upcoming) .45f else 1f)
                index == selected -> accent
                index == peakIndex -> accent.copy(alpha = .78f)
                else -> accent.copy(alpha = .5f)
            }
            drawRoundRect(color, Offset(left, plotBottom - height), Size(barWidth, height), CornerRadius(3.dp.toPx()))
        }

        // The selected value, centred over its bar and kept inside the plot.
        if (selectedValue > 0) {
            val centre = gutter + selected * step + step / 2
            val barTop = plotBottom - max(2.dp.toPx(), plotHeight * selectedValue / max(peak, 1L))
            val label = if (valueLabel.size.width <= size.width - gutter) valueLabel else compactValueLabel
            val x = chartLabelX(centre, label.size.width.toFloat(), gutter, size.width)
            drawLabel(label, x, barTop - label.size.height - 4.dp.toPx(), accent)
        }

        // X labels, thinned from the latest bar backwards so the newest is always named.
        val widest = xLabels.maxOf { it.size.width }
        val stride = max(1, ceil((widest * 1.5f + 8.dp.toPx()) / step).toInt())
        var index = bars.lastIndex
        while (index >= 0) {
            val label = xLabels[index]
            val centre = gutter + index * step + step / 2
            val x = chartLabelX(centre, label.size.width.toFloat(), gutter - 4.dp.toPx(), size.width)
            val color = if (index == selected) accent else muted
            drawLabel(label, x, size.height - xAxisHeight, color)
            index -= stride
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawLabel(layout: TextLayoutResult, x: Float, y: Float, color: Color) {
    drawText(layout, color = color, topLeft = Offset(x, y))
}
