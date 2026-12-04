package com.unitrading.ui

import com.unitrading.app.ArchivedReplayHistory
import com.unitrading.app.ReplayHistoryArchive
import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * A remote-style broker for chart order tests: two contracts with bars between 5480 and 5520 around a 5500.00 / 5500.25
 * quote, an empty account, and a record of every order sent and of the charts asked to stay live. Nothing leaves the process.
 */
internal class OfflineOrderBroker(private val replaySymbols: Boolean = false) : BrokerPlugin {
    private val front = Instrument("TESTZ6", "Offline futures", "离线测试", 2, 25, 1_250_000, minLotsHundredths = 100,
        lotStepHundredths = 100, quantityUnit = "张", quantityDecimals = 0, estimatesIncludeFees = false)
    private val second = front.copy(symbol = "OTHRZ6", name = "Other offline futures")
    val spec = if (replaySymbols) front.copy(symbol = "@MES", isContinuous = true, tradeSymbol = front.symbol) else front
    val time = if (replaySymbols) 1_796_243_040_000L else 1_798_589_000_000L
    override val descriptor = BrokerDescriptor("offline-orders", "离线下单测试", "Only synthetic fixtures", true, BrokerEnvironment.REMOTE_DEMO)
    override val capabilities = BrokerCapabilities(hedging = false)
    /** A second contract, for a chart that shows another symbol. */
    val other = if (replaySymbols) second.copy(symbol = "@MNQ", isContinuous = true, tradeSymbol = second.symbol) else second
    override val instruments = if (replaySymbols) listOf(spec, other, front, second, front.copy(symbol = "@TEST", isContinuous = true)) else listOf(spec, other)
    val replayArchive = object : ReplayHistoryArchive {
        override suspend fun firstMinute(symbol: String): Long? = when (symbol) {
            "@MES" -> 1_793_491_200_000L // 2026-11-01 in Shanghai
            "@MNQ" -> 1_793_577_600_000L
            else -> null
        }
        override suspend fun read(symbol: String, frame: Timeframe, priceDecimals: Int, range: CandleHistorySpan) =
            ArchivedReplayHistory()
    }
    override val accounts = listOf(AccountInfo("100", "离线测试账户"))
    override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
    override val market = MutableStateFlow(MarketSnapshot(instruments.associate { it.symbol to Quote(550000, 550025, time) }, time, connected = true))
    val placed = mutableListOf<OrderRequest>()
    /** The charts the screen asked to keep live, the one being worked on first; one entry for each time it asked. */
    val watched = mutableListOf<List<Pair<String, Timeframe>>>()
    val quoteWatches = mutableListOf<Set<String>>()
    private val liveBars = mutableMapOf<Pair<String, Timeframe>, List<Candle>>()
    override fun watchQuotes(symbols: Set<String>) { quoteWatches += symbols.toSet() }
    override fun watchAll(series: List<Pair<String, Timeframe>>) { watched += series }
    /** What the broker's own check answers; an error stands for any order it would refuse. */
    var refusal: String? = null
    override fun history(symbol: String, timeframe: Timeframe) = liveBars[symbol to timeframe] ?: (0..100).map { i ->
        val close = 550000L + (i % 9 - 4) * 500
        Candle(time - (100 - i + if (replaySymbols) 180 else 0) * timeframe.millis, close, close + 50, close - 50, close)
    }
    /** Simulate a broker that only delivers live bar updates to currently subscribed series. */
    fun deliverBar(series: Pair<String, Timeframe>, close: Long): Boolean {
        if (series !in watched.lastOrNull().orEmpty()) return false
        val previous = history(series.first, series.second)
        val last = previous.last()
        liveBars[series] = previous.dropLast(1) + last.copy(high = maxOf(last.high, close), low = minOf(last.low, close), close = close)
        market.value = market.value.copy(revision = market.value.revision + 1)
        return true
    }
    override fun openSession(accountId: String) = object : AccountSession {
        override val account = accounts.single()
        override val state = MutableStateFlow(AccountSnapshot("100", 25_000_000_000))
        override fun preview(request: OrderRequest): OrderPreview {
            refusal?.let { return OrderPreview(null, errors = listOf(it), marginKnown = false, feesKnown = false) }
            val marketable = market.value.quotes[request.symbol]?.let(request::isMarketableLimit) == true
            return OrderPreview(request.entryPrice ?: 550025, marginKnown = false, feesKnown = false,
                warnings = if (marketable) listOf(MARKETABLE_LIMIT_WARNING) else emptyList())
        }
        override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(null, errors = listOf("unused"))
        override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = TradeResult(false, "unused")
        override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) = TradeResult(false, "unused")
        override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult { placed += request; return TradeResult(true, "离线订单已接受") }
        override suspend fun closePosition(requestId: String, positionId: String) = TradeResult(false, "unused")
        override suspend fun cancelOrder(requestId: String, orderId: String) = TradeResult(false, "unused")
    }
}
