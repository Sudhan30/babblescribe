package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sudharsana.babbleflow.ui.theme.BabbleScribe
import dev.sudharsana.babbleflow.ui.theme.tabular
import kotlin.math.ceil
import kotlin.math.max

/** One point of the line: its [value] (null leaves a gap) and the short [axisLabel] under it. */
internal class LinePoint(val value: Double?, val axisLabel: String)

/**
 * A quiet line on the same palette as [InsightsChart]: hairline grid, accent line and dots, a dashed [reference] line
 * (the period median) and the selected value above its dot. Gaps in the data break the line instead of bridging it.
 */
@Composable internal fun InsightsLine(
    points: List<LinePoint>,
    selected: Int,
    onSelect: (Int) -> Unit,
    description: String,
    reference: Double? = null,
    modifier: Modifier = Modifier,
) {
    if (points.isEmpty()) return
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val hairline = BabbleScribe.colors.hairline
    val outline = MaterialTheme.colorScheme.outline
    val base = MaterialTheme.typography.bodySmall
    val labelStyle = remember(base, muted) { base.copy(fontSize = 11.sp, lineHeight = 14.sp, color = muted).tabular() }

    val peak = max(points.maxOfOrNull { it.value?.takeIf { v -> v.isFinite() } ?: 0.0 } ?: 0.0, reference?.takeIf { it.isFinite() } ?: 0.0).let { if (it <= 0.0) 1.0 else it }
    val xLabels = remember(points, labelStyle) { points.map { measurer.measure(it.axisLabel, labelStyle) } }
    val topLabel = remember(peak, labelStyle) { measurer.measure(axisCount(peak), labelStyle) }
    val zeroLabel = remember(labelStyle) { measurer.measure("0", labelStyle) }
    val picked = points[selected.coerceIn(points.indices)].value?.takeIf { it.isFinite() }
    val valueLabel = remember(picked, labelStyle) { picked?.let { measurer.measure(if (it >= Long.MAX_VALUE.toDouble()) axisCount(it) else Math.round(it).toString(), labelStyle.copy(color = accent)) } }
    val compactValueLabel = remember(picked, labelStyle) { picked?.let { measurer.measure(axisCount(it), labelStyle.copy(color = accent)) } }
    val gutter = with(density) { max(topLabel.size.width, zeroLabel.size.width) + 10.dp.toPx() }
    // Room for the peak label above the peak dot, whatever the font scale (a fixed 20dp overlapped the dot at 2.0x).
    val topPad = with(density) { insightsLineTopPad(max(valueLabel?.size?.height ?: 0, zeroLabel.size.height), density = this) }
    val axisGap = with(density) { 8.dp.toPx() }
    // Taller labels at large text make the canvas taller too, so the plot keeps its height. At normal text size this is 168dp.
    val canvasHeight = insightsCanvasHeight(topPad + xLabels.maxOf { it.size.height } + axisGap, LINE_LABEL_SPACE, density)

    Canvas(
        modifier.fillMaxWidth().height(canvasHeight)
            .semantics { contentDescription = description }
            .pointerInput(points.size, gutter) {
                detectTapGestures { tap ->
                    val step = (size.width - gutter) / points.size
                    onSelect(((tap.x - gutter) / step).toInt().coerceIn(points.indices))
                }
            },
    ) {
        val xAxisHeight = xLabels.maxOf { it.size.height }
        val plotBottom = size.height - xAxisHeight - axisGap
        val plotHeight = plotBottom - topPad
        if (size.width <= gutter || plotHeight <= 0f) return@Canvas
        val step = (size.width - gutter) / points.size
        fun x(i: Int) = gutter + i * step + step / 2
        fun y(v: Double) = plotBottom - (plotHeight * (v / peak)).toFloat()

        listOf(0f, .5f, 1f).forEach { fraction ->
            val gy = plotBottom - plotHeight * fraction
            drawLine(if (fraction == 0f) outline else hairline, Offset(gutter, gy), Offset(size.width, gy), 1.dp.toPx())
        }
        drawText(topLabel, color = muted, topLeft = Offset(gutter - 10.dp.toPx() - topLabel.size.width, topPad - topLabel.size.height / 2f))
        drawText(zeroLabel, color = muted, topLeft = Offset(gutter - 10.dp.toPx() - zeroLabel.size.width, plotBottom - zeroLabel.size.height / 2f))

        reference?.takeIf { it.isFinite() }?.let {
            drawLine(
                muted, Offset(gutter, y(it)), Offset(size.width, y(it)), 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
            )
        }
        points.forEachIndexed { i, p ->
            val v = p.value?.takeIf { it.isFinite() } ?: return@forEachIndexed
            val next = points.getOrNull(i + 1)?.value?.takeIf { it.isFinite() }
            if (next != null) drawLine(accent, Offset(x(i), y(v)), Offset(x(i + 1), y(next)), 2.dp.toPx())
        }
        points.forEachIndexed { i, p ->
            val v = p.value?.takeIf { it.isFinite() } ?: return@forEachIndexed
            drawCircle(accent, if (i == selected) 5.dp.toPx() else 3.dp.toPx(), Offset(x(i), y(v)))
        }
        if (picked != null && valueLabel != null) {
            val label = if (valueLabel.size.width <= size.width - gutter) valueLabel else compactValueLabel!!
            val lx = chartLabelX(x(selected), label.size.width.toFloat(), gutter, size.width)
            drawText(label, color = accent, topLeft = Offset(lx, (y(picked) - label.size.height - 8.dp.toPx()).coerceAtLeast(0f)))
        }

        val widest = xLabels.maxOf { it.size.width }
        val stride = max(1, ceil((widest * 1.5f + 8.dp.toPx()) / step).toInt())
        var index = points.lastIndex
        while (index >= 0) {
            val label = xLabels[index]
            val lx = chartLabelX(x(index), label.size.width.toFloat(), gutter - 4.dp.toPx(), size.width)
            drawText(label, color = if (index == selected) accent else muted, topLeft = Offset(lx, size.height - xAxisHeight))
            index -= stride
        }
    }
}

/** Room for the labels at normal text size on the line chart: the 14sp peak label and 14dp above the plot, the axis labels (14dp) and the 8dp gap. */
private val LINE_LABEL_SPACE = 50.dp

/** Space above the plot for the peak label: its height plus 8dp above the dot and 6dp for the dot itself, so the two never overlap at any font scale. */
internal fun insightsLineTopPad(labelHeightPx: Int, density: androidx.compose.ui.unit.Density): Float = labelHeightPx + with(density) { 14.dp.toPx() }
