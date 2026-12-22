package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class SharedProtectionTest {
    private val session = TradovateSession(TradovateEnvironment.DEMO, "synthetic-mock-session-only",
        null, 42, "mock", 4102444800000)
    private class Store(var text: String? = null) : ApiBudgetStore {
        var writes = 0
        var broken = false
        override suspend fun read() = text
        override suspend fun write(value: String) {
            if (broken) error("storage unavailable")
            text = value
            writes++
        }
    }

    @Test fun restartAgesOnlyOutstandingCallsAndRetainsDryrunPacing() = runTest {
        val store = Store()
        var wall = 1_800_000_000_000L
        suspend fun start() = TradovateRequestBudgets(testScheduler.timeSource) { wall }.acquire(session).also { it.restore(store) }
        val first = start()
        first.reserve(null)
        first.admit(false, "order/dryrun", BudgetWork.REQUIRED)
        advanceTimeBy(60_000)
        wall += 60_000
        first.dispatch(true)
        first.reserve(null)
        first.save(store, force = true)
        wall += 500
        val half = start()
        assertEquals(500L, half.dryDelay(null))
        assertEquals(2, half.state.value.total)
        wall += WINDOW_MS - 60_500
        val next = start()
        assertEquals(0, next.state.value.rest)
        assertEquals(1, next.state.value.ws)
        assertEquals(1, next.state.value.dryrun)
        assertEquals(60_000L, next.state.value.nextReleaseMs)
        wall += 60_000
        val expired = start()
        assertEquals(0, expired.state.value.total)
        assertEquals(0, expired.state.value.dryrun)
    }

    @Test fun rollbackAndV1CannotEraseLiveRecordsOrBrokerGuard() = runTest {
        val store = Store()
        val b = ApiBudget({ 1_800_000_000_000 }) { currentTime }
        b.restore(store)
        val n = b.admit(false, "account/list", BudgetWork.REQUIRED)
        b.observe(n, "account/list", 429)
        b.save(store, true)
        for (wall in listOf(1_700_000_000_000L, 1_900_000_000_000L)) {
            val recovered = ApiBudget({ wall }) { currentTime }
            recovered.restore(store)
            assertEquals(if (wall < 1_800_000_000_000) 1 else 0, recovered.state.value.total)
            assertEquals(WINDOW_MS, recovered.waitMs())
            assertFailsWith<TradovateRemoteException> { recovered.dispatch(true) }
        }
        val old = Store("""{"version":1,"rest":[150],"ws":[],"dry":[50],"cooldown":0,"routes":{},"remind":0,"pace":0}""")
        val legacy = ApiBudget { currentTime }
        legacy.restore(old)
        assertEquals(1, legacy.state.value.total)
        assertEquals(1, legacy.state.value.dryrun)
        advanceTimeBy(50)
        legacy.tick()
        assertEquals(1, legacy.state.value.total)
        assertEquals(0, legacy.state.value.dryrun)
        advanceTimeBy(100)
        legacy.tick()
        assertEquals(0, legacy.state.value.total)
    }

    @Test fun clockCorrectionAfterSavingDuringRollbackDoesNotClearDryrun() = runTest {
        var wall = 1_800_000_000_000L
        val store = Store()
        val b = ApiBudget({ wall }) { currentTime }
        b.restore(store)
        advanceTimeBy(3000)
        wall -= WINDOW_MS * 2
        b.reserve(null)
        b.save(store,true)
        wall = 1_800_000_003_100L
        val restored = ApiBudget({ wall }) { currentTime }
        restored.restore(store)
        assertEquals(1, restored.state.value.dryrun)
        assertEquals(WINDOW_MS - 100, restored.state.value.dryrunNextMs)
        assertEquals(900L, restored.dryDelay(null))
    }

    @Test fun serializedSavesCoalesceAndFailuresDoNotDropRunningCounts() = runTest {
        val store = Store()
        val b = ApiBudget({ 1000 }) { currentTime }
        b.restore(store)
        repeat(1000) { b.dispatch(it % 2 == 0) }
        coroutineScope { repeat(30) { launch { b.save(store) } } }
        assertEquals(1, store.writes)
        b.dispatch(false)
        store.broken = true
        b.save(store, true)
        assertEquals("WRITE_FAILED", b.state.value.persistence)
        assertEquals(1001, b.state.value.total)
        store.broken = false
        b.save(store, true)
        val next = ApiBudget({ 1000 }) { currentTime }
        coroutineScope { repeat(30) { launch { next.restore(store) } } }
        assertEquals(501, next.state.value.rest)
        assertEquals(500, next.state.value.ws)
        assertEquals(2, store.writes)
    }

    @Test fun idleLastBrokerReplacementRetainsBothLedgersAndLongRouteHold() = runTest {
        val pool = TradovateRequestBudgets(testScheduler.timeSource)
        val first = pool.acquire(session)
        first.dispatch(true)
        repeat(400) { first.reserve(null) }
        first.observe(null, "order/cancelorder", 200, quotaRow("""{"p-time":3700}"""))
        pool.release(session,first)
        val login = TradovateSession(TradovateEnvironment.DEMO,"mock-token-replacement-1234",null,42,"new",null)
        val second = pool.acquire(login)
        assertSame(first,second)
        assertEquals(1, second.state.value.total)
        assertFailsWith<DryrunHourlyLimitReached> { second.dryDelay(null) }
        pool.release(login,second)
        advanceTimeBy(WINDOW_MS)
        val third = pool.acquire(login)
        assertFailsWith<TradovateRemoteException> { third.checkRoute("order/cancelorder") }
        assertFalse(third.paused())
        assertEquals(0,third.state.value.dryrun)
        advanceTimeBy(100_000)
        third.checkRoute("order/cancelorder")
    }

    @Test fun retryAfterSupportsBothHttpFormsWithoutTrustingErrorText() {
        assertEquals(3000L,retryAfterMillis(" 3 ",null))
        assertEquals(7000L,retryAfterMillis("Sun, 06 Nov 1994 08:49:44 GMT","Sun, 06 Nov 1994 08:49:37 GMT"))
        assertNull(retryAfterMillis("-4",null))
        assertNull(retryAfterMillis("retry 429",null))
        assertNull(retryAfterMillis(null,null))
    }

    @Test fun customGatewayRestWaitAndEndpointTicketHaveDistinctScopes() = runTest {
        val host = TradovateHosts("demo-api.example.ninjatrader.com","md.example.ninjatrader.com")
        val b = ApiBudget { currentTime }
        val fake = MockTradovateWire()
        var ticket = false
        var calls = 0
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                calls++
                throw TradovateRemoteException(429,"mock").also {
                    it.retryAfterMs = 3000
                    if (ticket) it.penaltyMs = 4100
                }
            }
        }
        suspend fun read(hosts: TradovateHosts): TradovateRemoteException {
            val n = b.admit(false, BALANCE_PATH, BudgetWork.REQUIRED)
            return assertFailsWith {
                wire.dispatchRest(hosts,"mock","POST",BALANCE_PATH,null,null,null,this,b,n)
            }
        }
        assertEquals(3000L,read(host).scopedWaitMs)
        assertEquals(3000L,b.waitMs())
        advanceTimeBy(2999)
        assertFailsWith<TradovateRemoteException> { b.admit(true,"authorize",BudgetWork.REQUIRED) }
        advanceTimeBy(1)
        ticket = true
        assertEquals(4100L,read(host).scopedWaitMs)
        assertFalse(b.paused())
        assertNotNull(b.admit(true,"user/syncrequest",BudgetWork.REQUIRED))
        advanceTimeBy(4099)
        assertFailsWith<TradovateRemoteException> { b.checkRoute(BALANCE_PATH) }
        advanceTimeBy(1)
        b.checkRoute(BALANCE_PATH)
        assertNull(read(session.hosts).scopedWaitMs)
        assertEquals(WINDOW_MS,b.waitMs())
        assertEquals(3,calls)
        assertEquals(calls,b.state.value.rest)
    }

    @Test fun optionalReadersRespectScopedWaitWithoutStartingOwnHour() {
        val balance = BalancePause()
        assertTrue(balance.record(BalanceMetric.Http429, null, 100, 2000))
        assertTrue(balance.blocked(2099))
        assertFalse(balance.blocked(2100))
        val fee = FeeReadPolicy()
        fee.failure(FeeEndpoint.ITEMS,429,100,2000)
        assertFalse(fee.allowed(FeeEndpoint.ITEMS,2099))
        assertTrue(fee.allowed(FeeEndpoint.ITEMS,2100))
    }

    @Test fun wsEnvelopePenaltyOnRedirectedHostBlocksOnlyTheNamedRoute() = runTest {
        val b = ApiBudget { currentTime }
        val fake = MockTradovateWire()
        var calls = 0
        val wire = object : TradovateWireSocket by fake.market {
            override suspend fun send(text: String) {
                if (text.startsWith("md/getChart") && calls++ == 0) {
                    val id = text.lines()[1]
                    fake.market.queue.send("""[{"i":$id,"s":429,"p-time":2,"p-ticket":"mock","d":{}}]""")
                } else fake.market.send(text)
            }
        }
        val socket = TradovateSocket(wire,backgroundScope,{},{})
        socket.budget = b
        socket.standardHost = false
        try {
            socket.authorize("fake")
            val params = quotaRow("{}")
            assertEquals(429, assertFailsWith<TradovateRemoteException> { socket.request("md/getChart",params) }.status)
            assertFalse(b.paused())
            socket.request("md/cancelChart",params)
            advanceTimeBy(1999)
            assertFailsWith<TradovateRemoteException> { socket.request("md/getChart",params) }
            assertEquals(1,calls)
            advanceTimeBy(1)
            socket.request("md/getChart",params)
            assertEquals(2,calls)
            assertEquals(4,b.state.value.ws)
        } finally { socket.close() }
    }

    private val writes = listOf("order/placeorder","order/placeoso","order/placeoco",
        "order/modifyorder","order/cancelorder","order/liquidateposition")

    private suspend fun TestScope.checkWrite(route: String, payload: String, expected: CommandOutcome, penalized: Boolean = false) {
        val fake = MockTradovateWire()
        val paths = mutableListOf<String>()
        val wire = object : TradovateWire by fake {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String, path: String, body: JsonObject?): JsonElement {
                if (path !in writes) return fake.request(hosts,token,method,path,body)
                paths.add(path)
                return quotaRow(payload)
            }
        }
        val offset = currentTime
        val broker = TradovateBroker(session,wire,CoroutineScope(backgroundScope.coroutineContext +
            SupervisorJob(backgroundScope.coroutineContext.job)), now = { 1_798_589_000_000L + currentTime - offset },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
        val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
        q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q,testScheduler.timeSource)
        try {
            broker.connect()
            broker.watch("MESZ6",Timeframe.M5)
            advanceTimeBy(1000)
            val a = broker.openSession("100")
            val stamp = "2026-12-30T00:00:00Z"
            if (route in listOf("order/liquidateposition","order/placeoco"))
                fake.account.entity("position",quotaRow("""{"id":900,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500,"timestamp":"$stamp"}"""))
            if (route in listOf("order/modifyorder","order/cancelorder")) {
                fake.account.entity("order",quotaRow("""{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","timestamp":"$stamp"}"""))
                fake.account.entity("orderVersion",quotaRow("""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Limit","price":5510}"""))
            }
            runCurrent()
            val p = a.state.value.positions.singleOrNull()
            suspend fun send(id: String) = when (route) {
                "order/cancelorder" -> a.cancelOrder(id,"710")
                "order/modifyorder" -> a.modifyOrder(id,"710",1110,5_511_000_000)
                "order/liquidateposition" -> a.closePosition(id,p!!.id)
                "order/placeoco" -> a.modifyProtection(id,p!!.id,p.version,5_490_000_000,5_510_000_000)
                "order/placeoso" -> a.placeOrder(id,OrderRequest("MESZ6",Side.BUY,OrderKind.LIMIT,100,5_499_000_000,5_490_000_000,5_510_000_000))
                else -> a.placeOrder(id,OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,100))
            }
            val before = broker.apiUsage.value.total
            val reply = send("original")
            assertEquals(expected, reply.outcome, "$route ${reply.message}")
            assertEquals(expected == CommandOutcome.ACCEPTED, reply.accepted)
            assertFalse("secret" in reply.message)
            assertEquals(reply, send("original"))
            assertEquals(listOf(route),paths)
            assertFalse(broker.apiBudget.paused())
            assertEquals(if (penalized) 1 else 0,broker.apiUsage.value.pausedRoutes)
            assertEquals(expected == CommandOutcome.REJECTED,broker.market.value.tradingReady)
            if (penalized || expected == CommandOutcome.UNKNOWN)
                assertEquals(CommandOutcome.NOT_SENT,send("second").outcome,route)
            assertEquals(before + 1, broker.apiUsage.value.total)
            val beforeTasks = fake.requests.size
            advanceTimeBy(3000)
            runCurrent()
            // A position event requires exactly one balance refresh at +2s. It must not replay a write.
            val expectedReads = if (p == null) emptyList() else listOf(BALANCE_PATH)
            assertEquals(expectedReads, fake.requests.drop(beforeTasks).map { it.path })
            assertEquals(listOf(route),paths)
            assertEquals(before + 1 + expectedReads.size, broker.apiUsage.value.total)
            assertEquals(fake.requests.size + paths.size, broker.apiUsage.value.rest)
            assertEquals(fake.account.sent.size + fake.market.sent.size, broker.apiUsage.value.ws)
            if (expected == CommandOutcome.UNKNOWN) assertFalse(broker.market.value.tradingReady)
        } finally { broker.disconnect(); runCurrent() }
    }

    @Test fun everyTradeWriteRejectsHttp200TicketAndDoesNotReplay() = runTest {
        for (path in writes) checkWrite(path,
            """{"orderId":700,"ocoId":701,"p-ticket":"secret","p-time":2}""",CommandOutcome.REJECTED,true)
    }

    @Test fun waitOnlyAndCaptchaAreNotSuccessfulReceipts() = runTest {
        for (path in writes) {
            checkWrite(path,"""{"p-time":2}""",CommandOutcome.REJECTED,true)
            checkWrite(path,"""{"p-captcha":true}""",CommandOutcome.REJECTED,true)
        }
    }

    @Test fun ordinaryWriteRejectionsAreDefinitiveAndDoNotFreezeAnotherOperation() = runTest {
        for (path in writes) for (response in listOf("""{"errorText":"declined"}""",
            """{"errorCode":42}""","""{"failureReason":"Unauthorized"}"""))
            checkWrite(path,response,CommandOutcome.REJECTED)
    }

    @Test fun ambiguousAndInvalidWriteResultsDoNotPermitSecondSubmission() = runTest {
        for (path in writes) for (response in listOf("{}", """{"failureReason":"UnknownReason"}""",
            """{"errorCode":{},"orderId":700}""", """{"orderId":700,"errorText":"conflict"}"""))
            checkWrite(path,response,CommandOutcome.UNKNOWN)
        checkWrite("order/placeorder","""{"orderId":0}""",CommandOutcome.UNKNOWN)
    }

    @Test fun modifyAndCancelRecognizeCommandAcknowledgements() = runTest {
        for (path in listOf("order/modifyorder","order/cancelorder"))
            checkWrite(path,"""{"commandId":812}""",CommandOutcome.ACCEPTED)
    }

    @Test fun expiredShortPenaltyStillRetiresAlreadyQueuedSocketCall() = runTest {
        val fake = MockTradovateWire()
        val b = ApiBudget { currentTime }
        val gate = CompletableDeferred<Unit>()
        val wire = object : TradovateWireSocket by fake.market {
            override suspend fun send(text: String) {
                if (text.startsWith("md/subscribequote")) gate.await()
                fake.market.send(text)
            }
        }
        val socket = TradovateSocket(wire, backgroundScope, {}, {})
        socket.budget = b
        try {
            socket.authorize("mock")
            val holder = async { socket.request("md/subscribequote",quotaRow("{}")) }
            runCurrent()
            val stale = async {
                assertFailsWith<TradovateRemoteException> { socket.request("md/getChart",quotaRow("{}")) }
            }
            runCurrent()
            b.observe(null,"md/getChart",200,quotaRow("""{"p-time":0.2}"""))
            advanceTimeBy(300)
            gate.complete(Unit)
            holder.await()
            assertEquals(NOT_SENT, stale.await().status)
            assertEquals(listOf("authorize","md/subscribequote"),fake.market.sent)
            socket.request("md/getChart",quotaRow("{}"))
            assertEquals(1,fake.market.sent.count { it == "md/getChart" })
            assertEquals(3,b.state.value.total)
        } finally { socket.close() }
    }

    @Test fun queuedRestCannotReplayAfterShortServerCooldown() = runTest {
        val f = BalanceFixture(this, 2)
        try {
            f.broker.connect()
            f.settle()
            f.clear()
            val b = f.broker.apiBudget
            val before = b.state.value.total
            val initial = f.fake.requests.size
            // Start the next call during the first request's 300 ms pacing interval.
            // Await the mock wire, since connection warm-up can itself own the first slot.
            val received = CompletableDeferred<Unit>()
            f.hook = { id, row -> if (id == 100L) received.complete(Unit); row }
            val first = async { f.broker.refreshDailyPnl("100") }
            received.await()
            val queued = async { f.broker.refreshDailyPnl("101") }
            runCurrent()
            assertEquals(1,f.sent.size)
            b.observe(null, "account/list",429, standardHost = false, retryAfterMs = 20)
            advanceTimeBy(120)
            first.await()
            queued.await()
            assertFalse(b.paused())
            assertEquals(1,f.sent.size)
            assertEquals(before + 1,b.state.value.total)
            f.broker.refreshDailyPnl("101")
            assertEquals(2,f.sent.size)
            val others = f.fake.requests.drop(initial).map { it.path.substringBefore('?') }
            assertEquals(listOf("$LIMITS/ldeps"), others)
            assertEquals(before + 2 + others.size,b.state.value.total)
            assertEquals(listOf(100L,101L),f.sent.map { it.id })
        } finally { f.stop() }
    }

    @Test fun sharedHourOnlyExpiresAtTheLastSendAndLongerHeaderWins() = runTest {
        val b = ApiBudget { currentTime }
        val first = b.admit(false,"account/list",BudgetWork.REQUIRED)
        advanceTimeBy(1000)
        b.dispatch(true)
        b.observe(first,"account/list",429,retryAfterMs=WINDOW_MS + 5000)
        advanceTimeBy(500)
        b.observe(first,"account/list",429,retryAfterMs=100)
        assertEquals(WINDOW_MS+4500,b.waitMs())
        advanceTimeBy(WINDOW_MS+4499)
        assertFailsWith<TradovateRemoteException> { b.admit(false,"order/cancelorder",BudgetWork.REQUIRED,true) }
        advanceTimeBy(1)
        assertNotNull(b.admit(false,"order/cancelorder",BudgetWork.REQUIRED,true))
        assertEquals(1,b.state.value.total)
    }

    @Test fun actualDryrunAndCountersSurviveLastDisconnectReplacementAndNewRegistry() = runTest {
        val store = Store()
        fun registry() = TradovateRequestBudgets(testScheduler.timeSource) { 1_800_000_000_000 + currentTime }
        val pool = registry()
        var previous = ApiUsage()
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        for ((i,owner) in listOf(pool,pool,registry()).withIndex()) {
            val f = MockTradovateWire().apply {
                capacityCheck = { quotaRow("""{"rejectReason":"MaxOrderQtyLimitReached"}""") }
            }
            val login = TradovateSession(TradovateEnvironment.DEMO,"synthetic-token-relogin-$i",null,42,"demo",4102444800000)
            val b = TradovateBroker(login,f,CoroutineScope(backgroundScope.coroutineContext +
                SupervisorJob(backgroundScope.coroutineContext.job)),now = { 1_798_589_000_000L + currentTime },
                budgets = owner,budgetStore = store)
            val q = b.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(b)
            q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q,testScheduler.timeSource)
            try {
                b.connect()
                assertEquals(i,b.apiUsage.value.dryrun)
                val a = b.openSession(if (i == 1) "101" else "100")
                assertEquals(0L,a.orderCapacity(order).maximumLotsHundredths)
                assertEquals(1,f.requests.count { it.path == "order/dryrun" })
                val after = b.apiUsage.value
                assertEquals(i + 1,after.dryrun)
                assertEquals(previous.rest + f.requests.size, after.rest)
                assertEquals(previous.ws + f.account.sent.size + f.market.sent.size,after.ws)
                previous = after
            } finally {
                b.disconnect()
                // Wait for exactly the disconnect checkpoint, even when the disk dispatcher is asynchronous.
                b.apiBudget.save(store,force=true)
                runCurrent()
            }
        }
        assertFalse("synthetic" in assertNotNull(store.text))
    }
}
