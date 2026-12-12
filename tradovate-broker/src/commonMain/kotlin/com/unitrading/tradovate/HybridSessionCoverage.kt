package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.LocalDate

/** A wire EOH bounds a reply. An empty completed exchange session needs its own no-trade evidence. */
internal fun unobservedSessions(calendar: FuturesExchangeCalendar, frame: Timeframe, span: CandleHistorySpan,
    rows: List<Candle>, asOf: Long, noTrade: Set<LocalDate> = emptySet()): List<CandleHistorySpan> = buildList {
    for (day in calendar.sessions) {
        if (day.tradingDate in noTrade || day.closesAt > asOf) continue
        val start = if (frame.isDaily) nativeDateStamp(day.tradingDate) else day.opensAt
        val end = if (frame.isDaily) start + Timeframe.D1.millis else day.closesAt
        if (start < span.start || (if (frame.isDaily) start >= span.end else end > span.end)) continue
        val bar = rows.getOrNull(lowerBound(rows, start))
        if (bar == null || bar.timeMs >= end) add(CandleHistorySpan(start, minOf(span.end, end)))
    }
}

internal fun clipSpans(spans: List<CandleHistorySpan>, range: CandleHistorySpan): List<CandleHistorySpan> =
    spans.mapNotNull {
        val start = maxOf(range.start, it.start)
        val end = minOf(range.end, it.end)
        if (start < end) CandleHistorySpan(start, end) else null
    }

internal fun coverageWithout(spans: List<CandleHistorySpan>, gaps: List<CandleHistorySpan>): List<CandleHistorySpan> =
    if (gaps.isEmpty()) joinedHistorySpans(spans) else joinedHistorySpans(spans.flatMap { withoutHistoryGaps(it, gaps) })

/** Coalesce one outage across proved exchange closures. Never spend a wire request per overnight break. */
internal fun joinSessionOutages(spans: List<CandleHistorySpan>, calendar: FuturesExchangeCalendar, frame: Timeframe): List<CandleHistorySpan> {
    val result = mutableListOf<CandleHistorySpan>()
    for (span in joinedHistorySpans(spans)) {
        val left = result.lastOrNull()
        val closedBetween = left != null && span.start - left.end <= 4 * Timeframe.D1.millis &&
            calendar.unknownTradingDates.none { day ->
                val begin = historicalDayStart(day, frame.isDaily)
                begin < span.start && historicalDayStart(day.plus(1, DateTimeUnit.DAY), frame.isDaily) > left.end
            } && calendar.sessions.none { day ->
                if (frame.isDaily) nativeDateStamp(day.tradingDate) in left.end until span.start
                else day.opensAt < span.start && day.closesAt > left.end
            }
        if (closedBetween) result[result.lastIndex] = CandleHistorySpan(requireNotNull(left).start, span.end) else result += span
    }
    return result
}
