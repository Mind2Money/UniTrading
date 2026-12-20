package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.tradovate.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceRiskOverlapTest {
    @Test fun monitorAndPendingEvent() = runTest { measure("monitor") }
    @Test fun monitorAndFreezeWhileQueued() = runTest { measure("freeze") }
    @Test fun activeReadAfterSilentLoss() = runTest { measure("silentLoss") }
    @Test fun partialPnlStillNeedsBalances() = runTest { measure("pnlOnly") }
    @Test fun monitorDoesNotExtendItsTimeout() = runTest { measure("timeout") }

    private suspend fun TestScope.measure(case: String) {
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(1798589000000L + currentTime)
        }
        fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
        val fake = MockTradovateWire()
        // Exercise the original 20 s safety path with actual exposure and no trusted quote.
        fake.snapshot = JsonObject(fake.snapshot + ("positions" to JsonArray(listOf(
            obj("""{"id":901,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500}""")))))
        val cash = obj("""{"id":1,"accountId":100,"currencyId":1,"amount":25000,"tradeDate":{"year":2026,"month":11,"day":2}}""")
        fake.snapshot = JsonObject(fake.snapshot + ("cashBalances" to JsonArray(listOf(cash))))
        val times = mutableListOf<Long>()
        var pnl = -10
        var start = -1L
        var stoppedAt = -1L
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String,
                                         path: String, body: JsonObject?): JsonElement {
                if (path != "cashBalance/getcashbalancesnapshot" || body?.get("accountId")?.jsonPrimitive?.long != 100L)
                    return fake.request(hosts,token,method,path,body)
                val captured = pnl
                if (start >= 0) {
                    times += currentTime-start
                    if (case == "timeout") {
                        try { awaitCancellation() } finally { stoppedAt = currentTime-start }
                    }
                    delay(if (case == "silentLoss" && times.size == 1) 500L else 30L)
                    if (case == "pnlOnly" && times.size == 1) return obj("""{"totalPnL":$captured}""")
                }
                return obj("""{"totalCashValue":25000,"netLiq":25000,"initialMargin":350,"totalPnL":$captured,"realizedPnL":$captured,"openPnL":0}""")
            }
        }
        val adapter = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-risk-token", null,
            42, "test", 4102444800000), wire, backgroundScope, now = { clock.now().toEpochMilliseconds() },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val broker = OptInBalanceFixture(adapter)
        val queue = adapter.javaClass.getDeclaredField("restQueue").apply { isAccessible=true }.get(adapter)
        queue.javaClass.getDeclaredField("clock").apply { isAccessible=true }.set(queue,testScheduler.timeSource)
        try {
            adapter.connect()
            advanceTimeBy(200)
            val controller = AccountRiskController(MemorySnapshotStore(),clock,StandardTestDispatcher(testScheduler))
            val limits = RiskLimits(loss = 100_000_000L)
            assertNull(controller.configure(broker,"100",limits))
            val raw = broker.openSession("100")
            start = currentTime
            var lockTime = -1L
            val observer = backgroundScope.launch {
                controller.rules.first { controller.rule(broker,"100").trigger != null }
                lockTime = currentTime-start
            }
            if (case != "timeout") {
                fake.account.entity("cashBalance",cash)
                runCurrent()
                assertNull(raw.state.value.dailyPnl)
                assertNotNull(controller.restriction(broker,raw))
            }
            advanceTimeBy(when(case) { "silentLoss" -> 2010L; "timeout" -> 20000L; else -> 500L })
            pnl = -125
            if (case == "freeze") broker.refreshDailyPnl("101") // occupy one REST start
            val monitor = backgroundScope.launch { controller.monitor(BrokerRegistry(listOf(broker))) }
            if (case == "freeze") {
                assertNull(controller.configure(broker,"100",limits,RiskFreeze.DAY))
                assertTrue(controller.frozen(broker,"100"))
            }
            if (case == "timeout") {
                advanceTimeBy(11999)
                assertEquals(-1L,stoppedAt)
                advanceTimeBy(1); runCurrent()
                assertEquals(32000L,stoppedAt)
                assertNull(raw.state.value.dailyPnl)
                assertNotNull(controller.restriction(broker,raw))
                assertEquals(-1L,lockTime)
            } else {
                advanceTimeBy(3000); runCurrent()
                assertEquals(-125000000L,controller.rule(broker,"100").trigger?.pnl)
                assertEquals(-125000000L,raw.state.value.dailyPnl?.totalMicros)
                assertEquals(350000000L,raw.state.value.marginMicros)
                assertEquals(25000000000L,raw.state.value.balanceMicros)
                assertTrue(raw.state.value.marginKnown && raw.state.value.balanceKnown)
                assertNotNull(controller.restriction(broker,raw))
                assertEquals(when(case) { "silentLoss" -> 2330L; "freeze" -> 830L; else -> 530L },lockTime)
            }
            assertFalse(fake.requests.any { it.path.startsWith("order/") })
            println("LIVECHAIN $case ${times.joinToString(",")} $lockTime $stoppedAt")
            assertEquals(when (case) {
                "silentLoss" -> listOf(2000L,2300L)
                "pnlOnly" -> listOf(500L,2000L)
                "freeze" -> listOf(800L)
                "timeout" -> listOf(20000L)
                else -> listOf(500L)
            }, times)
            observer.cancelAndJoin()
            monitor.cancelAndJoin()
        } finally { broker.disconnect(); runCurrent() }
    }
}
