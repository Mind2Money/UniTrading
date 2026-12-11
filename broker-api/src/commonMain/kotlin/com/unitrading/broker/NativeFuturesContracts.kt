package com.unitrading.broker

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.Serializable

enum class NativeFuturesMode { DISABLED, UNADJUSTED, BACK_ADJUSTED }

data class NativeFuturesProductRule(val exchange: String, val primaryMonths: List<Int>, val lastTradeTime: LocalTime,
    val allowsNonPositiveHistory: Boolean = false, val requiresFirstNotice: Boolean = false,
    val historyLookbackDays: Int = 120, val recentPrefetchDays: Int = historyLookbackDays,
    val rollLookbackTradingDays: Int = 15) {
    init { require(historyLookbackDays > 0 && recentPrefetchDays > 0 && rollLookbackTradingDays > 0) }

    fun isNextMonth(old: DatedFuturesContract, next: DatedFuturesContract): Boolean {
        val index = primaryMonths.indexOf(old.month)
        if (index < 0) return false
        val month = primaryMonths[(index + 1) % primaryMonths.size]
        return next.month == month && next.year == old.year + if (month <= old.month) 1 else 0
    }
}

private val indexFutures = NativeFuturesProductRule("CME", listOf(3, 6, 9, 12), LocalTime(8, 30))
private val nativeProducts = mapOf(
    "ES" to indexFutures, "NQ" to indexFutures, "MES" to indexFutures, "MNQ" to indexFutures,
    "GC" to NativeFuturesProductRule("COMEX", listOf(2, 4, 6, 8, 10, 12), LocalTime(12, 30), requiresFirstNotice = true, historyLookbackDays = 150),
    "CL" to NativeFuturesProductRule("NYMEX", (1..12).toList(), LocalTime(13, 30), allowsNonPositiveHistory = true, historyLookbackDays = 45),
)
val defaultNativeWatchSymbols = listOf("ES1!", "NQ1!", "GC1!", "CL1!")
fun nativeFuturesRule(root: String) = nativeProducts[root]
fun nativeFuturesSymbol(root: String): String? = root.takeIf { it in nativeProducts }?.let { "${it}1!" }
fun nativeFuturesProduct(symbol: String): String? =
    symbol.removeSuffix("1!").takeIf { symbol.endsWith("1!") && it in nativeProducts }

@Serializable
data class FuturesProductId(val exchange: String, val root: String, val timeZone: String) {
    init { require(exchange.isNotBlank() && root.isNotBlank() && timeZone.isNotBlank()) }
}

@Serializable
data class BrokerFuturesId(val brokerId: String, val productId: Long, val maturityId: Long, val contractId: Long, val symbol: String) {
    init { require(brokerId.isNotBlank() && productId > 0 && maturityId > 0 && contractId > 0 && symbol.isNotBlank()) }
}

@Serializable
data class DatedFuturesContract(
    val product: FuturesProductId, val broker: BrokerFuturesId, val year: Int, val month: Int,
    val expirationDate: LocalDate, val lastTradeAt: Long, val priceDecimals: Int, val tickSize: Long,
    val pointValue: Double, val currency: String, val tradable: Boolean,
    val newOrderUntil: Long = lastTradeAt,
) {
    val quarterIndex get() = year * 12 + month
    init {
        require(year in 1970..9999 && month in 1..12 && lastTradeAt > 0 && newOrderUntil in 0..lastTradeAt)
        require(priceDecimals in 0..8 && tickSize > 0 && pointValue.isFinite() && pointValue > 0 && currency.isNotBlank())
    }
}

class FuturesContractRegistry(val product: FuturesProductId, val brokerId: String, val revision: String,
    val checkedAt: Long, val validUntil: Long, contracts: List<DatedFuturesContract>) {
    val contracts = contracts.sortedBy(DatedFuturesContract::quarterIndex)
    private val names = contracts.groupBy { it.broker.symbol }
    init {
        require(revision.isNotBlank() && checkedAt < validUntil && contracts.isNotEmpty())
        val first = this.contracts.first()
        require(contracts.all { it.product == product && it.broker.brokerId == brokerId && it.broker.productId == first.broker.productId &&
            it.priceDecimals == first.priceDecimals && it.tickSize == first.tickSize && it.pointValue == first.pointValue && it.currency == first.currency })
        require(contracts.distinctBy { it.broker.contractId }.size == contracts.size &&
            contracts.distinctBy { it.broker.maturityId }.size == contracts.size && contracts.distinctBy { it.quarterIndex }.size == contracts.size)
    }
    fun bySymbol(symbol: String) = names[symbol]?.let { matches ->
        matches.singleOrNull() ?: matches.singleOrNull { it.tradable && checkedAt < it.lastTradeAt }
    }
    fun isFresh(at: Long) = at in checkedAt until validUntil
}

@Serializable
data class FuturesExchangeSession(val tradingDate: LocalDate, val opensAt: Long, val closesAt: Long,
    val pauses: List<CandleHistorySpan> = emptyList()) {
    init {
        require(opensAt in 0 until closesAt)
        require(pauses.all { it.start > opensAt && it.end in (it.start + 1) until closesAt })
        require(pauses.zipWithNext().all { (left, right) -> left.end <= right.start })
    }

    fun contains(time: Long) = time in opensAt until closesAt && pauses.none { time in it.start until it.end }

    fun candleEnd(start: Long, duration: Long) = minOf(start + duration, closesAt,
        pauses.firstOrNull { it.start > start }?.start ?: closesAt)
}

class FuturesExchangeCalendar(val revision: String, val sessions: List<FuturesExchangeSession>,
    val unknownTradingDates: Set<LocalDate> = emptySet()) {
    private val byDate = sessions.associateBy { it.tradingDate }
    init {
        require(revision.isNotBlank() && sessions.isNotEmpty() && byDate.size == sessions.size)
        require(sessions.zipWithNext().all { (a, b) -> a.tradingDate < b.tradingDate && a.closesAt <= b.opensAt })
        require(unknownTradingDates.none(byDate::containsKey))
    }
    fun session(date: LocalDate) = byDate[date]
    fun previous(date: LocalDate) = sessions.lastOrNull { it.tradingDate < date }
    fun at(ms: Long): FuturesExchangeSession? {
        val i = sessions.binarySearchBy(ms, selector = FuturesExchangeSession::opensAt)
        return sessions.getOrNull(if (i >= 0) i else -i - 2)?.takeIf { it.contains(ms) }
    }
}

enum class NativeRollPhase { PREPARING, SWITCHING, ACTIVE, DEGRADED }

@Serializable
data class NativeContinuousStatus(
    val generation: Long, val phase: NativeRollPhase, val active: BrokerFuturesId? = null, val next: BrokerFuturesId? = null,
    val nextRollAt: Long? = null, val validUntil: Long? = null, val historyRevision: Long = 0, val detail: String? = null,
    val demoOrders: Boolean = false, val backAdjusted: Boolean = false,
) {
    fun executionPin(alias: String, accountId: String): NativeExecutionPin? =
        active?.takeIf { demoOrders && phase == NativeRollPhase.ACTIVE }?.let { NativeExecutionPin(alias, accountId, it, generation) }
}

@Serializable
data class NativeExecutionPin(val alias: String, val accountId: String, val actual: BrokerFuturesId, val generation: Long)

class NativeExecutionRejected(message: String) : IllegalArgumentException(message)

/** A price picked on an adjusted chart is usable only on a bar owned by the execution month. */
fun nativeChartPriceUsesExecutionMonth(timeline: FuturesTimeline?, active: BrokerFuturesId?, frame: Timeframe, barTime: Long?): Boolean {
    if (timeline == null || active == null || barTime == null) return false
    val owner = if (frame.isDaily) timeline.forDate(nativeUtcDate(barTime)) else timeline.at(barTime)
    return owner?.broker == active
}

fun resolveNativeExecution(request: OrderRequest, status: NativeContinuousStatus?, broker: BrokerDescriptor, accountId: String,
    now: Long, currentBrokerId: Long?, realTimeQuote: Boolean, ready: Boolean): BrokerFuturesId {
    fun checkOrder(condition: Boolean, message: String) { if (!condition) throw NativeExecutionRejected(message) }
    val pin = request.nativePin ?: throw NativeExecutionRejected("请重新确认自建连续合约订单")
    val actual = status?.active ?: throw NativeExecutionRejected("当前月份尚未核实")
    checkOrder(broker.environment == BrokerEnvironment.REMOTE_DEMO && status.demoOrders, "自建连续合约订单仅在已启用的 Demo 环境可用")
    checkOrder(status.phase == NativeRollPhase.ACTIVE && ready && status.validUntil?.let { now < it } == true &&
        status.nextRollAt?.let { now < it } != false, "换月映射已失效，请重新确认")
    checkOrder(pin.actual.brokerId == broker.id && pin.accountId == accountId && nativeFuturesProduct(pin.alias) != null &&
        request.sourceSymbol == pin.alias, "账户、券商或连续图表已变化")
    checkOrder(pin.actual == actual && pin.generation == status.generation && currentBrokerId == actual.contractId &&
        request.symbol == actual.symbol, "实际月份或合约 ID 已改变")
    checkOrder(realTimeQuote, "实际月份合约的实时 Bid/Ask 不可用")
    return actual
}
