package com.unitrading.ui

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

internal enum class FlowSide(val label: String) {
    ALL("全部"), BUY("主动买"), SELL("主动卖"), UNKNOWN("未知");

    fun matches(side: Side?) = when (this) {
        ALL -> true
        BUY -> side == Side.BUY
        SELL -> side == Side.SELL
        UNKNOWN -> side == null
    }
}

internal data class FlowQuery(
    val period: Timeframe,
    val ticks: Long = 1,
    val bubble: BubbleSettings? = null,
    val side: FlowSide = FlowSide.ALL,
    val minPrint: Long = 1,
    val bySize: Boolean = false,
)

internal data class FlowCandle(
    val time: Long, val open: Long, val high: Long, val low: Long, val close: Long,
    val trace: List<MarketTrade>,
)

internal data class FlowView(
    val query: FlowQuery,
    val frame: OrderFlowFrame = OrderFlowFrame(null, TapeStatus.SUBSCRIBING, OrderFlowAnalysis(), emptyList(), false, false),
    val candles: List<FlowCandle> = emptyList(),
    val prints: Int = 0,
    val tape: List<TapePrint> = emptyList(),
    val large: List<TradeBubble> = emptyList(),
    val buy: Long = 0,
    val sell: Long = 0,
    val unknown: Long = 0,
) {
    val analysis get() = frame.analysis
    val last get() = candles.lastOrNull()?.close
}

// History can arrive after the live tail. Resolve ties by the feed's sequence, even at equal prices.
private val printOrder = compareBy<TapePrint>({ it.trade.timeMs }, { it.trade.tradeId }, { it.sequence })

private class CandleBuilder(private val start: Long, private val width: Long) {
    private var opening: TapePrint? = null
    private var closing: TapePrint? = null
    private var high = Long.MIN_VALUE
    private var low = Long.MAX_VALUE
    private val samples = arrayOfNulls<TapePrint>(16)
    private var cached: FlowCandle? = null

    fun add(print: TapePrint) {
        val trade = print.trade
        if (opening == null || printOrder.compare(print, opening!!) < 0) opening = print
        if (closing == null || printOrder.compare(print, closing!!) > 0) closing = print
        high = maxOf(high, trade.price)
        low = minOf(low, trade.price)
        val i = ((trade.timeMs - start) * samples.size / width).toInt()
        val previous = samples[i]
        if (previous == null || printOrder.compare(previous, print) < 0) samples[i] = print
        cached = null
    }

    fun read(): FlowCandle = cached ?: FlowCandle(start, opening!!.trade.price, high, low, closing!!.trade.price,
        samples.mapNotNull { it?.trade }).also { cached = it }
}

/** Owned by a single background collector. Only immutable snapshots cross into Compose. */
internal class FlowAccumulator {
    private val prints = ArrayList<TapePrint>()
    private val bars = mutableMapOf<Long, CandleBuilder>()
    private var orderedBars = emptyList<CandleBuilder>()
    private var last = TradeBatch(null, TapeStatus.SUBSCRIBING)
    private var engine = OrderFlowEngine(OrderFlowSettings(bubbles = null))
    private var bubbles: BubbleEngine? = null
    private var previous: FlowQuery? = null
    private var recent = emptyList<TapePrint>()

    fun update(query: FlowQuery, batch: TradeBatch? = null): FlowView {
        val before = previous
        val reset = batch != null && (batch.reset || last.contract != batch.contract)
        if (reset) prints.clear()
        val rebuild = reset || !batch?.removed.isNullOrEmpty()
        if (batch != null) {
            if (!reset && batch.removed.isNotEmpty()) {
                val removed = batch.removed.mapTo(mutableSetOf()) { it.sequence }
                prints.removeAll { it.sequence in removed }
            }
            if (batch.contract != null) prints.addAll(batch.added)
            last = batch.copy(reset = false, added = emptyList(), removed = emptyList())
        }
        val delta = batch ?: last
        val replay = last.copy(reset = true, added = prints)
        val rebar = rebuild || before?.period != query.period
        val regroup = rebar || before.ticks != query.ticks
        if (regroup) engine = OrderFlowEngine(OrderFlowSettings(query.period, query.ticks, null))
        val frame = engine.apply(if (regroup) replay else delta)

        // Don't retain per-print bubble groups when another tool is active.
        val rebubble = rebuild || before?.bubble != query.bubble
        if (rebubble) bubbles = query.bubble?.let(::BubbleEngine)
        val qualified = bubbles?.apply(if (rebubble) replay else delta).orEmpty()
            .filter { query.side.matches(it.side) }
        val ordered = if (query.bySize) qualified.sortedByDescending { it.size } else qualified.asReversed()

        val width = query.period.millis
        if (rebar) {
            bars.clear()
            orderedBars = emptyList()
        }
        for (print in if (rebar) prints else delta.added) {
            val start = print.trade.timeMs.floorDiv(width) * width
            bars.getOrPut(start) { CandleBuilder(start, width) }.add(print)
        }
        if (orderedBars.size != bars.size) orderedBars = bars.keys.sorted().map { bars.getValue(it) }
        val refill = rebuild || before?.side != query.side || before.minPrint != query.minPrint
        if (refill || delta.added.isNotEmpty()) {
            val input = if (refill) prints else delta.added
            val filtered = input.filter { it.trade.size >= query.minPrint && query.side.matches(it.trade.aggressor) }
            recent = ((if (refill) emptyList() else recent) + filtered)
                .sortedWith(printOrder.reversed()).take(1_000)
        }
        var buy = 0L
        var sell = 0L
        var unknown = 0L
        for (b in qualified) when (b.side) {
            Side.BUY -> buy += b.size
            Side.SELL -> sell += b.size
            null -> unknown += b.size
        }
        previous = query
        return FlowView(query, frame.copy(bubbles = qualified), orderedBars.map { it.read() },
            prints.size, recent, ordered, buy, sell, unknown)
    }
}

private sealed interface ViewChange {
    data class Settings(val query: FlowQuery) : ViewChange
    data class Trades(val batch: TradeBatch) : ViewChange
}

/** Changing a filter, tab or period never reopens the network subscription or restarts backfill. */
internal fun MarketDataSource.flowViews(symbol: String, initial: FlowQuery, queries: Flow<FlowQuery>): Flow<FlowView> = flow {
    val model = FlowAccumulator()
    var query = initial
    merge(trades(symbol).map { ViewChange.Trades(it) }, queries.map { ViewChange.Settings(it) })
        .collect { change ->
            when (change) {
                is ViewChange.Trades -> emit(model.update(query, change.batch))
                is ViewChange.Settings -> if (query != change.query) {
                    query = change.query
                    emit(model.update(query))
                }
            }
        }
}.flowOn(Dispatchers.Default).conflate() // Never conflate unapplied tape changes.
