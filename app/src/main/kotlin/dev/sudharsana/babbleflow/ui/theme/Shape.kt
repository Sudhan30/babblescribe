package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** The one card corner radius: grouped cards, their hairline outline and the medium shape all share it. */
val CardRadius = 14.dp

internal val BabbleFlowShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(CardRadius),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** Grouped rows sit in a card of this shape: surface fill, 1dp divider border, no elevation. */
val CardShape = RoundedCornerShape(CardRadius)

/** Elevation is none by default; surfaces are separated with hairlines. */
object Elevation {
    val none = 0.dp
}
