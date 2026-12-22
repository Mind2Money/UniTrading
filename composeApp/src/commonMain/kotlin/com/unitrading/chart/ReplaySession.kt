package com.unitrading.chart

import com.unitrading.broker.CmeElectronicSession
import com.unitrading.broker.RegularChartDay
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant

/** Fixed at setup. Changing the displayed clock must never move the replay window. */
data class ReplaySession(val start: Int, val end: Int, val zone: TimeZone) {
    init { require(start in 0..1439 && end in 0..1439 && start != end) }

    private val open = LocalTime(start / 60, start % 60)
    private val close = LocalTime(end / 60, end % 60)

    internal fun dayAt(time: Long) = RegularChartDay(time, zone, open) { date ->
        val closingDate = if (start < end) date else date.plus(1, DateTimeUnit.DAY)
        val from = LocalDateTime(date, open).toInstant(zone).toEpochMilliseconds()
        val until = LocalDateTime(closingDate, close).toInstant(zone).toEpochMilliseconds()
        listOf(CmeElectronicSession(from, until))
    }

    internal fun contains(time: Long) = dayAt(time).sessionAt(time) != null
}
