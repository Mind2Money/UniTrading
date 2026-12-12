package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
private const val HISTORICAL_GLOBEX_REVISION = "globex-standard-hours-v1"
private val combinedTradeDates = mapOf(LocalDate(2026, 9, 7) to LocalDate(2026, 9, 8),
    LocalDate(2026, 11, 26) to LocalDate(2026, 11, 27))
private val closedTradeDates = combinedTradeDates.keys + setOf(LocalDate(2026, 1, 1), LocalDate(2026, 12, 25))
private val christmasEve = LocalDate(2026, 12, 24)

// The exchange lists these holiday windows. Unverified hours stay unknown even when a dated bar exists.
private val unreviewedHolidayHours = setOf(
    "2026-01-19", "2026-01-20", "2026-02-16", "2026-02-17",
    "2026-04-02", "2026-04-03", "2026-05-25", "2026-05-26", "2026-06-18", "2026-06-19",
    "2026-07-03", "2026-07-06",
).map(LocalDate::parse).toSet()

private fun weekend(date: LocalDate) = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
private fun localTime(date: LocalDate, hour: Int, minute: Int = 0) =
    LocalDateTime(date, LocalTime(hour, minute)).toInstant(chicago).toEpochMilliseconds()

internal fun historicalTradingDate(time: Long, daily: Boolean = false): LocalDate {
    if (daily) return nativeUtcDate(time)
    val local = Instant.fromEpochMilliseconds(time).toLocalDateTime(chicago)
    return if (local.time.hour >= 17) local.date.plus(1, DateTimeUnit.DAY) else local.date
}

internal fun historicalDayStart(date: LocalDate, daily: Boolean): Long =
    if (daily) nativeDateStamp(date) else localTime(date.minus(1, DateTimeUnit.DAY), 17)

internal fun reviewedGlobexSession(product: FuturesProductId, date: LocalDate): FuturesExchangeSession? {
    if (nativeFuturesRule(product.root)?.exchange != product.exchange || product.timeZone != chicago.id ||
        weekend(date) || date in closedTradeDates || unverifiedHoliday(date) &&
        date !in combinedTradeDates.values && date != christmasEve) return null
    val previous = date.minus(1, DateTimeUnit.DAY)
    if (date in combinedTradeDates.values) {
        // Published holiday schedules merge the shortened session into the following trade date.
        val equity = product.exchange == "CME"
        val thanksgiving = date.month.ordinal + 1 == 11
        val close = if (thanksgiving) localTime(date, if (equity) 12 else 13, if (equity) 15 else 45) else localTime(date, 16)
        return FuturesExchangeSession(date, localTime(previous.minus(1, DateTimeUnit.DAY), 17),
            close,
            listOf(CandleHistorySpan(localTime(previous, if (equity) 12 else 13, if (equity) 0 else 30), localTime(previous, 17))))
    }
    if (date == christmasEve) return if (product.exchange == "CME")
        FuturesExchangeSession(date, localTime(previous, 17), localTime(date, 12, 15)) else null
    return FuturesExchangeSession(date, localTime(previous, 17), localTime(date, 16))
}

/** Apply standard product hours across years and leave exceptional hours to dated evidence. */
private fun unverifiedHoliday(date: LocalDate): Boolean {
    if (date in unreviewedHolidayHours) return true
    val day = date.day
    val weekday = date.dayOfWeek
    val mon = weekday == DayOfWeek.MONDAY
    val tue = weekday == DayOfWeek.TUESDAY
    val fri = weekday == DayOfWeek.FRIDAY
    return when (date.month.ordinal + 1) {
        1 -> day == 1 || day == 2 && mon || mon && day in 15..21 || tue && day in 16..22
        2 -> mon && day in 15..21 || tue && day in 16..22
        3, 4 -> date in easter(date.year).minus(3, DateTimeUnit.DAY)..easter(date.year).minus(2, DateTimeUnit.DAY)
        5 -> mon && day >= 25 || tue && day >= 26
        6 -> day == 19 || day == 18 && fri || day == 20 && mon
        7 -> day == 4 || day == 3 && (fri || weekday == DayOfWeek.THURSDAY) || day == 5 && mon
        9 -> mon && day <= 7 || tue && day in 2..8
        11 -> weekday == DayOfWeek.THURSDAY && day in 22..28 || fri && day in 23..29
        12 -> day in 24..25 || day == 26 && mon || day == 31 && fri
        else -> false
    }
}

private fun easter(year: Int): LocalDate {
    val cycle = year % 19
    val century = year / 100
    val withinCentury = year % 100
    val moon = (19 * cycle + century - century / 4 - (century - (century + 8) / 25 + 1) / 3 + 15) % 30
    val sunday = (32 + 2 * (century % 4) + 2 * (withinCentury / 4) - moon - withinCentury % 4) % 7
    val correction = (cycle + 11 * moon + 22 * sunday) / 451
    val date = moon + sunday - 7 * correction + 114
    return LocalDate(year, date / 31, date % 31 + 1)
}

/** Materialize only a chart page or roll window. Orders still use the broker directory. */
internal fun scopedNativeSessions(product: FuturesProductId, reference: FuturesExchangeCalendar,
    first: LocalDate, last: LocalDate): FuturesExchangeCalendar {
    val reported = reference.sessions.filter { it.tradingDate in first..last }.associateBy { it.tradingDate }
    val sessions = mutableListOf<FuturesExchangeSession>()
    val unknown = linkedSetOf<LocalDate>()
    val closed = linkedSetOf<LocalDate>()
    var day = first
    while (day <= last) {
        val standard = reviewedGlobexSession(product, day)
        val observed = reported[day]
        val candidate = when {
            day in closedTradeDates || day in reference.confirmedClosedDates -> null
            day in combinedTradeDates.values || day == christmasEve -> standard ?: observed
            day in reference.unknownTradingDates -> observed
            else -> observed ?: standard
        }
        if (candidate == null) {
            if (weekend(day) || day in closedTradeDates || day in reference.confirmedClosedDates) closed += day else unknown += day
        } else {
            val conflict = sessions.lastOrNull()?.takeIf { it.closesAt > candidate.opensAt }
            if (conflict == null) sessions += candidate
            else if (observed != null && conflict.tradingDate !in reported) {
                sessions.removeAt(sessions.lastIndex)
                unknown += conflict.tradingDate
                sessions += candidate
            } else unknown += day
        }
        day = day.plus(1, DateTimeUnit.DAY)
    }
    val known = sessions.ifEmpty { reference.sessions }
    return FuturesExchangeCalendar(HISTORICAL_GLOBEX_REVISION, known, unknown - known.map { it.tradingDate }.toSet(), closed - known.map { it.tradingDate }.toSet())
}
