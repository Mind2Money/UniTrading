package com.unitrading.broker

/** Broker daily markers are trading dates, including Monday's Sunday evening open.
 * The label of a week is Monday 00:00 UTC, independent of the chart time zone and DST. */
fun tradingWeekStart(timeMs: Long): Long {
    val day = timeMs.floorDiv(Timeframe.D1.millis)
    return (day - (day + 3).mod(7L)) * Timeframe.D1.millis
}

/**
 * Fold daily snapshots, never quotes or calendar placeholders. A revised daily row replaces
 * all its fields, so rebuilding the week can also remove an obsolete high, low or volume.
 * Skip the cut-off leading week of a rolling window. Explicit coverage also permits late
 * openings (e.g. a Monday holiday). A sole developing week remains visible on a short feed.
 */
fun aggregateTradingWeeks(source: List<Candle>, coveredFrom: Long? = null): List<Candle> {
    if (source.isEmpty()) return emptyList()
    val rows = if ((1 until source.size).any { source[it].timeMs < source[it - 1].timeMs })
        source.sortedBy(Candle::timeMs) else source
    val first = rows.first().timeMs
    val from = coveredFrom ?: if (tradingWeekStart(first) == tradingWeekStart(rows.last().timeMs))
        tradingWeekStart(first) else first.floorDiv(Timeframe.D1.millis) * Timeframe.D1.millis
    return buildList {
        for ((i, row) in rows.withIndex()) {
            if (i < rows.lastIndex && rows[i + 1].timeMs == row.timeMs) continue
            val week = tradingWeekStart(row.timeMs)
            if (week < from) continue
            val prior = lastOrNull()
            if (prior == null || prior.timeMs != week) add(row.copy(timeMs = week))
            else {
                val a = prior.volume
                val b = row.volume
                val volume = if (a == null || b == null || a > Long.MAX_VALUE - b) null else a + b
                set(lastIndex, prior.copy(high = maxOf(prior.high, row.high), low = minOf(prior.low, row.low),
                    close = row.close, volume = volume))
            }
        }
    }
}

/** Project only fully covered past weeks. Disjoint D1 ranges must not certify a gap
 * or a developing week. A fresh, complete D1 range supersedes a saved older W page. */
fun cachedTradingWeeks(daily: CachedCandleHistory, weekly: CachedCandleHistory, nowMs: Long,
    symbol: String = ""): CachedCandleHistory {
    val calendar = CmeTradingCalendars.schedule(symbol)
    fun covered(rows: List<Candle>, spans: List<CandleHistorySpan>, fromDaily: Boolean): List<Candle> {
        val windows = joinedHistorySpans(spans)
        var i = 0
        return rows.filter { bar ->
            val week = bar.timeMs
            while (i < windows.size && windows[i].end <= week) i++
            if (week != tradingWeekStart(week) || i >= windows.size || windows[i].start > week) return@filter false
            val next = week + Timeframe.W1.millis
            // A holiday session labelled next Monday can already be underway on
            // Friday. Search trade dates, not the session active over the weekend.
            val finalDay = if (fromDaily && calendar != null && calendar.covers(next - Timeframe.D1.millis)) {
                val index = calendar.days.binarySearchBy(next) { it.date.toEpochDays() * Timeframe.D1.millis }
                calendar.days.getOrNull(if (index >= 0) index - 1 else -index - 2)
            } else null
            val lastLabel = finalDay?.date?.toEpochDays()?.times(Timeframe.D1.millis)
            if (finalDay != null && lastLabel != null && lastLabel in week until next) {
                finalDay.end <= nowMs && windows[i].end >= lastLabel + Timeframe.D1.millis
            } else next <= nowMs && windows[i].end >= next
        }
    }
    val pages = covered(weekly.candles, weekly.coverage, false)
    val projected = covered(aggregateTradingWeeks(daily.candles, 0L), daily.coverage, true)
    val rows = mergeCandleHistory(pages, projected)
    return CachedCandleHistory(rows, joinedHistorySpans(rows.map { CandleHistorySpan(it.timeMs, it.timeMs + Timeframe.W1.millis) }))
}
