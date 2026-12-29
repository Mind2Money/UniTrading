package com.unitrading.ui

import com.unitrading.app.CandleCacheProvider
import com.unitrading.broker.Timeframe
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.chart.pine.pineCmeSessionAt
import com.unitrading.chart.regularChartDay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Choose by the chart's actual data feed. Weekly reads do not opt a feed into disk caching. */
internal fun weeklyHistoryTarget(provider: CandleCacheProvider?, initialBars: Int): Int? = when (provider) {
    CandleCacheProvider.TRADOVATE, CandleCacheProvider.RITHMIC -> initialBars
    null -> null
}

/** Partition ordinary chart timestamps. A week boundary alone never certifies coverage.
 * Rithmic maps daily YYYYMMDD markers to UTC trade dates and intraday close markers to
 * bar openings. The range is just a query envelope: keep only bars the source returns.
 * The exchange switches offsets on Sundays. Resolve each opening in its own local date.
 * DailyBar timestamps label trade dates at UTC midnight. RTH uses the app's session buckets.
 */
internal fun tradingWeekStart(timeMs: Long, frame: Timeframe, regular: Boolean): Long {
    if (frame == Timeframe.W1) return com.unitrading.broker.tradingWeekStart(timeMs)
    val zone = if (frame.isDaily && !regular) TimeZone.UTC else TimeZone.of("America/Chicago")
    val opening = when {
        regular -> LocalTime(8, 30)
        frame.isDaily -> LocalTime(0, 0)
        else -> LocalTime(17, 0)
    }
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone)
    // dayOfWeek.ordinal starts with Monday. Electronic trading starts the previous Sunday.
    val offset = if (regular || frame.isDaily) 0 else 1
    val days = (local.date.dayOfWeek.ordinal + offset) % 7
    val date = local.date.minus(if (days == 0 && local.time < opening) 7 else days, DateTimeUnit.DAY)
    return LocalDateTime(date, opening).toInstant(zone).toEpochMilliseconds()
}

/** Look back in local trading dates, not multiples of 24 hours. A closed weekend is never
 * added to Friday's request. The caller supplies the dated instrument's already loaded hours. */
internal fun tradingSessionAtOrBefore(symbol: String, at: Long, regular: Boolean,
    calendar: List<CmeElectronicSession>): CmeElectronicSession? {
    val zone = TimeZone.of("America/Chicago")
    val local = Instant.fromEpochMilliseconds(at).toLocalDateTime(zone)
    val published = com.unitrading.broker.CmeTradingCalendars.schedule(symbol)
    if (!regular) published?.dayAtOrBefore(at)?.let { day ->
        return day.intervals.lastOrNull { it.openMs <= at }
    }
    val first = calendar.firstOrNull()?.openMs
    val last = calendar.lastOrNull()?.closeMs
    if (!regular && first != null && last != null && at in first until last)
        return calendar.lastOrNull { it.openMs <= at }

    // Each fallback date describes a single opening. RTH keeps the chart's own
    // local regular hours, shortened further when the feed has a special close.
    for (back in 0..7) {
        val date = local.date.minus(back, DateTimeUnit.DAY)
        val hour = if (regular) 8 else 17
        val minute = if (regular) 30 else 0
        val open = LocalDateTime(date, LocalTime(hour, minute)).toInstant(zone).toEpochMilliseconds()
        if (open > at) continue
        val hours = if (regular) {
            if (date.dayOfWeek.ordinal >= 5) continue
            val day = regularChartDay(symbol, open)
            day.sessionAt(open) ?: day.nextOpenOrEnd(open).takeIf { it < day.dayEnd }?.let(day::sessionAt)
        } else pineCmeSessionAt(symbol, open)
        if (hours == null || hours.openMs > at) continue
        if (!regular && published?.covers(hours.openMs) == true) return hours
        val actual = calendar.lastOrNull { it.openMs < hours.closeMs && it.closeMs > hours.openMs }
        if (actual != null) {
            val start = if (regular) maxOf(hours.openMs, actual.openMs) else actual.openMs
            val end = if (regular) minOf(hours.closeMs, actual.closeMs) else actual.closeMs
            if (start <= at && start < end) return CmeElectronicSession(start, end)
            continue
        }
        if (first != null && last != null && hours.openMs >= first && hours.closeMs <= last) continue
        return hours
    }
    return null
}
