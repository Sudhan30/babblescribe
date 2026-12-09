package dev.sudharsana.babbleflow

import androidx.activity.ComponentActivity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.sudharsana.babbleflow.ui.components.ChartBar
import dev.sudharsana.babbleflow.ui.components.InsightsChart
import dev.sudharsana.babbleflow.ui.components.InsightsLine
import dev.sudharsana.babbleflow.ui.components.LinePoint
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The bar chart and the line keep their 168dp at normal text and grow with the height of their labels at large text (finished look: Insights). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InsightsChartLargeTextTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show() = compose.setContent {
        BabbleFlowTheme(false) {
            InsightsChart(listOf(ChartBar(5, "Mon"), ChartBar(9, "Tue")), 1, {}, "chart", Modifier.testTag("chart"))
            InsightsLine(listOf(LinePoint(5.0, "Mon"), LinePoint(9.0, "Tue")), 1, {}, "line", modifier = Modifier.testTag("line"))
        }
    }

    @Config(fontScale = 1f)
    @Test fun normalTextKeepsBothAt168dp() {
        show()
        compose.onNodeWithTag("chart").assertHeightIsEqualTo(168.dp)
        compose.onNodeWithTag("line").assertHeightIsEqualTo(168.dp)
    }

    /** At 2.0 Android scales 14sp text non linearly to about 27dp: the labels take 26dp more than at 1.0, so both canvases grow from 168dp to 194dp and the plot keeps its 126dp. */
    @Config(fontScale = 2f)
    @Test fun largeTextGrowsBothWithTheirLabels() {
        show()
        compose.onNodeWithTag("chart").assertHeightIsEqualTo(194.dp)
        compose.onNodeWithTag("line").assertHeightIsEqualTo(194.dp)
    }
}
