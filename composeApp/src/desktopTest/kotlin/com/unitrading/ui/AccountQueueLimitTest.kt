package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AccountQueueLimitTest {
    @Test fun entryWaitingOnAccountMutexCannotOutliveShortPenalty() = runTest {
        val f = MockTradovateWire()
        var first = true
        val wire = object : TradovateWire by f {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                val response = f.request(hosts, token, method, path, body)
                if (path != "order/placeorder" || !first) return response
                first = false
                return Json.parseToJsonElement("""{"p-time":0.025,"p-ticket":"mock"}""")
            }
        }
        val broker = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-guard-test-1234",
            null, 42, "test", 4102444800000), wire, CoroutineScope(backgroundScope.coroutineContext +
            SupervisorJob(backgroundScope.coroutineContext.job)), now = { 1_798_589_000_000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q, testScheduler.timeSource)
        try {
            broker.connect()
            broker.watch("MESZ6", Timeframe.M5)
            advanceTimeBy(1000)
            runCurrent()
            val raw = broker.openSession("100")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            // Hold the real per-account mutex without occupying commandLock or the REST queue.
            val holding = object : AccountSession by raw {
                override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult {
                    entered.complete(Unit)
                    release.await()
                    return TradeResult(false, "mock", outcome = CommandOutcome.NOT_SENT)
                }
            }
            val risk = AccountRiskController(MemorySnapshotStore())
            val firstAction = launch { risk.guard(broker, holding).cancelOrder("lock", "mock") }
            entered.await()
            val guarded = risk.guard(broker, raw)
            val input = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
            val before = f.requests.size
            val ws = f.account.sent.size + f.market.sent.size
            val prior = broker.apiUsage.value.total
            val task = async { guarded.placeOrder("queued", input) }
            runCurrent()
            assertFalse(task.isCompleted)
            assertEquals(before, f.requests.size)
            // A different sub-account on this login sees a ticket during the wait.
            val refusal = broker.openSession("101").placeOrder("other", input)
            assertEquals(CommandOutcome.REJECTED, refusal.outcome, refusal.message)
            assertEquals(25L, broker.apiUsage.value.routeWaitMs["order/placeorder"])
            advanceTimeBy(40)
            release.complete(Unit)
            firstAction.join()
            val result = task.await()
            assertEquals(CommandOutcome.NOT_SENT, result.outcome, result.message)
            assertContains(result.message, "核对最新账户状态")
            assertFalse(broker.tradeResultUnknown.value)
            assertTrue(broker.apiUsage.value.routeWaitMs.isEmpty())
            assertEquals(listOf("order/placeorder"), f.requests.drop(before).map { it.path })
            assertEquals(ws, f.account.sent.size + f.market.sent.size)
            assertEquals(prior + 1, broker.apiUsage.value.total)
            assertTrue(guarded.placeOrder("reviewed", input).accepted)
            assertEquals(2, f.requests.size - before)
        } finally {
            broker.disconnect()
            runCurrent()
        }
    }
}
