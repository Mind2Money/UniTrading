package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ProtectionQueueTest {
    private val cancel = "order/cancelorder"
    private val oco = "order/placeoco"
    private val entry = "order/placeorder"
    private val intact = "当前券商限制保护订单提交，原保护订单未撤销，请稍后重试。"

    @Test fun existingStopSurvivesKnownOcoHold() = runTest { replace(hold = oco) }
    @Test fun existingTargetSurvivesKnownOcoHold() = runTest { replace(hold = oco, target = true) }
    @Test fun cancelRouteRestrictedBeforeReplacement() = runTest { replace(hold = cancel) }
    @Test fun loginRestrictedBeforeReplacement() = runTest { replace(hold = "login") }
    @Test fun activeOcoHoldWhileCancelQueued() = runTest { replace(queued = 120_000L) }
    @Test fun transientOcoHoldWhileCancelQueued() = runTest { replace(queued = 25L) }
    @Test fun activeOcoHoldAfterCancelWarnsAboutGap() = runTest { replace(after = 120_000L) }
    @Test fun expiredOcoHoldAfterCancelDoesNotReplaySecondLeg() = runTest { replace(after = 25L) }
    @Test fun brokerRejectionOfSecondLegDoesNotSuggestSuccess() = runTest { replace(reject = true) }
    @Test fun unknownSecondLegRemainsUnconfirmed() = runTest { replace(unknown = true) }
    @Test fun firstWarningAllowsReplacement() = runTest { replace(total = 4001) }
    @Test fun redAllowsReplacement() = runTest { replace(total = 4501) }
    @Test fun beyondFiveThousandAllowsReplacement() = runTest { replace(total = 5001) }

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private suspend fun TestScope.fixture(block: suspend (TradovateBroker, MockTradovateWire, AccountSession) -> Unit) {
        val f = MockTradovateWire()
        val b = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "synthetic-guard-test-1234", null,
            42, "test", 4102444800000), f, CoroutineScope(backgroundScope.coroutineContext +
            SupervisorJob(backgroundScope.coroutineContext.job)), now = { 1_798_589_000_000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val q = b.field("restQueue")
        q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q, testScheduler.timeSource)
        try {
            b.connect()
            b.watch("MESZ6", Timeframe.M5)
            advanceTimeBy(1000)
            runCurrent()
            block(b, f, b.openSession("100"))
        } finally {
            b.disconnect()
            runCurrent()
        }
    }

    @Test fun chartTicketDoesNotBlockTrading() = runTest {
        fixture { b, f, a ->
            b.apiBudget.observe(null, "md/getChart", 200, penaltyMs = 12_000)
            val before = f.requests.size
            val result = a.placeOrder("chart-cooldown", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
            assertEquals(CommandOutcome.ACCEPTED, result.outcome)
            assertEquals(listOf(entry), f.requests.drop(before).map { it.path })
            assertTrue(b.apiUsage.value.routeWaitMs.getValue("md/getChart") > 0)
        }
    }

    private fun verifyClean(b: TradovateBroker) {
        assertTrue((b.field("awaiting") as Map<*, *>).isEmpty())
        assertTrue((b.field("unknownCommands") as Set<*>).isEmpty())
        assertTrue((b.field("attemptedRecovery") as Set<*>).isEmpty())
        val tracker = b.field("tradeFillTracker")
        assertTrue((tracker.field("entryTags") as Map<*, *>).isEmpty())
        assertTrue((tracker.field("entryOrders") as Map<*, *>).isEmpty())
        assertFalse(b.tradeResultUnknown.value)
    }

    private val MockTradovateWire.wsCount get() = market.sent.size + account.sent.size

    private suspend fun TestScope.replace(
        hold: String? = null, target: Boolean = false, queued: Long? = null, after: Long? = null,
        total: Int? = null, reject: Boolean = false, unknown: Boolean = false,
    ) = fixture { b, f, a ->
        val stamp = "2026-12-30T00:00:00Z"
        val old = if (target) "Limit" else "Stop"
        f.account.entity("position", quotaRow("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$stamp"}"""))
        f.account.entity("order", quotaRow("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","timestamp":"$stamp"}"""))
        f.account.entity("orderVersion", quotaRow("""{"id":1701,"orderId":701,"orderQty":1,"orderType":"$old","price":5510,"stopPrice":5490,"text":"${PROTECTION_TAG_PREFIX}first"}"""))
        runCurrent()
        val p = a.state.value.positions.single()
        assertEquals("701", if (target) p.takeProfitOrderId else p.stopLossOrderId)
        if (hold == "login") b.apiBudget.observe(null, null, 429)
        else if (hold != null) b.apiBudget.observe(null, hold, 200, penaltyMs = 120_000)
        if (queued != null) b.refreshDailyPnl("100") // occupy the previous 300 ms start slot
        if (total != null) repeat(total - b.apiUsage.value.total) { b.apiBudget.dispatch(false) }
        val writeStarts = mutableListOf<Long>()
        f.onOrder = { path, _ ->
            writeStarts += currentTime
            if (path == cancel) {
                if (after != null) {
                    b.apiBudget.observe(null, oco, 200, penaltyMs = after)
                    delay(40)
                }
                f.account.entity("order", quotaRow("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Canceled","timestamp":"$stamp"}"""))
            } else if (reject || unknown) throw TradovateRemoteException(if (reject) 429 else 503, "mock")
        }
        val http = f.requests.size
        val ws = f.wsCount
        val prior = b.apiUsage.value.total
        val task = async { a.modifyProtection("protect", p.id, p.version, 5_490_000_000L, 5_510_000_000L) }
        runCurrent()
        if (queued != null) {
            assertFalse(task.isCompleted)
            assertEquals(http, f.requests.size)
            verifyClean(b)
            b.apiBudget.observe(null, oco, 200, penaltyMs = queued)
        }
        val result = task.await()
        runCurrent()
        val retained = hold != null || queued != null
        val expected = when {
            retained -> emptyList()
            after != null -> listOf(cancel)
            else -> listOf(cancel, oco)
        }
        assertEquals(expected, f.requests.drop(http).map { it.path })
        if (total != null) {
            assertEquals(2, writeStarts.size)
            assertEquals(300L, writeStarts.last() - writeStarts.first())
        }
        assertEquals(ws, f.wsCount)
        assertEquals(prior + expected.size, b.apiUsage.value.total)
        assertEquals(retained, a.state.value.orders.any { it.id == "701" })
        when {
            retained -> {
                assertEquals(CommandOutcome.NOT_SENT, result.outcome)
                if (queued == null) assertEquals(intact, result.message)
                else {
                    assertContains(result.message, intact)
                    assertContains(result.message, "核对最新账户状态")
                }
                assertEquals(p, a.state.value.positions.single())
                verifyClean(b)
            }
            after != null || reject -> {
                assertEquals(if (reject) CommandOutcome.REJECTED else CommandOutcome.NOT_SENT, result.outcome)
                assertContains(result.message, "原止损已撤销")
                assertContains(result.message, "新保护未建立")
                verifyClean(b)
            }
            unknown -> {
                assertEquals(CommandOutcome.UNKNOWN, result.outcome)
                assertContains(result.message, "新 OCO 状态未知")
                assertTrue(b.tradeResultUnknown.value)
            }
            else -> assertEquals(CommandOutcome.ACCEPTED, result.outcome)
        }
        advanceTimeBy(3000)
        assertEquals(expected, f.requests.drop(http).map { it.path }.filter { it.startsWith("order/") })
    }

    @Test fun expiredPenaltyWhileWaitingForCommandLock() = runTest { queue() }
    @Test fun expiredLoginHoldWhileWaitingForCommandLock() = runTest { queue(login = true) }
    @Test fun expiredPenaltyWhileWaitingForRest() = runTest { queue(rest = true) }
    @Test fun unrelatedRouteAndLocalPressureDoNotInvalidateEntry() = runTest { queue(unrelated = true) }

    private suspend fun TestScope.queue(rest: Boolean = false, login: Boolean = false, unrelated: Boolean = false) =
        fixture { b, f, a ->
            val gate = b.field("commandLock") as Mutex
            if (rest) b.refreshDailyPnl("100") else gate.lock()
            val http = f.requests.size
            val ws = f.wsCount
            val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
            val task = async { a.placeOrder("entry", order) }
            runCurrent()
            assertFalse(task.isCompleted)
            assertEquals(http, f.requests.size)
            verifyClean(b)
            when {
                login -> b.apiBudget.observe(null, null, 429, standardHost = false, retryAfterMs = 25)
                unrelated -> {
                    repeat(5001 - b.apiUsage.value.total) { b.apiBudget.dispatch(false) }
                    for (path in listOf("order/dryrun", "order/placeoco", "fillFee/items", "md/getChart"))
                        b.apiBudget.observe(null, path, 200, penaltyMs = 35_000)
                }
                else -> b.apiBudget.observe(null, entry, 200, quotaRow("""{"p-time":0.025}"""))
            }
            advanceTimeBy(40)
            b.apiBudget.tick()
            assertFalse(b.apiBudget.paused())
            assertNull(b.apiUsage.value.routeWaitMs[entry])
            if (!rest) gate.unlock()
            val result = task.await()
            runCurrent()
            assertEquals(ws, f.wsCount)
            if (unrelated) {
                assertEquals(CommandOutcome.ACCEPTED, result.outcome)
                assertEquals(listOf(entry), f.requests.drop(http).map { it.path })
            } else {
                assertEquals(CommandOutcome.NOT_SENT, result.outcome)
                assertContains(result.message, "核对最新账户状态")
                assertEquals(http, f.requests.size)
                verifyClean(b)
                assertEquals(result, a.placeOrder("entry", order))
                assertEquals(http, f.requests.size)
                assertTrue(a.placeOrder("new-intent", order).accepted)
                assertEquals(listOf(entry), f.requests.drop(http).map { it.path })
            }
        }

    @Test fun blockedForOverThirtySecondsNeverStartsRecoveryForUnsentWrite() = runTest {
        fixture { b, f, a ->
            val release = CompletableDeferred<Unit>()
            val queue = b.field("restQueue") as TradovateRestQueue
            var occupied = 0
            val holds = List(8) { launch { queue.request({ true }) { occupied++; release.await() } } }
            advanceTimeBy(8 * 300L); runCurrent()
            assertEquals(8, occupied)
            val syncs = f.account.sent.count { it == "user/syncrequest" }
            val task = async { a.placeOrder("waiting", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)) }
            runCurrent()
            assertFalse(task.isCompleted)
            assertFalse(b.market.value.tradingReady)
            assertContains(b.market.value.statusMessage, "尚未发送")
            b.apiBudget.observe(null, entry, 200, penaltyMs = 25)
            advanceTimeBy(31_000)
            verifyClean(b)
            assertFalse(task.isCompleted)
            release.complete(Unit)
            holds.joinAll()
            val result = task.await()
            assertEquals(CommandOutcome.NOT_SENT, result.outcome)
            assertContains(result.message, "核对最新账户状态")
            assertTrue(f.requests.none { it.path == entry })
            assertEquals(syncs, f.account.sent.count { it == "user/syncrequest" })
            assertTrue(b.market.value.tradingReady)
            verifyClean(b)
        }
    }

    @Test fun finalAdmissionIsAtomicWithBothRouteEpochsAndLoginEpoch() = runTest {
        for (path in listOf(oco, cancel, null)) {
            val budget = ApiBudget { currentTime }
            val intent = budget.tradeStamp().forReplacementCancel()
            val epoch = budget.checkRoute(cancel, intent)
            if (path == null) budget.observe(null, null, 429, standardHost = false, retryAfterMs = 10)
            else budget.observe(null, path, 200, penaltyMs = 10)
            advanceTimeBy(10)
            assertFailsWith<TradovateRemoteException> {
                budget.admit(false, cancel, BudgetWork.REQUIRED, queuedEpoch = epoch, trade = intent)
            }
            assertEquals(0, budget.state.value.total)
            val fresh = budget.tradeStamp()
            assertNotNull(budget.admit(false, cancel, BudgetWork.REQUIRED, trade = fresh))
        }
    }

    @Test fun ticketAtSubmissionAndZeroLengthTicketCannotReleaseAnOldIntent() = runTest {
        val budget = ApiBudget { currentTime }
        budget.observe(null, oco, 200, penaltyMs = 25)
        val held = budget.tradeStamp()
        advanceTimeBy(25)
        assertFailsWith<TradovateRemoteException> { budget.checkRoute(cancel, held.forReplacementCancel()) }
        val old = budget.tradeStamp()
        budget.observe(null, entry, 200, quotaRow("""{"p-ticket":"mock","p-time":0}"""))
        assertFailsWith<TradovateRemoteException> { budget.checkRoute(entry, old) }
        budget.checkRoute(entry, budget.tradeStamp())
        budget.checkRoute(cancel, held) // a plain cancel does not depend on OCO
    }

    @Test fun restoredRouteCountdownUsesMonotonicTimeOnly() = runTest {
        val store = object : ApiBudgetStore {
            var saved: String? = null
            override suspend fun read() = saved
            override suspend fun write(value: String) { saved = value }
        }
        var wall = 1890000000000L
        val before = ApiBudget({ wall }) { currentTime }
        before.restore(store)
        before.observe(null, "order/dryrun?hidden=123", 200, penaltyMs = 35000)
        before.observe(null, oco, 200, penaltyMs = 120000)
        before.save(store, force = true)
        assertFalse("hidden" in assertNotNull(store.saved))
        for (change in listOf(WINDOW_MS, -2 * WINDOW_MS)) {
            wall += change
            val b = ApiBudget({ wall }) { currentTime }
            b.restore(store)
            assertEquals(mapOf("order/dryrun" to 35000L, oco to 120000L), b.state.value.routeWaitMs)
            assertEquals(0L, b.state.value.cooldownMs)
            advanceTimeBy(35000)
            b.tick()
            assertEquals(mapOf(oco to 85000L), b.state.value.routeWaitMs)
            advanceTimeBy(85000)
            b.tick()
            assertEquals(0, b.state.value.pausedRoutes)
            assertTrue(b.state.value.routeWaitMs.isEmpty())
        }
    }
}
