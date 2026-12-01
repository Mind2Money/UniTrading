package com.unitrading.broker

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.TimeZone
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
private val openTime = LocalTime(17, 0)
private val closeTime = LocalTime(16, 0)

/** A Globex trading day is named for the date on which it ends. */
internal data class ExtendedChartSession(val open: Long, val close: Long, val closingDay: DayOfWeek) {
    fun bucket(time: Long, timeframe: Timeframe): Long? =
        if (closingDay !in weekends && time in open until close) open + (time - open) / timeframe.millis * timeframe.millis else null
}

private val weekends = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

internal fun extendedSession(timeMs: Long): ExtendedChartSession {
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(chicago)
    val openDate = if (local.time >= openTime) local.date else local.date.minus(1, DateTimeUnit.DAY)
    val closeDate = openDate.plus(1, DateTimeUnit.DAY)
    return ExtendedChartSession(
        LocalDateTime(openDate, openTime).toInstant(chicago).toEpochMilliseconds(),
        LocalDateTime(closeDate, closeTime).toInstant(chicago).toEpochMilliseconds(),
        closeDate.dayOfWeek,
    )
}

fun usesExtendedSessionBuckets(timeframe: Timeframe): Boolean =
    timeframe.seconds in (Timeframe.HOUR + 1) until Timeframe.DAY && !timeframe.isSeconds

fun extendedChartBucket(timeMs: Long, timeframe: Timeframe): Long? = extendedSession(timeMs).bucket(timeMs, timeframe)

fun extendedChartBucketEnd(bucketStart: Long, timeframe: Timeframe): Long =
    minOf(bucketStart + timeframe.millis, extendedSession(bucketStart).close)

/** Earliest bucket boundary for a source query covering an arbitrary timestamp. */
fun extendedChartHistoryStart(timeMs: Long, timeframe: Timeframe): Long =
    (extendedChartBucket(timeMs, timeframe) ?: timeMs).coerceAtLeast(0)

/** Input is sorted by start time, with one snapshot per source candle. */
fun aggregateExtendedChartBars(timeframe: Timeframe, source: List<Candle>, coveredFrom: Long): List<Candle> {
    if (source.isEmpty()) return emptyList()
    var session = extendedSession(source.first().timeMs)
    val result = mutableListOf<Candle>()
    for (bar in source) {
        if (bar.timeMs !in session.open until session.close) session = extendedSession(bar.timeMs)
        val start = session.bucket(bar.timeMs, timeframe) ?: continue
        if (start < coveredFrom) continue
        val prior = result.lastOrNull()
        if (prior?.timeMs != start) {
            result += bar.copy(timeMs = start)
        } else {
            val a = prior.volume
            val b = bar.volume
            val volume = if (a == null || b == null || b > Long.MAX_VALUE - a) null else a + b
            result[result.lastIndex] = prior.copy(
                high = maxOf(prior.high, bar.high), low = minOf(prior.low, bar.low), close = bar.close, volume = volume,
            )
        }
    }
    return result
}
