package com.unitrading.chart.pine

// The interpreter produces only chart data. It has no references to Compose, orders or broker sessions.
internal data class PineAlertCall(val message: String, val frequency: String)

internal data class PineResult(
    val title: String,
    val overlay: Boolean,
    val plots: List<PinePlot>,
    val levels: List<PineLevel>,
    val fills: List<PineFill>,
    val marks: List<PineMark>,
    val drawings: List<PineDrawing>,
    val backgroundSamples: PineColorSamples,
    val barColorSamples: PineColorSamples,
    val priceBackgroundSamples: PineColorSamples = PineColorSamples(0),
    val candlePlots: List<PineCandlePlot> = emptyList(),
    val alerts: List<PineAlertCondition> = emptyList(),
    val visualOrder: List<Int> = emptyList(),
    val valueFormat: String = "inherit",
    val precision: Int? = null,
    val explicitPlotZorder: Boolean = false,
    val behindChart: Boolean? = null,
    val priceTables: List<PineTable> = emptyList(),
    val paneTables: List<PineTable> = emptyList(),
    val logs: List<PineLogEntry> = emptyList(),
    val priceScale: PinePriceScale = PinePriceScale.DEFAULT,
    val footprintSources: Set<PineFootprintSource> = emptySet(),
    val alertCalls: List<PineAlertCall> = emptyList(),
) {
    constructor(title: String, overlay: Boolean, plots: List<PinePlot>, levels: List<PineLevel>, fills: List<PineFill>,
        marks: List<PineMark>, drawings: List<PineDrawing>, backgrounds: Array<Int?>, barColors: Array<Int?>,
        priceBackgrounds: Array<Int?> = emptyArray(), valueFormat: String = "inherit", precision: Int? = null,
        explicitPlotZorder: Boolean = false, behindChart: Boolean? = null) :
        this(title, overlay, plots, levels, fills, marks, drawings, PineColorSamples(backgrounds),
            PineColorSamples(barColors), PineColorSamples(priceBackgrounds), valueFormat = valueFormat,
            precision = precision, explicitPlotZorder = explicitPlotZorder, behindChart = behindChart)

    val backgrounds get() = backgroundSamples.colors
    val barColors get() = barColorSamples.colors
    val priceBackgrounds get() = priceBackgroundSamples.colors
}

internal data class PinePlot(
    val id: Int, val title: String, val samples: PinePlotSamples,
    val style: PinePlotStyle, val width: Float, val offset: Int, val baseline: Double, val onPrice: Boolean,
    val displayed: Boolean = true,
    val dataWindow: Boolean = false,
    val pattern: PineStroke = PineStroke.SOLID,
    val valueFormat: String? = null,
    val precision: Int? = null,
    val trackPrice: Boolean = false,
    val join: Boolean = false,
    val statusLine: Boolean = displayed || dataWindow,
    val editable: Boolean = true,
    val overrideRgb: Int? = null,
    val columnFraction: Float = .8f,
    val overrideOpacity: Int? = null,
) {
    // Flat exports are only needed by consumers that explicitly request the complete series.
    // All chart paths read the shared pages directly, including styles and the crosshair.
    val values: DoubleArray get() = samples.values
    val colors: Array<Int?> get() = samples.colors
    fun colorAt(index: Int): Int? = samples.color(index)?.withPineRgb(overrideRgb, overrideOpacity)
    val trackIndex: Int get() = if (trackPrice) samples.lastFinite() else -1
}
internal fun Int.withPineRgb(rgb: Int?, opacity: Int? = null): Int {
    val alpha = this ushr 24
    if (alpha == 0) return this
    val effective = if (opacity == null) alpha else (alpha * opacity + 127) / 255
    return (effective shl 24) or ((rgb ?: this) and 0xFFFFFF)
}

internal data class PineLevel(
    val id: Int, val title: String, val value: Double, val color: Int?, val pattern: PineStroke, val width: Float, val onPrice: Boolean,
    val displayed: Boolean = true, val editable: Boolean = true,
)
internal data class PineFill(val first: Int, val second: Int, val samples: PineColorSamples, val onPrice: Boolean,
    val id: Int = -1, val gradient: PineGradient? = null, val fillGaps: Boolean = false) {
    constructor(first: Int, second: Int, colors: Array<Int?>, onPrice: Boolean, id: Int = -1,
        gradient: PineGradient? = null, fillGaps: Boolean = false) :
        this(first, second, PineColorSamples(colors), onPrice, id, gradient, fillGaps)
    val colors get() = samples.colors
    fun copy(colors: Array<Int?>) = copy(samples = PineColorSamples(colors))
    fun checkpoint(size: Int, firstVisible: Int = 0) =
        copy(samples = samples.checkpoint(size, firstVisible), gradient = gradient?.checkpoint(size, firstVisible))
}
internal data class PineGradient(val topSamples: PinePlotSamples, val bottomSamples: PinePlotSamples) {
    constructor(size: Int) : this(PinePlotSamples(size), PinePlotSamples(size))
    val top get() = topSamples.values
    val bottom get() = bottomSamples.values
    val topColors get() = topSamples.colors
    val bottomColors get() = bottomSamples.colors
    fun checkpoint(size: Int, firstVisible: Int) =
        PineGradient(topSamples.checkpoint(size, firstVisible), bottomSamples.checkpoint(size, firstVisible))
}
internal data class PineCandlePlot(
    val id: Int, val title: String, val samples: PineCandleSamples, val onPrice: Boolean, val displayed: Boolean,
    val ohlcBar: Boolean = false, val statusLine: Boolean = false, val valueFormat: String? = null, val precision: Int? = null,
    val dataWindow: Boolean = false,
    val editable: Boolean = true, val overrideRgb: Int? = null, val strokeWidth: Float? = null, val overrideOpacity: Int? = null,
) {
    constructor(id: Int, title: String, opens: DoubleArray, highs: DoubleArray, lows: DoubleArray, closes: DoubleArray,
        colors: Array<Int?>, wickColors: Array<Int?>, borderColors: Array<Int?>, onPrice: Boolean, displayed: Boolean) :
        this(id, title, PineCandleSamples(opens.size).apply {
            for (i in opens.indices) write(i, opens[i], highs[i], lows[i], closes[i], colors[i], wickColors[i], borderColors[i])
        }, onPrice, displayed)

    // Compatibility exports are not used for painting, scaling, or the status line.
    val opens get() = samples.opens
    val highs get() = samples.highs
    val lows get() = samples.lows
    val closes get() = samples.closes
    val colors get() = samples.colors
    val wickColors get() = samples.wickColors
    val borderColors get() = samples.borderColors
    fun colorAt(index: Int): Int? = samples.color(index)?.withPineRgb(overrideRgb, overrideOpacity)
}
internal data class PineAlertCondition(val title: String, val message: String, val samples: PineAlertSamples) {
    val values get() = samples.values
}
internal data class PineMark(
    val index: Int, val value: Double, val location: PineLocation, val shape: PineShape, val color: Int?,
    val text: String, val textColor: Int?, val size: Float, val onPrice: Boolean, val siteId: Int = -1,
    val arrow: PineRelativeArrow? = null,
)
internal data class PineRelativeArrow(val magnitude: Double, val minHeight: Int, val maxHeight: Int)
internal enum class PinePriceScale { DEFAULT, LEFT, RIGHT, NONE }

internal enum class PinePlotStyle(val pineName: String) {
    LINE("line"), LINE_BREAK("linebr"), STEPLINE("stepline"), HISTOGRAM("histogram"), COLUMNS("columns"),
    CIRCLES("circles"), CROSS("cross"), AREA("area"), AREA_BREAK("areabr"),
    STEPLINE_BREAK("steplinebr"), STEPLINE_DIAMOND("stepline_diamond"),
}
internal enum class PineStroke { SOLID, DASHED, DOTTED }
internal enum class PineLineArrows(val first: Boolean, val last: Boolean) {
    NONE(false, false), LEFT(true, false), RIGHT(false, true), BOTH(true, true);

    val count: Int get() = if (this == BOTH) 2 else if (this == NONE) 0 else 1
}
internal enum class PineExtend { NONE, LEFT, RIGHT, BOTH }
internal enum class PineLocation { ABOVE_BAR, BELOW_BAR, TOP, BOTTOM, ABSOLUTE }
internal enum class PineShape {
    CIRCLE, TRIANGLE_UP, TRIANGLE_DOWN, ARROW_UP, ARROW_DOWN, CROSS, X_CROSS, DIAMOND, SQUARE, FLAG, TEXT,
    TEXT_OUTLINE, LABEL_UP, LABEL_DOWN, LABEL_CENTER, LABEL_LEFT, LABEL_RIGHT,
    LABEL_UPPER_LEFT, LABEL_UPPER_RIGHT, LABEL_LOWER_LEFT, LABEL_LOWER_RIGHT;

    val isLabel: Boolean get() = this >= LABEL_UP
    val isSideLabel: Boolean get() = this >= LABEL_LEFT
}
internal enum class PineXloc { BAR_INDEX, BAR_TIME }
internal enum class PineTextAlign { LEFT, CENTER, RIGHT }
internal enum class PineTextVertical { TOP, CENTER, BOTTOM }
internal data class PineColor(val argb: Int)
internal data class PinePolylineVertex(val x: Double, val y: Double)

internal sealed interface PineDrawing {
    val onPrice: Boolean

    data class Line(
        val x1: Double, val y1: Double, val x2: Double, val y2: Double, val byTime: Boolean,
        val extend: PineExtend, val color: Int?, val pattern: PineStroke, val width: Float, override val onPrice: Boolean,
        val arrows: PineLineArrows = PineLineArrows.NONE,
    ) : PineDrawing

    data class LineFill(val first: Line, val second: Line, val color: Int) : PineDrawing {
        override val onPrice: Boolean get() = first.onPrice
    }

    data class Box(
        val left: Double, val top: Double, val right: Double, val bottom: Double, val byTime: Boolean,
        val extend: PineExtend, val border: Int?, val borderPattern: PineStroke, val borderWidth: Float,
        val background: Int?, val text: String, val textColor: Int?, override val onPrice: Boolean,
        val textSize: Float = 12f, val textAlign: PineTextAlign = PineTextAlign.CENTER,
        val textVertical: PineTextVertical = PineTextVertical.CENTER,
        val monospace: Boolean = false, val textFormatting: Int = 0, val wrapText: Boolean = false,
    ) : PineDrawing

    data class Label(
        val x: Double, val y: Double, val byTime: Boolean, val location: PineLocation, val shape: PineShape,
        val color: Int?, val text: String, val textColor: Int?, val size: Float, override val onPrice: Boolean,
        val tooltip: String = "", val textAlign: PineTextAlign = PineTextAlign.CENTER, val monospace: Boolean = false,
        val textFormatting: Int = 0,
    ) : PineDrawing

    data class Polyline(
        val vertices: List<PinePolylineVertex>, val byTime: Boolean, val curved: Boolean, val closed: Boolean,
        val color: Int?, val fill: Int?, val pattern: PineStroke, val width: Float, override val onPrice: Boolean,
        val arrows: PineLineArrows = PineLineArrows.NONE,
    ) : PineDrawing {
        // Object snapshots own their vertices. Only open straight paths ordered by bar can be
        // cut to the viewport without losing a closing edge or the tangents of a curve.
        val orderedBars = !byTime && !curved && !closed && vertices.indices.all { i ->
            vertices[i].x.isFinite() && (i == 0 || vertices[i - 1].x <= vertices[i].x)
        }
    }
}
