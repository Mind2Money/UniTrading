package com.unitrading.broker

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** A native feed exposes a dated market and never derives the month from a continuous price. */
interface NativeContinuousMarket {
    fun configureNativeFutures(mode: NativeFuturesMode, demoOrders: Boolean = false)
    fun nativeStatus(symbol: String): NativeContinuousStatus? = null
    fun nativeTimeline(symbol: String): FuturesTimeline? = null
    fun nativeCalendar(symbol: String): FuturesExchangeCalendar? = null
    fun nativeCoverageStart(symbol: String): Long? = null
    fun nativeChartBars(symbol: String, frame: Timeframe, mode: NativeFuturesMode): List<Candle> = emptyList()
    fun nativeChartNotice(symbol: String, frame: Timeframe): String? = null
    fun nativeDisplayedHistory(symbol: String): NativeDisplayedHistory? = null
    fun nativeChartSnapshot(symbol: String, frame: Timeframe, mode: NativeFuturesMode): NativeChartSnapshot? = null
    /** Current basis, also available during a temporary chart rebuild. */
    fun nativeHistoryVersion(symbol: String): NativeHistoryVersion? = null
    fun nativeChartHistoryVersion(symbol: String, frame: Timeframe): NativeHistoryVersion? = nativeHistoryVersion(symbol)
    /** Read-only chart seeding while the saved workspace's market symbol is being restored. */
    fun prepareNativeChartPreview(symbol: String, frame: Timeframe) {}
    suspend fun nativeChartPage(symbol: String, frame: Timeframe, from: Long, until: Long,
        demand: NativeChartDemand, targetBars: Int = NATIVE_HISTORY_PAGE_BARS): HistoricalRangeResult =
        (this as? BrokerPlugin)?.historicalRange(symbol, frame, from, until) ?: HistoricalRangeResult(emptyList())
    suspend fun nativeRestoreViewport(symbol: String, frame: Timeframe, at: Long, visibleBars: Int): HistoricalRangeResult =
        HistoricalRangeResult(emptyList())
    fun nativeChartPriceShift(symbol: String, frame: Timeframe, before: NativeHistoryPriceBasis,
        after: NativeHistoryPriceBasis, start: Long, end: Long): Long? = null
    fun nativeChartRepairRange(symbol: String, frame: Timeframe, before: NativeHistoryPriceBasis,
        after: NativeHistoryPriceBasis, from: Long, until: Long): CandleHistorySpan? = null
    suspend fun nativeRollRecords(symbol: String): List<FuturesRollRecord> = emptyList()
    suspend fun nativeRevalidateRoll(symbol: String, effectiveAt: Long): FuturesRollRecord? = null
    suspend fun nativeHistory(symbol: String, frame: Timeframe, from: Long, until: Long, includeRetired: Boolean = false): NativeFuturesHistory? = null
}

const val NATIVE_HISTORY_PAGE_BARS = 512

const val NATIVE_INITIAL_VISIBLE_BARS = 256

enum class NativeChartDemand {
    FIRST_VISIBLE, VISIBLE_WINDOW, DEFAULT_HISTORY, LEFT_PAGE, LIVE_GAP, PINE_WARMUP, VIEWPORT_RESTORE, PRICE_REPAIR
}

/** Market history versions change independently of live ticks and the order-confirmation route token. */
data class NativeHistoryVersion(
    val seriesId: String,
    val rollGeneration: Long,
    val historyRevision: Long,
    val adjustmentMode: NativeFuturesMode,
    val ready: Boolean,
    val routeGeneration: Long = 0,
    val ledgerRevision: Long = 0,
    val sourceRevisionFingerprint: Long = 0,
    val marketSource: String? = null,
    val coverageStart: Long? = null,
    val cachedThrough: Long? = null,
    val projectionLedgerRevision: Long? = null,
    val officialPriceBasis: String? = null,
) {
    fun priceBasis() = NativeHistoryPriceBasis(seriesId, marketSource, rollGeneration,
        historyRevision, projectionLedgerRevision ?: ledgerRevision, adjustmentMode, officialPriceBasis)
}

/** Coverage can grow while a chart session and its existing price projection are still valid. */
data class NativeHistoryPriceBasis(val seriesId: String, val marketSource: String?, val rollGeneration: Long,
    val historyRevision: Long, val ledgerRevision: Long, val adjustmentMode: NativeFuturesMode, val officialPriceBasis: String? = null)

data class NativeDisplayedHistory(val earliest: Long, val officialSymbol: String? = null,
    val cached: Boolean = false, val referenceCutoff: Long? = null)

enum class NativeChartCacheOrigin { MEMORY, DISK }

data class NativeChartSnapshot(val version: NativeHistoryVersion, val candles: List<Candle>, val notice: String? = null,
    val defaultHistoryReady: Boolean = true, val cacheOrigin: NativeChartCacheOrigin? = null,
    val defaultState: NativeDefaultHistoryState? = null, val missing: List<CandleHistorySpan> = emptyList()) {
    val sourceRevisionFingerprint get() = version.sourceRevisionFingerprint
}

/** The exchange opens on a whole hour. Derived intraday frames use intervals that divide that hour. */
fun nativeSourceFrame(requested: Timeframe): Timeframe = when {
    requested.isDaily -> Timeframe.D1
    Timeframe.HOUR % requested.seconds == 0 -> requested
    requested.seconds % Timeframe.HOUR == 0 -> Timeframe.H1
    requested.seconds % Timeframe.M15.seconds == 0 -> Timeframe.M15
    requested.seconds % Timeframe.MINUTE == 0 -> Timeframe.M1
    else -> Timeframe.ofSeconds(1)
}

data class DatedFuturesBar(val contract: BrokerFuturesId, val candle: Candle, val tradingDate: LocalDate,
    val availableAt: Long, val sessionOpen: Long, val sourceRevision: String, val sessionClose: Long = Long.MAX_VALUE) {
    init { require(availableAt >= candle.timeMs && sourceRevision.isNotBlank()) }
}

class NativeFuturesBasis(val active: DatedFuturesContract?, val revision: Long, private val offsets: Map<BrokerFuturesId, Long>?,
    val ledgerFingerprint: Long = revision) {
    fun covers(id: BrokerFuturesId) = offsets == null || id in offsets
    fun offset(id: BrokerFuturesId): Long? = if (offsets == null) 0 else offsets[id]
    fun apply(id: BrokerFuturesId, bar: Candle): Candle? {
        val delta = offset(id) ?: return null
        return if (delta == 0L) bar else bar.copy(open = checkedAdd(bar.open, delta), high = checkedAdd(bar.high, delta),
            low = checkedAdd(bar.low, delta), close = checkedAdd(bar.close, delta))
    }
}

fun FuturesTimeline.priceBasis(records: List<FuturesRollRecord>, mode: NativeFuturesMode, asOf: Long): NativeFuturesBasis {
    val active = observedContract(asOf)
    if (mode != NativeFuturesMode.BACK_ADJUSTED) return NativeFuturesBasis(active, 0L, null)
    val observed = records.filter { it.pointInTimeAvailableAt <= asOf && it.evidence.boundary.effectiveAt <= asOf }
        .groupBy { it.evidence.boundary.effectiveAt }
    val offsets = mutableMapOf<BrokerFuturesId, Long>()
    var revision = 0L
    var fingerprint = 0L
    if (active != null) offsets[active.broker] = 0L
    for (roll in observedRolls(asOf).asReversed()) {
        val current = offsets[roll.next.broker] ?: continue
        val row = observed[roll.effectiveAt]?.filter { it.evidence.boundary.matches(roll) }?.maxByOrNull { it.generation } ?: continue
        offsets[roll.old.broker] = checkedAdd(current, row.evidence.difference)
        revision = maxOf(revision, row.generation)
        fingerprint = 31L * fingerprint + row.generation
    }
    return NativeFuturesBasis(active, revision, offsets, fingerprint)
}

data class NativeFuturesProjection(val candles: List<Candle>, val adjustmentComplete: Boolean, val active: DatedFuturesContract?,
    val historyRevision: Long, val missingAdjustmentBars: Int = 0, val unmatchedContractBars: Int = 0,
    val verifiedCoverage: List<CandleHistorySpan> = emptyList(), val connected: CandleHistorySpan? = null,
    val gaps: List<CandleHistorySpan> = emptyList())

/** Official bars have no known dated owner. A bridge is a price comparison, never an order or replay identity. */
data class OfficialReferenceBar(val candle: Candle, val tradingDate: LocalDate, val sessionOpen: Long, val sessionClose: Long,
    val raw: Candle = candle, val normalization: Long = 0L, val contentRevision: String = "")
data class OfficialReferenceHistory(val symbol: String, val anchor: BrokerFuturesId, val bridgeOffset: Long,
    val observedAt: Long, val fingerprint: String, val bars: List<OfficialReferenceBar>,
    val officialId: Long? = null, val referenceDay: LocalDate? = null, val boundary: FuturesExchangeSession? = null,
    val verifiedCoverage: List<CandleHistorySpan> = emptyList())

fun Candle.shiftPrices(delta: Long): Candle = if (delta == 0L) this else copy(open = checkedAdd(open, delta),
    high = checkedAdd(high, delta), low = checkedAdd(low, delta), close = checkedAdd(close, delta))

data class NativeFuturesHistory(
    val timeline: FuturesTimeline, val sourceBars: List<DatedFuturesBar>, val sourceFrame: Timeframe,
    val missing: List<CandleHistorySpan>, val records: List<FuturesRollRecord>, val warning: String? = null,
    val statistics: HistoricalRequestStatistics? = null, val retired: Map<BrokerFuturesId, List<Candle>> = emptyMap(),
    val coverage: CandleHistorySpan? = null,
    val marketSource: String? = null,
    val rawHistoryRevision: Long = 0L,
    val nativeVersion: NativeHistoryVersion? = null,
    val official: OfficialReferenceHistory? = null,
    val officialStatus: HistoricalRangeStatus? = null,
) {
    val sourceRevisionFingerprint: Long by lazy {
        sourceBars.asSequence().map { it.sourceRevision }.distinct().fold(1125899906842597L + (official?.fingerprint?.hashCode() ?: 0)) { hash, id -> 31L * hash + id.hashCode() }
    }

    fun origin(bar: Candle): DatedFuturesContract? {
        val reference = official?.bars
        if (reference != null && reference.binarySearchBy(bar.timeMs) { it.candle.timeMs } >= 0) return null
        return if (sourceFrame.isDaily) timeline.forDate(nativeUtcDate(bar.timeMs)) else timeline.at(bar.timeMs)
    }

    fun project(frame: Timeframe, mode: NativeFuturesMode, asOf: Long): NativeFuturesProjection {
        require(frame.seconds >= sourceFrame.seconds)
        val basis = timeline.priceBasis(records, mode, asOf)
        val output = ArrayList<Candle>()
        var complete = true
        var adjustmentMissing = 0
        var ownershipMissing = 0
        var last = Long.MIN_VALUE
        val gaps = missing.sortedBy { it.start }
        var gap = 0
        var rejectedStart = Long.MIN_VALUE
        fun append(priced: Candle, date: LocalDate, sessionOpen: Long, sessionClose: Long) {
            if (priced.timeMs <= last) return
            last = priced.timeMs
            if (frame == sourceFrame) { output.add(priced); return }
            val start = nativeBucketStart(frame, priced.timeMs, date, sessionOpen)
            if (start == rejectedStart) return
            if (output.lastOrNull()?.timeMs != start) {
                val end = if (frame.isDaily) nativeCalendarBucketEnd(frame, start) else minOf(start + frame.millis, sessionClose)
                while (gap < gaps.size && gaps[gap].end <= start) gap++
                if (coverage?.start?.let { start < it } == true ||
                    gaps.getOrNull(gap)?.let { it.start < end && it.start < minOf(asOf, coverage?.end ?: asOf) } == true) {
                    rejectedStart = start
                    return
                }
            }
            addNativeBar(output, start, priced)
        }
        official?.takeIf { asOf >= it.observedAt }?.let { prefix ->
            val delta = if (mode == NativeFuturesMode.BACK_ADJUSTED)
                basis.offset(prefix.anchor)?.let { checkedAdd(it, prefix.bridgeOffset) } else 0L
            if (delta == null) { complete = false; adjustmentMissing += prefix.bars.size }
            else for (row in prefix.bars) append(row.candle.shiftPrices(delta), row.tradingDate, row.sessionOpen, row.sessionClose)
        }
        for (row in sourceBars) {
            val bar = row.candle
            if (row.availableAt > asOf || bar.timeMs <= last) continue
            if (origin(bar)?.broker != row.contract) { ownershipMissing++; continue }
            val priced = basis.apply(row.contract, bar)
            if (priced == null) { complete = false; adjustmentMissing++; continue }
            append(priced, row.tradingDate, row.sessionOpen, row.sessionClose)
        }
        return NativeFuturesProjection(output, complete, basis.active, basis.revision, adjustmentMissing, ownershipMissing)
    }
}

private const val NATIVE_WEEK = 7 * Timeframe.DAY
private const val NATIVE_MONTH = 30 * Timeframe.DAY

fun nativeBucketStart(frame: Timeframe, time: Long, date: LocalDate, sessionOpen: Long): Long = when {
    !frame.isDaily -> sessionOpen + (time - sessionOpen) / frame.millis * frame.millis
    frame == Timeframe.D1 -> nativeDateStamp(date)
    frame.seconds == NATIVE_WEEK -> nativeDateStamp(date.minus(date.dayOfWeek.ordinal, DateTimeUnit.DAY))
    frame.seconds == NATIVE_MONTH -> nativeDateStamp(LocalDate(date.year, date.month, 1))
    else -> nativeDateStamp(date) / frame.millis * frame.millis
}

private fun nativeCalendarBucketEnd(frame: Timeframe, start: Long): Long =
    if (frame.seconds == NATIVE_MONTH) nativeDateStamp(nativeUtcDate(start).plus(1, DateTimeUnit.MONTH)) else start + frame.millis

fun addNativeBar(output: MutableList<Candle>, start: Long, priced: Candle) {
    val before = output.lastOrNull()
    if (before?.timeMs != start) output.add(if (priced.timeMs == start) priced else priced.copy(timeMs = start))
    else {
        val volume = if (before.volume != null && priced.volume != null) checkedAdd(before.volume, priced.volume) else null
        output[output.lastIndex] = before.copy(high = maxOf(before.high, priced.high), low = minOf(before.low, priced.low),
            close = priced.close, volume = volume)
    }
}
