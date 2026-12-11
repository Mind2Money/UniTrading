package com.unitrading.broker

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** A native feed exposes a dated market and never derives the month from a continuous price. */
interface NativeContinuousMarket {
    fun configureNativeFutures(mode: NativeFuturesMode, demoOrders: Boolean = false)
    fun nativeStatus(symbol: String): NativeContinuousStatus? = null
    fun nativeTimeline(symbol: String): FuturesTimeline? = null
    fun nativeCoverageStart(symbol: String): Long? = null
    fun nativeChartBars(symbol: String, frame: Timeframe, mode: NativeFuturesMode): List<Candle> = emptyList()
    fun nativeChartNotice(symbol: String, frame: Timeframe): String? = null
    suspend fun nativeRollRecords(symbol: String): List<FuturesRollRecord> = emptyList()
    suspend fun nativeHistory(symbol: String, frame: Timeframe, from: Long, until: Long, includeRetired: Boolean = false): NativeFuturesHistory? = null
}

data class DatedFuturesBar(val contract: BrokerFuturesId, val candle: Candle, val tradingDate: LocalDate,
    val availableAt: Long, val sessionOpen: Long, val sourceRevision: String) {
    init { require(availableAt >= candle.timeMs && sourceRevision.isNotBlank()) }
}

class NativeFuturesBasis(val active: DatedFuturesContract?, val revision: Long, private val offsets: Map<BrokerFuturesId, Long>?) {
    fun covers(id: BrokerFuturesId) = offsets == null || id in offsets
    fun apply(id: BrokerFuturesId, bar: Candle): Candle? {
        val delta = if (offsets == null) 0 else offsets[id] ?: return null
        return if (delta == 0L) bar else bar.copy(open = checkedAdd(bar.open, delta), high = checkedAdd(bar.high, delta),
            low = checkedAdd(bar.low, delta), close = checkedAdd(bar.close, delta))
    }
}

fun FuturesTimeline.priceBasis(records: List<FuturesRollRecord>, mode: NativeFuturesMode, asOf: Long): NativeFuturesBasis {
    val active = at(asOf)
    if (mode != NativeFuturesMode.BACK_ADJUSTED) return NativeFuturesBasis(active, 0L, null)
    val observed = records.filter { it.evidence.availableAt <= asOf && it.evidence.boundary.effectiveAt <= asOf }
        .groupBy { it.evidence.boundary.effectiveAt }
    val offsets = mutableMapOf<BrokerFuturesId, Long>()
    var revision = 0L
    if (active != null) offsets[active.broker] = 0L
    for (roll in boundaries.asReversed()) {
        val current = offsets[roll.next.broker] ?: continue
        val row = observed[roll.effectiveAt]?.filter { it.evidence.boundary.matches(roll) }?.maxByOrNull { it.generation } ?: continue
        offsets[roll.old.broker] = checkedAdd(current, row.evidence.difference)
        revision = maxOf(revision, row.generation)
    }
    return NativeFuturesBasis(active, revision, offsets)
}

data class NativeFuturesProjection(val candles: List<Candle>, val adjustmentComplete: Boolean, val active: DatedFuturesContract?,
    val historyRevision: Long)

data class NativeFuturesHistory(
    val timeline: FuturesTimeline, val sourceBars: List<DatedFuturesBar>, val sourceFrame: Timeframe,
    val missing: List<CandleHistorySpan>, val records: List<FuturesRollRecord>, val warning: String? = null,
    val statistics: HistoricalRequestStatistics? = null, val retired: Map<BrokerFuturesId, List<Candle>> = emptyMap(),
) {
    fun origin(bar: Candle): DatedFuturesContract? =
        if (sourceFrame.isDaily) timeline.forDate(nativeUtcDate(bar.timeMs)) else timeline.at(bar.timeMs)

    fun project(frame: Timeframe, mode: NativeFuturesMode, asOf: Long): NativeFuturesProjection {
        require(frame.seconds >= sourceFrame.seconds)
        val basis = timeline.priceBasis(records, mode, asOf)
        val output = ArrayList<Candle>()
        var complete = true
        var last = Long.MIN_VALUE
        for (row in sourceBars) {
            val bar = row.candle
            if (row.availableAt > asOf || bar.timeMs == last || origin(bar)?.broker != row.contract) continue
            val priced = basis.apply(row.contract, bar)
            if (priced == null) { complete = false; continue }
            last = bar.timeMs
            if (frame == sourceFrame) { output.add(priced); continue }
            val start = when {
                !frame.isDaily -> row.sessionOpen + (bar.timeMs - row.sessionOpen) / frame.millis * frame.millis
                frame == Timeframe.D1 -> nativeDateStamp(row.tradingDate)
                frame.seconds == 7 * Timeframe.DAY -> nativeDateStamp(row.tradingDate.minus(row.tradingDate.dayOfWeek.ordinal, DateTimeUnit.DAY))
                else -> nativeDateStamp(row.tradingDate) / frame.millis * frame.millis
            }
            val before = output.lastOrNull()
            if (before?.timeMs != start) output.add(priced.copy(timeMs = start))
            else {
                val volume = if (before.volume != null && priced.volume != null) checkedAdd(before.volume, priced.volume) else null
                output[output.lastIndex] = before.copy(high = maxOf(before.high, priced.high), low = minOf(before.low, priced.low),
                    close = priced.close, volume = volume)
            }
        }
        return NativeFuturesProjection(output, complete, basis.active, basis.revision)
    }
}
