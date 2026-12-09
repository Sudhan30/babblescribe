package dev.sudharsana.babbleflow

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.insightsCanvasHeight
import org.junit.Assert.assertEquals
import org.junit.Test

/** The chart and line canvases are 168dp at normal text and grow with their measured labels at large text. */
class InsightsCanvasHeightTest {
    private val xhdpi = Density(density = 2f, fontScale = 1f)

    @Test fun `normal text keeps the canvas at 168dp`() {
        // Bar chart: 14dp value label + 6dp gap, 14dp axis label, 8dp gap = 42dp. Line: 14dp + 14dp, 14dp, 8dp = 50dp.
        assertEquals(168.dp, insightsCanvasHeight(42f * 2, 42.dp, xhdpi))
        assertEquals(168.dp, insightsCanvasHeight(50f * 2, 50.dp, xhdpi))
    }

    @Test fun `a label measured a pixel taller than 14dp does not move the canvas`() {
        assertEquals(168.dp, insightsCanvasHeight(42f * 2 + 1f, 42.dp, xhdpi))
        assertEquals(168.dp, insightsCanvasHeight(42f * 2 + 1f, 42.dp, Density(density = 2.625f, fontScale = 1f)))
    }

    @Test fun `large text grows the canvas by the extra label space`() {
        // At font scale 2.0 the 14sp labels are 28dp tall: (28 + 6) + 28 + 8 = 70dp, which is 28dp over the 42dp baseline.
        assertEquals(196.dp, insightsCanvasHeight(70f * 2, 42.dp, xhdpi))
        // The line chart: (28 + 14) + 28 + 8 = 78dp over 50dp.
        assertEquals(196.dp, insightsCanvasHeight(78f * 2, 50.dp, xhdpi))
    }

    @Test fun `smaller labels never shrink the canvas`() {
        assertEquals(168.dp, insightsCanvasHeight(20f * 2, 42.dp, xhdpi))
    }
}
