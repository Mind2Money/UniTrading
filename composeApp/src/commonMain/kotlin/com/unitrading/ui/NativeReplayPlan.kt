package com.unitrading.ui

import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.*

/** Frozen for one replay, with reference availability evaluated against the replay clock. */
internal class NativeReplayPlan(val timeline: FuturesTimeline, private val records: List<FuturesRollRecord>,
    val mode: NativeFuturesMode) {
    val contracts = listOf(timeline.first) + timeline.boundaries.map { it.next }

    fun checkPage(page: ReplayHistoryPage) {
        require(page.timeline?.let(timeline::matches) == true || page.candles.isEmpty() && page.retired.isEmpty()) {
            "券商月份时间线已修订，请重新开始回放"
        }
    }

    fun version(at: Long): Pair<Long, Long> {
        val basis = timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, at)
        return (basis.active?.broker?.contractId ?: 0L) to basis.revision
    }

    fun display(instrument: Instrument, at: Long): Instrument {
        val effective = timeline.at(at)
        val (id, revision) = version(at)
        return instrument.copy(tradeSymbol = effective?.broker?.symbol, quoteSymbol = null,
            nativeContinuous = requireNotNull(instrument.nativeContinuous).copy(active = effective?.broker, demoOrders = false,
                next = null, nextRollAt = null, generation = id, historyRevision = revision))
    }

    fun rebase(bars: List<Candle>, frame: Timeframe, at: Long, adjustmentOverride: Boolean? = null): List<Candle> {
        if (!(adjustmentOverride ?: (mode == NativeFuturesMode.BACK_ADJUSTED))) return bars
        val basis = timeline.priceBasis(records, NativeFuturesMode.BACK_ADJUSTED, at)
        fun owner(bar: Candle) = if (frame.isDaily) timeline.forDate(nativeUtcDate(bar.timeMs)) else timeline.at(bar.timeMs)
        val start = bars.indexOfFirst { owner(it)?.broker?.let(basis::covers) == true }
        if (start < 0) return emptyList()
        val suffix = bars.subList(start, bars.size)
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
