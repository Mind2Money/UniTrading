package com.unitrading.chart.pine

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal data class PineSession(val ranges: List<Pair<Int, Int>>, val days: String) {
    fun barWindow(timeMs: Long, periodMs: Long, zone: TimeZone, shift: Int, charge: (Int) -> Unit): PineSecurityWindow? {
        val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone)
        val minute = local.hour * 60 + local.minute
        for ((start, end) in ranges) {
            val overnight = start >= end
            val fromPreviousDay = overnight && minute < end
            val startsToday = minute >= start && (overnight || minute < end)
            if (!fromPreviousDay && !startsToday) continue

            val startDate = local.date.plus(if (fromPreviousDay) -1 else 0, DateTimeUnit.DAY)
            val interval = window(startDate, start, end, zone) ?: continue
            if (timeMs !in interval.start until interval.end) continue
            return pineShiftSessionBar(interval, timeMs, periodMs, shift) { previous, direction ->
                adjacentSession(previous, direction, zone, charge)
            }
        }
        return null
    }

    private fun window(date: LocalDate, start: Int, end: Int, zone: TimeZone): PineSecurityWindow? {
        val endDate = if (start >= end) date.plus(1, DateTimeUnit.DAY) else date
        // Pine labels an overnight session by the day on which it ends.
        val tradingDate = if (end == 0) date else endDate
        val sessionDay = '1' + (tradingDate.dayOfWeek.ordinal + 1) % 7
        if (sessionDay !in days) return null
        val startMs = LocalDateTime(date, LocalTime(start / 60, start % 60)).toInstant(zone).toEpochMilliseconds()
        val endMs = LocalDateTime(endDate, LocalTime(end / 60, end % 60)).toInstant(zone).toEpochMilliseconds()
        return if (endMs > startMs) PineSecurityWindow(startMs, endMs) else null
    }

    private fun adjacentSession(interval: PineSecurityWindow, direction: Int, zone: TimeZone, charge: (Int) -> Unit): PineSecurityWindow? {
        val date = Instant.fromEpochMilliseconds(interval.start).toLocalDateTime(zone).date
        for (day in 0..7) {
            val openingDate = date.plus(day * direction, DateTimeUnit.DAY)
            var nearest: PineSecurityWindow? = null
            for ((start, end) in ranges) {
                charge(1)
                val candidate = window(openingDate, start, end, zone) ?: continue
                if (direction > 0) {
                    if (candidate.start >= interval.end && (nearest == null || candidate.start < nearest.start)) nearest = candidate
                } else if (candidate.end <= interval.start && (nearest == null || candidate.end > nearest.end)) nearest = candidate
            }
            if (nearest != null) return nearest
        }
        return null
    }
}

private val sessionFormat = Regex("""(?:24x7|\d{4}-\d{4}(?:,\d{4}-\d{4})*)(?::[1-7]+)?""")

internal fun parsePineSession(text: String): PineSession? {
    if (text.length > MAX_PINE_TEXT || !sessionFormat.matches(text)) return null
    val days = text.substringAfter(':', "1234567")
    val times = text.substringBefore(':')
    if (times == "24x7") return PineSession(listOf(0 to 0), days)
    fun minute(hhmm: String): Int? {
        val hour = hhmm.take(2).toInt()
        val minute = hhmm.takeLast(2).toInt()
        return if (hour in 0..23 && minute in 0..59) hour * 60 + minute else null
    }
    return PineSession(times.split(',').map { range ->
        val start = minute(range.substringBefore('-')) ?: return null
        val end = minute(range.substringAfter('-')) ?: return null
        start to end
    }, days)
}
