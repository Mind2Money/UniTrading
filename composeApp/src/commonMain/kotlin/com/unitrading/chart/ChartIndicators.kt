package com.unitrading.chart

import com.unitrading.ui.englishLabel
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.ui.TradingColors
import com.unitrading.ui.TradingPalette
import com.unitrading.chart.pine.PinePriceScale
import kotlin.math.abs
import kotlin.math.roundToLong

internal class ComputedIndicator(val config: IndicatorConfig, val series: List<IndicatorSeries>, val pine: ChartPinePanel? = null) {
    val overlay: Boolean get() = pine?.result?.overlay ?: (config.volumeOnPrice || config.kind.pane == IndicatorPane.OVERLAY)
    val title: String get() = pine?.title ?: config.indicatorTitle()

    fun readout(index: Int, instrument: Instrument): IndicatorReadout = pine?.readout(index, instrument) ?: IndicatorReadout(title,
        series.map { formatIndicatorValue(config.kind, it.values.getOrNull(index) ?: Double.NaN, instrument) to if (it.line.histogram) "" else it.color })

    fun bounds(range: IntRange, slots: IntRange, candles: List<Candle>, periodMs: Long): ClosedFloatingPointRange<Double> =
        pine?.let { paddedPineRange(it.bounds(range, slots, candles, periodMs)) } ?: paneRange(config.kind, series, range)

    fun formatPaneValue(value: Double, instrument: Instrument): String = if (pine == null) formatIndicatorValue(config.kind, value, instrument) else formatPineResultValue(value, pine.result, instrument)
}

internal fun computeIndicators(configs: List<IndicatorConfig>, candles: List<Candle>, timeframe: com.unitrading.broker.Timeframe): List<ComputedIndicator> =
    configs.filter { it.visible && it.kind != IndicatorKind.PINE }.map { config ->
        val values = computeIndicator(config, candles)
        if (config.kind == IndicatorKind.VWAP && timeframe.seconds >= 86_400) {
            values.forEach { it.values.fill(Double.NaN) }
        }
        ComputedIndicator(config, values)
    }

/** Pixel rows a pane plots values in: below its title row and above its bottom padding. */
internal fun paneValueArea(paneTop: Float, paneHeight: Float, labelHeight: Float, labelPadding: Float): Pair<Float, Float> =
    (paneTop + labelHeight + labelPadding * 3) to (paneTop + paneHeight - labelPadding * 2)

/** Formatted value under pixel row [y], using the same resized bounds as the drawing. */
internal fun paneValueLabel(panes: List<ComputedIndicator>, y: Float, layout: List<IndicatorPaneBounds>, range: IntRange,
    instrument: Instrument, labelHeight: Float, labelPadding: Float, slots: IntRange = range, periodMs: Long = 1,
    candles: List<Candle> = emptyList(),
): String? {
    val paneIndex = layout.indexOfFirst { y >= it.top && y < it.bottom }
    val item = panes.getOrNull(paneIndex) ?: return null
    val pane = layout[paneIndex]
    val (valueTop, valueBottom) = paneValueArea(pane.top, pane.height, labelHeight, labelPadding)
    if (valueBottom <= valueTop || y !in valueTop..valueBottom) return null
    val bounds = item.bounds(range, slots, candles, periodMs)
    val fraction = ((valueBottom - y) / (valueBottom - valueTop)).toDouble()
    val value = bounds.start * (1.0 - fraction) + bounds.endInclusive * fraction
    return item.formatPaneValue(value, instrument)
}

/** Overlay values inside [range], rounded to price units for the automatic scale. */
internal fun overlayScaleValues(overlays: List<ComputedIndicator>, range: IntRange): List<Long> = buildList {
    for (item in overlays) if (!item.config.volumeOnPrice) for (s in item.series) for (i in range) {
        val v = s.values.getOrNull(i) ?: continue
        if (v.isFinite()) add(v.roundToLong())
    }
}

fun parseHexColor(value: String?): Color? =
    value?.removePrefix("#")?.takeIf { (it.length == 6 || it.length == 8) && it.all { c -> c.digitToIntOrNull(16) != null } }?.let {
        val rgb = it.take(6).toInt(16)
        val alpha = if (it.length == 8) it.takeLast(2).toInt(16) else 255
        Color((alpha shl 24) or rgb)
    }

/** Polyline through the non-NaN values of [range]; a gap restarts the line. */
internal fun DrawScope.drawSeriesLine(values: DoubleArray, range: IntRange, color: Color, lineStyle: IndicatorLineStyle, x: (Int) -> Float, y: (Double) -> Float) {
    val path = Path()
    var open = false
    for (index in range) {
        val v = values.getOrNull(index) ?: break
        val row = y(v)
        if (v.isNaN() || !row.isFinite()) { open = false; continue }
        if (!open) { path.moveTo(x(index), row); open = true } else path.lineTo(x(index), row)
    }
    val width = lineStyle.width.dp.toPx()
    val effect = indicatorLineEffect(lineStyle)
    drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = effect))
}

internal fun DrawScope.indicatorLineEffect(lineStyle: IndicatorLineStyle): PathEffect? =
    linePatternEffect(lineStyle.pattern, lineStyle.width.dp.toPx())

internal fun DrawScope.linePatternEffect(pattern: IndicatorLinePattern, width: Float): PathEffect? {
    return when (pattern) {
        IndicatorLinePattern.SOLID -> null
        IndicatorLinePattern.DASHED -> PathEffect.dashPathEffect(floatArrayOf(maxOf(width * 4, 6.dp.toPx()), maxOf(width * 3, 4.dp.toPx())))
        IndicatorLinePattern.DOTTED -> PathEffect.dashPathEffect(floatArrayOf(width, width * 3))
    }
}

/** The busiest visible candle occupies the bottom quarter, independent of the price scale. */
internal fun DrawScope.drawVolumeOverlay(item: ComputedIndicator, range: IntRange, candles: List<Candle>,
    bounds: Rect, width: Float, palette: TradingPalette, x: (Int) -> Float) {
    val values = item.series.firstOrNull()?.values ?: return
    var peak = 0.0
    val visible = maxOf(0, range.first)..minOf(range.last, values.lastIndex, candles.lastIndex)
    for (i in visible) if (values[i].isFinite() && values[i] > peak) peak = values[i]
    if (peak <= 0 || bounds.height <= 0) return
    val up = parseHexColor(item.config.colors["up"]) ?: palette.Up.copy(alpha = palette.Up.alpha * .5f)
    val down = parseHexColor(item.config.colors["down"]) ?: palette.Down.copy(alpha = palette.Down.alpha * .5f)
    for (i in visible) {
        val v = values[i]
        if (!v.isFinite() || v <= 0) continue
        val height = (bounds.height * .25f * (v / peak)).toFloat().coerceAtLeast(1f)
        drawRect(if (candles[i].close < candles[i].open) down else up,
            Offset(x(i) - width / 2, bounds.bottom - height), Size(width, height))
    }
}

/** Overlay lines share the candles' price scale; [x] maps an absolute candle index to its centre. */
internal fun DrawScope.drawIndicatorOverlays(overlays: List<ComputedIndicator>, range: IntRange, scale: PriceScale, palette: TradingPalette, x: (Int) -> Float) {
    overlays.forEach { item ->
        item.series.forEach { s -> drawSeriesLine(s.values, range, parseHexColor(s.color) ?: palette.Ink, item.config.lineStyle(s.line.name), x) { scale.yOf(it) } }
    }
}

/**
 * Separate panes use [layout]. Every pane owns its range, dashed guides, right-axis
 * bounds and a title with the values at [readoutIndex].
 */
internal fun DrawScope.drawIndicatorPanes(
    panes: List<ComputedIndicator>,
    candles: List<Candle>,
    range: IntRange,
    readoutIndex: Int,
    instrument: Instrument,
    left: Float,
    right: Float,
    layout: List<IndicatorPaneBounds>,
    step: Float,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
    palette: TradingPalette,
    axisLeft: Boolean = false,
    slots: IntRange = range,
    periodMs: Long = 1,
    pineTextBudget: PineTextBudget,
    pineGeometryLimit: Int,
    pineTooltip: PineTooltipHover? = null,
    pineTableTooltip: PineTooltipHover? = pineTooltip,
    pineClick: PineClickRequest? = null,
    chinese: Boolean,
    x: (Double) -> Float,
    sampler: ChartSampler? = null,
    cornerButtonSize: Float = 0f,
) {
    val labelPadding = 3.dp.toPx()
    val labelHeight = textMeasurer.measure("0", labelStyle).size.height.toFloat()
    panes.forEachIndexed { paneIndex, item ->
        val pane = layout.getOrNull(paneIndex) ?: return@forEachIndexed
        val paneTop = pane.top
        val paneBottom = pane.bottom
        val (valueTop, valueBottom) = paneValueArea(paneTop, pane.height, labelHeight, labelPadding)
        if (valueBottom <= valueTop) return@forEachIndexed
        val kind = item.config.kind
        val bounds = item.bounds(range, slots, candles, periodMs)
        val halfSpan = bounds.endInclusive / 2 - bounds.start / 2
        fun y(v: Double) = valueBottom - ((v / 2 - bounds.start / 2) / halfSpan * (valueBottom - valueTop)).toFloat()
        drawPixelRule(palette.Border, Offset(left, paneTop), Offset(right, paneTop), 1f)
        val guides = item.config.guides.filter { it in bounds }
        guides.forEach { guide ->
            val color = if (kind == IndicatorKind.RSI) parseHexColor(item.config.guideColor(guide)) ?: palette.Muted else palette.Grid
            drawPixelRule(color, Offset(left, y(guide)), Offset(right, y(guide)), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
        }
        clipRect(left, paneTop + 1f, right, paneBottom) {
            drawChartContent(sampler, Rect(left, paneTop, right, paneBottom)) {
                item.pine?.let { pine ->
                    val localX: (Double) -> Float = { x(it + pine.offset) }
                    val localRange = pine.local(range)
                    val hit = pineClick?.probe(Rect(left, valueTop, right, valueBottom))
                    drawPineBackground(pine.result, localRange, left, right, valueTop, valueBottom, step, localX)
                    clipRect(left, valueTop, right, paneBottom) {
                        drawPineVisuals(pine.result, localRange, pine.local(slots), candles, periodMs,
                            left, right, valueTop, valueBottom, step, textMeasurer,
                            barOrigin = pine.offset, textBudget = pineTextBudget, geometryBudget = PineGeometryBudget(pineGeometryLimit),
                            tooltip = pineTooltip, hit = hit, chinese = chinese, x = localX, y = ::y)
                    }
                    drawPineTables(pine.result.paneTables, left, right, valueTop, valueBottom, textMeasurer, pineTableTooltip, hit, chinese)
                    pineClick?.record(item.config.id, pine.title, hit)
                }
                item.series.forEach { s ->
                    if (s.line.histogram) {
                        val zero = y(0.0)
                        val width = (step * .5f).coerceIn(1f, 8f * density)
                        for (index in range) {
                            val v = s.values.getOrNull(index) ?: break
                            if (v.isNaN()) continue
                            val barY = y(v)
                            drawRect(if (kind == IndicatorKind.VOLUME) { val bar = candles.getOrNull(index); if (bar != null && bar.close < bar.open) palette.Down else palette.Up } else if (v >= 0) palette.Up else palette.Down, Offset(x(index.toDouble()) - width / 2, minOf(barY, zero)), Size(width, maxOf(abs(barY - zero), 1f)))
                        }
                    } else drawSeriesLine(s.values, range, parseHexColor(s.color) ?: palette.Ink, item.config.lineStyle(s.line.name), { x(it.toDouble()) }, ::y)
                }
            }
        }
        val paneAxisLeft = when (item.pine?.result?.priceScale) {
            PinePriceScale.LEFT -> true
            PinePriceScale.RIGHT -> false
            else -> axisLeft
        }
        fun axisText(text: String, center: Float) {
            val layout = textMeasurer.measure(text, labelStyle)
            val labelY = (center - layout.size.height / 2).coerceIn(paneTop, maxOf(paneTop, paneBottom - layout.size.height))
            // Keep the axis scale and the plot fixed. Only the label beside the chevron needs extra room.
            val inset = if (labelY < paneTop + cornerButtonSize) cornerButtonSize else 0f
            val labelX = if (paneAxisLeft) maxOf(0f, left - layout.size.width - 8f)
                else minOf(right + 8f, size.width - layout.size.width - inset).coerceAtLeast(0f)
            drawText(layout, topLeft = pixelOrigin(labelX, labelY))
        }
        axisText(item.formatPaneValue(bounds.endInclusive, instrument), valueTop)
        axisText(item.formatPaneValue(bounds.start, instrument), valueBottom)
        if (kind == IndicatorKind.RSI) {
            // Keep nearby labels from overlapping each other or the axis bounds in short panes.
            val labelRows = mutableListOf(valueTop, valueBottom)
            guides.sortedDescending().forEach { guide ->
                val row = y(guide)
                if (labelRows.all { abs(it - row) >= labelHeight + labelPadding }) {
                    axisText(formatParam(guide), row)
                    labelRows.add(row)
                }
            }
        }
        var cursor = left + labelPadding * 2
        val titleTop = paneTop + labelPadding
        val readout = item.readout(readoutIndex, instrument)
        val title = textMeasurer.measure(if (chinese) readout.title else englishLabel(readout.title), labelStyle.copy(color = palette.Muted))
        clipRect(left, paneTop, right, paneBottom) {
            drawText(title, topLeft = pixelOrigin(cursor, titleTop))
            cursor += title.size.width + labelPadding * 3
            readout.values.forEach { (value, hex) ->
                val color = parseHexColor(hex) ?: palette.Ink
                val valueLayout = textMeasurer.measure(value, labelStyle.copy(color = color, fontWeight = FontWeight.Medium))
                drawText(valueLayout, topLeft = pixelOrigin(cursor, titleTop))
                cursor += valueLayout.size.width + labelPadding * 3
            }
        }
    }
}
