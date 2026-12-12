package com.unitrading.chart

import com.unitrading.broker.Candle
import com.unitrading.broker.FuturesExchangeCalendar
import com.unitrading.broker.nativeUtcDate
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateCmeElectronicBars
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.chart.pine.pineCmeSchedule
import com.unitrading.chart.pine.pineCmeSessionAt
import com.unitrading.chart.pine.pineSecurityWindow
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/**
 * Builds a chart solely from completed source bars through [through]. The last displayed candle is deliberately
 * partial: taking a broker's finished higher-timeframe candle would reveal its future high, low and close.
 */
internal fun replayChartBars(source: List<Candle>, through: Int, sourceFrame: Timeframe, chartFrame: Timeframe,
    symbol: String, regular: Boolean, electronic: Boolean = false): List<Candle> {
    require(through in -1..source.lastIndex)
    if (through == -1) return emptyList()
    require(chartFrame.seconds >= sourceFrame.seconds && chartFrame.seconds % sourceFrame.seconds == 0) { "图表周期必须是回放数据周期的整数倍" }
    val visible = source.subList(0, through + 1)
    if (regular && chartFrame.seconds <= Timeframe.DAY) {
        val required = if (chartFrame.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1
        require(sourceFrame == required) { "常规时段需要对应的 1 秒或 1 分钟历史数据" }
        return aggregateRegularMinutes(symbol, chartFrame, visible)
    }
    require(!regular || chartFrame.seconds <= Timeframe.DAY) { "多日周期暂不支持常规时段" }
    if (sourceFrame == chartFrame) return visible
    require(chartFrame.seconds < Timeframe.DAY) { "日线及以上需券商结算数据，暂不能从分钟线安全合成" }
    if (electronic) return aggregateCmeElectronicBars(visible, chartFrame, visible.first().timeMs)
    val result = ArrayList<Candle>()
    for (bar in visible) {
        val bucket = MathFloorDiv.floor(bar.timeMs, chartFrame.millis) * chartFrame.millis
        val previous = result.lastOrNull()
        if (previous == null || previous.timeMs != bucket) result.add(bar.copy(timeMs = bucket))
        else {
            val a = previous.volume
            val b = bar.volume
            val volume = if (a == null || b == null) null else (a + b).takeIf { it >= a && it >= b }
            result[result.lastIndex] = previous.copy(high = maxOf(previous.high, bar.high), low = minOf(previous.low, bar.low), close = bar.close, volume = volume)
        }
    }
    return result
}

/** Broker candles become visible only after their entire time interval has elapsed in the replay. */
internal fun replayCompletedBrokerBars(bars: List<Candle>, frame: Timeframe, replayEndMs: Long, electronic: Boolean = false,
    symbol: String? = null): List<Candle> =
    bars.asSequence().filter { bar ->
        if (symbol != null && electronic) return@filter pineSecurityWindow(bar, frame, symbol, false, true).end <= replayEndMs
        val session = if (electronic) cmeElectronicSessionAt(bar.timeMs) else null
        if (session != null) session.bucketEnd(bar.timeMs, frame) <= replayEndMs
        else bar.timeMs <= replayEndMs && frame.millis <= replayEndMs - bar.timeMs
    }.sortedBy(Candle::timeMs).toList()

/** Final daily bars come from the archive. A developing day is built only from revealed minutes. */
internal fun replaySecurityDailyBars(native: List<Candle>, revealed: List<Candle>, symbol: String, replayEnd: Long,
    calendar: FuturesExchangeCalendar? = null): List<Candle>? {
    val completed = native.filter {
        val end = if (calendar == null) pineSecurityWindow(it, Timeframe.D1, symbol, false, false).end
            else calendar.session(nativeUtcDate(it.timeMs))?.closesAt ?: Long.MAX_VALUE
        end <= replayEnd
    }
    val supplied = calendar?.at(replayEnd - 1)
    if (calendar != null && supplied == null) return completed
    val fallback = if (supplied == null) pineCmeSessionAt(symbol, replayEnd - 1) ?: return completed else null
    val holiday = if (supplied == null) pineCmeSchedule(symbol)?.affectedAt(replayEnd - 1) else null
    val openMs = supplied?.opensAt ?: holiday?.daily?.start ?: requireNotNull(fallback).openMs
    val closeMs = supplied?.closesAt ?: holiday?.daily?.end ?: requireNotNull(fallback).closeMs
    if (replayEnd >= closeMs) return completed
    val today = revealed.filter { it.timeMs >= openMs && it.timeMs < replayEnd }
    if (today.isEmpty()) return completed
    // A partial input beginning after the session open cannot establish the true daily high/low/open.
    if (revealed.first().timeMs > openMs) return null
    val date = supplied?.tradingDate ?: holiday?.tradeDate ?: Instant.fromEpochMilliseconds(closeMs).toLocalDateTime(TimeZone.of("America/Chicago")).date
    val stamp = LocalDateTime(date, LocalTime(0, 0)).toInstant(TimeZone.UTC).toEpochMilliseconds()
    var volume: Long? = 0
    for (bar in today) {
        val n = bar.volume
        volume = if (volume == null || n == null || n > Long.MAX_VALUE - volume) null else volume + n
    }
    val developing = Candle(stamp, today.first().open, today.maxOf { it.high }, today.minOf { it.low }, today.last().close, volume)
    return completed + developing
}

private object MathFloorDiv {
    fun floor(value: Long, divisor: Long): Long = value / divisor - if (value % divisor < 0) 1 else 0
}
