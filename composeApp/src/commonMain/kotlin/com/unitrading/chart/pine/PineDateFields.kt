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
private val pineWrittenDate = Regex("""(?i)^(\d{1,2})\s+([a-z]{3})\s+(\d{4})(?:\s+(\d{1,2}):(\d\d)(?::(\d\d))?)?(?:\s+(.+))?$""")
private val pineIsoDateTime = Regex("""^(\d{4}-\d{2}-\d{2})[ T](\d{1,2}):(\d\d)(?::(\d\d))?(?:\s*(.+))?$""")
private val pineOffsetSuffix = Regex("""^([+-]\d\d)(\d\d)$""")
private val pineShortMonths = "jan feb mar apr may jun jul aug sep oct nov dec".split(' ')

internal fun pineTimestampText(text: String): Long? {
    val source = text.trim()
    return runCatching { Instant.parse(source).toEpochMilliseconds() }.getOrNull()
        ?: runCatching { LocalDate.parse(source).atMidnight().toInstant(TimeZone.UTC).toEpochMilliseconds() }.getOrNull()
        ?: runCatching {
            val written = pineWrittenDate.matchEntire(source)
            val iso = if (written == null) pineIsoDateTime.matchEntire(source) ?: return null else null
            val date = if (written == null) LocalDate.parse(iso!!.groupValues[1]) else {
                val month = pineShortMonths.indexOf(written.groupValues[2].lowercase()) + 1
                LocalDate(written.groupValues[3].toInt(), month, written.groupValues[1].toInt())
            }
            val time = (written?.groupValues?.drop(4) ?: iso!!.groupValues.drop(2))
            val zone = time[3].ifEmpty { "UTC" }.replace(pineOffsetSuffix, "$1:$2")
            LocalDateTime(date.year, date.month, date.day, time[0].toIntOrNull() ?: 0, time[1].toIntOrNull() ?: 0, time[2].toIntOrNull() ?: 0)
                .toInstant(pineTimeZone(zone, TimeZone.UTC, PineArgs())).toEpochMilliseconds()
        }.getOrNull()
}

internal fun pineTimestamp(args: PineArgs, defaultZone: TimeZone): Double {
    val prefix = args["component0"] as? String
    if (args.has("dateString") || prefix != null && !args.has("component1")) {
        val text = args.text("dateString", prefix.orEmpty())
        return pineTimestampText(text)?.toDouble() ?: args.error("timestamp 的日期字符串无效")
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
