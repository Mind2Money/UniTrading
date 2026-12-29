package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Timeframe
import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.cmeElectronicSessionAt
import com.unitrading.broker.usesCmeElectronicSession
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal data class PineCalendarBar(val candle: Candle, val window: PineSecurityWindow)

private val chicago = TimeZone.of("America/Chicago")

/** Daily broker bars are labelled by UTC trading date; regular-session bars use Chicago session times. */
private fun dailyDate(bar: Candle, regular: Boolean): LocalDate =
    Instant.fromEpochMilliseconds(bar.timeMs).toLocalDateTime(if (regular) chicago else TimeZone.UTC).date

private fun firstMonday(year: Int): LocalDate {
    val first = LocalDate(year, 1, 1)
    return first.plus((7 - first.dayOfWeek.ordinal) % 7, DateTimeUnit.DAY)
}

internal data class PineCalendarBucket(val start: LocalDate, val end: LocalDate, val year: Int)

internal fun pineCalendarBucket(date: LocalDate, period: PineResolution): PineCalendarBucket = when (period.unit) {
    PineResolutionUnit.MONTH -> {
        val month = (date.month.ordinal / period.count) * period.count + 1
        val start = LocalDate(date.year, month, 1)
        val nextYear = LocalDate(date.year + 1, 1, 1)
        PineCalendarBucket(start, minOf(start.plus(period.count, DateTimeUnit.MONTH), nextYear), date.year)
    }
    PineResolutionUnit.WEEK -> {
        val year = if (date < firstMonday(date.year)) date.year - 1 else date.year
        val anchor = firstMonday(year)
        val nextYear = firstMonday(year + 1)
        val week = (date.toEpochDays() - anchor.toEpochDays()) / 7
        val start = anchor.plus((week / period.count) * period.count * 7, DateTimeUnit.DAY)
        PineCalendarBucket(start, minOf(start.plus(period.count * 7, DateTimeUnit.DAY), nextYear), year)
    }
    else -> error("Not a calendar bucket")
}

private fun expectedCalendarClose(end: LocalDate, cme: Boolean, regular: Boolean, schedule: PineCmeSchedule?): Long {
    var last = end.minus(1, DateTimeUnit.DAY)
    if (cme || regular) {
        while (last.dayOfWeek.ordinal >= 5 || last in schedule?.skippedDates.orEmpty()) last = last.minus(1, DateTimeUnit.DAY)
        schedule?.date(last)?.let { return it.daily.end }
        val close = if (regular) LocalTime(15, 15) else LocalTime(16, 0)
        return LocalDateTime(last, close).toInstant(chicago).toEpochMilliseconds()
    }
    return LocalDateTime(end, LocalTime(0, 0)).toInstant(TimeZone.UTC).toEpochMilliseconds()
}

/** Use the same holiday boundaries as request.security("1W") for a weekly chart.
 * UTC Monday is just the date label. CME often opens on the previous local evening. */
internal fun pineTradingWeekWindow(marker: Long, regular: Boolean, schedule: PineCmeSchedule?): PineSecurityWindow {
    val monday = utcPineTradingDate(marker)
    val end = monday.plus(7, DateTimeUnit.DAY)
    var first = monday
    while (first < end && (first.dayOfWeek.ordinal >= 5 || first in schedule?.skippedDates.orEmpty()))
        first = first.plus(1, DateTimeUnit.DAY)
    if (first >= end) return PineSecurityWindow(marker, marker + Timeframe.W1.millis)
    val open = schedule?.date(first)?.daily?.start ?: (if (regular) LocalDateTime(first, LocalTime(8, 30))
        else LocalDateTime(first.minus(1, DateTimeUnit.DAY), LocalTime(17, 0))).toInstant(chicago).toEpochMilliseconds()
    return PineSecurityWindow(open, expectedCalendarClose(end, true, regular, schedule))
}

/** Build calendar bars only from the caller's daily snapshots, including a safely developing replay day. */
internal fun pineAggregateCalendar(
    daily: List<Candle>, period: PineResolution, symbol: String, regular: Boolean, asOf: Long?, line: Int,
    cme: Boolean = usesCmeElectronicSession(symbol),
): List<PineCalendarBar> {
    require(period.aggregated)
    if (daily.isEmpty()) return emptyList()
    val schedule = pineCmeSchedule(symbol, regular).takeIf { cme }
    fun sessionAt(time: Long): CmeElectronicSession? = if (schedule == null) cmeElectronicSessionAt(time) else schedule.electronicSessionAt(time)
    data class Group(val bars: MutableList<Candle>, val end: LocalDate?, val year: Int)
    val groups = mutableListOf<Group>()
    val firstDate = dailyDate(daily.first(), regular)
    val firstYearIncomplete = period.unit == PineResolutionUnit.DAY && firstDate > LocalDate(firstDate.year, 1, 7)
    val initialBucket = if (period.unit == PineResolutionUnit.DAY) null else pineCalendarBucket(firstDate, period)
    var firstExpected = initialBucket?.start
    if (firstExpected != null && (cme || regular)) {
        while (firstExpected!!.dayOfWeek.ordinal >= 5 || firstExpected in schedule?.skippedDates.orEmpty())
            firstExpected = firstExpected!!.plus(1, DateTimeUnit.DAY)
    }
    val firstBucketIncomplete = firstExpected != null && firstDate > firstExpected
    var previousYear = Int.MIN_VALUE
    var dayIndex = 0
    var previousDate: LocalDate? = null
    var previousBucket: PineCalendarBucket? = null
    for (bar in daily) {
        val date = dailyDate(bar, regular)
        if (period.unit == PineResolutionUnit.DAY) {
            // Without the first trading days of a year the n-day phase is unknowable.
            if (firstYearIncomplete && date.year == firstDate.year) continue
            if (date.year != previousYear) { previousYear = date.year; dayIndex = 0 }
            if (previousDate?.year == date.year && date.toEpochDays() - previousDate!!.toEpochDays() > 7)
                throw PineException("日线历史存在较大缺口，无法确定多日周期分组", line)
            previousDate = date
            if (dayIndex % period.count == 0) groups.add(Group(mutableListOf(), null, date.year))
            groups.last().bars.add(bar)
            dayIndex++
        } else {
            val current = pineCalendarBucket(date, period)
            if (firstBucketIncomplete && current == initialBucket) continue
            if (current != previousBucket) { groups.add(Group(mutableListOf(), current.end, current.year)); previousBucket = current }
            groups.last().bars.add(bar)
        }
    }
    if (groups.isEmpty() && (firstYearIncomplete || firstBucketIncomplete))
        throw PineException("该周期缺少完整的起始日线，请先加载更早历史", line)
    return groups.mapIndexed { index, group ->
        val bars = group.bars
        val first = bars.first(); val last = bars.last()
        var volume: Long? = 0
        for (bar in bars) {
            val n = bar.volume
            volume = if (volume == null || n == null || n < 0 || n > Long.MAX_VALUE - volume) null else volume + n
        }
        val open = pineSecurityWindow(first, Timeframe.D1, regular, false, cme, schedule, ::sessionAt).start
        val lastClose = pineSecurityWindow(last, Timeframe.D1, regular, false, cme, schedule, ::sessionAt).end
        val end = when {
            index != groups.lastIndex -> lastClose
            period.unit == PineResolutionUnit.DAY && bars.size >= period.count -> lastClose
            period.unit == PineResolutionUnit.DAY && asOf != null &&
                Instant.fromEpochMilliseconds(asOf).toLocalDateTime(if (regular) chicago else TimeZone.UTC).year > group.year -> lastClose
            period.unit == PineResolutionUnit.DAY -> Long.MAX_VALUE
            else -> maxOf(lastClose, expectedCalendarClose(requireNotNull(group.end), cme, regular, schedule))
        }
        PineCalendarBar(Candle(first.timeMs, first.open, bars.maxOf { it.high }, bars.minOf { it.low }, last.close, volume),
            PineSecurityWindow(open, end))
    }
}
