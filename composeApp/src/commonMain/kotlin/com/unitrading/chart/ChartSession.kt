package com.unitrading.chart

import com.unitrading.broker.BrokerEnvironment
import com.unitrading.broker.Candle
import com.unitrading.broker.CmeTradingCalendars
import com.unitrading.broker.Quote
import com.unitrading.broker.RegularChartDay
import com.unitrading.broker.Timeframe
import com.unitrading.broker.aggregateRegularMinutes
import com.unitrading.broker.aggregateTradingWeeks
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.isRegularSessionTime
import com.unitrading.broker.supportsRegularHistory
import com.unitrading.broker.supportsRegularSymbol
import com.unitrading.broker.usesCmeElectronicSession
import com.unitrading.chart.pine.pineCmeSchedule
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** A skipped RTH date is closed even when the affected interval starts on a later date. */
internal fun regularChartDay(symbol: String, timeMs: Long, custom: ReplaySession? = null): RegularChartDay {
    if (custom != null) return custom.dayAt(timeMs)
    val schedule = pineCmeSchedule(symbol, regular = true) ?: return RegularChartDay(timeMs)
    return RegularChartDay(timeMs, schedule.zone) { date ->
        if (date in schedule.skippedDates) emptyList() else schedule.date(date)?.sessions
    }
}

internal fun regularChartSession(symbol: String, timeMs: Long, custom: ReplaySession? = null) =
    regularChartDay(symbol, timeMs, custom).sessionAt(timeMs)

internal fun isRegularChartTime(symbol: String, timeMs: Long, custom: ReplaySession? = null) =
    regularChartSession(symbol, timeMs, custom) != null

internal fun Timeframe.regularSourcePeriod() = if (this == Timeframe.W1) Timeframe.D1 else this

/** Providers maintain a separate regular D1 feed. A scheduled RTH closure must not leak
 * into a weekly chart through a daily snapshot built with the normal-hours template. */
internal fun regularTradingWeeks(symbol: String, days: List<Candle>, coveredFrom: Long? = null): List<Candle> {
    val skipped = pineCmeSchedule(symbol, regular = true)?.skippedDates.orEmpty()
    val openDays = if (skipped.isEmpty()) days else days.filterNot {
        com.unitrading.chart.pine.utcPineTradingDate(it.timeMs) in skipped
    }
    return aggregateTradingWeeks(openDays, coveredFrom)
}

internal fun aggregateChartMinutes(symbol: String, timeframe: Timeframe, candles: List<Candle>,
    coverageStartMs: Long? = null, custom: ReplaySession? = null, checkActive: () -> Unit = {}): List<Candle> {
    val source = aggregateRegularMinutes(symbol, timeframe.regularSourcePeriod(), candles,
        { regularChartDay(symbol, it, custom) }, coverageStartMs, checkActive)
    return if (timeframe == Timeframe.W1) regularTradingWeeks(symbol, source, coverageStartMs) else source
}

internal val BrokerEnvironment.isRithmicChartSource: Boolean get() = when (this) {
    BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_LIVE -> true
    else -> false
}

private fun isChicagoWeekday(timeMs: Long) =
    Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(TimeZone.of("America/Chicago")).date.dayOfWeek.ordinal < 5

/** Background warming has no symbol. Display and replay use the product calendar. */
internal fun isRegularWarmTime(timeMs: Long): Boolean = isRegularSessionTime(timeMs) && isChicagoWeekday(timeMs)

/** The live clock can enter a new bucket before its first candle is available. */
internal fun rithmicIntradayCountdown(symbol: String, timeframe: Timeframe, regular: Boolean, nowMs: Long): String? {
    if (timeframe.isDaily) return null
    if (!regular) {
        if (CmeTradingCalendars.schedule(symbol)?.covers(nowMs) == true ||
            usesCmeElectronicSession(symbol) && timeframe.seconds in Timeframe.HOUR until Timeframe.DAY) {
            val session = cmeElectronicSessionAt(symbol, nowMs) ?: return null
            val start = session.bucketStart(nowMs, timeframe)
            return barCountdown(start, session.bucketEnd(start, timeframe) - start, nowMs)
        }
        return barCountdown(nowMs - nowMs % timeframe.millis, timeframe.millis, nowMs)
    }
    if (!isChicagoWeekday(nowMs)) return null
    val session = regularChartSession(symbol, nowMs) ?: return null
    val start = session.bucketStart(nowMs, timeframe)
    val end = session.bucketEnd(start, timeframe)
    return barCountdown(start, end - start, nowMs)
}

/** The divider goes before the first candle of the next trading session, including after a gap. */
internal fun tradingDayDividerSlots(candles: List<Candle>, range: IntRange, symbol: String, regular: Boolean,
    custom: ReplaySession? = null): List<Int> {
    if (range.isEmpty() || !regular && !usesCmeElectronicSession(symbol)) return emptyList()
    val first = range.first.coerceAtLeast(1)
    if (first > range.last) return emptyList()
    val schedule = CmeTradingCalendars.schedule(symbol)
    fun window(timeMs: Long): LongRange? = if (regular) {
        regularChartSession(symbol, timeMs, custom)?.let { it.openMs until it.closeMs }
    } else if (schedule != null && schedule.covers(timeMs)) {
        schedule.dayAtOrBefore(timeMs)?.takeIf { it.segment(timeMs) != null }?.let { it.start until it.end }
    } else cmeElectronicSessionAt(timeMs)?.let { it.openMs until it.closeMs }
    return buildList {
        var previous = window(candles[first - 1].timeMs)
        for (index in first..range.last) {
            val time = candles[index].timeMs
            if (previous?.contains(time) == true) continue
            val next = window(time) ?: continue
            if (previous != null && next.first != previous.first) add(index)
            previous = next
        }
    }
}

/** Only for painting. A non-null ask identifies the two-sided quote, even for a locked market. */
internal data class ChartPriceDisplay(val price: Long, val ask: Long? = null, val rthClose: Boolean = false) {
    val distinctAsk get() = ask?.takeUnless { it == price }
    val side get() = when (ask) {
        null -> null
        price -> "Bid/Ask"
        else -> "Bid"
    }
    val description get() = when {
        ask != null -> "quote/$price/$ask"
        rthClose -> "close/$price"
        else -> "candle/$price"
    }
}

/** Never invent a second side from a trade or fall back to a different price source. */
internal fun chartGuide(bidAskLines: Boolean, close: Long?, quote: Quote?): ChartPriceDisplay? {
    if (!bidAskLines) return close?.let { ChartPriceDisplay(it) }
    if (quote == null || quote.bid <= 0L || quote.ask < quote.bid) return null
    return ChartPriceDisplay(quote.bid, quote.ask)
}

internal fun chartPriceDisplay(symbol: String, regularSession: Boolean, nowMs: Long?, close: Long?, quote: Quote?,
    custom: ReplaySession? = null, bidAskLines: Boolean = false): ChartPriceDisplay? {
    if (regularSession && (nowMs == null || (custom == null && !isChicagoWeekday(nowMs)) || !isRegularChartTime(symbol, nowMs, custom))) {
        // A regular-hours chart must not be rescaled by an overnight quote.
        return if (bidAskLines) null else close?.let { ChartPriceDisplay(it, rthClose = true) }
    }
    return chartGuide(bidAskLines, close, quote)
}

internal fun chartSessionSource(symbol: String, timeframe: Timeframe, regular: Boolean): Timeframe =
    if (regular && supportsRegularHistory(symbol, timeframe.regularSourcePeriod()))
        if (timeframe.isSeconds) Timeframe.ofSeconds(1) else Timeframe.M1 else timeframe

internal fun chartSessionCandles(candles: List<Candle>, symbol: String, timeframe: Timeframe, regular: Boolean,
    custom: ReplaySession? = null, checkActive: () -> Unit = {}): Pair<List<Candle>, String?> {
    if (!regular) return candles to null
    if (timeframe.regularSourcePeriod().seconds > Timeframe.DAY) return emptyList<Candle>() to "多日周期暂不支持常规时段，请切换电子交易时间或日线。"
    if (!supportsRegularSymbol(symbol)) return emptyList<Candle>() to "该品种暂无常规时段模板，请切换电子交易时间。"
    if (!supportsRegularHistory(symbol, timeframe.regularSourcePeriod())) return emptyList<Candle>() to "该周期暂不支持常规时段，请切换电子交易时间。"
    val result = aggregateChartMinutes(symbol, timeframe, candles, custom = custom, checkActive = checkActive)
    return result to if (result.isEmpty() && candles.isNotEmpty()) "常规时段历史尚未完整加载，请稍候或切换电子交易时间。" else null
}
