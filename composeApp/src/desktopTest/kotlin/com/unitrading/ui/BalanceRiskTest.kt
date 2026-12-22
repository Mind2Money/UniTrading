package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

// Exercise the generic opt-in controller and its real balance queue without enabling
// any local daily controls on a production Tradovate login.
internal class OptInBalanceFixture(source: BrokerPlugin) : BrokerPlugin by source {
    override val descriptor = source.descriptor.copy(id = "offline-pnl-test")
    override val capabilities = source.capabilities.copy(allowLocalPnlRules = true)
}

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceRiskTest {
    @Test fun monitorRefreshesOnlyWhenDueAndKeepsItsOwnActiveRead() = runTest {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(1798589000000L + currentTime)
        }
        val fake = MockTradovateWire()
        fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
        // Exercise the original 20 s safety path with actual exposure and no trusted quote.
        fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(
            obj("""{"id":901,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500}""")))))
        val cash = obj("""{"id":1,"accountId":100,"currencyId":1,"amount":25000,"tradeDate":{"year":2026,"month":11,"day":2}}""")
        fake.snapshot = JsonObject(fake.snapshot + ("cashBalances" to JsonArray(listOf(cash))))
        fake.balanceSnapshots[100] = obj("""{"totalCashValue":25000,"totalPnL":1}""")
        val adapter = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-risk-token", null,
            42, "test", 4102444800000), fake, backgroundScope, now = { clock.now().toEpochMilliseconds() },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val broker = OptInBalanceFixture(adapter)
        val queue = adapter.javaClass.getDeclaredField("restQueue").apply { isAccessible=true }.get(adapter)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible=true }.set(queue, testScheduler.timeSource)
        adapter.connect()
        val risk = AccountRiskController(MemorySnapshotStore(), clock, StandardTestDispatcher(testScheduler))
        assertNull(risk.configure(broker, "100", RiskLimits(loss = 100_000_000L)))
        fake.requests.clear()
        val monitor = backgroundScope.launch { risk.monitor(BrokerRegistry(listOf(broker))) }
        try {
            advanceTimeBy(19_000); runCurrent()
            assertTrue(fake.requests.none { it.path.startsWith("cashBalance/") })
            fake.balanceSnapshots[100] = obj("""{"totalPnL":-100,"realizedPnL":9,"openPnL":7}""")
            advanceTimeBy(1_100); runCurrent()
            assertEquals(1, fake.requests.count { it.path.startsWith("cashBalance/") })
            assertEquals(-100_000_000L, risk.rule(broker, "100").trigger?.pnl)
            assertNotNull(risk.restriction(broker, broker.openSession("100")))
            assertFalse(fake.requests.any { it.path.startsWith("order/") })
        } finally { monitor.cancelAndJoin(); broker.disconnect() }
    }

    @Test fun rateLimitMakesPnlUnknownWithoutSendingAnOrderOrRetrying() = runTest {
        val fake = MockTradovateWire()
        val clock = TestClock()
        fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
        fake.snapshot = JsonObject(fake.snapshot + ("cashBalances" to JsonArray(listOf(
            obj("""{"id":1,"accountId":100,"currencyId":1,"amount":25000,"tradeDate":{"year":2026,"month":11,"day":2}}""")))))
        fake.balanceSnapshots[100L] = obj("""{"totalCashValue":25000,"totalPnL":1}""")
        var limited = false
        var attempts = 0
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (limited && path.startsWith("cashBalance/")) {
                    attempts++
                    throw TradovateRemoteException(429, "mock")
                }
                return fake.request(hosts, token, method, path, body)
            }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val adapter = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-safety-token", null,
            42, "test", 4102444800000), wire, scope, now = { clock.now().toEpochMilliseconds() },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val broker = OptInBalanceFixture(adapter)
        val queue = adapter.javaClass.getDeclaredField("restQueue").apply { isAccessible=true }.get(adapter)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible=true }.set(queue, testScheduler.timeSource)
        try {
            adapter.connect()
            val risk = AccountRiskController(MemorySnapshotStore(), clock, StandardTestDispatcher(testScheduler))
            val raw = broker.openSession("100")
            assertNull(risk.configure(broker, "100", RiskLimits(loss = 100_000_000L)))
            assertNull(risk.restriction(broker, raw))
            limited = true
            broker.refreshDailyPnl("100")
            assertNull(raw.state.value.dailyPnl)
            assertNotNull(risk.restriction(broker, raw))
            assertContains(broker.market.value.statusMessage, "429")
            broker.refreshDailyPnl("101")
            assertEquals(1, attempts)
            assertFalse(fake.requests.any { it.path.startsWith("order/") })
        } finally { broker.disconnect(); runCurrent(); scope.cancel() }
    }
}
