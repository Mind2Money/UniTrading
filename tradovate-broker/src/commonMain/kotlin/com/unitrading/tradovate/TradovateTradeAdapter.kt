package com.unitrading.tradovate

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Raw exchange prints, distinct from second bars (Seconds) and range bars (Range). */
internal fun tradeChartRequest(symbol: String, openMs: Long) = buildJsonObject {
    put("symbol", symbol)
    putJsonObject("chartDescription") {
        put("underlyingType", "Tick")
        put("elementSize", 1)
        put("elementSizeUnit", "UnderlyingUnits")
        put("withHistogram", false)
    }
    // Omitting closestTimestamp keeps the live leg open. Never fill a count from an older day.
    putJsonObject("timeRange") { put("asFarAsTimestamp", Instant.fromEpochMilliseconds(openMs).toString()) }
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
