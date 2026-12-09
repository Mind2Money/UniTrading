package com.unitrading.chart.pine

import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toLocalDateTime
import kotlin.math.abs
import kotlin.time.Instant

internal const val MAX_PINE_FORMAT_ARGUMENTS = 128
private const val DEFAULT_TIME_FORMAT = "yyyy-MM-dd'T'HH:mm:ssZ"
private const val MAX_CACHED_PATTERNS = 32
private val months = listOf("January", "February", "March", "April", "May", "June",
    "July", "August", "September", "October", "November", "December")
private val weekdays = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
private val numericMask = Regex("('(?:[^']|'')*')?(,?[#0]+(?:,[#0]+)*)(?:\\.([#0]{1,10}))?(%)?('(?:[^']|'')*')?")

internal expect fun pineTimeZoneLabel(zoneId: String, millis: Long, offsetSeconds: Int, longName: Boolean): String

/** Parsed templates are local to the interpreter and can be reused on each bar. */
internal class PineTextFormats {
    private sealed interface Part {
        data class Literal(val text: String) : Part
        data class Argument(val index: Int, val kind: String, val pattern: String) : Part
        data class TimeField(val token: Char, val width: Int) : Part
    }

    private data class NumberFormat(
        val patternLength: Int, val prefix: String, val suffix: String, val percent: String,
        val wholeDigits: Int, val minDecimals: Int, val maxDecimals: Int, val groupSize: Int,
    )

    private val messages = mutableMapOf<String, List<Part>>()
    private val times = mutableMapOf<String, List<Part>>()
    private val numbers = mutableMapOf<String, NumberFormat>()

    fun format(args: PineArgs, charge: (Int) -> Unit): String {
        val format = args.text("formatString")
        charge(format.length)
        val parts = messages[format] ?: parse(format, args, time = false).also {
            if (messages.size < MAX_CACHED_PATTERNS) messages[format] = it
        }
        return buildString {
            for (part in parts) {
                val text = when (part) {
                    is Part.Literal -> part.text
                    is Part.Argument -> argument(part, args, charge)
                    is Part.TimeField -> error("Unexpected time field")
                }
                charge(text.length)
                val remaining = MAX_PINE_STRING - length
                if (remaining > 0) append(text, 0, minOf(text.length, remaining))
            }
        }
    }

    fun formatTime(args: PineArgs, zone: TimeZone, charge: (Int) -> Unit): String =
        formatTime(args.number("time"), args.text("format", DEFAULT_TIME_FORMAT), zone, args, charge)

    private fun argument(part: Part.Argument, args: PineArgs, charge: (Int) -> Unit): String {
        val name = "arg${part.index}"
        // A missing argument leaves its placeholder unexpanded.
        if (!args.has(name)) return "{${part.index}}"
        val value = args[name]
        return when (part.kind) {
            "date", "time" -> formatTime(pineNumber(value, args.line), datePattern(part), TimeZone.UTC, args, charge)
            "number" -> number(pineNumber(value, args.line), part.pattern, args, charge)
            else -> when {
                pineNa(value) -> "NaN"
                value is Double -> number(value, "", args, charge)
                value is String || value is Boolean -> value.toString()
                value is PineArray -> pineCollectionText(value.values, value.values.size, args, charge)
                value is PineEnumValue -> value.title
                value is PineColor -> "#" + value.argb.toUInt().rotateLeft(8).toString(16).padStart(8, '0').uppercase()
                else -> args.error("str.format 暂只支持数值、布尔值、文字、枚举和颜色")
            }
        }
    }

    private fun datePattern(part: Part.Argument): String = if (part.kind == "date") when (part.pattern) {
        "short" -> "M/d/yy"
        "", "medium" -> "MMM d, yyyy"
        "long" -> "MMMM d, yyyy"
        "full" -> "EEEE, MMMM d, yyyy"
        else -> part.pattern
    } else when (part.pattern) {
        "short" -> "h:mm a"
        "", "medium" -> "h:mm:ss a"
        "long" -> "h:mm:ss a z"
        "full" -> "h:mm:ss a zzzz"
        else -> part.pattern
    }

    private fun number(value: Double, pattern: String, args: PineArgs, charge: (Int) -> Unit): String {
        if (!value.isFinite()) return value.toString()
        val format = numbers[pattern] ?: parseNumber(pattern, args).also {
            if (numbers.size < MAX_CACHED_PATTERNS) numbers[pattern] = it
        }
        charge(format.patternLength)
        val source = if (format.percent.isNotEmpty()) value * 100.0 else value
        val text = formatDecimal(source, format.minDecimals, format.maxDecimals, format.wholeDigits)
        val grouped = if (format.groupSize > 0 && 'E' !in text) groupThousands(text, format.groupSize) else text
        if (format.prefix.isEmpty() && format.suffix.isEmpty()) return grouped + format.percent
        return buildString {
            if (grouped.startsWith('-')) append('-')
            append(format.prefix)
            append(grouped.removePrefix("-"))
            append(format.percent)
            append(format.suffix)
        }
    }

    private fun parseNumber(pattern: String, args: PineArgs): NumberFormat {
        val mask = when (pattern) {
            "" -> "#,###.###"
            "integer" -> "#,###"
            "currency" -> "'$'#,###.00"
            "percent" -> "#,###%"
            else -> pattern
        }
        val parsed = mask.takeIf { it.length <= 64 }?.let(numericMask::matchEntire)
            ?: args.error("str.format 的数字格式无效：$pattern")
        val (prefix, whole, fraction, percentSign, suffix) = parsed.destructured
        fun unquote(text: String) = text.removeSurrounding("'").replace("''", "'")
        return NumberFormat(mask.length, unquote(prefix), unquote(suffix), percentSign, whole.count { it == '0' },
            fraction.lastIndexOf('0') + 1, fraction.length, whole.substringAfterLast(',', "").length)
    }

    private fun groupThousands(text: String, groupSize: Int): String = buildString {
        val wholeEnd = text.indexOf('.').takeIf { it >= 0 } ?: text.length
        val start = if (text.startsWith('-')) 1 else 0
        append(text, 0, start)
        for (i in start until wholeEnd) {
            if (i > start && (wholeEnd - i) % groupSize == 0) append(',')
            append(text[i])
        }
        append(text, wholeEnd, text.length)
    }

    private fun formatTime(value: Double, pattern: String, zone: TimeZone, args: PineArgs, charge: (Int) -> Unit): String {
        // Pine formats a missing timestamp as the start of the Unix epoch in the selected zone.
        val timestamp = if (value.isNaN()) 0L else value.takeIf { it in -62_135_596_800_000.0..253_402_300_799_999.0 }
            ?.toLong() ?: args.error("格式化时间戳超出可用范围")
        charge(pattern.length)
        val parts = times[pattern] ?: parse(pattern, args, time = true).also {
            if (times.size < MAX_CACHED_PATTERNS) times[pattern] = it
        }
        val instant = Instant.fromEpochMilliseconds(timestamp)
        val date = instant.toLocalDateTime(zone)
        val offset by lazy(LazyThreadSafetyMode.NONE) { zone.offsetAt(instant).totalSeconds }
        return buildString {
            for (part in parts) {
                val text = when (part) {
                    is Part.Literal -> part.text
                    is Part.Argument -> error("Unexpected format argument")
                    is Part.TimeField -> {
                        val width = part.width
                        val token = part.token
                        fun digits(n: Int) = n.toString().padStart(width, '0')
                        when (token) {
                            'y' -> if (width == 2) digits(date.year % 100) else digits(date.year)
                            'M' -> when {
                                width >= 4 -> months[date.month.ordinal]
                                width == 3 -> months[date.month.ordinal].take(3)
                                else -> digits(date.month.ordinal + 1)
                            }
                            'd' -> digits(date.day)
                            'D' -> digits((date.date.toEpochDays() - LocalDate(date.year, 1, 1).toEpochDays()).toInt() + 1)
                            'E' -> weekdays[date.dayOfWeek.ordinal].let { if (width >= 4) it else it.take(3) }
                            'w' -> digits(pineIsoWeek(date))
                            'W' -> digits((date.day - 1) / 7 + 1)
                            'a' -> if (date.hour < 12) "AM" else "PM"
                            'h' -> digits(date.hour % 12)
                            'H' -> digits(date.hour)
                            'm' -> digits(date.minute)
                            's' -> digits(date.second)
                            'S' -> digits(date.nanosecond / 1_000_000)
                            'Z' -> formatOffset(offset)
                            'z' -> pineTimeZoneLabel(zone.id, timestamp, offset, longName = width >= 4)
                            else -> error("Unexpected time field")
                        }
                    }
                }
                val remaining = MAX_PINE_STRING - length
                if (remaining == 0) break
                append(text, 0, minOf(text.length, remaining))
            }
        }.also { charge(it.length) }
    }

    private fun formatOffset(seconds: Int): String {
        val minutes = abs(seconds) / 60
        val sign = if (seconds < 0) '-' else '+'
        return "$sign${(minutes / 60).toString().padStart(2, '0')}${(minutes % 60).toString().padStart(2, '0')}"
    }

    private fun parse(pattern: String, args: PineArgs, time: Boolean): List<Part> = buildList {
        val literal = StringBuilder()
        fun flushText() {
            if (literal.isEmpty()) return
            add(Part.Literal(literal.toString()))
            literal.clear()
        }
        var quoted = false
        var index = 0
        while (index < pattern.length) {
            val char = pattern[index++]
            when {
                char == '\'' -> {
                    if (pattern.getOrNull(index) == '\'') {
                        literal.append(char)
                        index++
                    } else quoted = !quoted
                }
                quoted -> literal.append(char)
                time && (char in 'a'..'z' || char in 'A'..'Z') -> {
                    if (char !in "yMdDEwWahHmsSZz") args.error("不支持的时间格式符 $char")
                    flushText()
                    val start = index - 1
                    while (pattern.getOrNull(index) == char) index++
                    add(Part.TimeField(char, index - start))
                }
                !time && char == '{' -> {
                    flushText()
                    val end = argumentEnd(pattern, index, args)
                    val fields = pattern.substring(index, end).split(',', limit = 3)
                    val arg = fields[0].trim().toIntOrNull()?.takeIf { it in 0 until MAX_PINE_FORMAT_ARGUMENTS }
                        ?: args.error("str.format 的参数索引无效")
                    val kind = fields.getOrElse(1) { "" }.trim()
                    if (kind !in setOf("", "number", "date", "time")) args.error("str.format 不支持格式 $kind")
                    add(Part.Argument(arg, kind, fields.getOrElse(2) { "" }.trim()))
                    index = end + 1
                }
                !time && char == '}' -> args.error("str.format 的花括号未配对")
                else -> literal.append(char)
            }
        }
        if (quoted && time) args.error("时间格式中的引号未配对")
        flushText()
    }

    private fun argumentEnd(pattern: String, start: Int, args: PineArgs): Int {
        var quoted = false
        for (index in start until pattern.length) {
            when (pattern[index]) {
                '\'' -> quoted = !quoted
                '}' -> if (!quoted) return index
                '{' -> if (!quoted) args.error("str.format 的占位符不能嵌套")
            }
        }
        args.error("str.format 的花括号未配对")
    }
}
