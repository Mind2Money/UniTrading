package com.unitrading.tradovate

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ApiBudgetTest {
    private suspend fun ApiBudget.seed(total: Int) {
        repeat(total - state.value.total) { assertTrue(dispatch(false)) }
    }

    @Test fun exactWindowAndNoRepeatWhileHoveringAtRed() = runTest {
        val b = ApiBudget { currentTime }
        b.seed(1)
        advanceTimeBy(60_000)
        b.seed(2)
        advanceTimeBy(WINDOW_MS - 61_000)
        b.seed(3499)
        assertEquals(ApiPressure.NORMAL,b.pressure)
        b.seed(3500)
        assertEquals(ApiPressure.YELLOW,b.pressure)
        b.seed(3999)
        assertEquals(ApiPressure.YELLOW,b.pressure)
        assertTrue(b.dispatch(true,BudgetWork.PRELOAD))
        assertEquals(ApiPressure.ORANGE,b.pressure)
        for (kind in listOf(BudgetWork.FEE,BudgetWork.PRELOAD,BudgetWork.AUTO_SEARCH))
            assertFalse(b.dispatch(false,kind))
        assertEquals(4000,b.state.value.total)
        assertFalse(b.state.value.showNotice)
        b.dispatch(true)
        assertTrue(b.state.value.showNotice)
        assertEquals(ApiPressure.ORANGE,b.pressure)
        advanceTimeBy(999)
        b.tick()
        assertEquals(4001,b.state.value.total)
        advanceTimeBy(1)
        b.tick()
        assertEquals(4000,b.state.value.total)
        assertFalse(b.state.value.showNotice)
        b.dispatch(true)
        assertEquals(ApiPressure.ORANGE,b.pressure)
        assertFalse(b.state.value.showNotice)
        advanceTimeBy(60_000)
        b.tick()
        assertEquals(4000,b.state.value.total)
        b.dispatch(false)
        assertTrue(b.state.value.showNotice)
        assertTrue(b.dispatch(false,BudgetWork.HISTORY_DETAILS))
        b.seed(4499)
        assertEquals(ApiPressure.ORANGE,b.pressure)
        assertTrue(b.dispatch(false,BudgetWork.HISTORY_DETAILS))
        assertEquals(ApiPressure.RED,b.pressure)
        assertFalse(b.dispatch(false,BudgetWork.HISTORY_DETAILS))
        advanceTimeBy(11_999)
        b.tick()
        assertTrue(b.state.value.showNotice)
        advanceTimeBy(1)
        b.tick()
        assertFalse(b.state.value.showNotice)
        assertEquals(ApiPressure.RED,b.pressure)
        advanceTimeBy(WINDOW_MS)
        b.tick()
        assertEquals(ApiUsage(),b.state.value)
    }

    @Test fun actualRestAndBothSocketsContinuePastRedThenIdleExpiry() = runTest {
        with(QuotaWire(this, accounts = 2)) {
            try {
                load()
                fun verify() {
                    val u = broker.apiUsage.value
                    assertEquals(paths.size,u.rest)
                    assertEquals(fake.account.sent.size + fake.market.sent.size,u.ws)
                    assertEquals(u.rest+u.ws,u.total)
                }
                verify()
                val initial = broker.apiUsage.value.total
                for (n in initial+1..5001) {
                    broker.refreshDailyPnl(if (n%2 == 0) "100" else "101")
                    verify()
                    val u = broker.apiUsage.value
                    assertEquals(n,u.total)
                    if (n in 3499..3500 || n in 3999..4001 || n in 4499..4501 || n==4600 || n==4800 || n==5000 || n==5001) {
                        println("BUDGET actual=$n rest=${u.rest} ws=${u.ws} pressure=${u.pressure} notice=${u.showNotice}")
                        assertEquals(when {
                            n < 3500 -> ApiPressure.NORMAL
                            n < 4000 -> ApiPressure.YELLOW
                            n < 4500 -> ApiPressure.ORANGE
                            else -> ApiPressure.RED
                        }, u.pressure)
                        assertEquals(n == 4001, u.showNotice)
                    }
                }
                assertFalse(broker.apiUsage.value.showNotice)
                val sync = fake.account.sent.size
                broker.resynchronize()
                tick(1500)
                assertTrue(fake.account.sent.size > sync)
                assertTrue(broker.apiUsage.value.total>5001)
                verify()
                tick(WINDOW_MS + 1001)
                assertEquals(ApiUsage(),broker.apiUsage.value)
            } finally { broker.disconnect() }
        }
    }

    @Test fun idleMaintenanceReleasesSeparateWireBurstsWithoutAnotherRequest() = runTest {
        with(QuotaWire(this@runTest)) {
            try {
                load()
                // QuotaWire.tick only advances the coroutine scheduler. Do not manually tick ApiBudget.
                tick(WINDOW_MS + 2_000)
                assertEquals(0, broker.apiUsage.value.total)
                val start = paths.size
                val sockets = fake.account.sent.size + fake.market.sent.size
                fun expect(remaining: Int, sent: Int) {
                    val usage = broker.apiUsage.value
                    assertEquals(sent, paths.size - start)
                    assertEquals(sockets, fake.account.sent.size + fake.market.sent.size)
                    assertEquals(remaining, usage.rest)
                    assertEquals(0, usage.ws)
                    assertEquals(remaining, usage.total)
                }
                repeat(80) { broker.refreshDailyPnl("100") }
                expect(80, 80)
                val firstEnd = currentTime
                tick(600_000)
                repeat(120) { broker.refreshDailyPnl("100") }
                expect(200, 200)
                val secondEnd = currentTime
                tick(firstEnd + WINDOW_MS + 1_001 - currentTime)
                expect(120, 200)
                tick(secondEnd + WINDOW_MS + 1_001 - currentTime)
                expect(0, 200)
            } finally { broker.disconnect() }
        }
    }

    @Test fun concurrentDispatchDoesNotResetOrDuplicate() = runTest {
        val b = ApiBudget { 100L }
        withContext(Dispatchers.Default) {
            repeat(12) { i -> launch { repeat(500) { assertTrue(b.dispatch(i%2==0)) } } }
        }
        assertEquals(ApiUsage(3000,3000,true,6000,6000,WINDOW_MS),b.state.value)
        assertEquals(0, ApiBudget { 100L }.state.value.total)
    }

    @Test fun automaticSearchStopsAtOrangeButManualReadsAndHardLimitRemain() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                assertTrue(checks.reference(input).first().explicitDenial)
                broker.apiBudget.seed(4000)
                assertNull(checks.firstDeniedCheck(input,700))
                assertEquals(0,sends)
                broker.apiBudget.seed(4501)
                assertNull(checks.firstDeniedCheck(input,700))
                assertEquals(700L,account.orderCapacity(input,700).maximumLotsHundredths)
                assertEquals(2,sends)
                repeat(398) { assertEquals(QuantityDecision.ACCEPTED,checks.check(QuantityCheck(input)).decision) }
                val end = broker.apiUsage.value.total
                assertEquals(400,sends)
                assertEquals(400,checks.check(QuantityCheck(input)).quota?.used)
                assertEquals(400,sends)
                assertEquals(end,broker.apiUsage.value.total)
            } finally { broker.disconnect() }
        }
    }

    @Test fun crossingDuringAutomaticBoundaryConfirmationCannotIssueAnotherProbe() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                broker.apiBudget.seed(3999)
                assertNull(checks.firstDeniedCheck(input,700)?.maximumLotsHundredths)
                assertEquals(1,sends)
                assertEquals(4000,broker.apiUsage.value.total)
                assertEquals(700L,account.orderCapacity(input,700).maximumLotsHundredths)
                assertEquals(3,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun foregroundChartAndCleanupStillRunWhilePreloadWaits() = runTest {
        with(QuotaWire(this)) {
            try {
                load()
                broker.apiBudget.seed(4000)
                val before = fake.market.sent.size
                broker.preloadHistory(listOf("MESZ6" to Timeframe.M5))
                tick(6000)
                assertEquals(before,fake.market.sent.size)
                broker.apiBudget.seed(4500)
                broker.watch("MESZ6", Timeframe.M1)
                tick(1200)
                assertContains(fake.market.sent.drop(before),"md/getChart")
                assertTrue(broker.market.value.tradingReady)
                assertEquals(fake.market.sent.size + fake.account.sent.size,broker.apiUsage.value.ws)
            } finally { broker.disconnect() }
        }
    }

    @Test fun yellowSpacesBackgroundReadsAndOrangeDefersThenResumes() = runTest {
        for (level in listOf(0,3500,4000,4500)) {
            val f = FeeFixture(this,100)
            try {
                f.broker.apiBudget.seed(level)
                f.connect()
                f.settle()
                if (level >= 4000) {
                    assertTrue(f.sent.isEmpty())
                    f.invalidate()
                    advanceTimeBy(5000)
                    assertTrue(f.sent.isEmpty())
                    advanceTimeBy(WINDOW_MS)
                    f.settle()
                }
                assertEquals(2, f.sent.size)
                val spacing = f.sent.last().at - f.sent.first().at
                println("BUDGET fees start=$level intervalMs=$spacing")
                if (level==3500) assertTrue(spacing>=1000) else assertTrue(spacing in 100..999)
                assertEquals(100,f.fees().size)
            } finally { f.stop() }
        }
    }

    @Test fun actualBrokerPenaltyAnd429StayIndependentOfLocalWarning() = runTest {
        with(QuotaWire(this)) {
            try {
                load()
                broker.apiBudget.seed(4500)
                fake.capacityCheck = { quotaRow("""{"p-ticket":"test","p-time":5}""") }
                assertContains(account.orderCapacity(input,null).message.orEmpty(),"时间惩罚")
                assertContains(account.orderCapacity(input,null).message.orEmpty(),"时间惩罚")
                assertEquals(1,sends)
                tick(5000)
                fake.capacityCheck = { throw TradovateRemoteException(429,"mock") }
                assertContains(account.orderCapacity(input,null).message.orEmpty(),"429")
                assertTrue(broker.apiUsage.value.cooldownMs > 0)
                assertEquals(2,sends)
                assertEquals(4502,broker.apiUsage.value.total)
            } finally { broker.disconnect() }
        }
    }

    @Test fun redDoesNotMaskRawSocket429OrCountHeartbeat() = runTest {
        val budget = ApiBudget { currentTime }
        budget.seed(4500)
        val fake = MockTradovateWire()
        val wire = object : TradovateWireSocket by fake.market {
            override suspend fun send(text: String) {
                if (text.startsWith("md/getChart")) {
                    val id = text.lines()[1]
                    fake.market.queue.send("""a[{"s":429,"i":$id,"d":{}}]""")
                } else fake.market.send(text)
            }
        }
        val socket = TradovateSocket(wire,backgroundScope,{},{})
        socket.budget = budget
        try {
            socket.authorize("synthetic")
            advanceTimeBy(7501)
            assertEquals(1,budget.state.value.ws)
            assertEquals(NOT_SENT,assertFailsWith<TradovateRemoteException> {
                socket.request("md/getChart",quotaRow("{}"),work = BudgetWork.PRELOAD)
            }.status)
            assertEquals(429,assertFailsWith<TradovateRemoteException> {
                socket.request("md/getChart",quotaRow("{}"))
            }.status)
            assertEquals(2,budget.state.value.ws)
        } finally { socket.close() }
    }
    @Test fun redAllowsTradesAndStillChecksOwnershipAndVersions() = runTest {
        val stamp = "2026-12-30T00:00:00Z"
        for (start in listOf(3499,3500,4000,4001,4500,4501,5001))
        for (operation in listOf("open","limit","trigger","oso","add","reduce","modify","cancel","stop","take","close","flatten")) {
            val wire = MockTradovateWire()
            val login = TradovateSession(TradovateEnvironment.DEMO,"synthetic-red-budget-token",null,42,"test",4102444800000)
            val broker = TradovateBroker(login,wire,CoroutineScope(backgroundScope.coroutineContext +
                SupervisorJob(backgroundScope.coroutineContext.job)),now = { 1798589000000L + currentTime },
            budgets = TradovateRequestBudgets(testScheduler.timeSource))
            val q = broker.javaClass.getDeclaredField("restQueue").apply { isAccessible = true }.get(broker)
            q.javaClass.getDeclaredField("clock").apply { isAccessible = true }.set(q,testScheduler.timeSource)
            try {
                broker.connect()
                broker.watch("MESZ6",Timeframe.M5)
                advanceTimeBy(1000)
                // Each matrix case receives a new market tick at its own virtual time.
                wire.market.quote(time = 1_798_589_000_000L + currentTime)
                runCurrent()
                val a = broker.openSession("100")
                suspend fun entity(type: String, text: String) = wire.account.entity(type,quotaRow(text))
                if (operation !in listOf("open","limit","trigger","oso","modify","cancel")) {
                    val held = if (operation=="reduce") 2 else 1
                    entity("position","""{"id":900,"accountId":100,"contractId":200,"netPos":$held,"netPrice":5500,"timestamp":"$stamp"}""")
                }
                if (operation in listOf("modify","cancel")) {
                    entity("order","""{"id":710,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","timestamp":"$stamp"}""")
                    entity("orderVersion","""{"id":1110,"orderId":710,"orderQty":1,"orderType":"Limit","price":5510}""")
                }
                if (operation in listOf("stop","take")) {
                    entity("order","""{"id":701,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":702,"timestamp":"$stamp"}""")
                    entity("order","""{"id":702,"accountId":100,"contractId":200,"action":"Sell","ordStatus":"Working","parentId":700,"ocoId":701,"timestamp":"$stamp"}""")
                    entity("orderVersion","""{"id":1701,"orderId":701,"orderQty":1,"orderType":"Stop","stopPrice":5490}""")
                    entity("orderVersion","""{"id":1702,"orderId":702,"orderQty":1,"orderType":"Limit","price":5510}""")
                }
                runCurrent()
                broker.apiBudget.seed(start)
                if (start == 4001) {
                    repeat(400) { broker.apiBudget.reserve(null) }
                    assertFailsWith<DryrunHourlyLimitReached> { broker.apiBudget.dryDelay(null) }
                }
                val p = a.state.value.positions.singleOrNull()
                val result = when (operation) {
                    "limit" -> a.placeOrder(operation,OrderRequest("MESZ6",Side.BUY,OrderKind.LIMIT,100,5_499_000_000))
                    "trigger" -> a.placeOrder(operation,OrderRequest("MESZ6",Side.BUY,OrderKind.STOP,100,5_510_000_000))
                    "oso" -> a.placeOrder(operation,OrderRequest("MESZ6",Side.BUY,OrderKind.LIMIT,100,5_499_000_000,5_490_000_000,5_510_000_000))
                    "modify" -> {
                        assertFalse(a.modifyOrder("stale","710",1100,5_511_000_000).accepted)
                        assertFalse(broker.openSession("101").modifyOrder("foreign","710",1110,5_511_000_000).accepted)
                        a.modifyOrder("move","710",1110,5_511_000_000)
                    }
                    "cancel" -> a.cancelOrder("cancel","710")
                    "stop" -> a.modifyProtection("stop",p!!.id,p.version,5_491_000_000,p.takeProfit)
                    "take" -> a.modifyProtection("take",p!!.id,p.version,p.stopLoss,5_512_000_000)
                    "close" -> a.closePosition("close",p!!.id)
                    "flatten" -> broker.confirmedFlatten("100",{true}) {
                        it.expectedSide = p!!.side
                        a.closePosition("flatten",p.id)
                    }
                    else -> a.placeOrder(operation,OrderRequest("MESZ6",
                        if (operation=="reduce") Side.SELL else Side.BUY,OrderKind.MARKET,100))
                }
                assertTrue(result.accepted,"$operation ${result.message}")
                val sent = wire.requests.single { it.path.startsWith("order/") }
                val expected = when (operation) {
                    "oso" -> "placeoso"
                    "cancel" -> "cancelorder"
                    "stop","take","modify" -> "modifyorder"
                    "close","flatten" -> "liquidateposition"
                    else -> "placeorder"
                }
                assertEquals("order/$expected",sent.path)
                if (operation=="stop") assertEquals(5_491_000_000L,sent.body?.priceValue("stopPrice"))
                if (operation=="take") assertEquals(5_512_000_000L,sent.body?.priceValue("price"))
                assertEquals(start + 1,broker.apiUsage.value.total)
                println("BUDGET from=$start $operation -> ${sent.path}")
            } finally { broker.disconnect(); runCurrent() }
        }
    }

    @Test fun manualJoinKeepsAnAutomaticFlightEligibleWhenCrossingOrange() = runTest {
        with(QuotaWire(this,true)) {
            try {
                load()
                broker.apiBudget.seed(3999)
                val automatic = async { checks.firstDeniedCheck(input,700) }
                tick(100)
                assertEquals(1,sends)
                val manual = async { account.orderCapacity(input,700) }
                tick(1100)
                assertEquals(700L,manual.await().maximumLotsHundredths)
                assertEquals(700L,automatic.await()?.maximumLotsHundredths)
                assertEquals(2,sends)
            } finally { broker.disconnect() }
        }
    }

    @Test fun redDefersMissingHistoryEntitiesWithoutLosingThem() = runTest {
        for (start in listOf(4000,4501)) {
            val f = FeeFixture(this,2)
            try {
                f.fake.historyItems["fill"] = f.fake.snapshot.getValue("fills").jsonArray
                f.fake.snapshot = JsonObject(f.fake.snapshot + ("fills" to JsonArray(emptyList())))
                f.broker.apiBudget.seed(start)
                f.connect()
                f.settle()
                fun reads() = f.fake.requests.count { it.path.startsWith("fill/items") }
                assertEquals(if (start == 4000) 1 else 0,reads())
                assertTrue(f.sent.isEmpty())
                advanceTimeBy(WINDOW_MS + 3000)
                f.settle()
                assertEquals(1,reads())
                assertEquals(1,f.sent.size)
                assertEquals(setOf(1L,2L),f.fees().keys)
            } finally { f.stop() }
        }
    }

    @Test fun yellowPreloadDelaysWithoutPostponingVisibleCharts() = runTest {
        with(QuotaWire(this)) {
            try {
                load()
                broker.apiBudget.seed(3500)
                broker.preloadHistory(listOf("MESZ6" to Timeframe.M5))
                tick(400)
                assertFalse("md/getChart" in fake.market.sent)
                broker.watch("MESZ6",Timeframe.M1)
                tick(300)
                assertEquals(1,fake.market.sent.count { it=="md/getChart" })
                tick(2500)
                assertTrue(fake.market.sent.count { it=="md/getChart" }>=2)
            } finally { broker.disconnect() }
        }
    }
}
