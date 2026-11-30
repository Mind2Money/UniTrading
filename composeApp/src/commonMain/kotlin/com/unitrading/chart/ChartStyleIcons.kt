package com.unitrading.chart

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle

/** Small diagrams of the data each chart style displays. Icon tint follows the surrounding UI. */
internal object ChartStyleIcons {
    private fun icon(name: String, strokes: List<String>, fills: List<Pair<String, Float>> = emptyList()): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            fills.forEach { (path, alpha) ->
                addPath(addPathNodes(path), fill = SolidColor(Color.Black), fillAlpha = alpha)
            }
            strokes.forEach { path ->
                addPath(addPathNodes(path), stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f,
                    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
            }
        }.build()

    private val icons by lazy {
        mapOf(
            ChartStyle.CANDLES to icon("candles",
                listOf("M6 3V21M12 4V20M18 3V21"),
                listOf("M4 7H8V16H4Z" to 1f, "M10 6H14V13H10Z" to 1f, "M16 10H20V18H16Z" to 1f)),
            ChartStyle.BARS to icon("bars",
                listOf("M6 3V21M3 8H6M6 15H9M17 3V21M14 15H17M17 8H20")),
            ChartStyle.HOLLOW to icon("hollowCandles",
                listOf("M6 3V7M6 16V21M4 7H8V16H4ZM12 3V6M12 13V21M10 6H14V13H10ZM18 3V10M18 18V21M16 10H20V18H16Z")),
            ChartStyle.VOLUME_CANDLES to icon("volumeCandles",
                listOf("M6 3V21M16 3V21"),
                listOf("M5 7H7V16H5Z" to 1f, "M12 8H20V18H12Z" to 1f)),
            ChartStyle.LINE to icon("line",
                listOf("M2 19L7 13L11 16L17 7L22 10")),
            ChartStyle.MARKED_LINE to icon("markedLine",
                listOf("M2 19L6 14M8 13L10 15M12 15L16 8M18 7L22 10",
                    "M7 11.7A1.3 1.3 0 1 0 7 14.3A1.3 1.3 0 1 0 7 11.7Z",
                    "M11 14.7A1.3 1.3 0 1 0 11 17.3A1.3 1.3 0 1 0 11 14.7Z",
                    "M17 5.7A1.3 1.3 0 1 0 17 8.3A1.3 1.3 0 1 0 17 5.7Z")),
            ChartStyle.STEP to icon("step",
                listOf("M2 19H7V14H12V16H17V7H22")),
            ChartStyle.AREA to icon("area",
                listOf("M2 18L7 12L11 15L17 7L22 10M2 21H22"),
                listOf("M2 18L7 12L11 15L17 7L22 10V21H2Z" to .22f)),
            ChartStyle.HLC_AREA to icon("hlcArea",
                listOf("M2 15L7 9L11 11L17 5L22 7", "M2 19L7 14L11 16L17 10L22 12",
                    "M2 17L7 11.5L11 13.5L17 7.5L22 9.5"),
                listOf("M2 15L7 9L11 11L17 5L22 7V12L17 10L11 16L7 14L2 19Z" to .18f)),
            ChartStyle.BASELINE to icon("baseline",
                listOf("M2 12H5M8 12H11M14 12H17M20 12H22", "M2 17L7 15L11 12L16 7L22 9"),
                listOf("M2 17L7 15L11 12H2Z" to .22f, "M11 12L16 7L22 9V12Z" to .22f)),
            ChartStyle.COLUMNS to icon("columns",
                listOf("M2 21H22"),
                listOf("M4 14H8V20H4Z" to 1f, "M10 8H14V20H10Z" to 1f, "M16 4H20V20H16Z" to 1f)),
            ChartStyle.HIGH_LOW to icon("highLow",
                listOf("M6 5V19M4 5H8M4 19H8M17 3V16M15 3H19M15 16H19")),
            ChartStyle.HEIKIN_ASHI to icon("heikinAshi",
                listOf("M6 5V8M6 16V21M4 8H8V16H4ZM12 3V6M12 14V19M18 3V9M18 17V21M16 9H20V17H16Z"),
                listOf("M10 6H14V14H10Z" to 1f)),
        )
    }

    operator fun get(style: ChartStyle): ImageVector = icons.getValue(style)
}
