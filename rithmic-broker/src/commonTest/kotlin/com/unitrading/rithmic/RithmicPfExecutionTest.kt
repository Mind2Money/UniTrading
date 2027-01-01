package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

/** Compare the same fake wire with and without a blocked PF snapshot read. */
@OptIn(ExperimentalCoroutinesApi::class)
class RithmicPfExecutionTest {
    private enum class Action(val template: Int, val basket: String? = null) {
        ENTRY(Rt.REQUEST_NEW_ORDER),
        CLOSE(Rt.REQUEST_EXIT_POSITION),
        CANCEL(Rt.REQUEST_CANCEL_ORDER, "E1"),
        STOP(Rt.REQUEST_MODIFY_ORDER, "S1"),
        TARGET(Rt.REQUEST_MODIFY_ORDER, "T1"),
    }

    private class BlockedDisk : RithmicPfStore {
        val gate = CompletableDeferred<Unit>()
        var reading = false
        override suspend fun read(key: String): String? {
            reading = true
            try { gate.await() } finally { reading = false }
            return null
        }
        override suspend fun write(key: String, value: String) { gate.await() }
    }

    private data class Trace(val startupMs: Long, val commandMs: Long, val requests: List<Int>)

    private suspend fun TestScope.execute(action: Action, disk: BlockedDisk?): Trace {
        val server = FakeRithmicServer(FAKE_GATEWAY).apply {
            systemNames = listOf("LucidTrading")
            knownSymbols["ESZ6"] = "CME"
            accountBuyLimit = 4
            accountSellLimit = 4
            maxOrderQuantity = 40
            productSides = mapOf("ES" to (4 to 4), "MES" to (40 to 40))
            productMaxOrder = mapOf("ES" to 4, "MES" to 40)
            if (action == Action.CANCEL) openOrders += limitEntry("E1", RithmicEnums.BUY, 3, 5490.0)
            if (action == Action.CLOSE || action == Action.STOP || action == Action.TARGET)
                positions += positionRow(3, 5500.0)
            if (action == Action.STOP || action == Action.TARGET) {
                openOrders += limitEntry("S1", RithmicEnums.SELL, 3, 5490.0, "E1", RithmicEnums.PRICE_STOP_MARKET)
                openOrders += limitEntry("T1", RithmicEnums.SELL, 3, 5510.0, "E1")
            }
        }
        val login = RithmicCredentials(RithmicEnvironment.PAPER, FAKE_GATEWAY, "LucidTrading", "test-user", "test-password")
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val broker = RithmicBroker(login, server, scope, { FAKE_TIME }, pfStore = disk)
        try {
            val start = currentTime
            withTimeout(5_000) {
                broker.connect()
                broker.watch("MESZ6", Timeframe.M5)
            }
            runCurrent()
            assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
            val session = broker.openSession("ACC1")
            val frame = session.state.value
            val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 1_000)
            val before = server.requests.size
            val begin = currentTime
            val result = withTimeout(1_000) {
                repeat(50) { session.orderCapacity(request, null) }
                when (action) {
                    Action.ENTRY -> session.placeOrder("entry", request)
                    Action.CLOSE -> session.closePosition("close", frame.positions.single().id)
                    Action.CANCEL -> session.cancelOrder("cancel", frame.orders.single().id)
                    Action.STOP, Action.TARGET -> {
                        val position = frame.positions.single()
                        val stop = if (action == Action.STOP) 548500L else position.stopLoss
                        val target = if (action == Action.TARGET) 551500L else position.takeProfit
                        session.modifyProtection("edit", position.id, position.version, stop, target)
                    }
                }
            }
            assertTrue(result.accepted, "$action ${result.message}")
            val elapsed = currentTime - begin
            runCurrent()
            assertEquals(1, server.requests(Rt.REQUEST_ACCOUNT_RMS_INFO).size)
            assertEquals(1, server.requests(Rt.REQUEST_PRODUCT_RMS_INFO).size)
            val sent = server.requests.drop(before)
            assertEquals(listOf(action.template), sent.map { it.templateId }, action.name)
            action.basket?.let { assertEquals(it, sent.single().str(Rf.BASKET_ID)) }
            if (disk != null) assertTrue(disk.reading && !disk.gate.isCompleted, "Read must remain suspended through $action")
            return Trace(begin - start, elapsed, server.requests.map { it.templateId })
        } finally {
            disk?.gate?.complete(Unit)
            broker.disconnect()
            runCurrent()
        }
    }

    private fun compare(action: Action) = runTest {
        val baseline = execute(action, null)
        val withDisk = execute(action, BlockedDisk())
        assertEquals(baseline, withDisk, action.name)
    }

    @Test fun blockedRestoreDoesNotDelayMarketEntry() = compare(Action.ENTRY)
    @Test fun blockedRestoreDoesNotDelayClose() = compare(Action.CLOSE)
    @Test fun blockedRestoreDoesNotDelayCancel() = compare(Action.CANCEL)
    @Test fun blockedRestoreDoesNotDelayStopEdit() = compare(Action.STOP)
    @Test fun blockedRestoreDoesNotDelayTargetEdit() = compare(Action.TARGET)
}
