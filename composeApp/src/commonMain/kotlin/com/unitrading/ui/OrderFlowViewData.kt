package com.unitrading.ui

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import com.unitrading.chart.pine.PineSessionPrints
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
    val pine: FlowPineRequest = FlowPineRequest(),
    val sweep: Boolean = false,
    val placement: SweepPrice = SweepPrice.LAST,
    val zones: BubbleZones = BubbleZones(),
    val adjacentMs: Long? = 5L, // null requests a session estimate
)

internal data class FlowPineRequest(val frames: Set<Timeframe> = emptySet(), val footprint: Boolean = false)

internal data class FlowView(
    val query: FlowQuery,
    val frame: OrderFlowFrame = OrderFlowFrame(null, TapeStatus.SUBSCRIBING, OrderFlowAnalysis(), emptyList(), false, false),
    val candles: List<Candle> = emptyList(),
    val prints: Int = 0,
    val tape: List<TapePrint> = emptyList(),
    val large: List<TradeBubble> = emptyList(),
    val buy: Long = 0,
    val sell: Long = 0,
    val unknown: Long = 0,
    val clock: Long? = null,
    val feeds: Map<Timeframe, List<Candle>> = emptyMap(),
    val pineTape: OrderFlowSnapshot? = null,
    val gapMs: Long = query.adjacentMs ?: 5L,
    val cvd: List<Candle> = emptyList(),
) {
    val analysis get() = frame.analysis
    val last get() = candles.lastOrNull()?.close
}

// History can arrive after the live tail. Resolve ties by the feed's sequence, even at equal prices.
private val printOrder = sweepOrder

private class CandleBuilder(private val start: Long) {
    private var opening: TapePrint? = null
    private var closing: TapePrint? = null
    private var high = Long.MIN_VALUE
    private var low = Long.MAX_VALUE
    private var volume = 0L
    val lastTime get() = closing?.trade?.timeMs
    private var cached: Candle? = null

    fun add(print: TapePrint) {
        val trade = print.trade
        if (opening == null || printOrder.compare(print, opening!!) < 0) opening = print
        if (closing == null || printOrder.compare(print, closing!!) > 0) closing = print
        volume += trade.size
        high = maxOf(high, trade.price)
        low = minOf(low, trade.price)
        cached = null
    }

    fun read(): Candle = cached ?: Candle(start, opening!!.trade.price, high, low, closing!!.trade.price, volume)
        .also { cached = it }
}

/** All chart periods use the same unfiltered trades, even when the bubble threshold changes. */
private class FlowBars(private val width: Long) {
    private val bars = mutableMapOf<Long, CandleBuilder>()
    private var ordered = emptyList<CandleBuilder>()
    val clock get() = ordered.lastOrNull()?.lastTime
    var candles = emptyList<Candle>()
        private set

    fun add(prints: List<TapePrint>) {
        if (prints.isEmpty()) return
        for (print in prints) {
            val start = print.trade.timeMs.floorDiv(width) * width
            bars.getOrPut(start) { CandleBuilder(start) }.add(print)
        }
        if (ordered.size != bars.size) ordered = bars.keys.sorted().map { bars.getValue(it) }
        candles = ordered.map { it.read() }
    }
}

/** Owned by a single background collector. Only immutable snapshots cross into Compose. */
internal class FlowAccumulator {
    private val prints = ArrayList<TapePrint>()
    private val periods = mutableMapOf<Timeframe, FlowBars>()
    private var sortedPrints: PineSessionPrints? = null
    private var last = TradeBatch(null, TapeStatus.SUBSCRIBING)
    private var engine = OrderFlowEngine(OrderFlowSettings(bubbles = null))
    private val bubbles = LocatedBubbles()
    private var cvd = FlowCvd(Timeframe.M1.millis)
    private var previous: FlowQuery? = null
    private var calibratedMs: Long? = null
    private var nextSample = 33
    private var recent = emptyList<TapePrint>()

    // Called synchronously on the same collector. The new view copies the current
    // tape before the next delta can mutate it, including live prints ahead of history.
    fun seed(): TradeBatch = last.copy(reset = true, added = prints)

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

        // A Pine request can only read this contract's current session. No external history or quotes.
        val needed = query.pine.frames + query.period
        if (rebuild) periods.clear() else periods.keys.retainAll(needed)
        for (period in needed) {
            val existing = periods[period]
            if (existing == null) periods[period] = FlowBars(period.millis).also { it.add(prints) }
            else existing.add(delta.added)
        }
        val chart = periods.getValue(query.period)
        if (rebar) cvd = FlowCvd(query.period.millis)
        val cvdBars = cvd.apply(if (rebar) prints else delta.added, frame.analysis.bars)
        // Freeze a successful estimate for the session. A fresh snapshot or contract
        // invalidates it. On a thin opening tape retry only after the sample doubles.
        if (rebuild) {
            calibratedMs = null
            nextSample = 33
        }
        if (query.sweep && query.bubble?.window == BubbleWindow.MS_5 && query.adjacentMs == null &&
            calibratedMs == null && prints.size >= nextSample) {
            last.contract?.let { calibratedMs = estimateGapMs(prints, it.instrument.tickSize) }
            nextSample = prints.size * 2
        }
        val gapMs = query.adjacentMs ?: calibratedMs ?: 5L
        val qualified = bubbles.update(query, replay, batch, chart.candles, gapMs)
        val ordered = if (query.bySize) qualified.sortedByDescending { it.size } else qualified.asReversed()
        val feeds = query.pine.frames.associateWith { periods.getValue(it).candles }
        val previousPrints = sortedPrints
        sortedPrints = when {
            !query.pine.footprint || last.contract == null -> null
            rebuild || previousPrints == null -> PineSessionPrints.from(prints.map { it.trade })
            else -> previousPrints.append(delta.added.map { it.trade })
        }
        val pineTape = if (query.pine.footprint) last.contract?.let { contract ->
            OrderFlowSnapshot(contract.instrument.executionSymbol, trades = sortedPrints.orEmpty(),
                connected = last.status == TapeStatus.LIVE, startedAtMs = contract.tradingDay.openMs,
                truncated = frame.gap || frame.truncated)
        } else null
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
        return FlowView(query, frame.copy(bubbles = qualified), chart.candles,
            prints.size, recent, ordered, buy, sell, unknown, chart.clock, feeds, pineTape, gapMs, cvdBars)
    }
}

private sealed interface ViewChange {
    data class Settings(val queries: Set<FlowQuery>) : ViewChange
    data class Trades(val batch: TradeBatch) : ViewChange
}

// One cold subscription per symbol. Equal requests share the computed frame. When a
// screen changes its filter or timeframe only its calculation needs to branch off.
internal fun MarketDataSource.splitFlowViews(
    symbol: String, initial: Set<FlowQuery>, requests: Flow<Set<FlowQuery>>,
): Flow<Map<FlowQuery, FlowView>> = flow {
    require(initial.isNotEmpty())
    var models = initial.associateWith { FlowAccumulator() }
    var frames = emptyMap<FlowQuery, FlowView>()
    val tape = if (this@splitFlowViews is SharedTradeFeed) chartTrades(symbol) else trades(symbol)
    merge(tape.map { ViewChange.Trades(it) }, requests.map { ViewChange.Settings(it) })
        .collect { change ->
            when (change) {
                is ViewChange.Trades -> frames = models.mapValues { (q, model) -> model.update(q, change.batch) }
                is ViewChange.Settings -> {
                    if (change.queries.isEmpty() || change.queries == models.keys) return@collect
                    val previous = models
                    val reusable = previous.filterKeys { it !in change.queries }.values.iterator()
                    val seed = previous.values.first().seed()
                    models = change.queries.associateWith { query ->
                        previous[query] ?: if (reusable.hasNext()) reusable.next() else FlowAccumulator()
                    }
                    frames = models.mapValues { (q, model) ->
                        frames[q] ?: model.update(q, if (model in previous.values) null else seed)
                    }
                }
            }
            emit(frames)
        }
}.flowOn(Dispatchers.Default).conflate() // Never conflate unapplied tape changes.

internal fun MarketDataSource.flowViews(symbol: String, initial: FlowQuery, queries: Flow<FlowQuery>): Flow<FlowView> =
    splitFlowViews(symbol, setOf(initial), queries.map { setOf(it) }).map { it.values.single() }
