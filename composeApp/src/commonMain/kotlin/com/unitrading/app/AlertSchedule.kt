package com.unitrading.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.time.Instant

internal const val OUTSIDE_SCHEDULE = "非监控时段"
internal val alertWeekdays = (1..5).toSet()
internal val alertEveryDay = (1..7).toSet()

internal data class AlertWindow(val start: Long, val end: Long) {
    operator fun contains(time: Long) = time >= start && time < end
}

/** ISO weekdays refer to the local date on which the interval opens. End is exclusive. */
@Serializable
internal data class AlertSchedule(
    val zone: ChartTimeZone = ChartTimeZone.NEW_YORK,
    val days: Set<Int> = alertWeekdays,
    val startMinute: Int = 9 * 60 + 30,
    val endMinute: Int = 16 * 60,
) {
    fun validation(): String? = when {
        days.isEmpty() || !alertEveryDay.containsAll(days) -> "请至少选择一个监控日"
        startMinute !in 0..1439 || endMinute !in 0..1440 -> "请输入有效时间，如 09:30"
        startMinute == endMinute -> "开始和结束时间不能相同，全天请用 00:00 至 24:00"
        else -> null
    }

    val overnight get() = endMinute < startMinute
    private val fullDay get() = startMinute == 0 && endMinute == 1440
    private val region by lazy { TimeZone.of(zone.zoneId) }

    // Reuse UTC boundaries across ticks. Immutable copies get a fresh cache. Never persist it.
    @Transient private val cached = MutableStateFlow<Pair<Long, AlertWindow>?>(null)

    fun currentOrNext(now: Long): AlertWindow {
        cached.value?.let { (from, window) -> if (now >= from && now < window.end) return window }
        val window = resolve(now)
        cached.value = now to window
        return window
    }

    private fun resolve(now: Long): AlertWindow {
        require(validation() == null)
        if (fullDay && days == alertEveryDay) return AlertWindow(Long.MIN_VALUE, Long.MAX_VALUE)
        val today = Instant.fromEpochMilliseconds(now).toLocalDateTime(region).date
        fun LocalDate.selected() = dayOfWeek.ordinal + 1 in days
        // Yesterday may still be open. A window wholly inside a skipped hour can miss a week.
        for (offset in (if (overnight) -1 else 0)..14) {
            val date = today.plus(offset, DateTimeUnit.DAY)
            if (!date.selected()) continue
            var first = date
            var last = date
            if (fullDay) {
                // Adjacent all-day sessions share a baseline through midnight.
                while (first.plus(-1, DateTimeUnit.DAY).selected()) first = first.plus(-1, DateTimeUnit.DAY)
                while (last.plus(1, DateTimeUnit.DAY).selected()) last = last.plus(1, DateTimeUnit.DAY)
            }
            val start = boundary(first, startMinute)
            val end = boundary(if (overnight) last.plus(1, DateTimeUnit.DAY) else last, endMinute)
            if (end > now && end > start) return AlertWindow(start, end)
        }
        error("No valid alert window")
    }

    // Pin a repeated fall-back boundary to its first occurrence. A skipped spring boundary
    // advances to the first valid minute, so 02:15–02:45 never becomes a 03:15 alert.
    private fun boundary(date: LocalDate, minute: Int): Long {
        for (value in minute until 1440) {
            val local = date.atTime(value / 60, value % 60)
            val instant = local.toInstant(region)
            if (instant.toLocalDateTime(region) == local) return instant.toEpochMilliseconds()
        }
        return date.plus(1, DateTimeUnit.DAY).atTime(0, 0).toInstant(region).toEpochMilliseconds()
    }
}

internal fun clockText(minutes: Int): String =
    (minutes / 60).toString().padStart(2, '0') + ":" + (minutes % 60).toString().padStart(2, '0')

internal fun alertMinute(input: String): Int? {
    val value = input.trim().replace('：', ':')
    val digits = if (value.length in 4..5 && value[value.length - 3] == ':') value.removeRange(value.length - 3, value.length - 2) else value
    if (digits.length !in 3..4 || digits.any { it !in '0'..'9' }) return null
    val hour = digits.dropLast(2).toInt()
    val minute = digits.takeLast(2).toInt()
    if (minute > 59 || hour > 24 || hour == 24 && minute != 0) return null
    return hour * 60 + minute
}
