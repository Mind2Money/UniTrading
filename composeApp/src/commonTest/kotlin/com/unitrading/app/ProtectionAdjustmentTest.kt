package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Previously recorded warnings remain visible when automatic protection replacement is disabled. */
class ProtectionAdjustmentTest {
    @Test fun interruptedRepairRemainsVisibleAfterRestart() = runTest {
        val store = MemorySnapshotStore()
        val item = ProtectionRecovery("broker/a/ES", "broker", "account", "ES")
        val before = ProtectionRecoveries(store, coroutineContext)
        assertTrue(before.begin(item))
        assertTrue(before.unread.value.isEmpty())
        val restarted = ProtectionRecoveries(store, coroutineContext)
        assertEquals(listOf(item), restarted.unread.value)
        assertFalse(restarted.begin(item))
        restarted.dismiss(item)
        assertTrue(ProtectionRecoveries(store, coroutineContext).unread.value.isEmpty())
    }

    @Test fun marketAddReduceAndReversalNeverCancelOrReplaceOldProtection() = runTest {
        val position = Position("a:ES", "ES", Side.BUY, 200, 10_000, 0, stopLoss = 9_900,
            takeProfit = 10_100, marginMicros = 0, stopLossOrderId = "stop", takeProfitOrderId = "target")
        fun leg(id: String, role: OrderRole, price: Long) = PendingOrder(id,
            OrderRequest("ES", Side.SELL, if (role == OrderRole.STOP_LOSS) OrderKind.STOP else OrderKind.LIMIT, 200, price),
            0, role = role, positionId = position.id, ocoGroup = "pair", protectionReplaceable = true)
        val original = AccountSnapshot("a", 0, positions = listOf(position), orders = listOf(
            leg("stop", OrderRole.STOP_LOSS, 9_900), leg("target", OrderRole.TAKE_PROFIT, 10_100)))
        for ((side, lots) in listOf(Side.BUY to 100L, Side.SELL to 100L, Side.SELL to 300L)) {
            val events = mutableListOf<String>()
            val session = object : AccountSession {
                override val account = AccountInfo("a", "test")
                override val state = MutableStateFlow(original)
                override fun preview(request: OrderRequest) = OrderPreview(10_000)
                override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(entryPrice)
                override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = TradeResult(false, "unused")
                override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                    events += "place"
                    assertNull(request.stopLoss)
                    assertNull(request.takeProfit)
                    val signed = 200L + if (request.side == Side.BUY) request.lotsHundredths else -request.lotsHundredths
                    val filled = position.copy(side = if (signed > 0) Side.BUY else Side.SELL, lotsHundredths = kotlin.math.abs(signed))
                    state.value = original.copy(positions = listOf(filled),
                        executions = listOf(Execution("fill", "ES", request.side, request.lotsHundredths, 10_000, 1, "entry")))
                    return TradeResult(true, "accepted", "entry")
                }
                override suspend fun closePosition(requestId: String, positionId: String) = TradeResult(false, "unused")
                override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult { events += "cancel"; return TradeResult(true, "cancelled") }
                override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?): TradeResult {
                    events += "protect"; return TradeResult(true, "protected")
                }
            }
            val broker = object : BrokerPlugin {
                override val descriptor = BrokerDescriptor("test", "test", "test", environment = BrokerEnvironment.REMOTE_DEMO)
                override val capabilities = BrokerCapabilities(hedging = false)
                override val instruments = emptyList<Instrument>()
                override val accounts = listOf(session.account)
                override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
                override val market = MutableStateFlow(MarketSnapshot())
                override fun openSession(accountId: String): AccountSession = session
                override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
            }
            val controller = AccountRiskController(MemorySnapshotStore(), io = coroutineContext)
            val result = controller.guard(broker, session).placeOrder("test", OrderRequest("ES", side, OrderKind.MARKET, lots))
            assertTrue(result.accepted, result.message)
            assertEquals(listOf("place"), events)
            assertEquals(original.orders, session.state.value.orders)
            assertTrue(controller.protectionRecoveries.unread.value.isEmpty())
        }
    }
}
