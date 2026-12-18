package com.unitrading.broker

import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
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

private val chicago = TimeZone.of("America/Chicago")
private const val minuteMs = 60_000L
private val sessionOpen = LocalTime(8, 30)
private val sessionClose = LocalTime(15, 15)

/** User-selected shared RTH template applies to every non-empty broker symbol. */
fun supportsRegularSymbol(symbol: String): Boolean = symbol.isNotBlank()

fun supportsRegularHistory(symbol: String, timeframe: Timeframe): Boolean =
    supportsRegularSymbol(symbol) && timeframe.seconds in 1..Timeframe.DAY

/** A single chart template shared by the history loader, replay and chart status. */
class RegularChartDay(timeMs: Long, zone: TimeZone, boundary: LocalTime,
    overrides: (LocalDate) -> List<CmeElectronicSession>?,
) {
    // Existing exchange calendars group their windows by local calendar date.
    constructor(timeMs: Long, zone: TimeZone = chicago, overrides: (LocalDate) -> List<CmeElectronicSession>? = { null }) :
        this(timeMs, zone, LocalTime(0, 0), overrides)

    // A replay day may run from an evening open through the following morning.
    private fun at(date: LocalDate, zone: TimeZone, time: LocalTime) = LocalDateTime(date, time).toInstant(zone).toEpochMilliseconds()
    private val date = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(zone).date.let {
        if (timeMs < at(it, zone, boundary)) it.minus(1, DateTimeUnit.DAY) else it
    }
    private val dayStart = at(date, zone, boundary)
    val dayEnd = at(date.plus(1, DateTimeUnit.DAY), zone, boundary)
    private val sessions = overrides(date) ?: listOf(CmeElectronicSession(
        LocalDateTime(date, sessionOpen).toInstant(zone).toEpochMilliseconds(),
        LocalDateTime(date, sessionClose).toInstant(zone).toEpochMilliseconds()))

    fun contains(timeMs: Long) = timeMs in dayStart until dayEnd
    fun sessionAt(timeMs: Long) = sessions.firstOrNull { it.contains(timeMs) }
    fun nextOpenOrEnd(timeMs: Long) = sessions.firstOrNull { it.openMs > timeMs }?.openMs ?: dayEnd
    fun bucket(timeMs: Long, timeframe: Timeframe): Long? {
        val session = sessionAt(timeMs) ?: return null
        return if (timeframe == Timeframe.D1) sessions.first().openMs else session.bucketStart(timeMs, timeframe)
    }
}

fun isRegularSessionTime(timeMs: Long): Boolean {
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(chicago)
    return local.time >= sessionOpen && local.time < sessionClose
}

fun regularBucketEnd(bucketStart: Long, timeframe: Timeframe): Long =
    minOf(bucketStart + timeframe.millis, LocalDateTime(Instant.fromEpochMilliseconds(bucketStart).toLocalDateTime(chicago).date, sessionClose)
        .toInstant(chicago).toEpochMilliseconds())

fun regularChartBucket(symbol: String, timeframe: Timeframe, timeMs: Long): Long? =
    if (supportsRegularHistory(symbol, timeframe)) RegularChartDay(timeMs).bucket(timeMs, timeframe) else null

/**
 * Rebuild complete regular-session buckets from source minutes in a historical query.
 * [coverageStartMs] is the first instant actually covered by that query, including verified
 * minutes without a trade. When omitted, the first observed minute is the only known boundary.
 * The last bucket can be provisional while the market is open.
 */
fun aggregateRegularMinutes(symbol: String, timeframe: Timeframe, minutes: List<Candle>,
    coverageStartMs: Long? = null, checkActive: () -> Unit = {}): List<Candle> =
    aggregateRegularMinutes(symbol, timeframe, minutes, { RegularChartDay(it) }, coverageStartMs, checkActive)

/** Resolve exchange overrides once per local day, retaining the unfiltered query coverage. */
fun aggregateRegularMinutes(symbol: String, timeframe: Timeframe, minutes: List<Candle>,
    dayAt: (Long) -> RegularChartDay, coverageStartMs: Long? = null, checkActive: () -> Unit = {}): List<Candle> {
    if (minutes.isEmpty() || !supportsRegularHistory(symbol, timeframe)) return emptyList()
    var ordered = true
    for (i in 1 until minutes.size) {
        if (i % 1024 == 0) checkActive()
        if (minutes[i - 1].timeMs > minutes[i].timeMs) { ordered = false; break }
    }
    val bars = if (ordered) minutes else minutes.sortedBy(Candle::timeMs)
    val sourceMs = if (timeframe.isSeconds) 1_000L else minuteMs
    val coveredFrom = coverageStartMs ?: bars.first().timeMs.let { it - it % sourceMs }
    val result = mutableListOf<Candle>()
    var day = dayAt(bars.first().timeMs)
    for ((index, bar) in bars.withIndex()) {
        if (index % 1024 == 0) checkActive()
        // A repeated minute is a replacement snapshot with cumulative volume.
        if (index < bars.lastIndex && bars[index + 1].timeMs == bar.timeMs) continue
        if (!day.contains(bar.timeMs)) day = dayAt(bar.timeMs)
        val bucket = day.bucket(bar.timeMs, timeframe) ?: continue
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
