package com.unitrading.ui

import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.*

/** Frozen for one replay, with reference availability evaluated against the replay clock. */
internal class NativeReplayPlan(val timeline: FuturesTimeline, private val records: List<FuturesRollRecord>,
    val mode: NativeFuturesMode, val calendar: FuturesExchangeCalendar? = null, private val marketSource: String? = null,
    private val rawHistoryRevision: Long? = null) {
    val contracts = listOf(timeline.first) + timeline.boundaries.map { it.next }
    private val changePoints = (listOf(0L, timeline.firstSession?.opensAt ?: 0L) +
        timeline.boundaries.flatMap { listOf(it.effectiveAt, maxOf(it.effectiveAt, it.volume?.usableAt ?: 0L)) } + contracts.map { it.lastTradeAt } +
        records.map { maxOf(it.pointInTimeAvailableAt, it.evidence.boundary.effectiveAt) }).distinct().sorted()
    private val bases = changePoints.map { from -> lazy { timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, from) } }

    private fun basis(at: Long): NativeFuturesBasis {
        val found = changePoints.binarySearch(at)
        return bases[if (found >= 0) found else (-found - 2).coerceAtLeast(0)].value
    }

    fun checkPage(page: ReplayHistoryPage) {
        require(page.timeline?.let(timeline::matches) == true || page.candles.isEmpty() && page.retired.isEmpty()) {
            "券商月份时间线已修订，请重新开始回放"
        }
        require(marketSource == null || page.marketSource == marketSource || page.candles.isEmpty() && page.retired.isEmpty()) {
            "券商月份历史来源已改变，请重新开始回放"
        }
        require(rawHistoryRevision == null || page.rawHistoryRevision == rawHistoryRevision || page.candles.isEmpty() && page.retired.isEmpty()) {
            "券商原始月份历史已修订，请重新开始回放"
        }
    }

    fun completed(bars: List<Candle>, frame: Timeframe, at: Long): List<Candle> {
        val schedule = calendar ?: return bars.filter { it.timeMs + frame.millis <= at }
        return bars.filter { bar ->
            val session = if (frame.isDaily) schedule.session(nativeUtcDate(bar.timeMs)) else schedule.at(bar.timeMs)
            session != null && (if (frame.isDaily) session.closesAt else minOf(session.closesAt, bar.timeMs + frame.millis)) <= at
        }
    }

    fun calendarBars(daily: List<Candle>, frame: Timeframe): List<Candle> {
        if (frame == Timeframe.D1) return daily
        return buildList {
            for (bar in daily) addNativeBar(this, nativeBucketStart(frame, bar.timeMs, nativeUtcDate(bar.timeMs), 0L), bar)
        }
    }

    fun version(at: Long): Pair<Long, Long> {
        val basis = basis(at)
        return (basis.active?.broker?.contractId ?: 0L) to basis.ledgerFingerprint
    }

    fun historyVersion(symbol: String, at: Long, loaded: Long, ready: Boolean, adjustmentOverride: Boolean? = null): NativeHistoryVersion {
        val basis = basis(at)
        val adjusted = adjustmentOverride ?: (mode == NativeFuturesMode.BACK_ADJUSTED)
        return NativeHistoryVersion(symbol, basis.active?.quarterIndex?.toLong() ?: 0, loaded,
            if (adjusted) NativeFuturesMode.BACK_ADJUSTED else NativeFuturesMode.UNADJUSTED, ready,
            ledgerRevision = basis.ledgerFingerprint, sourceRevisionFingerprint = rawHistoryRevision ?: 0L, marketSource = marketSource)
    }

    fun display(instrument: Instrument, at: Long): Instrument {
        val effective = timeline.observedContract(at)
        val (id, revision) = version(at)
        return instrument.copy(tradeSymbol = effective?.broker?.symbol, quoteSymbol = null,
            nativeContinuous = requireNotNull(instrument.nativeContinuous).copy(active = effective?.broker, demoOrders = false,
                next = null, nextRollAt = null, generation = id, historyRevision = revision))
    }

    fun rebase(bars: List<Candle>, frame: Timeframe, at: Long, adjustmentOverride: Boolean? = null): List<Candle> {
        val unobserved = timeline.boundaries.firstOrNull { it.effectiveAt <= at && (it.volume?.usableAt ?: 0L) > at }
        val visible = if (unobserved == null) bars else {
            val cut = if (frame.isDaily) nativeDateStamp(unobserved.tradingDate) else unobserved.effectiveAt
            bars.subList(0, lowerBound(bars, cut))
        }
        if (!(adjustmentOverride ?: (mode == NativeFuturesMode.BACK_ADJUSTED))) return visible
        val basis = basis(at)
        fun owner(bar: Candle) = if (frame.isDaily) timeline.forDate(nativeUtcDate(bar.timeMs)) else timeline.at(bar.timeMs)
        val start = visible.indexOfFirst { owner(it)?.broker?.let(basis::covers) == true }
        if (start < 0) return emptyList()
        val suffix = visible.subList(start, visible.size)
        val gap = suffix.indexOfFirst { owner(it)?.broker?.let(basis::covers) != true }
        return object : AbstractList<Candle>() {
            override val size get() = if (gap < 0) suffix.size else gap
            override fun get(index: Int): Candle {
                if (index !in indices) throw IndexOutOfBoundsException("Candle index: $index")
                val bar = suffix[index]
                return requireNotNull(owner(bar)?.broker?.let { basis.apply(it, bar) })
            }
        }
    }
}

internal data class ReplayOrderMarket(val product: ReplaySeries, val instrument: Instrument, val actual: DatedFuturesContract? = null) {
    val mark get() = if (actual == null) product.mark else product.actualMarks[actual.broker]

    fun record(bar: Candle) {
        if (actual != null) product.actualMarks[actual.broker] = bar
        if (actual == null || product.native?.timeline?.at(bar.timeMs)?.broker == actual.broker) product.mark = bar
    }

    fun nextRetired(from: Long): Candle? = actual?.let {
        product.nextRetired(it.broker, from)?.takeIf { bar -> bar.timeMs < it.lastTradeAt }
    }
}
