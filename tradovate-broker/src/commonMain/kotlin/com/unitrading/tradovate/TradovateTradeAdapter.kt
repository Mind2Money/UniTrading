package com.unitrading.tradovate

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Raw exchange prints, distinct from second bars (Seconds) and range bars (Range). */
internal fun tradeChartRequest(symbol: String, openMs: Long) = tradeChartRequest(symbol, openMs, null)

internal fun tradeChartRequest(symbol: String, openMs: Long, beforeMs: Long?) = buildJsonObject {
    put("symbol", symbol)
    putJsonObject("chartDescription") {
        put("underlyingType", "Tick")
        put("elementSize", 1)
        put("elementSizeUnit", "UnderlyingUnits")
        put("withHistogram", false)
    }
    // Only the original subscription omits closestTimestamp. Older pages never request a count
    // that could reach into another trading day. Enforce the exclusive upper bound on receipt.
    putJsonObject("timeRange") {
        put("asFarAsTimestamp", Instant.fromEpochMilliseconds(openMs).toString())
        if (beforeMs != null) put("closestTimestamp", Instant.fromEpochMilliseconds(beforeMs).toString())
    }
}

/** Accessed by the stream's serial decoder only. Stable IDs are deduplicated in TradeWindow.
 * Without IDs, give a boundary millisecond to one source, preserving identical prints within it. */
internal class TradovateTape(val stream: TradeStream, val liveId: String) {
    private var firstLive = Long.MAX_VALUE
    private var lastHistory = Long.MIN_VALUE

    fun live(chart: JsonObject) = stream.offer {
        val packet = parseTradePacket(chart, stream.contract.instrument)
        val trades = packet.trades.filter {
            it.tradeId != null || it.timeMs > lastHistory
        }
        trades.minOfOrNull { it.timeMs }?.let { firstLive = minOf(it, firstLive) }
        packet.copy(trades = trades)
    }

    fun history(rows: List<MarketTrade>, start: Long, before: Long) = stream.offerHistoryPage(start, before) {
        val trades = rows.filter { it.tradeId != null || it.timeMs < firstLive }
        trades.maxOfOrNull { it.timeMs }?.let { lastHistory = maxOf(it, lastHistory) }
        TradePacket(trades)
    }
}

/** Stage a single page until EOH. A malformed or timed-out page can then be replaced safely
 * even on feeds that don't attach trade IDs. No JSON decoding runs under the broker lock. */
internal class TradovateTapePage(val tape: TradovateTape, private val before: Long, lost: Boolean,
    private val from: Long = tape.stream.historyFromMs) {
    private val stream = tape.stream
    private val rows = mutableListOf<MarketTrade>()
    private var invalid = lost
    private val done = CompletableDeferred<TapeReplayStatus>()
    val trades: List<MarketTrade> get() = rows
    // Only read/written under the broker lock. EOH and the first live packet can
    // share a websocket frame and one channel ID, ahead of the serial decoder.
    var ended = false
        private set

    fun abort() { done.cancel() }
    suspend fun await(): TapeReplayStatus =
        withTimeoutOrNull(30_000) { done.await() } ?: TapeReplayStatus.TIMEOUT

    fun receive(chart: JsonObject) {
        val eoh = chart.bool("eoh") == true
        if (eoh) ended = true
        stream.offerHistory {
            if (done.isCompleted) return@offerHistory TradePacket()
            val packet = try { parseTradePacket(chart, stream.contract.instrument) }
                catch (_: IllegalArgumentException) { TradePacket(incomplete = true) }
            invalid = invalid || packet.incomplete
            if (!invalid) packet.trades.filterTo(rows) { trade ->
                trade.timeMs in from until before &&
                    stream.historyIntervals.any { it.contains(trade.timeMs) }
            }
            if (eoh) done.complete(when {
                invalid -> TapeReplayStatus.INVALID
                rows.isEmpty() -> TapeReplayStatus.EMPTY
                else -> TapeReplayStatus.FINISHED
            })
            TradePacket()
        }
    }
}

/** md/getChart Tick stream. b, a and p are independent offsets in ticks from bp, including zero. */
internal fun parseTradePacket(chart: JsonObject, spec: Instrument): TradePacket {
    val rows = chart["tks"] as? JsonArray ?: return TradePacket(incomplete = chart.bool("eoh") != true)
    if (rows.isEmpty()) return TradePacket()
    val base = chart.long("bp") ?: return TradePacket(incomplete = true)
    val time = chart.long("bt") ?: return TradePacket(incomplete = true)
    if (spec.tickSize <= 0 || decimalUnits(chart.str("ts"), spec.priceDecimals) != spec.tickSize)
        return TradePacket(incomplete = true)

    fun price(offset: Long?): Long? {
        offset ?: return null
        return try {
            checkedMultiply(checkedAdd(base, offset), spec.tickSize).takeIf { it > 0 }
        } catch (_: IllegalArgumentException) { null }
    }

    fun decode(row: JsonObject): MarketTrade? {
        val size = row.long("s")?.takeIf { it > 0 } ?: return null
        val at = checkedAdd(time, row.long("t") ?: return null)
        val trade = price(row.long("p")) ?: return null
        val bid = price(row.long("b"))
        val ask = price(row.long("a"))
        val side = when {
            bid == null || ask == null || bid >= ask -> null
            trade >= ask -> Side.BUY
            trade <= bid -> Side.SELL
            else -> null
        }
        return MarketTrade(at, trade, size, side, row.long("id"), bid, ask,
            if (side == null) DirectionSource.UNKNOWN else DirectionSource.BID_ASK_INFERRED)
    }

    val trades = rows.mapNotNull {
        try { (it as? JsonObject)?.let(::decode) } catch (_: IllegalArgumentException) { null }
    }
    return TradePacket(trades, incomplete = trades.size != rows.size)
}
