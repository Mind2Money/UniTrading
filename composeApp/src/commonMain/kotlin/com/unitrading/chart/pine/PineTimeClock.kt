package com.unitrading.chart.pine

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.Timeframe
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.regularBucketEnd
import com.unitrading.broker.regularChartBucket
import com.unitrading.chart.regularChartSession
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Time calls need the exchange schedule even when higher-timeframe candles have not been loaded. */
internal class PineTimeClock(
    private val symbol: String,
    private val regular: Boolean,
    private val electronic: Boolean,
    private val electronicSessionAt: (Long) -> CmeElectronicSession?,
    private val charge: (Int) -> Unit,
) {
    private val weekdaysOnly = regular || electronic
    private val schedule = pineCmeSchedule(symbol, regular).takeIf { weekdaysOnly }
    private val zone = schedule?.zone ?: if (weekdaysOnly) TimeZone.of("America/Chicago") else TimeZone.UTC
    private data class CalendarWindow(val bucket: PineCalendarBucket, val window: PineSecurityWindow)
    private val recentCalendarWindows = mutableMapOf<PineResolution, CalendarWindow>()

    /** Positive [shift] moves forward through the requested period. */
    fun window(time: Long, period: PineResolution, shift: Int): PineSecurityWindow? {
        if (!period.isIntraday) {
            val known = recentCalendarWindows[period]?.takeIf { time in it.window.start until it.window.end }
            val current = known ?: calendarWindow(calendarBucket(tradingDate(time) ?: return null, period)).also {
                if (recentCalendarWindows.size < 32 || period in recentCalendarWindows) recentCalendarWindows[period] = it
            }
            return if (shift == 0) current.window else calendarWindow(shiftBucket(current.bucket, period, shift)).window
        }
        val frame = period.nominalFrame
        if (!weekdaysOnly) {
            val start = time - time.mod(frame.millis) + shift * frame.millis
            return PineSecurityWindow(start, start + frame.millis)
        }
        val session = exchangeSession(time) ?: return null
        return pineShiftSessionBar(session, time, frame.millis, shift) { interval, direction ->
            charge(1)
            schedule?.affectedAt(interval.start)?.adjacentSession(interval, direction) ?: run {
                val date = schedule?.tradeDateAt(interval.start) ?: localDate(interval.end - 1)
                val next = shiftTradingDate(date, direction)
                schedule?.date(next)?.firstOrLastSession(direction) ?: dailySession(next)
            }
        }
    }

    private fun localDate(time: Long) = Instant.fromEpochMilliseconds(time).toLocalDateTime(zone).date
    private fun moment(date: LocalDate, hour: Int) =
        LocalDateTime(date, LocalTime(hour, 0)).toInstant(zone).toEpochMilliseconds()

    private fun tradingDate(time: Long): LocalDate? {
        schedule?.affectedAt(time)?.let { return it.tradeDate.takeIf { _ -> it.sessionAt(time) != null } }
        return when {
            regular -> localDate(time).takeIf { it.dayOfWeek.ordinal < 5 && regularChartSession(symbol, time) != null }
            electronic -> electronicSessionAt(time)?.let { localDate(it.closeMs) }
            else -> localDate(time)
        }
    }

    private fun exchangeSession(time: Long): PineSecurityWindow? {
        schedule?.affectedAt(time)?.let { override ->
            return override.sessionAt(time)?.let { PineSecurityWindow(it.openMs, it.closeMs) }
        }
        return if (regular) {
            if (localDate(time).dayOfWeek.ordinal >= 5) null
            else regularChartSession(symbol, time)?.let { PineSecurityWindow(it.openMs, it.closeMs) }
        } else electronicSessionAt(time)?.let { PineSecurityWindow(it.openMs, it.closeMs) }
    }

    private fun dailySession(date: LocalDate): PineSecurityWindow = schedule?.date(date)?.daily ?: when {
        regular -> {
            val start = checkNotNull(regularChartBucket(symbol, Timeframe.D1, moment(date, 12)))
            PineSecurityWindow(start, regularBucketEnd(start, Timeframe.D1))
        }
        electronic -> checkNotNull(cmeElectronicSessionAt(moment(date, 12))).let { PineSecurityWindow(it.openMs, it.closeMs) }
        else -> PineSecurityWindow(moment(date, 0), moment(date.plus(1, DateTimeUnit.DAY), 0))
    }

    private fun firstTradingDate(date: LocalDate): LocalDate {
        var next = date
        val skipped = schedule?.skippedDates.orEmpty()
        while (weekdaysOnly && next.dayOfWeek.ordinal >= 5 || next in skipped) next = next.plus(1, DateTimeUnit.DAY)
        return next
    }

    /** [date] is already a trading date. Each full trading week skips two dates for exchange sessions. */
    private fun shiftTradingDate(date: LocalDate, shift: Int): LocalDate {
        fun shiftWeekdays(count: Int): LocalDate {
            val days = if (weekdaysOnly) count + 2 * (date.dayOfWeek.ordinal + count).floorDiv(5) else count
            return date.plus(days, DateTimeUnit.DAY)
        }
        var next = shiftWeekdays(shift)
        val skipped = schedule?.skippedDates.orEmpty()
        while (shift != 0 && skipped.isNotEmpty()) {
            val missed = if (shift > 0) skipped.count { date < it && it <= next }
                else -skipped.count { next <= it && it < date }
            val adjusted = shiftWeekdays(shift + missed)
            if (adjusted == next) break
            next = adjusted
        }
        return next
    }

    private fun calendarBucket(date: LocalDate, period: PineResolution): PineCalendarBucket {
        if (period.unit != PineResolutionUnit.DAY) return pineCalendarBucket(date, period)
        val yearStart = firstTradingDate(LocalDate(date.year, 1, 1))
        val days = (date.toEpochDays() - yearStart.toEpochDays()).toInt()
        val weekdays = if (weekdaysOnly) days - 2 * ((days + yearStart.dayOfWeek.ordinal) / 7) else days
        val tradingDays = weekdays - schedule?.skippedDates.orEmpty().count { it >= yearStart && it < date }
        val start = shiftTradingDate(yearStart, (tradingDays / period.count) * period.count)
        val end = minOf(shiftTradingDate(start, period.count), LocalDate(date.year + 1, 1, 1))
        return PineCalendarBucket(start, end, date.year)
    }

    private fun calendarWindow(bucket: PineCalendarBucket): CalendarWindow {
        val first = firstTradingDate(bucket.start)
        val last = shiftTradingDate(firstTradingDate(bucket.end), -1)
        val open = dailySession(first)
        val end = if (first == last) open.end else dailySession(last).end
        return CalendarWindow(bucket, PineSecurityWindow(open.start, end))
    }

    private fun shiftBucket(bucket: PineCalendarBucket, period: PineResolution, shift: Int): PineCalendarBucket {
        if (period.unit == PineResolutionUnit.DAY && period.count == 1)
            return calendarBucket(shiftTradingDate(bucket.start, shift), period)
        if (period.unit == PineResolutionUnit.WEEK && period.count == 1)
            return pineCalendarBucket(bucket.start.plus(shift * 7, DateTimeUnit.DAY), period)
        if (period.unit == PineResolutionUnit.MONTH) {
            val periodsPerYear = (12 + period.count - 1) / period.count
            val ordinal = bucket.year * periodsPerYear + bucket.start.month.ordinal / period.count + shift
            val date = LocalDate(ordinal.floorDiv(periodsPerYear), ordinal.mod(periodsPerYear) * period.count + 1, 1)
            return pineCalendarBucket(date, period)
        }
        var target = bucket
        repeat(kotlin.math.abs(shift)) {
            charge(1)
            val date = if (shift > 0) firstTradingDate(target.end) else shiftTradingDate(firstTradingDate(target.start), -1)
            target = calendarBucket(date, period)
        }
        return target
    }
}

/** Skip whole sessions when crossing a gap and keep the final bar clipped to the session close. */
internal inline fun pineShiftSessionBar(
    session: PineSecurityWindow, time: Long, periodMs: Long, shift: Int,
    adjacentSession: (PineSecurityWindow, Int) -> PineSecurityWindow?,
): PineSecurityWindow? {
    val direction = if (shift < 0) -1 else 1
    var range = session
    var index = (time - range.start) / periodMs + shift
    while (true) {
        val count = (range.end - range.start - 1) / periodMs + 1
        if (index in 0 until count) {
            val start = range.start + index * periodMs
            return PineSecurityWindow(start, minOf(start + periodMs, range.end))
        }
        if (direction > 0) index -= count
        range = adjacentSession(range, direction) ?: return null
        if (direction < 0) index += (range.end - range.start - 1) / periodMs + 1
    }
}
