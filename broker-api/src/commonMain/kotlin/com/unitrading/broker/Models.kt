package com.unitrading.broker

import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

@Serializable
enum class Side { BUY, SELL }
@Serializable
enum class OrderKind { MARKET, LIMIT, STOP }
/**
 * Bar interval in seconds. Whole days are multiples of 86400, and an interval that is not a whole number of minutes is a
 * second interval. Equality is by length, so custom intervals compare with presets. An interval is built with [ofSeconds],
 * [ofMinutes] or [of], never from a bare number, so no call can pass minutes where seconds are meant.
 */
@Serializable
@ConsistentCopyVisibility
data class Timeframe private constructor(val seconds: Int) {
    init { require(seconds in 1..MAX_SECONDS) { "周期必须在 1 秒到 ${MAX_SECONDS / DAY} 天之间" } }
    val millis: Long get() = seconds * 1_000L
    /** Daily and longer bars: they carry a date, not a time of day. */
    val isDaily: Boolean get() = seconds % DAY == 0
    /** A second interval: brokers serve it with their second bars, and its times are shown to the second. */
    val isSeconds: Boolean get() = seconds % MINUTE != 0
    /**
     * A stable name for keys and tags: the number of minutes for a whole-minute interval, as before second intervals
     * existed, and the seconds with an `s` otherwise.
     */
    val id: String get() = if (isSeconds) "${seconds}s" else "${seconds / MINUTE}"
    val label: String get() = when {
        seconds == WEEK -> "1周"
        isDaily -> "${seconds / DAY}天"
        seconds % HOUR == 0 -> "${seconds / HOUR}小时"
        isSeconds -> "${seconds}秒"
        else -> "${seconds / MINUTE}分钟"
    }
    companion object {
        const val MINUTE = 60
        const val HOUR = 3_600
        const val DAY = 86_400
        const val WEEK = 7 * DAY
        const val MAX_SECONDS = DAY * 366
        fun ofSeconds(seconds: Int) = Timeframe(seconds)
        fun ofMinutes(minutes: Int): Timeframe {
            require(minutes in 1..MAX_SECONDS / MINUTE) { "周期必须在 1 秒到 ${MAX_SECONDS / DAY} 天之间" }
            return Timeframe(minutes * MINUTE)
        }
        val M1 = ofMinutes(1)
        val M5 = ofMinutes(5)
        val M15 = ofMinutes(15)
        val H1 = ofMinutes(60)
        val D1 = ofMinutes(1440)
        val W1 = ofSeconds(WEEK)
        /** Dropdown presets grouped by unit: seconds, minutes, hours, days, weeks. */
        val presets: List<Timeframe> = listOf(1, 5, 10, 15, 30).map(::ofSeconds) +
            listOf(1, 2, 3, 5, 10, 15, 30, 45, 60, 120, 180, 240, 360, 480, 720, 1440).map(::ofMinutes) + W1
        val defaultFavorites: List<Timeframe> = listOf(M1, M5, M15, H1)
        /** [count] units of [unitSeconds] (1, [MINUTE], [HOUR] or [DAY]), or null when outside the supported range. */
        fun of(count: Int, unitSeconds: Int): Timeframe? {
            if (count <= 0 || unitSeconds <= 0 || count > MAX_SECONDS / unitSeconds) return null
            return Timeframe(count * unitSeconds)
        }
    }
}

@Serializable
data class FuturesContractSpec(
    val productCode: String?,
    val exchange: String?,
    val pointValue: Double,
    /** Expiration date reported by broker reference data, in the exchange calendar. */
    val expirationDate: LocalDate? = null,
)

@Serializable
data class Instrument(
    val symbol: String,
    val name: String,
    val category: String,
    val priceDecimals: Int,
    val tickSize: Long = 1,
    val tickValueMicrosPerLot: Long,
    val minLotsHundredths: Long = 1,
    val maxLotsHundredths: Long = 10_000,
    val lotStepHundredths: Long = 1,
    val leverage: Int = 100,
    val minStopTicks: Long = 10,
    val commissionMicrosPerLot: Long = 0,
    val currency: String = "USD",
    val quantityUnit: String = "手",
    val quantityDecimals: Int = 2,
    val displayPriceDecimals: Int = priceDecimals,
    val estimatesIncludeFees: Boolean = true,
    /** Continuous series are chart symbols; orders must name their resolved dated contract. */
    val isContinuous: Boolean = false,
    val tradeSymbol: String? = null,
    /** Per-symbol resolution progress/failure, independent of connection notifications. */
    val tradeSymbolStatus: String? = null,
    /** Last volume-confirmed dated contract, kept for Bid/Ask display while unconfirmed; never an order symbol. */
    val quoteSymbol: String? = null,
    /** Broker contract metadata. Older snapshots retain their price/quantity encoding. */
    val futures: FuturesContractSpec? = null,
) {
    val isFutures: Boolean get() = futures != null || isContinuous ||
        category.substringBefore('·').trim().lowercase() in futuresCategories
    val executionSymbol: String? get() = if (isContinuous) tradeSymbol else symbol
    val executionLabel: String get() = executionSymbol ?: tradeSymbolStatus ?: "主力待确认"
    /** Contract whose quotes a watch list shows; equals [executionSymbol] whenever the mapping is confirmed. */
    val priceSymbol: String? get() = executionSymbol ?: quoteSymbol?.takeIf { isContinuous }
    fun formatPrice(price: Long): String {
        val full = formatFixed(price, priceDecimals)
        if (displayPriceDecimals >= priceDecimals) return full
        val trimmed = full.trimEnd('0').trimEnd('.')
        val parts = trimmed.split('.')
        return if (displayPriceDecimals == 0 && parts.size == 1) trimmed
            else parts[0] + "." + parts.getOrElse(1) { "" }.padEnd(displayPriceDecimals, '0')
    }
    fun parsePrice(text: String) = parseFixed(text, priceDecimals)
    fun formatQuantity(value: Long) = if (quantityDecimals == 0) (value / 100).toString() else formatFixed(value, 2)
    fun parseQuantity(text: String): Long? = if (quantityDecimals == 0) parseFixed(text, 0)?.let { runCatching { checkedMultiply(it, 100) }.getOrNull() } else parseFixed(text, 2)
}

private val futuresCategories = setOf("期货", "期货合约", "连续合约", "future", "futures")

@Serializable
data class Quote(
    val bid: Long, val ask: Long, val timeMs: Long,
    /** Last trade and exchange settlement reference in the same price units; null when unavailable. */
    val lastTrade: Long? = null, val settlement: Long? = null,
)

/** A snapshot of the first local reservation to expire, independent of telemetry. */
data class CapacityQuota(val used: Int, val limit: Int, val nextReleaseMs: Long)
data class OrderCapacity(val maximumLotsHundredths: Long? = null, val message: String? = null,
    val localQuota: CapacityQuota? = null)
@Serializable
data class Candle(val timeMs: Long, val open: Long, val high: Long, val low: Long, val close: Long, val volume: Long? = null)
@Serializable
enum class BrokerEnvironment(val label: String, val live: Boolean = false) {
    LOCAL_DEMO("本地模拟"), REMOTE_DEMO("Tradovate Demo"), LIVE("Tradovate Live · 真实账户", true),
    RITHMIC_TEST("Rithmic Test"), RITHMIC_PAPER("Rithmic Paper Trading"), RITHMIC_LIVE("Rithmic Live · 真实账户", true),
    HYPERPROP("Hyperprop · 账户", true);
    /** Server-backed environments; local demos are the only ones that are not. */
    val remote: Boolean get() = this != LOCAL_DEMO
}
@Serializable
data class BrokerDescriptor(val id: String, val name: String, val description: String, val simulated: Boolean = true,
    val environment: BrokerEnvironment = if (simulated) BrokerEnvironment.LOCAL_DEMO else BrokerEnvironment.LIVE)
data class BrokerCatalog(val instruments: List<Instrument>, val accounts: List<AccountInfo>)
@Serializable
data class BrokerCapabilities(
    val orderKinds: Set<OrderKind> = OrderKind.entries.toSet(),
    val modifyProtection: Boolean = true,
    val modifyPendingOrders: Boolean = true,
    val hedging: Boolean = true,
    val resynchronize: Boolean = false,
    val addProtection: Boolean = true,
    val removeProtection: Boolean = true,
    val atomicProtectionEdit: Boolean = true,
    /** A pending entry's stop loss and take profit can move before it fills; add/remove/atomic rules as for positions. */
    val modifyPendingProtection: Boolean = true,
    /** A [PendingOrder.standaloneEditable] order can change its quantity as well as its price. */
    val modifyOrderQuantity: Boolean = false,
    /**
     * A stop loss or take profit can be added to a position after entry, as a plain stop or limit order, and the two stand
     * as one OCO pair at the broker. Adding the second line replaces the first with the pair, so a change that adds a line
     * may move the other one in the same step, whatever [atomicProtectionEdit] says. Pending entries still follow
     * [addProtection].
     */
    val ocoProtection: Boolean = false,
    /**
     * The broker reports an account's day P&L together with its own trading day ([DailyPnl.tradingDay]). The P&L lock
     * needs both: without the trading day it could neither trigger nor tell when the locked day has ended.
     */
    val tradingDayPnl: Boolean = false,
    /**
     * The broker keeps a pending entry's stop loss and take profit at the same distance from it when its price changes:
     * moving the entry moves them too. Elsewhere they stay at the prices they had.
     */
    val bracketsFollowEntry: Boolean = false,
    /** The broker adapter can request one-second historical bars; availability still depends on the contract and range. */
    val secondHistory: Boolean = false,
    /** Local daily lock, freeze and automatic flatten may be disabled independently of P&L reporting. */
    val allowLocalPnlRules: Boolean = true,
) {
    /** Whether an open position can take a stop loss or take profit it does not have yet. */
    val addPositionProtection: Boolean get() = addProtection || ocoProtection
}
@Serializable
data class AccountInfo(val id: String, val name: String, val currency: String = "USD", val readOnly: Boolean = false)
/** Display-only exchange hours keyed by the dated quote contract, scoped to one market connection. */
data class MarketSessionCalendar(
    val ready: Boolean,
    val byContract: Map<String, List<CmeElectronicSession>>,
)

@Serializable
data class MarketSnapshot(
    val quotes: Map<String, Quote> = emptyMap(),
    val simulatedTimeMs: Long = 0,
    val revision: Long = 0,
    val connected: Boolean = true,
    val statusMessage: String = "",
    val tradingReady: Boolean = true,
    /** A recent account-connection round-trip time, unavailable when null. */
    val connectionLatencyMs: Long? = null,
    @kotlinx.serialization.Transient val sessionCalendar: MarketSessionCalendar? = null,
)
@Serializable
data class OrderRequest(
    val symbol: String,
    val side: Side,
    val kind: OrderKind,
    val lotsHundredths: Long,
    val entryPrice: Long? = null,
    val stopLoss: Long? = null,
    val takeProfit: Long? = null,
    /** Pins the reviewed continuous-to-dated mapping; never sent to the broker's order endpoint. */
    val sourceSymbol: String? = null,
    /** Local origin used by the account risk guard; never sent to a broker order endpoint. */
    val fromPositionDrawing: Boolean = false,
)
@Serializable
data class OrderPreview(
    val entryPrice: Long?,
    val marginMicros: Long = 0,
    val feesMicros: Long = 0,
    val stopLossPnlMicros: Long? = null,
    val takeProfitPnlMicros: Long? = null,
    val errors: List<String> = emptyList(),
    val quoteRevision: Long = 0,
    val marginKnown: Boolean = true,
    val feesKnown: Boolean = true,
    val warnings: List<String> = emptyList(),
) { val valid: Boolean get() = errors.isEmpty() && entryPrice != null }

@Serializable
data class Position(
    val id: String,
    val symbol: String,
    val side: Side,
    val lotsHundredths: Long,
    val entryPrice: Long,
    val openedAtMs: Long,
    val stopLoss: Long? = null,
    val takeProfit: Long? = null,
    val marginMicros: Long,
    val entryFeeMicros: Long = 0,
    val version: Long = 1,
    val protectionEditable: Boolean = true,
    val feesKnown: Boolean = true,
    val stopLossOrderId: String? = null,
    val takeProfitOrderId: String? = null,
    val protectionRevision: String? = null,
    val protectionNote: String? = null,
)
@Serializable
enum class OrderRole { ENTRY, STOP_LOSS, TAKE_PROFIT, UNRESOLVED }
@Serializable
data class PendingOrder(
    val id: String,
    val request: OrderRequest,
    val createdAtMs: Long,
    val version: Long = 1,
    val role: OrderRole = OrderRole.ENTRY,
    /** The position a stop loss or take profit protects. Set even when [editable] is false because several orders share that position. */
    val positionId: String? = null,
    val editable: Boolean = true,
    val note: String? = null,
    val filledLotsHundredths: Long = 0,
    /**
     * Separate bracket orders holding an entry's request.stopLoss / takeProfit, where the broker keeps them apart. While
     * the entry has not filled, the orders they name wait for it: they cannot fill before it does, and then only take
     * back what it added, so the app leaves them out of the account's exposure until then.
     */
    val stopLossOrderId: String? = null,
    val takeProfitOrderId: String? = null,
    /** Whether an entry's stop loss and take profit can be moved before it fills. */
    val protectionEditable: Boolean = true,
    /**
     * Whether this order can change on its own, by its id, apart from the position or entry it may belong to: its price,
     * and its quantity where the broker has [BrokerCapabilities.modifyOrderQuantity]. Set for a stop or target the broker
     * could not pair, or whose pairing keeps its position's protection locked.
     */
    val standaloneEditable: Boolean = false,
    /**
     * Orders that share it cancel each other once one fills (a bracket's stop and target), so at most one of them fills;
     * null when the broker does not say. Where a bracket has several targets, a filled one takes its lots off the stop,
     * so of one group no more fills than the larger of its stops' and its targets' lots.
     */
    val ocoGroup: String? = null,
    /** True only when the broker explicitly says this working order cannot increase or reverse a position. */
    val reduceOnly: Boolean = false,
) {
    val isProtection: Boolean get() = role == OrderRole.STOP_LOSS || role == OrderRole.TAKE_PROFIT
    /** A quantity replacement must not detach exits or change a partially filled or linked order. */
    val editableEntrySize: Boolean get() = role == OrderRole.ENTRY && editable && !reduceOnly &&
        filledLotsHundredths == 0L && positionId == null && ocoGroup == null && !standaloneEditable &&
        (request.kind == OrderKind.LIMIT || request.kind == OrderKind.STOP) && request.entryPrice != null &&
        request.stopLoss == null && request.takeProfit == null && stopLossOrderId == null && takeProfitOrderId == null
}
@Serializable
data class ClosedTrade(
    val id: String,
    val positionId: String,
    val symbol: String,
    val side: Side,
    val lotsHundredths: Long,
    val entryPrice: Long,
    val exitPrice: Long,
    val openedAtMs: Long,
    val closedAtMs: Long,
    val netPnlMicros: Long?,
    val reason: String,
    val grossPnlMicros: Long? = null,
    val feesMicros: Long? = null,
    val directionKnown: Boolean = true,
    /** Optional for old cache rows and providers without a verified pair. */
    val evidence: TradeEvidence? = null,
)
/** Original executions retain their full sizes. ClosedTrade.lotsHundredths is this match's allocation.
 * When directionKnown is false the two legs are buy and sell, not a claim about entry order. */
@Serializable
data class TradeEvidence(val first: Execution, val second: Execution, val source: TradeMatch)
@Serializable
enum class TradeMatch { TDV_PAIR, RITHMIC_BRACKET, RITHMIC_FIFO, STATEMENT }
@Serializable
data class ActivityEvent(val timeMs: Long, val message: String)
@Serializable
data class Execution(val id: String, val symbol: String, val side: Side, val lotsHundredths: Long, val price: Long, val timeMs: Long, val orderId: String,
    /** False for raw fills whose action the broker did not identify. */
    val sideKnown: Boolean = true,
    /** Explicit ISO trading date from the broker, never inferred from UTC fill time. */
    val tradingDay: String? = null)
@Serializable
data class DailyPnl(
    val totalMicros: Long,
    val realizedMicros: Long? = null,
    val openMicros: Long? = null,
    /** Broker session date, never inferred from the device's calendar. */
    val tradingDay: String? = null,
    /** Time the authoritative snapshot was received. */
    val updatedAtMs: Long,
)
@Serializable
data class AccountSnapshot(
    val accountId: String,
    val balanceMicros: Long,
    val equityMicros: Long = balanceMicros,
    val marginMicros: Long = 0,
    val positions: List<Position> = emptyList(),
    val orders: List<PendingOrder> = emptyList(),
    val trades: List<ClosedTrade> = emptyList(),
    val events: List<ActivityEvent> = emptyList(),
    val executions: List<Execution> = emptyList(),
    val balanceKnown: Boolean = true,
    val equityKnown: Boolean = true,
    val marginKnown: Boolean = true,
    val equityEstimated: Boolean = false,
    val dailyPnl: DailyPnl? = null,
    /** The broker's drawdown line and the room above it; null for an account without a known rule. */
    val drawdown: AccountDrawdown? = null,
    /** Changes when a broker-reported order-capacity rule changes, even if holdings did not. */
    val orderCapacityRevision: String? = null,
    /** A broker row lacking a price or instrument must not make the account appear flat for post-close cleanup. */
    val holdingsComplete: Boolean = true,
    /** False when balanceMicros is only a display fallback pending the broker's account balance update. */
    @kotlinx.serialization.Transient val balanceConfirmed: Boolean = true,
) {
    val freeMarginMicros: Long get() = equityMicros - marginMicros
    val floatingPnlMicros: Long get() = equityMicros - balanceMicros
}
@Serializable
enum class CommandOutcome { ACCEPTED, REJECTED, UNKNOWN, NOT_SENT }
@Serializable
data class TradeResult(val accepted: Boolean, val message: String, val entityId: String? = null,
    val outcome: CommandOutcome = if (accepted) CommandOutcome.ACCEPTED else CommandOutcome.REJECTED)
