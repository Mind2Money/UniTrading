package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceFailureTest {
    private suspend fun TestScope.fixture(n: Int = 5, enabled: Boolean = true, block: suspend BalanceFixture.() -> Unit) {
        val f = BalanceFixture(this, n)
        try {
            f.broker.connect(); f.settle(); f.clear()
            if (enabled) ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
            f.block()
        } finally { f.stop() }
    }

    @Test fun first429StopsAdmittedAndUnsentChildrenAndBlocksRiskAndResync() = runTest {
        for (enabled in listOf(true,false)) fixture(20, enabled) {
            var limitedAt = 0L
            hook = { _, _ ->
                limitedAt = currentTime
                throw TradovateRemoteException(429, "private-data")
            }
            ids.forEach { change(it) }
            settle()
            assertEquals(1, sent.size)
            assertTrue(ids.all { state(it).dailyPnl == null && !state(it).marginKnown })
            assertContains(broker.market.value.statusMessage, "429")
            if (enabled) {
                val report = ApiDiagnostics.summary()
                assertContains(report, "balanceHttp429=1/1/1")
                assertContains(report, "balanceSent=1/1/1")
                assertContains(report, "balanceAdmitted=4/4/4")
                assertContains(report, "balanceUnsent=19/19/19")
                assertContains(report, "balanceCancelled=0/0/0")
                assertContains(report, "balancePendingAccounts=0 balanceInFlight=0")
                assertFalse("private-data" in report || "mock100" in report || "accountId" in report)
            } else assertEquals("disabled", ApiDiagnostics.summary())
            hook = { _, row -> row }
            broker.refreshDailyPnl("101")
            repeat(100) { change(102) }; settle()
            val beforeSync = broker.apiUsage.value.total
            assertEquals(NOT_SENT, assertFailsWith<TradovateRemoteException> { broker.resynchronize() }.status)
            settle()
            assertEquals(beforeSync, broker.apiUsage.value.total)
            assertTrue(broker.apiUsage.value.cooldownMs > 0)
            assertEquals(1, sent.size)
            advanceTimeBy(limitedAt + 3599999 - currentTime)
            broker.refreshDailyPnl("100")
            assertEquals(1, sent.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(1, sent.size)
            broker.refreshDailyPnl("100")
            assertEquals(2, sent.size)
            assertNotNull(state().dailyPnl)
            replace(); runCurrent(); (field("reconnectJob") as? Job)?.join(); settle()
            assertNotNull(state().dailyPnl)
        }
    }

    @Test fun lateThrottleDoesNotCancelOrPublishOtherFlights() = runTest {
        fixture(20) {
            var limitedAt = 0L
            val limited = CompletableDeferred<Unit>()
            hook = { id, row ->
                if (id == 102L) {
                    limitedAt = currentTime
                    limited.complete(Unit)
                    throw TradovateRemoteException(429, "mock")
                }
                limited.await(); row
            }
            ids.forEach { change(it) }
            settle()
            assertEquals(3, sent.size)
            assertTrue(sent.all { it.at < limitedAt })
            assertEquals(2, replies.size)
            assertTrue(ids.all { state(it).dailyPnl == null })
            val report = ApiDiagnostics.summary()
            assertContains(report, "balanceStaleResponses=2/2/2")
            assertContains(report, "balanceUnsent=17/17/17")
            assertContains(report, "balanceInFlight=0")
        }
    }

    @Test fun stale429StillStopsTheNextRevision() = runTest {
        fixture {
            hook = { _, _ -> throw TradovateRemoteException(429, "mock") }
            change(); advanceTimeBy(2010); change()
            settle()
            assertEquals(1, sent.size)
            assertNull(state().dailyPnl)
            assertContains(ApiDiagnostics.summary(), "balanceHttp429=1/1/1")
        }
    }

    @Test fun penaltiesAreScopedToRouteAndDoNotReplay() = runTest {
        for (mode in listOf("ticket", "time", "captcha", "noDuration")) fixture {
            var at = 0L
            hook = { _, _ ->
                at = currentTime
                buildJsonObject {
                    if (mode != "time") put("p-ticket","sensitive-ticket")
                    if (mode != "noDuration") put("p-time", 3.25)
                    if (mode == "captcha") put("p-captcha", true)
                    put("errorText","sensitive-message")
                }
            }
            change(); change(101); settle()
            val wait = if (mode in setOf("captcha","noDuration")) 3600000L else 3250L
            hook = { _, row -> row }
            advanceTimeBy(at+wait-1-currentTime); broker.refreshDailyPnl("101")
            assertEquals(1, sent.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(1, sent.size)
            broker.refreshDailyPnl("101")
            assertEquals(2, sent.size)
            assertNotNull(state(101).dailyPnl)
            val log = ApiDiagnostics.recentLimits()
            assertContains(log, "REST_PENALTY")
            assertFalse("sensitive-ticket" in log || "sensitive-message" in log)
        }
    }

    @Test fun nonThrottleErrorsInvalidateOnlyTheirAccountAndNeverSelfRetry() = runTest {
        for (mode in listOf("401","403","423","503","timeout","transport","empty","identity","business","malformed","invalidArray")) fixture {
            val old = state(101)
            hook = { _, row ->
                when (mode) {
                    "timeout" -> withTimeout(10) { awaitCancellation() }
                    "transport" -> throw TradovateRemoteException(0, "mock")
                    "empty" -> jsonBalance("{}")
                    "identity" -> JsonObject(row + ("accountId" to JsonPrimitive(101)))
                    "business" -> jsonBalance("""{"errorText":"denied","totalPnL":0}""")
                    "malformed" -> jsonBalance("""{"totalPnL":"NaN","initialMargin":0}""")
                    "invalidArray" -> JsonArray(emptyList())
                    else -> throw TradovateRemoteException(mode.toInt(), "mock")
                }
            }
            broker.refreshDailyPnl("100"); settle()
            assertNull(state().dailyPnl, mode)
            assertFalse(state().marginKnown)
            assertEquals(old, state(101))
            val issue = when (mode) {
                "401","403","423" -> "Http$mode"
                "503" -> "HttpError"
                "timeout" -> "Timeout"
                "transport" -> "Transport"
                else -> "Invalid"
            }
            assertContains(ApiDiagnostics.summary(), "balance$issue=1/1/1")
            advanceTimeBy(60_000)
            assertEquals(1, sent.size)
        }
    }

    @Test fun unknownAndZeroStayDistinctEvenWithAnEmptyCashBook() = runTest {
        fixture {
            deleted("cashBalance",1100)
            hook = { _, _ -> jsonBalance("""{"totalCashValue":0,"initialMargin":0,"netLiq":0,"totalPnL":0}""") }
            settle()
            assertTrue(state().balanceKnown && state().equityKnown && state().marginKnown)
            assertEquals(0L, state().balanceMicros)
            assertEquals(0L, state().dailyPnl?.totalMicros)
            assertNull(state().dailyPnl?.tradingDay)
            hook = { _, _ -> jsonBalance("""{"netLiq":45,"openPnL":2,"realizedPnL":3}""") }
            broker.refreshDailyPnl("100")
            assertFalse(state().balanceKnown || state().marginKnown)
            assertTrue(state().equityKnown)
            assertEquals(45000000L, state().equityMicros)
            assertNull(state().dailyPnl)
            hook = { _, _ -> jsonBalance("{}") }
            broker.refreshDailyPnl("100")
            assertFalse(state().balanceKnown || state().equityKnown || state().marginKnown)
        }
    }

    @Test fun activeCancellationReleasesSlotsAndDoesNotPoisonAnotherAccount() = runTest {
        fixture {
            finishStartup()
            val unchanged = state(101)
            hook = { _, _ -> awaitCancellation() }
            val risk = launch { broker.refreshDailyPnl("100") }
            advanceTimeBy(200); runCurrent()
            assertEquals(1, active)
            risk.cancelAndJoin()
            assertEquals(0, active)
            assertEquals(unchanged, state(101))
            val summary = ApiDiagnostics.summary()
            assertContains(summary, "balanceCancelled=1/1/1")
            assertContains(summary, "balanceInFlight=0")
            hook = { _, row -> row }
            change(); settle()
            assertEquals(-101000000L, state().dailyPnl?.totalMicros)
        }
    }

    @Test fun riskCanAcquireANextFreeSlotAheadOfUnstartedAccounts() = runTest {
        fixture(20) {
            val gate = CompletableDeferred<Unit>()
            hook = { _, row -> if (sent.size <= 4) gate.await(); row }
            ids.take(19).forEach { change(it) }
            advanceTimeBy(2_000 + 3 * 300L); runCurrent()
            assertEquals(4, active)
            val risk = launch { broker.refreshDailyPnl("119") }
            runCurrent()
            gate.complete(Unit); risk.join(); settle()
            assertEquals(119L, sent[4].id)
            assertEquals(4, peak)
            assertEquals(20, sent.size)
        }
    }

    @Test fun emergencyExitPrecedesDueBackgroundBalances() = runTest {
        fixture {
            change(); change(101)
            advanceTimeBy(1990); runCurrent()
            val orders = mutableListOf<String>()
            writes = { path, _ ->
                orders.add(path)
                assertTrue(sent.isEmpty())
                delay(200)
                fake.account.entity("position", position(100,0))
                jsonBalance("""{"orderId":820}""")
            }
            val raw = broker.openSession("100")
            broker.confirmedFlatten("100", { true }) { execution ->
                val held = raw.state.value.positions.single()
                execution.expectedSide = held.side
                assertTrue(raw.closePosition("balance-emergency",held.id).accepted)
                runCurrent()
                assertTrue(raw.state.value.positions.isEmpty())
                assertTrue(sent.isEmpty())
            }
            settle()
            assertEquals(listOf("order/liquidateposition"), orders)
            assertEquals(listOf(101L,100L), sent.map { it.id })
            assertTrue(sent.last().at - sent.first().at >= 100)
        }
    }

    @Test fun exactWindowBoundariesAndSourceCounts() = runTest {
        val meter = ApiMeter({ currentTime }, backgroundScope) {}
        meter.balanceCount(BalanceMetric.Sent, ApiSource.RISK, 1)
        meter.balanceCount(BalanceMetric.EventReceived, ApiSource.ACCOUNT_EVENT, 100)
        advanceTimeBy(59999)
        assertContains(meter.summary(), "balanceEventReceived=100/100/100")
        advanceTimeBy(1)
        assertContains(meter.summary(), "balanceEventReceived=0/100/100")
        assertContains(meter.summary(), "balanceSent.RISK=0/1/1")
        advanceTimeBy(3540000)
        assertContains(meter.summary(), "balanceSent.RISK=0/0/1")
        meter.close()
    }
}
