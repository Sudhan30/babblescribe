package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

internal val BabbleFlowShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** Grouped rows sit in a card of this shape: surface fill, 1dp divider border, no elevation. */
val CardShape = RoundedCornerShape(14.dp)

/** Elevation is none by default; surfaces are separated with hairlines. */
object Elevation {
    val none = 0.dp
}
