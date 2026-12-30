package com.unitrading.chart.pine

import com.unitrading.broker.Timeframe

/** Pine's calendar periods are not fixed numbers of seconds. */
internal enum class PineResolutionUnit { SECOND, MINUTE, DAY, WEEK, MONTH }

internal data class PineResolution(val unit: PineResolutionUnit, val count: Int) {
    val period: String get() = "$count" + when (unit) {
        PineResolutionUnit.SECOND -> "S"
        PineResolutionUnit.MINUTE -> ""
        PineResolutionUnit.DAY -> "D"
        PineResolutionUnit.WEEK -> "W"
        PineResolutionUnit.MONTH -> "M"
    }
    val aggregated: Boolean get() = unit == PineResolutionUnit.WEEK || unit == PineResolutionUnit.MONTH ||
        unit == PineResolutionUnit.DAY && count > 1
    /** Nominal duration is used only to order resolutions and supply the existing indicator runtime. */
    val nominalFrame: Timeframe get() = when (unit) {
        PineResolutionUnit.SECOND -> Timeframe.ofSeconds(count)
        PineResolutionUnit.MINUTE -> Timeframe.ofMinutes(count)
        PineResolutionUnit.DAY -> requireNotNull(Timeframe.of(count, Timeframe.DAY))
        PineResolutionUnit.WEEK -> requireNotNull(Timeframe.of(count * 7, Timeframe.DAY))
        PineResolutionUnit.MONTH -> requireNotNull(Timeframe.of(count * 30, Timeframe.DAY))
    }
    /** Daily bars are the common source for calendar aggregation on both brokers and in replay. */
    val sourceFrame: Timeframe get() = if (aggregated) Timeframe.D1 else nominalFrame
    val secondsForPine: Int get() = if (unit == PineResolutionUnit.MONTH) count * 2_629_800 else nominalFrame.seconds
    val isIntraday get() = unit == PineResolutionUnit.SECOND || unit == PineResolutionUnit.MINUTE

    companion object {
        fun fromChart(frame: Timeframe): PineResolution = when {
            frame == Timeframe.W1 -> PineResolution(PineResolutionUnit.WEEK, 1)
            frame.isDaily -> PineResolution(PineResolutionUnit.DAY, frame.seconds / Timeframe.DAY)
            frame.isSeconds -> PineResolution(PineResolutionUnit.SECOND, frame.seconds)
            else -> PineResolution(PineResolutionUnit.MINUTE, frame.seconds / Timeframe.MINUTE)
        }
    }
}

private val secondsFrames = sequence {
    for (seconds in listOf(1, 5, 10, 15, 30, 45)) yield(PineResolution(PineResolutionUnit.SECOND, seconds))
    for (minutes in 1 until 1440) yield(PineResolution(PineResolutionUnit.MINUTE, minutes))
    for (days in 1..365) yield(PineResolution(PineResolutionUnit.DAY, days))
    for (weeks in 1..52) yield(PineResolution(PineResolutionUnit.WEEK, weeks))
    for (months in 1..12) yield(PineResolution(PineResolutionUnit.MONTH, months))
}.sortedWith(compareBy<PineResolution> { it.secondsForPine }.thenBy { it.unit.ordinal }).toList()

internal fun pineFrameFromSeconds(seconds: Int): String {
    var low = 0
    var high = secondsFrames.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (secondsFrames[mid].secondsForPine < seconds) low = mid + 1 else high = mid
    }
    if (secondsFrames.getOrNull(low)?.secondsForPine == seconds) {
        while (secondsFrames.getOrNull(low + 1)?.secondsForPine == seconds) low++
    }
    return secondsFrames.getOrElse(low) { PineResolution(PineResolutionUnit.MONTH, 12) }.period
}

private val pineResolutionSyntax = Regex("^(\\d+)?([SDWM]?)$")
private val pineSecondsMultipliers = setOf(1, 5, 10, 15, 30, 45)

internal fun pineParseResolution(value: String): PineResolution? {
    val text = value.trim()
    if (text.isEmpty()) return null
    val match = pineResolutionSyntax.matchEntire(text) ?: return null
    val suffix = match.groupValues[2]
    val digits = match.groupValues[1]
    val count = if (digits.isEmpty()) 1 else digits.toIntOrNull() ?: return null
    if (count <= 0 || suffix.isEmpty() && digits.isEmpty()) return null
    val unit = when (suffix) {
        "S" -> PineResolutionUnit.SECOND.takeIf { count in pineSecondsMultipliers }
        "" -> PineResolutionUnit.MINUTE.takeIf { count <= 1440 }
        "D" -> PineResolutionUnit.DAY.takeIf { count <= 365 }
        "W" -> PineResolutionUnit.WEEK.takeIf { count <= 52 }
        "M" -> PineResolutionUnit.MONTH.takeIf { count <= 12 }
        else -> null
    } ?: return null
    return PineResolution(unit, count)
}
