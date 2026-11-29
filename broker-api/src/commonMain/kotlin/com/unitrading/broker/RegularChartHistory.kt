package com.unitrading.broker

import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** A broker that can serve previously built regular-session charts by their display period. */
interface RegularChartHistory {
    val regularHistory: StateFlow<Map<Pair<String, Timeframe>, List<Candle>>>
    /** Replace both sets of targets. Visible charts take priority over background reads. */
    fun watchRegularHistory(visible: List<Pair<String, Timeframe>>, prefetch: List<Pair<String, Timeframe>>)
}

private val regularSymbols = Regex("^@?(MES|MNQ|MYM|MCL|MGC|ES|NQ|YM|CL|GC)([FGHJKMNQUVXZ][0-9]{1,4})?$")
private val chicago = TimeZone.of("America/Chicago")
private const val minuteMs = 60_000L
private val sessionOpen = LocalTime(8, 30)
private val sessionClose = LocalTime(15, 15)

fun supportsRegularSymbol(symbol: String): Boolean = regularSymbols.matches(symbol.uppercase())

fun supportsRegularHistory(symbol: String, timeframe: Timeframe): Boolean =
    supportsRegularSymbol(symbol) && timeframe.seconds in Timeframe.MINUTE until Timeframe.DAY &&
        timeframe.seconds % Timeframe.MINUTE == 0

/** A single chart template shared by the history loader, replay and chart status. */
private class SessionDay(timeMs: Long) {
    private val date = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(chicago).date
    private val dayStart = LocalDateTime(date, LocalTime(0, 0)).toInstant(chicago).toEpochMilliseconds()
    private val dayEnd = LocalDateTime(date.plus(1, DateTimeUnit.DAY), LocalTime(0, 0))
        .toInstant(chicago).toEpochMilliseconds()
    private val weekday = date.dayOfWeek.ordinal < 5
    val open = LocalDateTime(date, sessionOpen).toInstant(chicago).toEpochMilliseconds()
    val close = LocalDateTime(date, sessionClose).toInstant(chicago).toEpochMilliseconds()

    fun contains(timeMs: Long) = timeMs in dayStart until dayEnd
    fun isRegular(timeMs: Long) = weekday && timeMs in open until close
    fun bucket(timeMs: Long, frameMs: Long): Long? {
        if (!isRegular(timeMs) || (timeMs - open) % minuteMs >= 1_000L) return null
        return open + (timeMs - open) / frameMs * frameMs
    }
}

fun isRegularSessionTime(timeMs: Long): Boolean {
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(chicago)
    return local.date.dayOfWeek.ordinal < 5 && local.time >= sessionOpen && local.time < sessionClose
}

fun regularBucketEnd(bucketStart: Long, timeframe: Timeframe): Long =
    minOf(bucketStart + timeframe.millis, SessionDay(bucketStart).close)

fun regularChartBucket(symbol: String, timeframe: Timeframe, timeMs: Long): Long? =
    if (supportsRegularHistory(symbol, timeframe)) SessionDay(timeMs).bucket(timeMs, timeframe.millis) else null

/**
 * Rebuild complete regular-session buckets from source minutes in a historical query.
 * [coverageStartMs] is the first instant actually covered by that query, including verified
 * minutes without a trade. When omitted, the first observed minute is the only known boundary.
 * The last bucket can be provisional while the market is open.
 */
fun aggregateRegularMinutes(symbol: String, timeframe: Timeframe, minutes: List<Candle>,
    coverageStartMs: Long? = null, checkActive: () -> Unit = {}): List<Candle> {
    if (minutes.isEmpty() || !supportsRegularHistory(symbol, timeframe)) return emptyList()
    var ordered = true
    for (i in 1 until minutes.size) {
        if (i % 1024 == 0) checkActive()
        if (minutes[i - 1].timeMs > minutes[i].timeMs) { ordered = false; break }
    }
    val bars = if (ordered) minutes else minutes.sortedBy(Candle::timeMs)
    val coveredFrom = coverageStartMs ?: bars.first().timeMs.let { it - it % minuteMs }
    val result = mutableListOf<Candle>()
    var day = SessionDay(bars.first().timeMs)
    for ((index, bar) in bars.withIndex()) {
        if (index % 1024 == 0) checkActive()
        // A repeated minute is a replacement snapshot with cumulative volume.
        if (index < bars.lastIndex && bars[index + 1].timeMs == bar.timeMs) continue
        if (!day.contains(bar.timeMs)) day = SessionDay(bar.timeMs)
        val bucket = day.bucket(bar.timeMs, timeframe.millis) ?: continue
        if (bucket < coveredFrom) continue
        val previous = result.lastOrNull()
        if (previous == null || previous.timeMs != bucket) {
            result.add(bar.copy(timeMs = bucket))
        } else {
            val a = previous.volume
            val b = bar.volume
            val volume = if (a == null || b == null || b > Long.MAX_VALUE - a) null else a + b
            result[result.lastIndex] = previous.copy(high = maxOf(previous.high, bar.high), low = minOf(previous.low, bar.low),
                close = bar.close, volume = volume)
        }
    }
    return result
}
