package com.unitrading.chart.pine

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal val pineDateFields = setOf("year", "month", "weekofyear", "dayofmonth", "dayofweek", "hour", "minute", "second")
internal val pineWeekdays = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
private val pineUtcOffset = Regex("^(UTC|GMT)([+-]?)(\\d)(?=:|$)")

internal fun pineTimeZone(name: String, default: TimeZone, args: PineArgs): TimeZone {
    if (name.isBlank()) return default
    val normalized = name.replace(pineUtcOffset) { match ->
        val (prefix, sign, hour) = match.destructured
        "$prefix${sign.ifEmpty { "+" }}0$hour"
    }
    return runCatching { TimeZone.of(normalized) }.getOrElse { args.error("无效的交易时区：$name") }
}

internal fun pineDateField(name: String, time: Long, zone: TimeZone): Double {
    val date = Instant.fromEpochMilliseconds(time).toLocalDateTime(zone)
    return when (name) {
        "year" -> date.year
        "month" -> date.month.ordinal + 1
        "weekofyear" -> pineIsoWeek(date)
        "dayofmonth" -> date.day
        "dayofweek" -> date.dayOfWeek.ordinal.let { (it + 1) % 7 + 1 }
        "hour" -> date.hour
        "minute" -> date.minute
        "second" -> date.second
        else -> error("Unknown calendar field $name")
    }.toDouble()
}

internal fun pineIsoWeek(date: LocalDateTime): Int {
    val thursday = date.date.plus(3 - date.dayOfWeek.ordinal, DateTimeUnit.DAY)
    return (thursday.toEpochDays() - LocalDate(thursday.year, 1, 1).toEpochDays()).toInt() / 7 + 1
}

internal val pineTimestampFields = listOf("year", "month", "day", "hour", "minute", "second")

internal fun pineTimestamp(args: PineArgs, defaultZone: TimeZone): Double {
    val prefix = args["component0"] as? String
    if (args.has("dateString") || prefix != null && !args.has("component1")) {
        val text = args.text("dateString", prefix.orEmpty())
        return runCatching { Instant.parse(text).toEpochMilliseconds() }.getOrElse {
            runCatching { LocalDate.parse(text).atMidnight().toInstant(TimeZone.UTC).toEpochMilliseconds() }
                .getOrElse { args.error("timestamp 的日期字符串须使用 ISO 格式") }
        }.toDouble()
    }
    val zone = pineTimeZone(args.text("timezone", prefix.orEmpty()), defaultZone, args)
    val components = pineTimestampFields.mapIndexed { index, field ->
        val position = "component${index + if (prefix == null) 0 else 1}"
        val argument = if (args.has(position)) position else field
        if (index < 3 && !args.has(argument)) args.error("timestamp 缺少参数 $field")
        val value = args.number(argument, 0.0)
        if (!value.isFinite()) return Double.NaN
        args.integer(argument, 0, -100_000, 100_000)
    }
    val (year, month, day, hour, minute) = components
    val second = components.last()
    return runCatching {
        val seconds = hour * 3600 + minute * 60 + second
        val local = ((seconds % 86_400) + 86_400) % 86_400
        val date = LocalDate(year, 1, 1).plus(month - 1, DateTimeUnit.MONTH)
            .plus(day - 1 + (seconds - local) / 86_400, DateTimeUnit.DAY)
        LocalDateTime(date.year, date.month, date.day, local / 3600, local / 60 % 60, local % 60)
            .toInstant(zone).toEpochMilliseconds().toDouble()
    }.getOrElse { args.error("timestamp 日期或时间超出范围") }
}

private fun LocalDate.atMidnight() = LocalDateTime(year, month, day, 0, 0)
