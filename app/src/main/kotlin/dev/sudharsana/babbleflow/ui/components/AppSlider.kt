package dev.sudharsana.babbleflow.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The app's slider: a 4dp track, teal up to the thumb and outline colour after it, and a round 20dp thumb, with no step dots and no gap.
 * The thumb's box is 48dp high, so the whole slider is a 48dp touch target. Range, steps and spoken values are Material's.
 * A slider focused by a keyboard or D-pad has an ink ring around its thumb. The ring is drawn outside the thumb's box and takes no room.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AppSlider(
    value: Float, onValueChange: (Float) -> Unit, valueRange: ClosedFloatingPointRange<Float>, modifier: Modifier = Modifier, steps: Int = 0,
) {
    val active = MaterialTheme.colorScheme.primary
    val inactive = MaterialTheme.colorScheme.outline
    // Only the state based Slider takes its own thumb and track. It is kept in step with [value] the way Material's value based one does it.
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    state.value = value
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val ring = MaterialTheme.colorScheme.onSurface
    Slider(
        state, onValueChange, modifier, interactionSource = interactions,
        thumb = {
            Box(Modifier.size(width = 20.dp, height = 48.dp), contentAlignment = Alignment.Center) {
                if (focused) Box(Modifier.requiredSize(28.dp).border(2.dp, ring, CircleShape))
                Box(Modifier.size(20.dp).background(active, CircleShape))
            }
        },
        track = { slider ->
            val fraction = slider.coercedValueAsFraction
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                val y = size.height / 2
                val from = Offset(if (rtl) size.width else 0f, y)
                val to = Offset(if (rtl) 0f else size.width, y)
                val at = Offset(if (rtl) size.width * (1 - fraction) else size.width * fraction, y)
                drawLine(inactive, from, to, size.height, StrokeCap.Round)
                if (fraction > 0f) drawLine(active, from, at, size.height, StrokeCap.Round)
            }
        },
    )
}
