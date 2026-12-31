package com.unitrading.rithmic

import com.unitrading.broker.*

internal val RITHMIC_HALF_DAY = Timeframe.ofMinutes(720)
private val dayMs = Timeframe.D1.millis
private val hourMs = Timeframe.H1.millis

internal fun localTradingDateChart(symbol: String, frame: Timeframe): Boolean =
    (frame == Timeframe.D1 || frame == Timeframe.W1) && usesCmeElectronicSession(symbol)

private data class TradingDay(val marker: Long, val open: Long, val close: Long)
private fun CmeTradeDate.bounds() = TradingDay(date.toEpochDays() * dayMs, start, end)

/** A UTC date label belongs to the exchange trade date, even if the first interval
 * opens several calendar days earlier. Outside published dates use the Chicago template. */
private fun dayAt(schedule: CmeSchedule?, at: Long): TradingDay? {
    if (schedule != null && schedule.covers(at))
        return schedule.dayAtOrBefore(at)?.takeIf { it.segment(at) != null }?.bounds()
    val session = cmeElectronicSessionAt(at) ?: return null
    return TradingDay((session.closeMs - 1).floorDiv(dayMs) * dayMs, session.openMs, session.closeMs)
}

internal fun tradingDateMarker(symbol: String, at: Long): Long? =
    dayAt(CmeTradingCalendars.schedule(symbol), at)?.marker

private fun dayFor(schedule: CmeSchedule?, marker: Long): TradingDay? {
    if (schedule != null) {
        val index = schedule.days.binarySearchBy(marker) { it.date.toEpochDays() * dayMs }
        if (index >= 0) return schedule.days[index].bounds()
        if (marker in schedule.days.first().bounds().marker..schedule.days.last().bounds().marker) return null
    }
    return dayAt(null, marker + 12 * hourMs)?.takeIf { it.marker == marker }
}

/** Align the first chart page with an exchange open. Billing and paging remain
 * per batch of hours, independent of how many dates or breaks that batch covers. */
internal fun calendarPageStart(schedule: CmeSchedule?, requested: Long, until: Long): Long {
    val day = schedule?.dayAtOrBefore(requested)
    val open = if (day == null) cmeElectronicSessionAt(requested)?.openMs
        else if (requested < day.end) day.start
        else schedule.days.getOrNull(schedule.lastCompletedIndex(requested) + 1)?.start
    return open?.let { barStart(it, Timeframe.H1) }?.takeIf { it < until } ?: requested
}

internal fun dayClosed(symbol: String, marker: Long, now: Long): Boolean =
    dayFor(CmeTradingCalendars.schedule(symbol), marker)?.close?.let { it <= now } == true

/** Translate a half-open date query into the full sessions before asking for hours.
 * In particular, [Friday, Saturday) may need Wednesday evening's open. */
internal fun tradingDayRange(symbol: String, start: Long, end: Long, asOf: Long, calendar: CmeSnapshot): CandleHistorySpan? {
    val schedule = calendar.schedule(symbol)
    require(end <= Int.MAX_VALUE.toLong() * 1_000L) { "所选日期超出券商历史接口范围" }
    var first = (start + dayMs - 1).floorDiv(dayMs) * dayMs
    var last = (end - 1).floorDiv(dayMs) * dayMs
    while (first <= last && dayFor(schedule, first) == null) first += dayMs
    while (last >= first && dayFor(schedule, last) == null) last -= dayMs
    if (first > last) return null
    val from = maxOf(0L, barStart(dayFor(schedule, first)!!.open, Timeframe.H1))
    val until = minOf(asOf, dayFor(schedule, last)!!.close)
    return if (from < until) CandleHistorySpan(from, until) else null
}

/** Hourly records use whole-hour opens. For a split session such as ZC, the
 * first print of an hour can belong to the 08:30 CT reopening. Only move the
 * bucket into that segment if the hour started in a known break. */
internal fun rithmicHalfDays(symbol: String, hours: List<Candle>, from: Long, snapshot: CmeSnapshot,
    previous: List<Candle> = emptyList(), rebuild: Long? = null): List<Candle> {
    val schedule = snapshot.schedule(symbol)
    val rows = if (schedule == null) hours else object : AbstractList<Candle>() {
        override val size get() = hours.size
        override fun get(index: Int): Candle {
            val row = hours[index]
            if (!schedule.covers(row.timeMs) || schedule.at(row.timeMs) != null) return row
            val next = schedule.at(row.timeMs + hourMs - 1) ?: return row
            return row.copy(timeMs = next.openMs)
        }
    }
    return aggregateCmeElectronicBars(rows, RITHMIC_HALF_DAY, from, previous, rebuild, symbol, snapshot)
}

/** Use exactly the same 12h buckets as the electronic chart. An interruption restarts
 * the 12h grid but need not change the trade date. Rebuild from the day's first open
 * after a revision, so neither old extrema nor old volume survive a correction. */
internal fun rithmicTradingDays(symbol: String, hours: List<Candle>, coveredFrom: Long,
    snapshot: CmeSnapshot, previous: List<Candle> = emptyList(), changedAt: Long? = null): List<Candle> {
    if (hours.isEmpty()) return emptyList()
    val schedule = snapshot.schedule(symbol)
    val changed = if (previous.isEmpty()) null else changedAt?.let { dayAt(schedule, it) }
    val from = maxOf(coveredFrom, changed?.open ?: 0L)
    val halves = rithmicHalfDays(symbol, hours, from, snapshot)
    return buildList {
        if (changed != null) {
            val first = dayAt(schedule, hours.first().timeMs)
            val earliest = if (first == null) coveredFrom else first.marker + if (first.open < coveredFrom) dayMs else 0L
            val start = lowerBound(previous, earliest)
            val end = lowerBound(previous, changed.marker)
            if (start < end) addAll(previous.subList(start, end))
        }
        for (half in halves) {
            val day = dayAt(schedule, half.timeMs) ?: continue
            if (day.open < coveredFrom) continue // A clipped leading day is not a full daily candle.
            val prior = lastOrNull()
            if (prior?.timeMs == day.marker) set(lastIndex, prior.addLater(half))
            else add(half.copy(timeMs = day.marker))
        }
    }
}

/** Only project fully covered, closed sessions. Never read the former native D/W
 * namespace or let two disjoint hour ranges certify a missing part of the day. */
internal fun cachedRithmicDays(symbol: String, hourly: CachedCandleHistory, pages: CachedCandleHistory,
    at: Long, snapshot: CmeSnapshot): CachedCandleHistory {
    val schedule = snapshot.schedule(symbol)
    val coverage = pages.coverage.toMutableList()
    val rows = buildList {
        for (span in hourly.coverage.sortedBy { it.start }) {
            val start = lowerBound(hourly.candles, span.start)
            val end = lowerBound(hourly.candles, span.end)
            if (start >= end) continue
            val days = rithmicTradingDays(symbol, hourly.candles.subList(start, end), span.start, snapshot)
                .filter { bar -> dayFor(schedule, bar.timeMs)?.close?.let { it <= minOf(at, span.end) } == true }
            if (days.isEmpty()) continue
            addAll(days)
            coverage.add(CandleHistorySpan(days.first().timeMs, days.last().timeMs + dayMs))
        }
    }
    return CachedCandleHistory(mergeCandleHistory(pages.candles, rows), coverage.sortedBy { it.start })
}
