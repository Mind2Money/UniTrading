package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import com.unitrading.app.UiLanguage
import com.unitrading.chart.*
import com.unitrading.chart.pine.pinePriceFactor

private fun FlowIndicators.containsBars(range: IntRange): Boolean =
    !range.isEmpty() && range.first >= 0 && range.last < candles.size

/** Use the same price-unit conversion and guard against extreme Pine values as the main chart. */
internal fun FlowIndicators.scaleValues(range: IntRange): List<Long> {
    if (overlays.isEmpty() || !containsBars(range)) return emptyList()
    return overlayScaleValues(overlays, range) + pineOverlayScaleValues(
        overlays.mapNotNull { it.pine }, range, range, candles, period, pinePriceFactor(instrument),
    )
}

internal fun FlowIndicators.candleTint(index: Int): Color? {
    for (i in overlays.indices.reversed()) overlays[i].pine?.candleColor(index)?.let { return it }
    return null
}

/** Absolute bar indices on the shared order-flow time axis. The caller excludes axis gutters. */
@Composable
internal fun FlowOverlays(
    indicators: FlowIndicators, range: IntRange, prices: FlowRange, modifier: Modifier, axis: FlowAxis = FlowAxis(range.last - range.first + 1),
) {
    if (indicators.items.isEmpty() || !indicators.containsBars(range)) return
    // A script with force_overlay can be present in both a separate pane and the price layer.
    val tables = remember(indicators) {
        indicators.items.distinctBy { it.config.id }.mapNotNull { item ->
            item.pine?.result?.priceTables?.takeIf { it.isNotEmpty() }
        }
    }
    if (indicators.overlays.isEmpty() && tables.isEmpty()) return
    val layers = remember(indicators) {
        indicators.overlays.sortedByDescending { it.config.volumeOnPrice || it.pine?.result?.behindChart == true }
    }
    val candles = indicators.candles
    val period = indicators.period
    val factor = pinePriceFactor(indicators.instrument)
    val colors = TradingColors
    val chinese = LocalLanguage.current == UiLanguage.CHINESE
    val measurer = rememberTextMeasurer(cacheSize = 96)
    val geometryLimit = 16_000 / indicators.items.count { it.pine != null }.coerceAtLeast(1)
    // Restart built-in lines at holes in a partial backfill. Pine owns its own gap semantics.
    val runs = remember(indicators, range) {
        buildList {
            if (layers.none { it.pine == null && !it.config.volumeOnPrice }) return@buildList
            var from = range.first
            for (i in range.first + 1..range.last) {
                if (candles[i].timeMs - candles[i - 1].timeMs > period) {
                    add(from until i)
                    from = i
                }
            }
            add(from..range.last)
        }
    }
    Canvas(modifier.clipToBounds().testTag("flow-overlays")) {
        if (size.width <= 0f || size.height <= 0f) return@Canvas
        val bounds = Rect(0f, 0f, size.width, size.height)
        val scale = PriceScale(prices.low, prices.high, 0f, size.height)
        val left = size.width * axis.left
        val step = size.width * axis.step
        fun x(index: Double) = left + (index - range.first + .5).toFloat() * step
        val budget = PineTextBudget()
        for (item in layers) {
            val pane = item.pine ?: continue
            drawPineBackground(pane.result, pane.local(range), 0f, size.width, 0f, size.height, step) { x(it + pane.offset) }
        }
        for (item in layers) {
            val pane = item.pine
            when {
                pane != null -> {
                    val local = pane.local(range)
                    val y = if (pane.independentScale) {
                        pane.independentY(pane.bounds(range, range, candles, period), 0f, size.height)
                    } else { value: Double -> scale.yOf(value * factor) }
                    drawPineVisuals(pane.result, local, local, candles, period,
                        0f, size.width, 0f, size.height, step, measurer, priceFactor = factor,
                        barOrigin = pane.offset, textBudget = budget, geometryBudget = PineGeometryBudget(geometryLimit),
                        chinese = chinese, x = { x(it + pane.offset) }, y = y)
                }
                item.config.volumeOnPrice -> drawVolumeOverlay(item, range, candles, bounds,
                    candleWidths(step, density).body, colors) { x(it.toDouble()) }
                else -> {
                    val line = listOf(item)
                    for (run in runs) drawIndicatorOverlays(line, run, scale, colors) { x(it.toDouble()) }
                }
            }
        }
        for (group in tables) drawPineTables(group, 0f, size.width, 0f, size.height, measurer, chinese = chinese)
    }
}
