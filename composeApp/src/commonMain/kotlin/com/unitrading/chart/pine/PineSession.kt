package com.unitrading.chart.pine

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal data class PineSession(val ranges: List<Pair<Int, Int>>, val days: String) {
    fun barTime(timeMs: Long, periodMs: Long, zone: TimeZone, close: Boolean): Double {
        val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone)
        val minute = local.hour * 60 + local.minute
        for ((start, end) in ranges) {
            val overnight = start >= end
            val fromPreviousDay = overnight && minute < end
            val startsToday = minute >= start && (overnight || minute < end)
            if (!fromPreviousDay && !startsToday) continue

            val startDate = local.date.plus(if (fromPreviousDay) -1 else 0, DateTimeUnit.DAY)
            val endDate = startDate.plus(if (overnight) 1 else 0, DateTimeUnit.DAY)
            // Pine labels an overnight session by the day on which it ends.
            val tradingDate = if (end == 0) startDate else endDate
            val sessionDay = '1' + (tradingDate.dayOfWeek.ordinal + 1) % 7
            if (sessionDay !in days) continue
            val startMs = LocalDateTime(startDate, LocalTime(start / 60, start % 60)).toInstant(zone).toEpochMilliseconds()
            val endMs = LocalDateTime(endDate, LocalTime(end / 60, end % 60)).toInstant(zone).toEpochMilliseconds()
            if (timeMs !in startMs until endMs) continue
            val barStart = startMs + (timeMs - startMs) / periodMs * periodMs
            return (if (close) minOf(barStart + periodMs, endMs) else barStart).toDouble()
        }
        return Double.NaN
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
