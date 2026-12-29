package com.unitrading.broker.orderflow

import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

data class OrderFlowSettings(
    val timeframe: Timeframe = Timeframe.M1,
    val ticksPerLevel: Long = 1,
    val bubbles: BubbleSettings? = BubbleSettings(),
) {
    init { require(ticksPerLevel > 0) }
}

data class OrderFlowFrame(
    val contract: TradeContract?,
    val status: TapeStatus,
    val analysis: OrderFlowAnalysis,
    val bubbles: List<TradeBubble>,
    val truncated: Boolean,
    val gap: Boolean,
)

/** One rolling calculation per view configuration, with no provider-specific protocol dependencies. */
class OrderFlowEngine(private val settings: OrderFlowSettings = OrderFlowSettings()) {
    private var contract: TradeContract? = null
    private var profile: RollingProfile? = null
    private val bubbles = settings.bubbles?.let(::BubbleEngine)

    fun apply(batch: TradeBatch): OrderFlowFrame {
        if (batch.reset || contract != batch.contract) {
            contract = batch.contract
            profile = batch.contract?.let {
                RollingProfile(settings.timeframe, settings.ticksPerLevel, it.instrument.tickSize)
            }
        }
        val current = profile
        if (current != null) {
            batch.removed.forEach { current.change(it.trade, remove = true) }
            batch.added.forEach { current.change(it.trade) }
        }
        return OrderFlowFrame(contract, batch.status, current?.snapshot(barLimit = Int.MAX_VALUE) ?: OrderFlowAnalysis(),
            bubbles?.apply(batch).orEmpty(), batch.truncated, batch.gap)
    }
}

/** Each collector sees a consistent profile and bubble set for exactly the same tape revision. */
fun MarketDataSource.orderFlow(symbol: String, settings: OrderFlowSettings = OrderFlowSettings()): Flow<OrderFlowFrame> =
    flow {
        val engine = OrderFlowEngine(settings)
        trades(symbol).collect { emit(engine.apply(it)) }
    }
