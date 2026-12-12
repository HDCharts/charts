package io.github.hdcharts.line

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.github.hdcharts.core.internal.ANIMATION_DURATION_LINE_CHART
import io.github.hdcharts.core.internal.TestTags
import io.github.hdcharts.core.model.toChartData
import io.github.hdcharts.core.style.AxesDefaults
import io.github.hdcharts.core.style.AxisLinesDefaults
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LineChartRevealClipTest {
    @Test
    fun firstEndpointStaysClippedAfterReveal() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val color = Color.Magenta
            setContent {
                LineChart(
                    data = listOf(50.0, 50.0, 75.0, 25.0).toChartData(),
                    modifier = Modifier.size(400.dp, 300.dp),
                    interactionEnabled = false,
                    style =
                        LineChartDefaults.style(
                            line = LineChartDefaults.line(color = color, alpha = 1f, strokeWidth = 12.dp, bezier = false),
                            points = LineChartDefaults.points(visible = false),
                            axes = AxesDefaults.style(lines = AxisLinesDefaults.style(visible = false)),
                            range = LineChartDefaults.range(min = 0.0, max = 100.0),
                        ),
                )
            }
            mainClock.advanceTimeBy(ANIMATION_DURATION_LINE_CHART * 2L / 3)
            val plot = onNodeWithTag(TestTags.LINE_CHART_PLOT).fetchSemanticsNode().boundsInRoot
            val x = plot.left.roundToInt()
            val during = onRoot().captureToImage().toPixelMap()
            val strokeRows = (plot.top.roundToInt() until plot.bottom.roundToInt()).filter { during[x + 2, it] == color }
            assertTrue(strokeRows.isNotEmpty(), "First segment should be visible during reveal")
            val center = strokeRows[strokeRows.size / 2]

            mainClock.advanceTimeBy(ANIMATION_DURATION_LINE_CHART.toLong())
            val after = onRoot().captureToImage().toPixelMap()
            for (frame in listOf(during, after)) {
                assertEquals(color, frame[x + 2, center])
                for (y in strokeRows) {
                    assertNotEquals(color, frame[x - 1, y], "Series entered the gutter at y=$y")
                }
            }
        }
}
