package com.unitrading.tradovate

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class BalanceSharingTest {
    private suspend fun TestScope.exercise(enabled: Boolean = true, work: suspend BalanceFixture.() -> Unit) {
        val f = BalanceFixture(this, 3)
        try {
            f.broker.connect()
            f.settle()
            f.finishStartup()
            f.clear()
            if (enabled) ApiDiagnostics.install(ApiMeter({ currentTime },backgroundScope) {})
            f.work()
            f.settle()
            assertEquals(0,f.active)
            assertEquals(4,(f.field("balanceSlots") as Semaphore).availablePermits)
            if (enabled) {
                val log = ApiDiagnostics.summary()
                assertContains(log,"balanceActiveSharedRequests=0 balanceWaitingCallers=0")
                assertContains(log,"balancePendingAccounts=0 balanceInFlight=0")
                assertFalse("accountId" in log || "private-marker" in log || "mock100" in log)
            }
        } finally { f.stop() }
    }

    private fun BalanceFixture.call(id: Long = 100) = test.launch { broker.refreshDailyPnl(id.toString()) }
    private fun BalanceFixture.blockSlots(): Semaphore {
        val slots = field("balanceSlots") as Semaphore
        repeat(4) { check(slots.tryAcquire()) }
        return slots
    }
    private fun Semaphore.releaseAll() = repeat(4) { release() }

    @Test fun cancellingFirstBeforeStartAndSecondAfterSendDoesNotCancelTheLast() = runTest {
        exercise {
            val slots = blockSlots()
            val gate = CompletableDeferred<Unit>()
            hook = { _,row -> gate.await(); row }
            val first = call()
            val second = call()
            val third = call()
            runCurrent()
            first.cancelAndJoin()
            assertContains(ApiDiagnostics.summary(),"balanceActiveSharedRequests=1 balanceWaitingCallers=2")
            slots.releaseAll()
            advanceTimeBy(200)
            second.cancelAndJoin()
            assertEquals(1,active)
            assertFalse(third.isCompleted)
            gate.complete(Unit)
            third.join()
            assertFalse(third.isCancelled)
            assertEquals(1,sent.size)
            assertNotNull(state().dailyPnl)
            val log = ApiDiagnostics.summary()
            assertContains(log,"balanceWaiterCancelled=2/2/2")
            assertContains(log,"balanceCoalescedBeforeSend=2/2/2")
            assertContains(log,"balanceSharedInFlight=1/1/1")
        }
    }

    @Test fun allWaitersLeavingEitherQueueReleaseTheirSender() = runTest {
        for (atRest in listOf(false,true)) exercise {
            val gate = CompletableDeferred<Unit>()
            val slots = if (atRest) null else blockSlots()
            val blocker = launch {
                if (atRest) {
                    val q = field("restQueue")
                    val pace = q.javaClass.getDeclaredField("pace").apply { isAccessible=true }.get(q) as PrioritySlots
                    pace.withPermit({true}) { gate.await() }
                }
            }
            runCurrent()
            val pending = List(100) { call() }
            runCurrent()
            pending.forEach { it.cancel() }
            pending.joinAll()
            gate.complete(Unit)
            blocker.join()
            slots?.releaseAll()
            advanceTimeBy(300)
            assertTrue(sent.isEmpty())
            assertContains(ApiDiagnostics.summary(),"balanceWaiterCancelled=100/100/100")
            call().join()
            assertEquals(1,sent.size)
        }
    }

    @Test fun deadlinesDoNotResetWhenAnotherCallerJoins() = runTest {
        exercise {
            val slots = blockSlots()
            val start = currentTime
            val early = async { withTimeoutOrNull(12000) { broker.refreshDailyPnl("100"); true } }
            advanceTimeBy(500)
            val late = async { withTimeoutOrNull(12000) { broker.refreshDailyPnl("100"); true } }
            advanceTimeBy(11499)
            assertTrue(early.isActive)
            advanceTimeBy(1)
            assertNull(early.await())
            assertEquals(12000L,currentTime-start)
            assertTrue(late.isActive)
            slots.releaseAll()
            assertEquals(true,late.await())
            assertEquals(12020L,currentTime-start)
            assertEquals(1,sent.size)
        }
    }

    @Test fun lastCancellationAfterSendFreesTheGroupAndASecondAccount() = runTest {
        exercise {
            hook = { id,row -> if (id == 100L) awaitCancellation() else row }
            val group = List(10) { call() }
            advanceTimeBy(50)
            assertEquals(1,active)
            val b = call(101)
            group.forEach { it.cancel() }
            group.joinAll()
            b.join()
            assertEquals(listOf(100L,101L),sent.map { it.id })
            assertNotNull(state(101).dailyPnl)
            assertFalse(b.isCancelled)
            assertContains(ApiDiagnostics.summary(),"balanceCancelled=1/1/1")
        }
    }

    @Test fun newerReadSurvivesLateCleanupAndDoesNotReuseCompletedData() = runTest {
        exercise {
            val gate = CompletableDeferred<Unit>()
            hook = { _,row -> if (sent.size == 1) gate.await(); row }
            val first = call()
            advanceTimeBy(30)
            versions[100] = 10
            val second = call()
            runCurrent()
            gate.complete(Unit)
            first.join()
            val third = call()
            listOf(second,third).joinAll()
            assertEquals(2,sent.size)
            assertEquals(-110000000L,state().dailyPnl?.totalMicros)
            versions[100] = 20
            call().join()
            assertEquals(3,sent.size)
            assertEquals(-120000000L,state().dailyPnl?.totalMicros)
            assertContains(ApiDiagnostics.summary(),"balanceSeparateRiskReads=1/1/1")
        }
    }

    @Test fun newAccountVersionNeverWaitsOnTheOlderBlockedRead() = runTest {
        exercise {
            val gate = CompletableDeferred<Unit>()
            hook = { _,row -> if (sent.size == 1) gate.await(); row }
            val first = List(5) { call() }
            advanceTimeBy(50)
            change()
            runCurrent()
            val next = List(10) { call() }
            next.joinAll()
            assertTrue(first.all { it.isActive })
            assertEquals(-101000000L,state().dailyPnl?.totalMicros)
            gate.complete(Unit)
            first.joinAll()
            settle()
            assertEquals(2,sent.size)
            assertEquals(-101000000L,state().dailyPnl?.totalMicros)
            val log = ApiDiagnostics.summary()
            assertContains(log,"balanceIndependentVersionReads=1/1/1")
            assertContains(log,"balanceStaleResponses=1/1/1")
        }
    }

    @Test fun staleWaitersAndNewVersionDoNotJoinWhileWaitingForPermits() = runTest {
        exercise {
            val slots = blockSlots()
            val old = List(4) { call() }
            runCurrent()
            change()
            runCurrent()
            val fresh = List(4) { call() }
            runCurrent()
            assertContains(ApiDiagnostics.summary(),"balanceActiveSharedRequests=2 balanceWaitingCallers=8")
            slots.releaseAll()
            (old+fresh).joinAll()
            settle()
            assertEquals(1,sent.size)
            assertEquals(-101000000L,state().dailyPnl?.totalMicros)
            assertContains(ApiDiagnostics.summary(),"balanceCoalescedBeforeSend=6/6/6")
        }
    }

    @Test fun noReuseAcrossBrokersOrClosedAccounts() = runTest {
        val other = BalanceFixture(this,3)
        try {
            other.broker.connect()
            other.clear()
            other.versions[100] = 12
            exercise {
                val slots = blockSlots()
                val a = List(3) { call() }
                val b = List(3) { other.call() }
                runCurrent()
                fake.account.entity("account",jsonBalance("""{"id":100,"closed":true}"""))
                runCurrent()
                slots.releaseAll()
                (a+b).joinAll()
                assertTrue(sent.isEmpty())
                assertEquals(1,other.sent.size)
                assertEquals(-112000000L,other.state().dailyPnl?.totalMicros)
            }
        } finally { other.stop() }
    }

    @Test fun sharingCannotPostponeTheOriginalEventWindow() = runTest {
        exercise {
            val start = currentTime
            change()
            advanceTimeBy(500)
            call().join()
            advanceTimeBy(1000)
            change(101)
            settle()
            assertEquals(listOf(500L,2000L),sent.map { it.at-start })
            assertEquals(listOf(100L,101L),sent.map { it.id })
        }
    }

    @Test fun waitingWorkerAdvancesWhenTheOldRiskVersionIsRetired() = runTest {
        exercise {
            val gate = CompletableDeferred<Unit>()
            hook = { _,row -> if (sent.size == 1) gate.await(); row }
            val start = currentTime
            change()
            advanceTimeBy(1000)
            val older = call()
            advanceTimeBy(1200)
            assertEquals(1,sent.size)
            change()
            advanceTimeBy(2100)
            assertTrue(older.isActive)
            assertEquals(listOf(1000L,4200L),sent.map { it.at-start })
            assertEquals(-102000000L,state().dailyPnl?.totalMicros)
            gate.complete(Unit)
            older.join()
            assertEquals(-102000000L,state().dailyPnl?.totalMicros)
        }
    }

    @Test fun cancelledRiskLeavesDueEventIntactWithoutWaitingForAnotherWindow() = runTest {
        exercise {
            hook = { _,row -> if (sent.size == 1) awaitCancellation() else row }
            change()
            advanceTimeBy(1800)
            val risk = call()
            advanceTimeBy(350)
            risk.cancelAndJoin()
            settle()
            assertEquals(2,sent.size)
            assertEquals(350L,sent.last().at-sent.first().at)
            assertEquals(-101000000L,state().dailyPnl?.totalMicros)
        }
    }

    @Test fun aSharedFailedReadIsCountedOnceAndNeverReplayedByWaiters() = runTest {
        for (mode in listOf("429","401","403","423","503","Ticket","Wait","Captcha","Transport","Timeout","Invalid")) exercise {
            val slots = blockSlots()
            hook = { _,_ ->
                when (mode) {
                    "Ticket" -> jsonBalance("""{"p-ticket":"private-marker","p-time":3.25}""")
                    "Wait" -> jsonBalance("""{"p-time":3}""")
                    "Captcha" -> jsonBalance("""{"p-captcha":true}""")
                    "Timeout" -> withTimeout(10) { awaitCancellation() }
                    "Transport" -> throw TradovateRemoteException(0,"private-marker")
                    "Invalid" -> jsonBalance("""{"accountId":101,"totalPnL":0}""")
                    else -> throw TradovateRemoteException(mode.toInt(),"private-marker")
                }
            }
            val jobs = List(10) { call() }
            runCurrent()
            slots.releaseAll()
            jobs.joinAll()
            assertTrue(jobs.none { it.isCancelled })
            assertNull(state().dailyPnl)
            assertFalse(state().marginKnown)
            assertEquals(1,sent.size)
            val report = ApiDiagnostics.summary()
            assertContains(report,"balanceSharedRequestFailed=1/1/1")
            assertContains(report,"balanceActualSent=1/1/1")
            assertContains(report,"balanceLogical.RISK=10/10/10")
            assertContains(report,"balanceSent.RISK=1/1/1")
            assertContains(report,"balanceRefreshFailed=1/1/1")
            val label = when(mode) {
                "503" -> "HttpError"
                "429","423","401","403" -> "Http$mode"
                else -> mode
            }
            assertContains(report,"balance$label=1/1/1")
            if (mode in setOf("429","Ticket","Wait","Captcha")) call(101).join()
            advanceTimeBy(60000)
            assertEquals(1,sent.size)
            if (mode !in setOf("429","Captcha")) {
                hook = { _,row -> row }
                call().join()
                assertEquals(2,sent.size)
                assertNotNull(state().dailyPnl)
            }
        }
    }

    @Test fun staleShared429StillProtectsTheWholeRoute() = runTest {
        exercise {
            hook = { _,_ -> delay(100); throw TradovateRemoteException(429,"private-marker") }
            val jobs = List(10) { call() }
            advanceTimeBy(50)
            change()
            jobs.joinAll()
            call(101).join()
            settle()
            assertEquals(1,sent.size)
            assertContains(ApiDiagnostics.summary(),"balanceHttp429=1/1/1")
            assertTrue(ids.all { state(it).dailyPnl == null })
        }
    }

    @Test fun everyRequiredFieldAndTradingDayMattersIncludingZeroes() = runTest {
        for (missing in listOf("totalCashValue","initialMargin","netLiq","totalPnL","realizedPnL","openPnL","tradeDate","none")) exercise {
            if (missing == "tradeDate") deleted("cashBalance",1100) else change()
            advanceTimeBy(1950)
            val zero = jsonBalance("""{"totalCashValue":0,"initialMargin":0,"netLiq":0,"totalPnL":0,"realizedPnL":0,"openPnL":0}""")
            hook = { _,_ -> delay(100); if (sent.size == 1) JsonObject(zero - missing) else zero }
            val calls = List(2) { call() }
            calls.joinAll()
            if (missing == "totalPnL") assertNull(state().dailyPnl)
            settle()
            assertEquals(if (missing == "none") 1 else 2,sent.size,missing)
            assertTrue(state().balanceKnown && state().marginKnown && state().equityKnown)
            assertEquals(0L,state().balanceMicros)
            assertEquals(0L,state().dailyPnl?.totalMicros)
            if (missing == "tradeDate") assertNull(state().dailyPnl?.tradingDay)
        }
    }

    @Test fun oneNecessaryEventReadSurvivesSharedTransportFailure() = runTest {
        exercise {
            change()
            advanceTimeBy(1900)
            hook = { _,row -> if (sent.size == 1) { delay(150); throw TradovateRemoteException(0,"private-marker") }; row }
            List(10) { call() }.joinAll()
            settle()
            assertEquals(2,sent.size)
            assertEquals(-101000000L,state().dailyPnl?.totalMicros)
            assertContains(ApiDiagnostics.summary(),"balanceSent.ACCOUNT_EVENT=1/1/1")
            assertContains(ApiDiagnostics.summary(),"balanceSent.RISK=1/1/1")
        }
    }

    @Test fun identicalOutcomesWithDiagnosticsEnabledAndDisabled() {
        val traces = mutableListOf<Pair<List<BalanceFixture.Sent>,List<com.unitrading.broker.AccountSnapshot>>>()
        for (enabled in listOf(false,true)) runTest {
            exercise(enabled) {
                change()
                advanceTimeBy(750)
                List(100) { call() }.joinAll()
                settle()
                assertEquals(1,sent.size)
                traces += sent.toList() to ids.map { state(it) }
                if (!enabled) assertEquals("disabled",ApiDiagnostics.summary())
            }
        }
        assertEquals(traces.first(),traces.last())
    }

    @Test fun sharingWindowsExpireWithoutErasingTotalsOrGauges() = runTest {
        val meter = ApiMeter({ currentTime },backgroundScope) {}
        meter.balanceCount(BalanceMetric.CoalescedBeforeSend,ApiSource.RISK,9)
        meter.balanceCount(BalanceMetric.LogicalRequests,ApiSource.RISK,10)
        meter.balanceCount(BalanceMetric.Sent,ApiSource.RISK,1)
        meter.balanceGauge(Any(),BalanceGauge(1,1,1,10))
        advanceTimeBy(59999)
        assertContains(meter.summary(),"balanceCoalescedBeforeSend=9/9/9")
        advanceTimeBy(1)
        assertContains(meter.summary(),"balanceActualSent=0/1/1")
        assertContains(meter.summary(),"balanceLogical.RISK=0/10/10")
        advanceTimeBy(3540000)
        assertContains(meter.summary(),"balanceCoalescedBeforeSend=0/0/9")
        assertContains(meter.summary(),"balanceActiveSharedRequests=1 balanceWaitingCallers=10")
        meter.close()
    }

    @Test fun slowTransportCleanupCannotExtendTheLastRiskDeadline() = runTest {
        exercise {
            val start = currentTime
            hook = { _,row ->
                if (sent.size == 1) {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) { delay(500) } }
                }
                row
            }
            val timed = List(2) { async { withTimeoutOrNull(12000) { broker.refreshDailyPnl("100"); true } } }
            timed.forEach { assertNull(it.await()) }
            assertEquals(12000L,currentTime-start)
            assertEquals(1,active)
            assertNull(state().dailyPnl)
            assertFalse(state().marginKnown)
            versions[100] = 15
            call().join()
            advanceTimeBy(600)
            assertEquals(2,sent.size)
            assertEquals(-115000000L,state().dailyPnl?.totalMicros)
            assertContains(ApiDiagnostics.summary(),"balanceTimeout=1/1/1")
            assertContains(ApiDiagnostics.summary(),"balanceStaleResponses=0/0/0")
        }
    }
}
