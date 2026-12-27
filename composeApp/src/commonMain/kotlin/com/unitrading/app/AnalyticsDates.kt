package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.time.Instant

internal val chicagoZone = TimeZone.of("America/Chicago")

internal enum class DateBasis { BROKER, EXCHANGE, TEMPLATE, CALENDAR, FALLBACK }
internal data class AssignedDate(val date: LocalDate, val basis: DateBasis)
internal data class HistoryRange(val fromMs: Long, val untilMs: Long) {
    init { require(fromMs < untilMs) }
    fun overlaps(other: HistoryRange) = fromMs < other.untilMs && other.fromMs < untilMs
}

/** The schedule revision is fixed for one render so chart, calendar, ledger and totals agree. */
internal class AnalysisDates(val trading: Boolean, val zone: TimeZone, private val calendar: CmeSnapshot) {
    private fun civil(time: Long) = Instant.fromEpochMilliseconds(time).toLocalDateTime(zone).date

    fun assign(symbol: String, time: Long, brokerDate: String? = null): AssignedDate {
        if (!trading) return AssignedDate(civil(time), DateBasis.CALENDAR)
        brokerDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let { return AssignedDate(it, DateBasis.BROKER) }
        val schedule = calendar.schedule(symbol)
        if (schedule != null && schedule.covers(time)) {
            val day = schedule.dayAtOrBefore(time)
            if (day?.segment(time) != null) return AssignedDate(day.date, DateBasis.EXCHANGE)
        } else if (usesCmeElectronicSession(symbol)) {
            cmeElectronicSessionAt(time)?.let {
                return AssignedDate(Instant.fromEpochMilliseconds(it.closeMs - 1).toLocalDateTime(chicagoZone).date, DateBasis.TEMPLATE)
            }
        }
        // An execution outside a published interval is still real. Never silently discard it.
        return AssignedDate(civil(time), DateBasis.FALLBACK)
    }

    fun close(row: ClosedTrade): AssignedDate {
        val pair = row.evidence
        val date = if (row.directionKnown) pair?.second?.tradingDay else
            listOfNotNull(pair?.first?.tradingDay, pair?.second?.tradingDay).distinct().singleOrNull()
        return assign(row.symbol, row.closedAtMs, date)
    }
    fun fill(row: Execution) = assign(row.symbol, row.timeMs, row.tradingDay).date

    fun window(date: LocalDate, symbol: String?): HistoryRange? {
        val tomorrow = date.plus(1, DateTimeUnit.DAY)
        if (!trading) return HistoryRange(date.atStartOfDayIn(zone).toEpochMilliseconds(), tomorrow.atStartOfDayIn(zone).toEpochMilliseconds())
        val schedule = symbol?.let(calendar::schedule)
        if (schedule != null) {
            val i = schedule.days.binarySearchBy(date) { it.date }
            if (i >= 0) return schedule.days[i].let { HistoryRange(it.start, it.end) }
            if (date in schedule.days.first().date..schedule.days.last().date) return null
        }
        if (symbol != null && usesCmeElectronicSession(symbol)) {
            val noon = LocalDateTime(date, LocalTime(12, 0)).toInstant(chicagoZone).toEpochMilliseconds()
            return cmeElectronicSessionAt(noon)?.let { HistoryRange(it.openMs, it.closeMs) }
        }
        val civilStart = date.atStartOfDayIn(zone).toEpochMilliseconds()
        val civilEnd = tomorrow.atStartOfDayIn(zone).toEpochMilliseconds()
        if (symbol != null) return HistoryRange(civilStart, civilEnd)
        // All contracts: require coverage of the union, including longer holiday sessions.
        val prev = date.minus(1, DateTimeUnit.DAY)
        val opening = LocalDateTime(prev, LocalTime(17, 0)).toInstant(chicagoZone).toEpochMilliseconds()
        var start = minOf(opening, civilStart)
        var end = maxOf(civilEnd, LocalDateTime(date, LocalTime(16, 0)).toInstant(chicagoZone).toEpochMilliseconds())
        for (day in calendar.tradingDates(date)) {
            start = minOf(start, day.start)
            end = maxOf(end, day.end)
        }
        return HistoryRange(start, end)
    }

    fun range(month: LocalDate, day: LocalDate?, symbol: String?): HistoryRange? {
        if (day != null) return window(day, symbol)
        val windows = calendarDates(month).filter { it.month == month.month }.mapNotNull { window(it, symbol) }
        if (windows.isEmpty()) return null
        return HistoryRange(windows.minOf { it.fromMs }, windows.maxOf { it.untilMs })
    }
}

internal enum class DateCoverage { FUTURE, CLOSED, MISSING, PARTIAL, VERIFIED, EMPTY, FILLS }

internal fun calendarCoverage(
    dates: AnalysisDates, book: HistoryBook, symbol: String?, month: LocalDate, now: Long,
    daily: Map<LocalDate, List<ClosedTrade>>, executions: List<Execution>,
): Map<LocalDate, DateCoverage> {
    val fills = executions.asSequence().filter { symbol == null || it.symbol == symbol }.map { dates.fill(it) }.toSet()
    return calendarDates(month).filter { it.month == month.month }.associateWith { day ->
        val window = dates.window(day, symbol)
        val hasCloses = !daily[day].isNullOrEmpty()
        when {
            !hasCloses && day in fills -> DateCoverage.FILLS
            window == null -> if (hasCloses) DateCoverage.PARTIAL else DateCoverage.CLOSED
            window.fromMs >= now && !hasCloses -> DateCoverage.FUTURE
            window.untilMs <= now && book.missing(symbol, window).isEmpty() ->
                if (hasCloses) DateCoverage.VERIFIED else DateCoverage.EMPTY
            hasCloses || book.last(symbol, window) != null -> DateCoverage.PARTIAL
            else -> DateCoverage.MISSING
        }
    }
}
