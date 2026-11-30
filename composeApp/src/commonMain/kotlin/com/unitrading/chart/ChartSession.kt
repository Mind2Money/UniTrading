package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.Quote
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.isRegularSessionTime
import com.unitrading.broker.supportsRegularHistory
import com.unitrading.broker.supportsRegularSymbol
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal fun isRegularChartTime(timeMs: Long): Boolean = isRegularSessionTime(timeMs)

/** Restrict background warming to weekday session hours; holidays follow the broker's data availability. */
internal fun isRegularWarmTime(timeMs: Long): Boolean = isRegularSessionTime(timeMs) &&
    Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(TimeZone.of("America/Chicago")).date.dayOfWeek.ordinal < 5

/** The chart's reference line is separate from the bid and ask used by trading. */
internal data class ChartPriceDisplay(val bid: Long, val ask: Long?, val rthClose: Boolean)

internal fun chartPriceDisplay(regularSession: Boolean, nowMs: Long?, close: Long?, quote: Quote?): ChartPriceDisplay? {
    if (regularSession && (nowMs == null || !isRegularWarmTime(nowMs))) {
        return close?.let { ChartPriceDisplay(it, null, true) }
    }
    return quote?.let { ChartPriceDisplay(it.bid, it.ask, false) }
}

internal fun chartSessionSource(symbol: String, timeframe: Timeframe, regular: Boolean): Timeframe =
    if (regular && supportsRegularHistory(symbol, timeframe))
        if (timeframe.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else timeframe

internal fun chartSessionCandles(candles: List<Candle>, symbol: String, timeframe: Timeframe, regular: Boolean,
    checkActive: () -> Unit = {}): Pair<List<Candle>, String?> {
    if (!regular) return candles to null
    if (timeframe.seconds > Timeframe.DAY) return emptyList<Candle>() to "多日周期暂不支持常规时段，请切换电子交易时间或日线。"
    if (!supportsRegularSymbol(symbol)) return emptyList<Candle>() to "该品种暂无常规时段模板，请切换电子交易时间。"
    if (!supportsRegularHistory(symbol, timeframe)) return emptyList<Candle>() to "该周期暂不支持常规时段，请切换电子交易时间。"
    val result = aggregateRegularMinutes(symbol, timeframe, candles, checkActive = checkActive)
    return result to if (result.isEmpty() && candles.isNotEmpty()) "常规时段历史尚未完整加载，请稍候或切换电子交易时间。" else null
}
