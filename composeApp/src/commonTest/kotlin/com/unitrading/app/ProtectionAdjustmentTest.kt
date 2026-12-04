package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ProtectionAdjustmentTest {
    private val position = Position("a:ES", "ES", Side.BUY, 200, 10_000, 0, stopLoss = 9_900,
        takeProfit = 10_100, marginMicros = 0, stopLossOrderId = "stop", takeProfitOrderId = "target")
    private fun leg(id: String, role: OrderRole, price: Long, quantity: Long = 200) = PendingOrder(id,
        OrderRequest("ES", Side.SELL, if (role == OrderRole.STOP_LOSS) OrderKind.STOP else OrderKind.LIMIT, quantity, price),
        0, role = role, positionId = position.id, ocoGroup = "pair", protectionReplaceable = true)
    private val stop = leg("stop", OrderRole.STOP_LOSS, 9_900)
    private val target = leg("target", OrderRole.TAKE_PROFIT, 10_100)
    private val initial = AccountSnapshot("a", 0, positions = listOf(position), orders = listOf(stop, target))
    private val add = OrderRequest("ES", Side.BUY, OrderKind.MARKET, 100)

    private class Session(initial: AccountSnapshot) : AccountSession {
        override val account = AccountInfo("a", "test")
        override val state = MutableStateFlow(initial)
        val confirmed = mutableSetOf<String>()
        var place: suspend (String, OrderRequest) -> TradeResult = { _, _ -> TradeResult(false, "unused") }
        var cancel: suspend (String, String) -> TradeResult = { _, _ -> TradeResult(false, "unused") }
        var protect: suspend (String, String, Long, Long?, Long?) -> TradeResult = { _, _, _, _, _ -> TradeResult(false, "unused") }
        override fun preview(request: OrderRequest) = OrderPreview(10_000)
        override fun previewOrderModification(orderId: String, entryPrice: Long) = OrderPreview(entryPrice)
        override suspend fun modifyOrder(requestId: String, orderId: String, expectedVersion: Long, entryPrice: Long) = TradeResult(false, "unused")
        override suspend fun placeOrder(requestId: String, request: OrderRequest) = place(requestId, request)
        override suspend fun closePosition(requestId: String, positionId: String) = TradeResult(false, "unused")
        override suspend fun cancelOrder(requestId: String, orderId: String) = cancel(requestId, orderId)
        override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long, stopLoss: Long?, takeProfit: Long?) =
            protect(requestId, positionId, expectedVersion, stopLoss, takeProfit)
        override suspend fun confirmProtectionCancelled(orderId: String, filledLotsHundredths: Long) =
            if (orderId in confirmed) TradeResult(true, "cancelled") else TradeResult(false, "撤销未确认", outcome = CommandOutcome.UNKNOWN)
    }

    private class Broker(private val session: Session) : BrokerPlugin {
        override val descriptor = BrokerDescriptor("test", "test", "test", environment = BrokerEnvironment.REMOTE_DEMO)
        override val capabilities = BrokerCapabilities(hedging = false)
        override val instruments = emptyList<Instrument>()
        override val accounts = listOf(session.account)
        override val catalog = MutableStateFlow(BrokerCatalog(instruments, accounts))
        override val market = MutableStateFlow(MarketSnapshot())
        override fun openSession(accountId: String): AccountSession = session
        override fun history(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
    }

    private fun fill(side: Side = Side.BUY, quantity: Long = 100, orderId: String = "new") =
        Execution("fill-$orderId", "ES", side, quantity, 10_000, 1, orderId)

    @Test fun planRejectsUnrelatedOrUnconfirmedProtection() {
        assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add))
        assertEquals(ProtectionPlan.Ambiguous, protectionPlan(initial.copy(orders = listOf(stop, target,
            leg("other", OrderRole.STOP_LOSS, 9_800))), add))
        assertEquals(ProtectionPlan.Ambiguous, protectionPlan(initial.copy(orders = listOf(stop.copy(
            request = stop.request.copy(lotsHundredths = 100)), target)), add))
        assertEquals(ProtectionPlan.Ambiguous, protectionPlan(initial.copy(orders = listOf(stop.copy(protectionReplaceable = false), target)), add))
        assertEquals(ProtectionPlan.Ambiguous, protectionPlan(initial.copy(orders = emptyList(),
            positions = listOf(position.copy(stopLossOrderId = null, takeProfitOrderId = null))), add))
        assertEquals(ProtectionPlan.None, protectionPlan(initial.copy(positions = emptyList()), add))
    }

    @Test fun fullFillCancelsConfirmedOldPairAndRecreatesAtSamePricesWithNewSize() = runTest {
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add))
        val newPosition = position.copy(lotsHundredths = 300, stopLoss = null, takeProfit = null,
            stopLossOrderId = null, takeProfitOrderId = null, protectionEditable = false)
        val session = Session(initial.copy(positions = listOf(newPosition), executions = listOf(fill())))
        val broker = Broker(session)
        val calls = mutableListOf<String>()
        val error = ProtectionAdjuster(50).adjust(session, broker, plan, add, "new", "req",
            cancel = { _, id ->
                calls += "cancel:$id"
                session.confirmed += id
                session.state.value = session.state.value.copy(orders = session.state.value.orders.filterNot { it.id == id },
                    positions = listOf(newPosition.copy(protectionEditable = session.state.value.orders.size == 1)))
                TradeResult(true, "accepted")
            },
            protect = { _, p, sl, tp ->
                calls += "protect:${p.lotsHundredths}:$sl:$tp"
                val protected = p.copy(stopLoss = sl, takeProfit = tp, stopLossOrderId = "new-stop", takeProfitOrderId = "new-target")
                session.state.value = session.state.value.copy(positions = listOf(protected), orders = listOf(
                    leg("new-stop", OrderRole.STOP_LOSS, sl!!, p.lotsHundredths),
                    leg("new-target", OrderRole.TAKE_PROFIT, tp!!, p.lotsHundredths)))
                TradeResult(true, "accepted")
            })
        assertNull(error)
        assertEquals(listOf("cancel:stop", "cancel:target", "protect:300:9900:10100"), calls)
    }

    @Test fun partialFillNeverCancelsTheOriginalProtection() = runTest {
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add.copy(lotsHundredths = 200)))
        val session = Session(initial.copy(positions = listOf(position.copy(lotsHundredths = 300)), executions = listOf(fill())))
        var writes = 0
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, add.copy(lotsHundredths = 200), "new", "req",
            cancel = { _, _ -> writes++; TradeResult(true, "bad") }, protect = { _, _, _, _ -> writes++; TradeResult(true, "bad") })
        assertNotNull(error)
        assertEquals(0, writes)
    }

    @Test fun aReductionRebuildsProtectionForTheRemainingPosition() = runTest {
        val reduce = add.copy(side = Side.SELL)
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, reduce))
        val remaining = position.copy(lotsHundredths = 100, stopLoss = null, takeProfit = null,
            stopLossOrderId = null, takeProfitOrderId = null, protectionEditable = false)
        val session = Session(initial.copy(positions = listOf(remaining), executions = listOf(fill(Side.SELL))))
        var placedSize = 0L
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, reduce, "new", "req",
            cancel = { _, id ->
                session.confirmed += id
                val orders = session.state.value.orders.filterNot { it.id == id }
                session.state.value = session.state.value.copy(orders = orders,
                    positions = listOf(remaining.copy(protectionEditable = orders.isEmpty())))
                TradeResult(true, "accepted")
            }, protect = { _, p, sl, tp ->
                placedSize = p.lotsHundredths
                session.state.value = session.state.value.copy(positions = listOf(p.copy(stopLoss = sl, takeProfit = tp,
                    stopLossOrderId = "new-stop", takeProfitOrderId = "new-target")), orders = listOf(
                    leg("new-stop", OrderRole.STOP_LOSS, sl!!, p.lotsHundredths),
                    leg("new-target", OrderRole.TAKE_PROFIT, tp!!, p.lotsHundredths)))
                TradeResult(true, "accepted")
            })
        assertNull(error)
        assertEquals(100, placedSize)
    }

    @Test fun anUnconfirmedCancellationNeverPlacesAReplacement() = runTest {
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add))
        val session = Session(initial.copy(positions = listOf(position.copy(lotsHundredths = 300)), executions = listOf(fill())))
        var replacements = 0
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, add, "new", "req",
            cancel = { _, _ -> TradeResult(true, "accepted") }, protect = { _, _, _, _ -> replacements++; TradeResult(true, "bad") })
        assertNotNull(error)
        assertEquals(0, replacements)
    }

    @Test fun unexpectedFillStopsBeforeCancellingAnything() = runTest {
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add))
        val session = Session(initial.copy(positions = listOf(position.copy(lotsHundredths = 300)),
            executions = listOf(fill(), fill(Side.SELL, 100, "stop"))))
        var writes = 0
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, add, "new", "req",
            cancel = { _, _ -> writes++; TradeResult(true, "bad") }, protect = { _, _, _, _ -> writes++; TradeResult(true, "bad") })
        assertNotNull(error)
        assertEquals(0, writes)
    }

    @Test fun aFillWithTheRightOrderIdButWrongSideIsNotTreatedAsTheMarketOrder() = runTest {
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, add))
        val session = Session(initial.copy(positions = listOf(position.copy(lotsHundredths = 300)),
            executions = listOf(fill(Side.SELL))))
        var writes = 0
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, add, "new", "req",
            cancel = { _, _ -> writes++; TradeResult(true, "bad") }, protect = { _, _, _, _ -> writes++; TradeResult(true, "bad") })
        assertNotNull(error)
        assertEquals(0, writes)
    }

    @Test fun reversalCancelsOldProtectionWithoutCreatingANewBracket() = runTest {
        val reverse = add.copy(side = Side.SELL, lotsHundredths = 300)
        val plan = assertIs<ProtectionPlan.Ready>(protectionPlan(initial, reverse))
        val short = position.copy(side = Side.SELL, lotsHundredths = 100, stopLoss = null, takeProfit = null,
            stopLossOrderId = null, takeProfitOrderId = null)
        val session = Session(initial.copy(positions = listOf(short), executions = listOf(fill(Side.SELL, 300))))
        var cancelled = 0
        var replacements = 0
        val error = ProtectionAdjuster(50).adjust(session, Broker(session), plan, reverse, "new", "req",
            cancel = { _, id ->
                cancelled++
                session.confirmed += id
                session.state.value = session.state.value.copy(orders = session.state.value.orders.filterNot { it.id == id })
                TradeResult(true, "accepted")
            }, protect = { _, _, _, _ -> replacements++; TradeResult(true, "bad") })
        assertNull(error)
        assertEquals(2, cancelled)
        assertEquals(0, replacements)
    }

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

    @Test fun guardedMarketOrderReconcilesProtectionAfterTheFill() = runTest {
        val session = Session(initial)
        val broker = Broker(session)
        val controller = AccountRiskController(MemorySnapshotStore(), io = coroutineContext)
        val calls = mutableListOf<String>()
        val updated = position.copy(lotsHundredths = 300, stopLoss = null, takeProfit = null,
            stopLossOrderId = null, takeProfitOrderId = null, protectionEditable = false)
        session.place = { _, request ->
            assertNull(request.stopLoss); assertNull(request.takeProfit)
            calls += "place"
            session.state.value = initial.copy(positions = listOf(updated), executions = listOf(fill()))
            TradeResult(true, "accepted", "new")
        }
        session.cancel = { _, id ->
            calls += "cancel:$id"
            session.confirmed += id
            val remaining = session.state.value.orders.filterNot { it.id == id }
            session.state.value = session.state.value.copy(orders = remaining,
                positions = listOf(updated.copy(protectionEditable = remaining.isEmpty())))
            TradeResult(true, "accepted")
        }
        session.protect = { _, _, _, sl, tp ->
            calls += "protect"
            val p = updated.copy(protectionEditable = true, stopLoss = sl, takeProfit = tp,
                stopLossOrderId = "new-stop", takeProfitOrderId = "new-target")
            session.state.value = session.state.value.copy(positions = listOf(p), orders = listOf(
                leg("new-stop", OrderRole.STOP_LOSS, sl!!, 300), leg("new-target", OrderRole.TAKE_PROFIT, tp!!, 300)))
            TradeResult(true, "accepted")
        }
        val result = controller.guard(broker, session).placeOrder("req", add)
        assertTrue(result.accepted, result.message)
        assertEquals(CommandOutcome.ACCEPTED, result.outcome)
        assertEquals(listOf("place", "cancel:stop", "cancel:target", "protect"), calls)
        assertTrue(controller.protectionRecoveries.unread.value.isEmpty())
    }

    @Test fun ambiguousOriginalProtectionLeavesADurableWarningWithoutCancelling() = runTest {
        val session = Session(initial.copy(orders = initial.orders + leg("other", OrderRole.STOP_LOSS, 9_800)))
        val controller = AccountRiskController(MemorySnapshotStore(), io = coroutineContext)
        var cancelled = false
        session.place = { _, _ -> TradeResult(true, "accepted", "new") }
        session.cancel = { _, _ -> cancelled = true; TradeResult(true, "bad") }
        val result = controller.guard(Broker(session), session).placeOrder("req", add)
        assertTrue(result.accepted)
        assertEquals(CommandOutcome.UNKNOWN, result.outcome)
        assertFalse(cancelled)
        assertEquals("ES", controller.protectionRecoveries.unread.value.single().symbol)
    }
}
