package com.unitrading.broker

/** Exchange-reported contracts, independent of this user's account fills. Null side means unknown. */
data class MarketTrade(
    val timeMs: Long,
    val price: Long,
    val size: Long,
    val aggressor: Side? = null,
    val tradeId: Long? = null,
    val bid: Long? = null,
    val ask: Long? = null,
    val directionSource: DirectionSource = if (aggressor == null) DirectionSource.UNKNOWN else DirectionSource.NATIVE,
    /** Exchange timestamp in microseconds when supplied. Null keeps millisecond providers unchanged. */
    val timeUs: Long?,
) {
    constructor(
        timeMs: Long, price: Long, size: Long, aggressor: Side? = null, tradeId: Long? = null,
        bid: Long? = null, ask: Long? = null,
        directionSource: DirectionSource = if (aggressor == null) DirectionSource.UNKNOWN else DirectionSource.NATIVE,
    ) : this(timeMs, price, size, aggressor, tradeId, bid, ask, directionSource, null)

    // Keep the original JVM constructor and its default-argument bridge for existing tape readers.
    constructor(timeMs: Long, price: Long, size: Long, aggressor: Side? = null) :
        this(timeMs, price, size, aggressor, tradeId = null)

    init { require((aggressor == null) == (directionSource == DirectionSource.UNKNOWN)) }
}

enum class DirectionSource { NATIVE, BID_ASK_INFERRED, UNKNOWN }

data class DepthLevel(val price: Long, val size: Long)

enum class DepthStatus { WAITING, AVAILABLE, UNAVAILABLE }

/** A bounded, contiguous live window. It never contains reconstructed OHLCV or historical fills. */
data class OrderFlowSnapshot(
    val symbol: String? = null,
    val trades: List<MarketTrade> = emptyList(),
    val bids: List<DepthLevel> = emptyList(),
    val asks: List<DepthLevel> = emptyList(),
    val bestBid: DepthLevel? = null,
    val bestAsk: DepthLevel? = null,
    val depthStatus: DepthStatus = DepthStatus.WAITING,
    val connected: Boolean = false,
    val startedAtMs: Long? = null,
    val truncated: Boolean = false,
    val statusMessage: String = "等待订阅",
)
