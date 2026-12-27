package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlinx.serialization.Serializable
import kotlin.time.Instant

internal val chicagoZone = TimeZone.of("America/Chicago")

internal enum class DateBasis { BROKER, EXCHANGE, TEMPLATE, CALENDAR, FALLBACK }
internal data class AssignedDate(val date: LocalDate, val basis: DateBasis)
@Serializable
internal data class HistoryRange(val fromMs: Long, val untilMs: Long) {
    init { require(fromMs < untilMs) }
    fun overlaps(other: HistoryRange) = fromMs < other.untilMs && other.fromMs < untilMs
}

/** The selection stays stable while "now", retention and verified holes move.
 * The adapter may only be able to read a subset of this selection. */
@Serializable
internal data class HistoryQuery(
    val symbol: String?, val target: HistoryRange, val basis: String = "", val selection: String = "",
    val sessionStartMs: Long? = null,
) {
    val fromMs get() = maxOf(target.fromMs, sessionStartMs ?: target.fromMs)
    val archived get() = fromMs >= target.untilMs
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
        } else {
            // Delisted contracts may no longer have a symbol entry. Keep the CME template
            // when a published session is unavailable instead of switching the date basis.
            cmeElectronicSessionAt(time)?.let {
                return AssignedDate(Instant.fromEpochMilliseconds(it.closeMs - 1).toLocalDateTime(chicagoZone).date, DateBasis.TEMPLATE)
            }
        }
        // Preserve unusual off-session rows for review using the CME evening boundary.
        // Do not certify a session or assign an alternative timezone to those records.
        val local = Instant.fromEpochMilliseconds(time).toLocalDateTime(chicagoZone)
        val nominal = if (local.hour >= 17) local.date.plus(1, DateTimeUnit.DAY) else local.date
        return AssignedDate(nominal, DateBasis.FALLBACK)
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
        if (symbol == null) {
            // Never stretch an all-contract day to civil midnight, which includes
            // part of the next trade date. Keep the full union on shortened holidays.
            val sessions = calendar.tradingDates(date)
            if (sessions.isNotEmpty()) return HistoryRange(sessions.minOf { it.start }, sessions.maxOf { it.end })
            val reference = calendar.schedule("ES")
            if (reference != null && date in reference.days.first().date..reference.days.last().date) return null
        }
        val noon = LocalDateTime(date, LocalTime(12, 0)).toInstant(chicagoZone).toEpochMilliseconds()
        return cmeElectronicSessionAt(noon)?.let { HistoryRange(it.openMs, it.closeMs) }
    }

    fun query(month: LocalDate, day: LocalDate?, symbol: String?, tdv: Boolean, nowMs: Long): HistoryQuery? {
        val target = range(month, day, symbol) ?: return null
        val selection = day?.toString() ?: month.toString().take(7)
        val basis = if (trading) "CME" else zone.id
        if (!tdv) return HistoryQuery(symbol, target, basis, selection)

        // fillPair/list has no date parameter. Only check the latest session.
        // During a break a month check can still read visible pairs, never an archived day.
        val sessions = if (trading) this else AnalysisDates(true, chicagoZone, calendar)
        val today = sessions.assign(symbol ?: "ES", nowMs).date
        val past = if (day != null) day < today else month < LocalDate(today.year, today.month, 1)
        val start = if (trading && past) target.untilMs else
            (sessions.window(today, symbol) ?: sessions.window(today, null))?.fromMs ?:
                LocalDateTime(today.minus(1, DateTimeUnit.DAY), LocalTime(17, 0)).toInstant(chicagoZone).toEpochMilliseconds()
        return HistoryQuery(symbol, target, basis, selection, start)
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
            hasCloses || book.hasEvidence(symbol, window) -> DateCoverage.PARTIAL
            else -> DateCoverage.MISSING
        }
    }
}
