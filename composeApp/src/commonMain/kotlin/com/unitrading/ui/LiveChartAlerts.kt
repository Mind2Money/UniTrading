package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.ChartAlertLevel
import com.unitrading.chart.ChartAlertHit
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.drawing.DrawingTool
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

/** Expiry must also work when there are no ticks, for example when the exchange is closed. */
@Composable
internal fun activeChartAlerts(controller: AlertController): List<AlertRule> {
    val book by controller.book.collectAsState()
    val rules = book.rules
    var now by remember(rules) { mutableLongStateOf(alertNow()) }
    val active = remember(rules, now, book.hiddenChartIds) { rules.filter { it.id !in book.hiddenChartIds && it.active(now) } }
    val expiry = remember(active) { active.mapNotNull { it.expires }.minOrNull() }
    if (expiry != null) LaunchedEffect(rules, expiry) {
        do {
            delay((expiry - alertNow()).coerceIn(1L, 60_000L))
            now = alertNow()
        } while (now < expiry)
    }
    return active
}

/** A price belongs to a symbol on a data feed. The rule interval controls evaluation, not which panes show it. */
internal fun alertLevelsForChart(
    active: List<AlertRule>, feed: String, instrument: Instrument, quoteTime: Long?,
    drawing: (DrawingTarget) -> Drawing?, history: (Timeframe) -> List<Candle>,
): List<ChartAlertLevel> = buildList {
    for (rule in active) {
        if (rule.signal != null || rule.feed != feed || rule.symbol != instrument.symbol ||
            rule.decimals != instrument.priceDecimals || rule.tick != instrument.tickSize) continue
        val link = rule.drawing
        if (link == null) {
            add(ChartAlertLevel(rule.id, rule.name, rule.price))
            if (rule.condition.zone) rule.upper?.let { add(ChartAlertLevel(rule.id, rule.name, it)) }
            continue
        }
        // Never show the old anchor price after a drawing has moved or disappeared.
        val item = drawing(link)?.takeIf { it.tool == link.tool && it.canAlert() } ?: continue
        val time = quoteTime ?: if (link.tool == DrawingTool.HORIZONTAL_LINE) 0L else continue
        val period = rule.frame.millis
        val slope = link.tool in listOf(DrawingTool.TREND_LINE, DrawingTool.RAY, DrawingTool.INFO_LINE, DrawingTool.EXTENDED_LINE)
        val bounds = item.alertBounds(time.floorDiv(period) * period, rule.frame,
            if (slope) history(rule.frame) else emptyList(), rule.extend) ?: continue
        if (!bounds.low.isFinite() || !bounds.high.isFinite()) continue
        val low = bounds.low.roundToLong()
        val high = bounds.high.roundToLong()
        add(ChartAlertLevel(rule.id, rule.name, low, projected = slope, movable = false))
        if (high != low) add(ChartAlertLevel(rule.id, rule.name, high, movable = false))
    }
}

@Composable
internal fun liveChartLevels(
    rules: List<AlertRule>, runtime: TradingRuntime, feed: BrokerPlugin, instrument: Instrument,
    quote: Quote?, revision: Long,
): List<ChartAlertLevel> {
    if (rules.isEmpty()) return emptyList()
    val matching = remember(rules, feed, instrument.symbol) {
        rules.filter { it.feed == feed.descriptor.id && it.symbol == instrument.symbol }
    }
    if (matching.isEmpty()) return emptyList()
    val linked = remember(matching) { matching.mapNotNull { it.drawing }.distinct() }
    val items = linked.associateWith { runtime.drawingsForChart(it.chart).findDrawing(it.symbol, it.id) }
    val time = if (linked.isEmpty()) null else quote?.timeMs
    return remember(matching, instrument, items, time, if (linked.isEmpty()) 0L else revision) {
        alertLevelsForChart(matching, feed.descriptor.id, instrument, time, items::get) {
            feed.history(instrument.symbol, it)
        }
    }
}

@Composable
internal fun liveAlertHits(controller: AlertController, feed: BrokerPlugin, spec: Instrument): List<ChartAlertHit> {
    val book by controller.book.collectAsState()
    return remember(book.history, book.hiddenChartIds, feed, spec) {
        book.history.mapNotNull { record ->
            if (record.ruleId in book.hiddenChartIds || record.feed != feed.descriptor.id || record.symbol != spec.symbol ||
                record.contract != spec.executionSymbol || record.decimals != spec.priceDecimals || record.price == null) null
            else ChartAlertHit(record.id, record.title, record.time, record.price, record.message)
        }
    }
}
