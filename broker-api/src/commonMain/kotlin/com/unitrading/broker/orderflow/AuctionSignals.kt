package com.unitrading.broker.orderflow

import com.unitrading.broker.FootprintBar
import com.unitrading.broker.ProfileLevel

enum class AuctionKind { ABSORPTION, EXHAUSTION, UNFINISHED }

/** A candidate at the actual high or low, not evidence of any particular resting order. */
data class AuctionSignal(val price: Long, val atHigh: Boolean, val kind: AuctionKind)

/**
 * Use the trade candle for this bar. A merged row cannot tell us what traded at the exact extreme.
 * While a bar is live, the close is its last print and these candidates can disappear.
 */
fun auctionSignals(
    bar: FootprintBar,
    high: Long,
    low: Long,
    close: Long,
    tickSize: Long,
    ticksPerLevel: Long = 1,
    minimumVolume: Long = 10,
): List<AuctionSignal> {
    require(tickSize > 0 && ticksPerLevel > 0 && minimumVolume > 0)
    val rows = bar.levels // occupied prices, ascending
    if (ticksPerLevel != 1L || rows.size < 2 || low <= 0 || high <= low || close !in low..high ||
        low % tickSize != 0L || high % tickSize != 0L || close % tickSize != 0L ||
        rows.first().price != low || rows.last().price != high) return emptyList()

    fun edge(extreme: ProfileLevel, inside: ProfileLevel, atHigh: Boolean): AuctionSignal? {
        // Never substitute a distant price, an empty row or unknown-side volume for an opposing trade.
        val distance = if (atHigh) high - inside.price else inside.price - low
        if (distance != tickSize || extreme.unknownVolume != 0L || inside.unknownVolume != 0L ||
            (inside.buyVolume == 0L && inside.sellVolume == 0L)) return null

        if (extreme.buyVolume > 0 && extreme.sellVolume > 0)
            return AuctionSignal(extreme.price, atHigh, AuctionKind.UNFINISHED)

        // After a one-sided test, require a retreat of at least one tick and a real baseline.
        val volume = if (atHigh) extreme.buyVolume else extreme.sellVolume
        val baseline = if (atHigh) inside.buyVolume else inside.sellVolume
        if (close == extreme.price || volume <= 0 || baseline <= 0) return null
        val kind = when {
            // Divide the larger operand to keep the threshold exact without overflowing Long.
            volume >= minimumVolume && volume / 2 >= baseline -> AuctionKind.ABSORPTION
            baseline >= minimumVolume && volume <= baseline / 4 -> AuctionKind.EXHAUSTION
            else -> return null
        }
        return AuctionSignal(extreme.price, atHigh, kind)
    }

    return listOfNotNull(
        edge(rows.first(), rows[1], atHigh = false),
        edge(rows.last(), rows[rows.lastIndex - 1], atHigh = true),
    )
}
