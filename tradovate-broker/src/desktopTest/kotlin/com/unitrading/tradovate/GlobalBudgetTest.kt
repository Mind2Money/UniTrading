package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class GlobalBudgetTest {
    private fun session(environment: TradovateEnvironment = TradovateEnvironment.DEMO, accessToken: String = "synthetic-global-test-token",
        userId: Long = 42, expiresAtMs: Long = 4102444800000) = TradovateSession(environment, accessToken, null,
        userId, "test", expiresAtMs)
    private val login = session()
    private fun TestScope.client(pool: TradovateRequestBudgets, wire: TradovateWire,
        session: TradovateSession = login): TradovateBroker {
        val worker = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext.job))
        val b = TradovateBroker(session, wire, worker, now = { 1798589000000L + currentTime }, budgets = pool)
        val q = b.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(b)
        q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q, testScheduler.timeSource)
        return b
    }

    @Test fun twoBrokersOneLoginWithRenewalAndResyncShareExactWireCounts() = runTest {
        val pool = TradovateRequestBudgets(testScheduler.timeSource)
        val wires = List(2) { MockTradovateWire() }
        val a = client(pool, wires.first())
        val b = client(pool, wires.last(), session(expiresAtMs = 1798589010000L))
        try {
            a.connect()
            b.connect()
            a.watch("MESZ6", Timeframe.M5)
            b.watch("MESZ6", Timeframe.M1)
            advanceTimeBy(1000)
            b.resynchronize()
            a.refreshDailyPnl("101")
            b.refreshDailyPnl("100")
            runCurrent()
            assertSame(a.apiUsage, b.apiUsage)
            assertEquals("auth/renewaccesstoken", wires.last().requests.first().path)
            val u = a.apiUsage.value
            assertEquals(wires.sumOf { it.requests.size }, u.rest)
            assertEquals(wires.sumOf { it.account.sent.size + it.market.sent.size }, u.ws)
            assertEquals(0, pool.acquire(session(userId = 77)).state.value.total)
            assertEquals(0, pool.acquire(session(environment = TradovateEnvironment.LIVE)).state.value.total)
            a.disconnect()
            runCurrent()
            assertSame(b.apiBudget, pool.acquire(session(accessToken = "synthetic-rotated-login-token")))
            assertTrue(b.apiUsage.value.total >= u.total)
        } finally { a.disconnect(); b.disconnect() }
    }

    @Test fun budgetExpiresLocallyAfterLastReconnectFailsWithoutFurtherTraffic() = runTest {
        val mock = MockTradovateWire()
        var offline = false
        var failed = 0
        var rest = 0
        val wire = object : TradovateWire by mock {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String,
                body: JsonObject?): JsonElement {
                check(!path.startsWith("order/"))
                rest++
                if (offline) {
                    failed++
                    error("Mock offline")
                }
                return mock.request(hosts, token, method, path, body)
            }
        }
        fun traffic() = Triple(rest, mock.account.sent.size, mock.market.sent.size)
        val broker = client(TradovateRequestBudgets(testScheduler.timeSource), wire)
        try {
            broker.connect()
            advanceTimeBy(3_000)
            repeat(80) { broker.refreshDailyPnl("100") }
            offline = true
            mock.account.queue.close()
            advanceTimeBy(65_000)
            runCurrent()
            assertEquals(3, failed)
            val sent = traffic()
            assertEquals(sent.toList().sum(), broker.apiUsage.value.total)
            assertTrue(broker.apiUsage.value.total >= 80)
            // No manual tick, new dispatch or socket event can refresh the observed value here.
            advanceTimeBy(WINDOW_MS + 2_000)
            runCurrent()
            assertEquals(sent, traffic())
            assertEquals(0, broker.apiUsage.value.total)
            assertEquals(0, broker.apiUsage.value.rest)
            assertEquals(0, broker.apiUsage.value.ws)
        } finally { broker.disconnect() }
    }

    @Test fun checkpointsPreserveWindowReservationCooldownAndDedupWithoutSecrets() = runTest {
        var stored: String? = null
        val store = object : ApiBudgetStore {
            override suspend fun read() = stored
            override suspend fun write(value: String) { stored = value }
        }
        val b = TradovateRequestBudgets(testScheduler.timeSource) { 1_800_000_000_000L + currentTime }.acquire(login)
        b.restore(store)
        repeat(4499) { b.dispatch(false) }
        b.reserve(null)
        val sequence = b.admit(true, "authorize", BudgetWork.REQUIRED)
        b.observe(sequence, "authorize", 429, quotaRow("""{"p-ticket":"secret","p-time":5}"""))
        b.save(store, force = true)
        val text = assertNotNull(stored)
        for (key in listOf("test-token","secret","userId","account","p-ticket","accessToken"))
            assertFalse(key in text)
        val next = TradovateRequestBudgets(testScheduler.timeSource) { 1_800_000_000_000L + currentTime }.acquire(login)
        next.restore(store)
        next.restore(store)
        assertEquals(4500, next.state.value.total)
        assertEquals(1, next.state.value.dryrun)
        assertFalse(next.state.value.showNotice)
        assertEquals(WINDOW_MS, next.waitMs())
        advanceTimeBy(WINDOW_MS-1)
        assertFailsWith<TradovateRemoteException> { next.dispatch(false) }
        advanceTimeBy(1)
        next.tick()
        assertEquals(0, next.state.value.total)
        assertEquals(0, next.state.value.dryrun)
        assertTrue(next.dispatch(true))
    }

    @Test fun manyCallersAndMultipleHoursRetainOnlyLiveEvents() = runTest {
        var time = 0L
        val b = ApiBudget { time }
        withContext(Dispatchers.Default) {
            List(1000) { i -> async { assertTrue(b.dispatch(i % 2 == 0)) } }.awaitAll()
        }
        assertEquals(500, b.state.value.rest)
        assertEquals(500, b.state.value.ws)
        repeat(24) {
            time += 600000
            repeat(200) { b.dispatch(true) }
            time += WINDOW_MS - 600001
            b.tick()
            assertEquals(if (it == 0) 1200 else 400, b.state.value.total)
            time++
            b.tick()
            assertEquals(200, b.state.value.total)
            time++
            b.tick()
            assertEquals(200, b.state.value.total)
            time += 599999
            b.tick()
            assertEquals(0, b.state.value.total)
            repeat(200) { b.dispatch(false) }
        }
    }

    @Test fun staleAndConcurrent429UseMostRecentSendAcrossBothTransports() = runTest {
        val b = ApiBudget { currentTime }
        val first = b.admit(false, "account/list", BudgetWork.REQUIRED)
        advanceTimeBy(900)
        val latest = b.admit(true, "user/syncrequest", BudgetWork.REQUIRED)
        advanceTimeBy(100)
        b.observe(first, "account/list", 429)
        assertEquals(WINDOW_MS - 100, b.waitMs())
        advanceTimeBy(100)
        coroutineScope { repeat(10) { launch { b.observe(latest, "user/syncrequest", 429) } } }
        assertEquals(WINDOW_MS - 200, b.waitMs())
        assertFailsWith<TradovateRemoteException> { b.admit(false, "order/liquidateposition", BudgetWork.REQUIRED, true) }
        assertEquals(2, b.state.value.total)
        // A late unmatched frame cannot safely shorten a known wait.
        b.observe(null, null, 429)
        assertEquals(WINDOW_MS, b.waitMs())
        advanceTimeBy(WINDOW_MS - 1)
        assertFailsWith<TradovateRemoteException> { b.dispatch(true) }
        advanceTimeBy(1)
        assertTrue(b.dispatch(true))
        assertEquals(1, b.state.value.total)
    }

    @Test fun queuedRestAndReconnectCannotBypassUser429EvenWithoutDiagnostics() = runTest {
        for (enabled in listOf(false, true)) {
            val f = BalanceFixture(this, 20)
            try {
                if (enabled) ApiDiagnostics.install(ApiMeter({ currentTime }, backgroundScope) {})
                f.broker.connect(); f.settle(); f.clear()
                val gate = CompletableDeferred<Unit>()
                var received = 0L
                f.hook = { _, _ -> gate.await(); received = currentTime; throw TradovateRemoteException(429, "hidden") }
                val before = f.broker.apiUsage.value.total
                val jobs = f.ids.map { launch { f.broker.refreshDailyPnl(it.toString()) } }
                advanceTimeBy(50)
                gate.complete(Unit)
                jobs.joinAll()
                assertEquals(1, f.sent.size)
                assertEquals(before + 1, f.broker.apiUsage.value.total)
                val cooldown = f.broker.apiBudget.waitMs()
                assertTrue(cooldown > 0)
                f.replace()
                advanceTimeBy(cooldown - 1)
                assertTrue(f.fake.socketUrls.isEmpty())
                assertTrue(f.fake.requests.isEmpty())
                assertEquals(1, f.sent.size)
                f.hook = { _, row -> row }
                advanceTimeBy(1)
                runCurrent()
                (f.field("reconnectJob") as? Job)?.join()
                f.settle()
                assertTrue(f.fake.requests.any { it.path == "account/list" })
                // BalancePause additionally protects this endpoint from response time.
                assertEquals(1, f.sent.size)
                assertTrue(currentTime < received + WINDOW_MS)
                advanceTimeBy(received + WINDOW_MS - currentTime)
                f.broker.refreshDailyPnl("100")
                assertEquals(2, f.sent.size)
                assertNotNull(f.state().dailyPnl)
                if (enabled) {
                    val report = ApiDiagnostics.summary()
                    assertContains(report, "Global429Count=1")
                    assertContains(report, "RecoveryCount=1")
                    assertFalse("hidden" in report)
                }
            } finally { f.stop() }
        }
    }

    @Test fun cancelledSendLockWaiterAndHeartbeatAreFreeAndTimeoutIsCounted() = runTest {
        val f = MockTradovateWire()
        val gate = CompletableDeferred<Unit>()
        val b = ApiBudget { currentTime }
        var heartbeats = 0
        var requests = 0
        val wire = object : TradovateWireSocket by f.market {
            override suspend fun send(text: String) {
                if (text == "[]") { heartbeats++; return }
                requests++
                when {
                    text.startsWith("md/subscribequote") -> gate.await()
                    text.startsWith("md/subscribeDOM") -> error("test failure")
                    else -> f.market.send(text)
                }
            }
        }
        val socket = TradovateSocket(wire, backgroundScope, {}, {})
        socket.budget = b
        try {
            socket.authorize("synthetic")
            val blocked = launch { assertFailsWith<TimeoutCancellationException> { socket.request("md/subscribequote", quotaRow("{}")) } }
            runCurrent()
            val waiting = launch { socket.request("md/getChart", quotaRow("{}")) }
            runCurrent()
            waiting.cancelAndJoin()
            gate.complete(Unit)
            blocked.join()
            assertFailsWith<IllegalStateException> { socket.request("md/subscribeDOM", quotaRow("{}")) }
            assertEquals(3, requests)
            assertEquals(requests, b.state.value.ws)
            f.market.queue.send("""a[{"s":429,"i":2,"d":{}}]""")
            runCurrent()
            assertTrue(b.paused())
            val beats = heartbeats
            advanceTimeBy(5001)
            assertTrue(heartbeats >= beats + 2)
            assertFailsWith<TradovateRemoteException> { socket.request("md/getChart", quotaRow("{}")) }
            assertEquals(3, requests)
        } finally { socket.close() }
    }

    @Test fun crossing4499DuringReplacementDoesNotInterruptProtectionOrReplayOnFailure() = runTest {
        for (start in listOf(3999,4000,4499,4500))
        for (code in listOf(200, 429, 503, NOT_SENT)) {
            val wire = MockTradovateWire()
            val b = client(TradovateRequestBudgets(testScheduler.timeSource), wire)
            try {
                b.connect()
                b.watch("MESZ6", Timeframe.M5)
                advanceTimeBy(1000)
                // Each matrix case receives a new market tick at its own virtual time.
                wire.market.quote(time = 1_798_589_000_000L + currentTime)
                runCurrent()
                val a = b.openSession("100")
                val stamp = "2026-12-30T00:00:00Z"
                wire.account.entity("position", quotaRow("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$stamp"}"""))
                wire.account.entity("order", quotaRow("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","timestamp":"$stamp"}"""))
                wire.account.entity("orderVersion", quotaRow("""{"id":1701,"orderId":701,"orderQty":1,"orderType":"Stop","price":5510,"stopPrice":5490,"text":"${PROTECTION_TAG_PREFIX}first"}"""))
                runCurrent()
                val p = a.state.value.positions.single()
                assertEquals("701",p.stopLossOrderId)
                repeat(start - b.apiUsage.value.total) { b.apiBudget.dispatch(false) }
                wire.onOrder = { path, _ ->
                    if (path == "order/cancelorder") {
                        assertEquals(start + 1, b.apiUsage.value.total)
                        wire.account.entity("order", quotaRow("""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Canceled","timestamp":"$stamp"}"""))
                        if (code == NOT_SENT) b.apiBudget.observe(null, null, 429)
                    } else if (code != 200) throw TradovateRemoteException(code,"mock")
                }
                val result = a.modifyProtection("new-pair", p.id, p.version, p.stopLoss, 5_510_000_000)
                val expected = when (code) {
                    200 -> CommandOutcome.ACCEPTED
                    429 -> CommandOutcome.REJECTED
                    503 -> CommandOutcome.UNKNOWN
                    else -> CommandOutcome.NOT_SENT
                }
                assertEquals(expected, result.outcome, result.message)
                if (code != 200) assertContains(result.message, "原止损已撤销")
                assertEquals(start + if (code == NOT_SENT) 1 else 2, b.apiUsage.value.total)
                if (code == 429 || code == NOT_SENT) {
                    val flatten = b.confirmedFlatten("100", { true }) {
                        it.expectedSide = p.side
                        a.closePosition("emergency", p.id)
                    }
                    assertFalse(flatten.accepted)
                    assertTrue(b.apiBudget.paused())
                }
                advanceTimeBy(1000)
                val expectedOrders = if (code == NOT_SENT) listOf("order/cancelorder")
                    else listOf("order/cancelorder", "order/placeoco")
                assertEquals(expectedOrders, wire.requests.map { it.path }.filter { it.startsWith("order/") })
            } finally { b.disconnect() }
        }
    }

    @Test fun lossyDiagnosticsCannotChangeActualTotalsOrLetARequestEscape() = runTest {
        val meter = ApiMeter({ currentTime }, backgroundScope) {}
        ApiDiagnostics.install(meter)
        try {
            val b = ApiBudget { currentTime }
            // The single consumer cannot run until this producer yields.
            repeat(10000) { b.dispatch(it % 2 == 0) }
            assertEquals(10000, b.state.value.total)
            assertEquals(ApiPressure.RED, b.pressure)
            b.observe(null,null,429)
            assertFailsWith<TradovateRemoteException> { b.dispatch(false) }
            runCurrent()
            b.tick()
            val report = meter.summary()
            assertFalse("lost=0 " in report)
            assertContains(report, "GlobalRequests3600s=10000")
            assertContains(report, "Global429Count=1")
            assertContains(report, "BlockedBeforeSend=1")
        } finally { ApiDiagnostics.disable() }
    }

    @Test fun routePenaltiesDoNotPromoteAnErrorToUser429OrFollowQueryIds() = runTest {
        val b = ApiBudget { currentTime }
        val path = "fillFee/deps"
        val first = b.admit(false, path, BudgetWork.FEE)
        for (status in listOf(401, 403, 423, 500, 503, 200)) {
            b.observe(first, path, status, quotaRow("""{"errorText":"429 simultaneous chart"}"""))
            b.checkRoute(path)
            assertFalse(b.paused())
        }
        b.observe(first, path, 200, quotaRow("""{"p-ticket":"not-logged","p-time":2.125}"""))
        assertTrue(b.admit(false,"order/cancelorder", BudgetWork.REQUIRED) != null)
        advanceTimeBy(2124)
        assertFailsWith<TradovateRemoteException> { b.checkRoute("$path?masterid=777") }
        advanceTimeBy(1)
        b.checkRoute("$path?masterid=333")
        b.observe(first, path, 200, quotaRow("""{"p-time":1,"p-captcha":true}"""))
        advanceTimeBy(WINDOW_MS - 1)
        assertFailsWith<TradovateRemoteException> { b.checkRoute(path) }
        assertFalse(b.paused())
        advanceTimeBy(1)
        b.checkRoute(path)
    }

    @Test fun crossInstanceRest429StopsQueuedWebsocketAndManualOrderWork() = runTest {
        val pool = TradovateRequestBudgets(testScheduler.timeSource)
        val one = MockTradovateWire()
        val two = MockTradovateWire()
        val a = client(pool, one)
        val b = client(pool, two)
        try {
            a.connect()
            b.connect()
            b.watch("MESZ6", Timeframe.M5)
            advanceTimeBy(1000)
            val account = b.openSession("100")
            one.capacityCheck = { throw TradovateRemoteException(429, "synthetic") }
            val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
            a.openSession("100").orderCapacity(order)
            assertTrue(b.apiBudget.paused())
            val n = b.apiUsage.value.total
            assertEquals(NOT_SENT, assertFailsWith<TradovateRemoteException> { b.resynchronize() }.status)
            val trade = account.placeOrder("no-replay", order)
            assertEquals(CommandOutcome.NOT_SENT, trade.outcome)
            assertContains(trade.message,"券商官方")
            assertEquals(n, b.apiUsage.value.total)
            assertFalse(two.requests.any { it.path.startsWith("order/") })
            advanceTimeBy(WINDOW_MS)
            runCurrent()
            assertFalse(b.apiBudget.paused())
            assertFalse(two.requests.any { it.path.startsWith("order/") })
            assertEquals(1, one.requests.count { it.path == "order/dryrun" })
        } finally { a.disconnect(); b.disconnect() }
    }

    @Test fun twoSocketsUseTheSameLimitBeforeTheNextSendAndStillReadPushes() = runTest {
        val fake = MockTradovateWire()
        val b = ApiBudget { currentTime }
        var events = 0
        val first = TradovateSocket(fake.market, backgroundScope, {}, {})
        val second = TradovateSocket(fake.account, backgroundScope, { events++ }, {})
        first.budget = b
        second.budget = b
        try {
            first.authorize("fake")
            second.authorize("fake")
            fake.market.queue.send("""[{"s":429,"i":1}]""")
            runCurrent()
            fake.account.entity("position", quotaRow("""{"id":1}"""))
            runCurrent()
            assertEquals(1, events)
            assertFailsWith<TradovateRemoteException> { second.request("user/syncrequest", quotaRow("{}")) }
            assertEquals(2, b.state.value.total)
            assertEquals(listOf("authorize"), fake.account.sent)
        } finally { first.close(); second.close() }
    }

    @Test fun marginalRecoveryOnlyDelaysOptionalWork() = runTest {
        val b = ApiBudget { currentTime }
        repeat(2) { b.dispatch(false) }
        advanceTimeBy(10000)
        repeat(3998) { b.dispatch(true) }
        advanceTimeBy(WINDOW_MS - 10000)
        b.tick()
        assertEquals(ApiPressure.YELLOW, b.state.value.pressure)
        assertFalse(b.dispatch(true,BudgetWork.PRELOAD))
        assertTrue(b.dispatch(false))
        advanceTimeBy(1999)
        assertFalse(b.dispatch(false,BudgetWork.FEE))
        advanceTimeBy(1)
        assertTrue(b.dispatch(false,BudgetWork.FEE))
        assertEquals(4000, b.state.value.total)
        assertFalse(b.dispatch(false,BudgetWork.AUTO_SEARCH))
    }

    @Test fun simultaneousRestAndSocketDispatchMatchWireTotals() = runTest {
        val f = MockTradovateWire()
        val b = client(TradovateRequestBudgets(testScheduler.timeSource), f)
        try {
            b.connect()
            advanceTimeBy(500)
            val initial = b.apiUsage.value.total
            val peer = MockTradovateWire()
            val socket = TradovateSocket(peer.market, backgroundScope, {}, {})
            socket.budget = b.apiBudget
            try {
                socket.authorize("fake")
                coroutineScope {
                    repeat(500) { i ->
                        launch { b.refreshDailyPnl(if (i%2 == 0) "100" else "101") }
                        launch { socket.request("md/subscribequote",quotaRow("""{"symbol":"MESZ6"}""")) }
                    }
                }
                val u = b.apiUsage.value
                assertEquals(f.requests.size, u.rest)
                assertEquals(f.account.sent.size + f.market.sent.size + peer.market.sent.size, u.ws)
                assertTrue(u.total in (initial + 503) until (initial + 1001))
                assertEquals(500, peer.market.sent.count { it == "md/subscribequote" })
            } finally { socket.close() }
        } finally { b.disconnect() }
    }
}
