package com.unitrading.broker

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

private val chicago = TimeZone.of("America/Chicago")
private val electronicOpen = LocalTime(17, 0)
private val electronicClose = LocalTime(16, 0)
private val deliveryMonth = Regex("[FGHJKMNQUVXZ][0-9]{1,4}$")
private val continuousContract = Regex("[1-9][0-9]*!$")

data class CmeFuturesProduct(val code: String, val exchange: String, val feedPrefix: String)

private val calendarProducts = buildMap {
    for (code in listOf("6A", "6B", "6C", "6E", "6J", "6N", "6S", "ZN", "ZC", "SI", "SIL")) {
        val venue = when (code) { "ZN", "ZC" -> "CBOT"; "SI", "SIL" -> "COMEX"; else -> "CME" }
        put(code, CmeFuturesProduct(code, venue, venue))
    }
}

private val sessionProducts = buildMap {
    fun add(exchange: String, feedPrefix: String, vararg codes: String) {
        for (code in codes) put(code, CmeFuturesProduct(code, exchange, feedPrefix))
    }
    add("CME", "CME_MINI", "ES", "MES", "NQ", "MNQ", "RTY", "M2K")
    add("CBOT", "CBOT_MINI", "YM", "MYM")
    add("NYMEX", "NYMEX", "CL", "QM", "MCL")
    add("COMEX", "COMEX", "GC", "MGC")
}

/** Call for a known futures symbol, including a dated contract or a continuous series. */
fun futuresProductCode(symbol: String): String {
    val ticker = symbol.substringAfter(':').trim().uppercase().removePrefix("@")
    return if (ticker.endsWith("!")) ticker.replace(continuousContract, "") else ticker.replace(deliveryMonth, "")
}

private fun exchangeCode(prefix: String): String = prefix.trim().uppercase().removeSuffix("_DL").removeSuffix("_MINI")

fun cmeFuturesProduct(symbol: String): CmeFuturesProduct? {
    val code = futuresProductCode(symbol)
    val product = sessionProducts[code] ?: calendarProducts[code]?.takeIf { CmeTradingCalendars.schedule(symbol) != null } ?: return null
    val prefix = symbol.substringBefore(':', "")
    return product.takeIf { prefix.isEmpty() || exchangeCode(prefix) == product.exchange }
}

fun cmeFuturesProduct(instrument: Instrument): CmeFuturesProduct? {
    if (!instrument.isFutures) return null
    val product = cmeFuturesProduct(instrument.symbol) ?: return null
    val spec = instrument.futures ?: return product
    if (spec.productCode != null && !spec.productCode.equals(product.code, ignoreCase = true)) return null
    return product.takeIf { spec.exchange == null || exchangeCode(spec.exchange) == product.exchange }
}

/** Products with a built-in template or a published schedule. */
fun usesCmeElectronicSession(symbol: String): Boolean = cmeFuturesProduct(symbol) != null

fun usesCmeElectronicSession(instrument: Instrument): Boolean = cmeFuturesProduct(instrument) != null

data class CmeElectronicSession(val openMs: Long, val closeMs: Long) {
    fun contains(timeMs: Long): Boolean = timeMs in openMs until closeMs
    fun bucketStart(timeMs: Long, timeframe: Timeframe): Long = openMs + (timeMs - openMs) / timeframe.millis * timeframe.millis
    fun bucketEnd(startMs: Long, timeframe: Timeframe): Long = minOf(startMs + timeframe.millis, closeMs)
}

/** Standard weekly template. The local zone supplies the offset on each historical date. */
fun cmeElectronicSessionAt(timeMs: Long): CmeElectronicSession? {
    val local = Instant.fromEpochMilliseconds(timeMs).toLocalDateTime(chicago)
    if (local.time >= electronicClose && local.time < electronicOpen) return null
    val openingDate = if (local.time >= electronicOpen) local.date else local.date.minus(1, DateTimeUnit.DAY)
    if (openingDate.dayOfWeek == DayOfWeek.FRIDAY || openingDate.dayOfWeek == DayOfWeek.SATURDAY) return null
    val start = LocalDateTime(openingDate, electronicOpen).toInstant(chicago).toEpochMilliseconds()
    val end = LocalDateTime(openingDate.plus(1, DateTimeUnit.DAY), electronicClose).toInstant(chicago).toEpochMilliseconds()
    return CmeElectronicSession(start, end)
}

/** Rebuild selected buckets from ordered, unique broker candles. The rebuild starts at a bucket boundary. */
fun aggregateCmeElectronicBars(source: List<Candle>, frame: Timeframe, coveredFrom: Long,
    previous: List<Candle> = emptyList(), rebuildFrom: Long? = null, symbol: String = "",
    snapshot: CmeSnapshot = CmeTradingCalendars.snapshots.value): List<Candle> {
    val schedule = snapshot.schedule(symbol)
    if (source.isEmpty()) return emptyList()
    val first = if (rebuildFrom != null) maxOf(coveredFrom, rebuildFrom) else coveredFrom
    val startIndex = source.firstAtOrAfter(first)
    return buildList {
        if (rebuildFrom != null && coveredFrom < rebuildFrom) {
            addAll(previous.subList(previous.firstAtOrAfter(coveredFrom), previous.firstAtOrAfter(rebuildFrom)))
        }
        var session = cmeSessionOrTemplate(schedule, first)
        for (i in startIndex until source.size) {
            val bar = source[i]
            if (session?.contains(bar.timeMs) != true) session = cmeSessionOrTemplate(schedule, bar.timeMs)
            val bucket = session?.bucketStart(bar.timeMs, frame) ?: continue
            if (bucket < first) continue
            val last = lastOrNull()
            if (last?.timeMs != bucket) add(bar.copy(timeMs = bucket))
            else {
                val a = last.volume
                val b = bar.volume
                val volume = if (a == null || b == null || b > Long.MAX_VALUE - a) null else a + b
                set(lastIndex, last.copy(high = maxOf(last.high, bar.high), low = minOf(last.low, bar.low), close = bar.close, volume = volume))
            }
        }
    }
}

private fun List<Candle>.firstAtOrAfter(timeMs: Long): Int = binarySearchBy(timeMs) { it.timeMs }.let {
    if (it >= 0) it else -it - 1
}
