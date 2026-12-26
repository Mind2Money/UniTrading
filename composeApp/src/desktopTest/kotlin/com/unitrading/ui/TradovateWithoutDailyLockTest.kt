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

@OptIn(ExperimentalCoroutinesApi::class)
class TradovateWithoutDailyLockTest {
    private class Rig(val t: TestScope) {
        val f = MockTradovateWire()
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(1_798_589_000_000L + t.currentTime)
        }
        // Use the same epoch as MockTradovateWire’s automatic initial quote.
        val wall get() = clock.now().toEpochMilliseconds()
        val reads = mutableListOf<Long>()
        var delayMs = 0L
        var pnl = 0
        var open = 0
        var broken = false
        val wire = object : TradovateWire by f {
            override suspend fun request(hosts: TradovateHosts, token: String, method: String,
                                         path: String, body: JsonObject?): JsonElement {
                if (!path.startsWith("cashBalance") || (body?.get("accountId") as? JsonPrimitive)?.longOrNull != 100L)
                    return f.request(hosts,token,method,path,body)
                reads.add(t.currentTime)
                val reply = obj("""{"totalCashValue":25000,"netLiq":25000,"initialMargin":0,"totalPnL":$pnl,"realizedPnL":${pnl-open},"openPnL":$open}""")
                delay(delayMs)
                return if (broken) obj("""{"errorText":"mock"}""") else reply
            }
        }
        val b = TradovateBroker(TradovateSession(TradovateEnvironment.DEMO, "x".repeat(26), null,
            42, "offline", 4102444800000), wire, t.backgroundScope, now = { wall },
            budgets = TradovateRequestBudgets(t.testScheduler.timeSource))
        val store = MemorySnapshotStore()
        val risk by lazy { AccountRiskController(store, clock, StandardTestDispatcher(t.testScheduler)) }
        val session by lazy { b.openSession("100") }
        val guard by lazy { risk.guard(b,session) }
        val order = OrderRequest("MESZ6",Side.BUY,OrderKind.MARKET,100)
        val trigger get() = risk.rule(b,"100").trigger
        fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
        fun cash(day:Int) = obj("""{"id":1,"accountId":100,"currencyId":1,"amount":25000,"tradeDate":{"year":2026,"month":12,"day":$day}}""")
        lateinit var monitor: Job
        fun tick(ms: Long=0) { t.advanceTimeBy(ms);t.runCurrent() }
        suspend fun connect() {
            f.snapshot = JsonObject(f.snapshot + ("cashBalances" to JsonArray(listOf(cash(30)))))
            val queue = b.javaClass.getDeclaredField("restQueue").apply { isAccessible=true }.get(b)
            queue.javaClass.getDeclaredField("clock").apply { isAccessible=true }.set(queue,t.testScheduler.timeSource)
            b.connect();b.watchQuotes(setOf("MESZ6"));tick(1000);quote()
            reads.clear(); f.requests.clear()
        }
        suspend fun quote(bid:Int=5500) { f.market.quote("$bid","${bid}.25",wall); tick() }
        suspend fun hold(q:Int, age:Long=0) {
            f.account.entity("position", obj("""{"id":901,"accountId":100,"contractId":200,"netPos":$q,"netPrice":5500,"timestamp":"${Instant.fromEpochMilliseconds(wall-age)}"}"""))
            tick()
        }
        suspend fun shutdown() { if (::monitor.isInitialized) monitor.cancelAndJoin();b.disconnect();tick() }
    }

    private fun checkRig(legacy: Boolean = true, mixed: Boolean = false, block: suspend Rig.() -> Unit) = runTest {
        val r = Rig(this)
        try {
            with(r) {
                if (legacy) store.write("account-risk-v1", """{"${b.descriptor.id}":{
                    "100":{"limits":{"loss":100000000,"profit":100000000,"action":"FLATTEN"},
                        "frozenUntil":"2099-01-01","trigger":{"day":"2026-12-30","pnl":-125000000,"flattenStatus":"WAITING"}},
                    "101":{"limits":{"loss":100000000},"frozenUntil":"2099-01-01"}}}""")
                connect()
                assertFalse(risk.storageUnreadable.value)
                assertTrue(b.capabilities.tradingDayPnl)
                assertFalse(b.capabilities.allowLocalPnlRules)
                val plugins = if (mixed) listOf(b, RiskFixture(login = "another-login")) else listOf(b)
                monitor = backgroundScope.launch { risk.monitor(BrokerRegistry(plugins)) }
                tick()
                assertNull(risk.rule(b, "100").limits)
                assertNull(trigger)
                assertNull(risk.lockingTrigger(b, session))
                assertFalse(risk.frozen(b, "100"))
                assertFalse(risk.frozen(b, "101"))
                assertNull(risk.restriction(b, session))
                block()
                assertTrue(risk.unreadFailures.value.isEmpty())
                assertNull(trigger)
            }
        } finally { r.shutdown() }
    }

    private fun Rig.noWrites() = assertTrue(f.requests.none { it.path.startsWith("order/") })

    @Test fun noPreflightOnStaleFlatAccount() = checkRig {
        tick(150000)
        repeat(100) { assertNull(risk.refusal(b, session, RiskCheck.Place(order))); quote() }
        val res = guard.placeOrder("flat", order)
        assertEquals(CommandOutcome.ACCEPTED, res.outcome, res.message)
        assertEquals(1, f.requests.count { it.path == "order/placeorder" })
        assertTrue(reads.isEmpty())
    }

    @Test fun oldTradingDayAndWaitingFlattenDoNotSurviveRestartAsActiveRules() = checkRig(mixed = true) {
        val restored = AccountRiskController(store, clock, StandardTestDispatcher(t.testScheduler))
        assertFalse(restored.storageUnreadable.value)
        assertNull(restored.rule(b, "100").trigger)
        assertNull(restored.restriction(b, session))
        assertNull(restored.rule(b, "101").limits)
        assertFalse(restored.frozen(b, "101"))
        tick(130000)
        assertTrue(reads.isEmpty())
        noWrites()
    }

    @Test fun configurationRejectedEvenWhenOldDayNeedsRefreshing() = checkRig {
        tick(130000)
        for (period in listOf(null, RiskFreeze.DAY, RiskFreeze.WEEK)) {
            assertNotNull(risk.configure(b, "100", RiskLimits(loss = 100000000), period))
            assertNotNull(risk.configure(b, "101", RiskLimits(profit = 100000000, action = RiskAction.FLATTEN), period))
        }
        assertTrue(reads.isEmpty())
        assertFalse(f.requests.any { it.path.startsWith("cashBalance/") })
        noWrites()
    }

    @Test fun cooldownAloneNeverEnablesDailyRulesOrStartsBalanceTraffic() = checkRig {
        assertNull(risk.configureCooldown(b, "100", 10, hard = true))
        tick(130000)
        val restored = AccountRiskController(store, clock, StandardTestDispatcher(t.testScheduler))
        assertEquals(10, restored.rule(b, "100").cooldown?.minutes)
        assertNull(restored.rule(b, "100").limits)
        assertNull(restored.rule(b, "100").trigger)
        assertNull(restored.restriction(b, session))
        assertTrue(reads.isEmpty())
        noWrites()
    }

    @Test fun cleanInstallWithPositionDoesNotPoll() = checkRig(legacy = false) {
        hold(1); tick(190000)
        assertEquals(1, reads.size)
        noWrites()
    }

    @Test fun oneHourWithOpenPositionKeepsOnlyAccountEventRefresh() = checkRig(mixed = true) {
        hold(1); tick(1999)
        assertTrue(reads.isEmpty())
        tick(1)
        assertEquals(1, reads.size)
        repeat(720) { tick(5000); quote() }
        assertEquals(1, reads.size)
        assertFalse(f.requests.any { it.path.startsWith("cashBalance/") })
        hold(0); tick(3000); tick(300000)
        assertEquals(2, reads.size)
        noWrites()
    }

    @Test fun staleQuotesNeverStartPolling() = checkRig {
        hold(1); tick(21000); tick(125000)
        assertEquals(1, reads.size)
        noWrites()
    }

    @Test fun lossJumpLeavesOrderOwnershipWithUser() = checkRig {
        hold(1); tick(3000)
        pnl = -101; open = -100; quote(5480)
        assertEquals(1, reads.size)
        f.account.entity("cashBalance", cash(30)); tick(3000)
        assertEquals(-101000000L, session.state.value.dailyPnl?.totalMicros)
        assertNull(risk.restriction(b, session))
        assertEquals(2, reads.size)
        assertEquals(1, session.state.value.positions.size)
        noWrites()
    }

    @Test fun profitAndNewTradingDayAreDisplayDataOnly() = checkRig {
        hold(1); tick(3000); pnl = 105; open = 105; quote(5521)
        assertEquals(1, reads.size)
        f.account.entity("cashBalance", cash(31)); tick(4000)
        assertEquals(105000000L, session.state.value.dailyPnl?.totalMicros)
        assertEquals("2026-12-31", session.state.value.dailyPnl?.tradingDay)
        assertNull(risk.restriction(b, session))
        noWrites()
    }

    @Test fun partialAndReversalAndLateFeeHaveNoExtraRiskRead() = checkRig {
        hold(2); tick(1000); hold(1); tick(3000); hold(-1); tick(3000)
        assertEquals(Side.SELL, session.state.value.positions.single().side)
        hold(0); pnl = -99; tick(4000)
        val before = reads.size
        pnl = -101
        f.account.entity("fillFee", obj("""{"id":802,"accountId":100,"commission":2}"""))
        tick(204000)
        assertEquals(before, reads.size)
        noWrites()
    }

    @Test fun oscillationCannotTriggerExtraReadOrFlatten() = checkRig {
        hold(1); tick(3000)
        repeat(100) { quote(5479); quote(5521); tick(10) }
        assertEquals(1, reads.size)
        noWrites()
    }

    @Test fun eventSnapshotDelayedBeyondQuoteJumpStillOnlyRefreshesOnce() = checkRig {
        delayMs = 1500; pnl = -125; hold(1); tick(2200)
        quote(5475); quote(); tick(1700)
        assertEquals(-125000000L, session.state.value.dailyPnl?.totalMicros)
        assertEquals(1, reads.size)
        assertNull(risk.restriction(b, session))
        noWrites()
    }

    @Test fun unorderedPositionCannotFlatten() = checkRig {
        hold(1); tick(3000); hold(0, 8000); tick(3000)
        assertEquals(100L, session.state.value.positions.single().lotsHundredths)
        val calls = reads.size
        tick(22000); assertEquals(calls, reads.size)
        noWrites()
    }

    @Test fun workingOrdersAreNotCancelledByOldRules() = checkRig {
        f.account.entity("order", obj("""{"id":801,"accountId":100,"contractId":200,"action":"Buy","ordStatus":"Working"}"""))
        f.account.entity("orderVersion", obj("""{"id":802,"orderId":801,"orderQty":1,"orderType":"Limit","price":5499}"""))
        tick(180000)
        assertTrue(session.state.value.positions.isEmpty())
        assertEquals(1, session.state.value.orders.size)
        assertTrue(reads.isEmpty())
        noWrites()
    }

    @Test fun userCanStillManuallyFlattenAfterReportedLoss() = checkRig {
        pnl = -125; hold(1); tick(3000)
        assertEquals(-125000000L, session.state.value.dailyPnl?.totalMicros)
        noWrites()
        f.onOrder = { path, _ ->
            if (path == "order/liquidateposition") t.backgroundScope.launch { delay(50); hold(0) }
        }
        val result = risk.flattenAccounts(BrokerRegistry(listOf(b)), listOf(FlattenTarget(b, session.account)))
        assertTrue(result.single().confirmed)
        tick(180000)
        assertTrue(session.state.value.positions.isEmpty())
        assertEquals(1, f.requests.count { it.path == "order/liquidateposition" })
    }

    @Test fun missingPnlNeverBecomesZeroOrLocksAccount() = checkRig {
        broken = true; hold(1); tick(3000)
        assertNull(session.state.value.dailyPnl)
        assertNull(risk.restriction(b, session))
        assertEquals(1, reads.size)
        noWrites()
    }

    @Test fun resyncRestoresPositionWithoutStartingMonitor() = checkRig {
        f.snapshot = JsonObject(f.snapshot + ("positions" to JsonArray(listOf(
            obj("""{"id":901,"accountId":100,"contractId":200,"netPos":1,"netPrice":5500}""")))))
        b.resynchronize(); tick(1000)
        assertEquals(100L, session.state.value.positions.single().lotsHundredths)
        val sent = reads.size
        assertTrue(sent > 0)
        tick(125000)
        assertEquals(sent, reads.size)
        assertEquals(1, f.market.sent.count { it == "md/subscribequote" })
        noWrites()
    }

    @Test fun rapidRoundTripStillShowsFinalPnl() = checkRig {
        delayMs = 900; hold(1); tick(50); hold(0); pnl = -111
        tick(5000)
        assertEquals(-111000000L, session.state.value.dailyPnl?.totalMicros)
        tick(90000)
        assertEquals(1, reads.size)
        noWrites()
    }

    @Test fun passiveUpdatesDoNotForceUnrelatedRiskRead() = checkRig {
        f.account.entity("position", obj("""{"id":902,"accountId":101,"contractId":200,"netPos":-1,"netPrice":5500}"""))
        tick(120000)
        assertEquals(1, f.requests.count { it.path.startsWith("cashBalance/") })
        assertTrue(reads.isEmpty())
        noWrites()
    }

    @Test fun orderLimitsSurviveMigrationAndLegacyBracketsAreCleared() = checkRig {
        val old = AccountRiskRule(
            limits = RiskLimits(loss = 100000000),
            frozenUntil = kotlinx.datetime.LocalDate.parse("2099-01-01"),
            trigger = RiskTrigger(kotlinx.datetime.LocalDate.parse("2026-12-30"), -125000000, FlattenStatus.WAITING),
            orderLimits = AccountOrderLimits(maxLots = 100, blockedSymbols = setOf("MESZ6")),
            brackets = AccountBrackets(loss = 20000000, profit = 30000000)
        )
        store.write("account-risk-v1", Json.encodeToString(mapOf(b.descriptor.id to mapOf("100" to old))))
        val restored = AccountRiskController(store, clock, StandardTestDispatcher(t.testScheduler))
        assertFalse(restored.storageUnreadable.value)
        assertEquals(old.copy(limits = null, frozenUntil = null, trigger = null, brackets = AccountBrackets()), restored.rule(b, "100"))
        assertNotNull(restored.refusal(b, session, RiskCheck.Place(order)))
        assertNotEquals(CommandOutcome.ACCEPTED, restored.guard(b, session).placeOrder("blocked", order).outcome)
        assertNull(restored.configureOrders(b, "100", old.orderLimits.copy(blockedSymbols = emptySet())))
        val next = AccountRiskController(store, clock, StandardTestDispatcher(t.testScheduler))
        assertEquals(AccountBrackets(), next.rule(b, "100").brackets)
        assertEquals(100L, next.rule(b, "100").orderLimits.maxLots)
        assertNull(next.rule(b, "100").trigger)
        assertNull(next.rules.value[b.descriptor.id]?.get("100")?.limits)
        assertNotNull(next.refusal(b, session, RiskCheck.Place(order.copy(lotsHundredths = 200))))
        noWrites()
    }
}
