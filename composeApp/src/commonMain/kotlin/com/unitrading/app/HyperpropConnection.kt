package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow

internal const val HYPERPROP_BROKER_ID = "hyperprop-personal"

/** A connected trading account which cannot be used until a market feed has been chosen explicitly. */
internal class HyperpropUnboundBroker(private var personal: HyperpropPersonalSession?) : BrokerPlugin {
    override val descriptor = BrokerDescriptor(HYPERPROP_BROKER_ID, "Hyperprop", "请选择 TDV 或 Rithmic 行情来源", false, BrokerEnvironment.HYPERPROP)
    override val capabilities = BrokerCapabilities(orderKinds = emptySet(), modifyProtection = false, modifyPendingOrders = false)
    override val instruments = emptyList<Instrument>()
    override val accounts = requireNotNull(personal).check.accounts.map {
        AccountInfo(it.id, listOfNotNull(it.number, it.firm).joinToString(" · "), readOnly = true)
    }
    override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
    override val market = MutableStateFlow(MarketSnapshot(connected = false, tradingReady = false, statusMessage = "请选择行情数据源"))
    private val snapshots = accounts.associate { it.id to MutableStateFlow(AccountSnapshot(it.id, 0, balanceKnown = false, equityKnown = false, marginKnown = false)) }
    override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
    override fun openSession(accountId: String): AccountSession {
        val account = accounts.first { it.id == accountId }
        return object : AccountSession {
            override val account = account
            override val state = snapshots.getValue(accountId)
            override fun preview(request: OrderRequest) = OrderPreview(null, errors = listOf("请选择行情数据源"))
            override fun previewOrderModification(orderId: String, entryPrice: Long) = preview(OrderRequest("", Side.BUY, OrderKind.MARKET, 0))
            override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = refused()
            override suspend fun placeOrder(requestId: String, request: OrderRequest) = refused()
            override suspend fun closePosition(requestId: String, positionId: String) = refused()
            override suspend fun cancelOrder(requestId: String, orderId: String) = refused()
            override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) = refused()
            private fun refused() = TradeResult(false, "请选择行情数据源后操作")
        }
    }
    internal fun takeSession(): HyperpropPersonalSession = requireNotNull(personal).also { personal = null }
    override fun disconnect() { personal?.close(); personal = null }
}

/** Only genuine, currently registered TDV/Rithmic logins may supply a Hyperprop chart. */
internal fun hyperpropSources(plugins: List<BrokerPlugin>): List<BrokerPlugin> = plugins.filter {
    it.descriptor.environment in setOf(BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.LIVE,
        BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER, BrokerEnvironment.RITHMIC_LIVE)
}

/** Replace the bound feed without closing its trading session or disconnecting either TDV/Rithmic login. */
internal suspend fun bindHyperpropSource(registry: BrokerRegistry, source: BrokerPlugin, sourceAccountId: String): HyperpropChartBroker {
    require(hyperpropSources(registry.plugins).any { it === source }) { "行情数据源已断开，请重新选择" }
    require(source.market.value.connected) { "行情数据源尚未连接" }
    require(source.catalog.value.accounts.any { it.id == sourceAccountId }) { "行情数据源账户已变化，请重新选择" }
    val old = registry.plugins.firstOrNull { it.descriptor.id == HYPERPROP_BROKER_ID }
        ?: throw IllegalArgumentException("请先在设置中连接 Hyperprop")
    val personal = when (old) {
        is HyperpropUnboundBroker -> old.takeSession()
        is HyperpropChartBroker -> old.takeSession()
        else -> throw IllegalArgumentException("Hyperprop 连接状态异常，请重新连接")
    }
    if (hyperpropSources(registry.plugins).none { it === source } || !source.market.value.connected ||
        source.catalog.value.accounts.none { it.id == sourceAccountId }) {
        registry.register(HyperpropUnboundBroker(personal))
        throw IllegalArgumentException("行情数据源已断开，请重新选择")
    }
    val next = HyperpropChartBroker(source, personal,
        sourceAvailable = { registry.plugins.any { it === source } && source.catalog.value.accounts.any { it.id == sourceAccountId } },
        sourceAccountId = sourceAccountId)
    registry.register(next)
    return next
}
