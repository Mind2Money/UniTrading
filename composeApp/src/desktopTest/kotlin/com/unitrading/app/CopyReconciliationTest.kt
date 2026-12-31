package com.unitrading.app

import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicRatioInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.*

class CopyReconciliationTest {
    private val a = CopyAccount("tdv", "A")
    private val b = CopyAccount("rith", "B")
    private val group = CopyGroup("team", "team", a, followers = listOf(CopyFollower(b, maxContracts = COPY_QTY_CEILING)))
    private val setup = CopyTrialSetup("NQH7", mapOf(a to 10, b to 10))
    private val empty = AccountSnapshot(a.account, 100000L)
    private val buy = OrderRequest("NQH7", Side.BUY, OrderKind.MARKET, 100L)
    private val quotas = listOf(CopyQuota(10, 10000L))

    private fun side(micro: Boolean, ratio: Int? = null, account: Long? = 4L, product: Long? = null, single: Long? = null) =
        RithmicRatioInfo(null, ratio, micro, account, product, single, false)

    @Test fun unknownRatioNeverGetsTheUserEnteredDiscount() {
        val cap = assertNotNull(copyRmsCapacity("NQH27", listOf(side(false), side(false)),
            listOf(side(true, 10), side(true))))
        assertEquals(1, cap.rms?.ratio)
        val q = assertNotNull(cap.quota("NQH27", 10))
        assertEquals(400L, q.available(true, CopyLots()))
        assertEquals(100L, q.available(true, CopyLots(100, 200)))
        assertTrue(q.exceeds(CopyLots(100, 400)))
        assertFalse(q.exceeds(CopyLots(100, 300)))
    }

    @Test fun productAndSingleOrderLimitsAreNativeAcrossBothSidesAndMultipliers() {
        val cap = assertNotNull(copyRmsCapacity("MNQH27", listOf(
            side(true, 5, 20, 50, 8), side(true, 5, 18, 60, 12)),
            listOf(side(false, product = 3, account = 15, single = 2), side(false, account = 18))))
        val q = assertNotNull(cap.quota("MNQH27", 10))
        assertEquals(15, cap.max)
        assertEquals(300L, q.available(false, CopyLots(), false))
        assertEquals(200L, q.available(false, CopyLots()))
        assertEquals(800L, q.available(true, CopyLots()))
        assertEquals(5000L, q.available(true, CopyLots(), false))
        val doubled = group.copy(followers = listOf(group.followers.single().copy(size = CopySize.RATIO, value = 2.0)))
        val leader = CopyCapacity(100, "custom", 1, unit = "Mini")
        val projected = assertNotNull(doubled.quotas(mapOf(a to leader, b to cap), setup.copy(symbol = "MNQH7")))[b]!!
        assertEquals(100L, projected.available(false, CopyLots()))
        assertEquals(400L, projected.available(true, CopyLots()))
        assertEquals(2500L, projected.available(true, CopyLots(), false))
        val display = assertNotNull(doubled.limit(mapOf(a to leader, b to cap), setup.copy(symbol = "MNQH7"),
            empty, CopyReservations()))
        assertEquals(25, display.microRoom)
        assertEquals(4, display.microRemaining)
    }

    @Test fun manualAndCachedCapsNeverRelaxKnownBrokerLimits() {
        val channels = assertNotNull(copyRmsCapacity("NQH27", List(2) { side(false) }, List(2) { side(true, 5) }))
        val custom = CopyCapacity(20, "custom", 1, unit = "Micro", rms = channels.rms)
        val reduced = custom.tightenedBy(channels.copy(max = 3), "MNQH27", 2)
        assertEquals(6, reduced.max)
        assertEquals(6, reduced.tightenedBy(channels, "MNQH27", 10).max)
        val noRatio = assertNotNull(copyRmsCapacity("MNQH27",
            List(2) { side(true) }, List(2) { side(false) }))
        assertEquals(1, channels.tightenedBy(noRatio, "NQH27", 10).rms?.ratio)
    }

    @Test fun missingSidesCannotAuthorizeGrowth() {
        val mini = List(2) { side(false, account = null) }
        val micro = List(2) { side(true, 10, null, 0) }
        assertNull(copyRmsCapacity("NQH27", mini, micro))
        assertEquals(0L, assertNotNull(assertNotNull(copyRmsCapacity("NQH27", mini, micro, manual = true))
            .quota("NQH27", 10)).available(true, CopyLots()))
        assertFails { copyRmsCapacity("NQH27", mini, micro.map { it.copy(incomplete = true) }) }
        assertFails { copyRmsCapacity("NQH27", mini, emptyList()) }
    }

    private fun accepted(ledger: CopyReservations, book: AccountSnapshot = empty, request: OrderRequest = buy) {
        val pending = assertNotNull(ledger.reserve(a, book, quotas, RiskCheck.Place(request)) {})
        pending.finish(TradeResult(true, "accepted", "new"))
    }

    private fun fill(id: String, side: Side, size: Long, order: String) =
        Execution(id, buy.symbol, side, size, 5000L, 1, order)

    @Test fun rapidRoundTripReleasesOnlyWithDistinctKnownFillsAndMatchingNet() {
        val ledger = CopyReservations()
        val initial = empty.copy(executions = listOf(fill("old", Side.SELL, 100L, "earlier")))
        accepted(ledger, initial)
        val entry = fill("entry", Side.BUY, 100L, "new")
        val exit = fill("close", Side.SELL, 100L, "close")
        val opened = initial.copy(executions = initial.executions + entry)
        assertEquals(100L, ledger.outstanding(a, opened))
        assertEquals(100L, ledger.outstanding(a, opened.copy(executions = opened.executions + exit.copy(sideKnown = false))))
        assertEquals(100L, ledger.outstanding(a, opened.copy(executions = opened.executions + listOf(exit, exit))))
        val closed = opened.copy(executions = opened.executions + exit)
        assertEquals(100L, ledger.outstanding(a, closed.copy(holdingsComplete = false)))
        assertEquals(100L, ledger.outstanding(a, closed.copy(accountId = "other")))
        assertEquals(0L, ledger.outstanding(a, closed))
        assertEquals(0L, ledger.outstanding(a, empty))
    }

    @Test fun confirmedCancellationAndPartialTerminalWaitForConsistentSnapshot() = runBlocking {
        val ledger = CopyReservations()
        accepted(ledger, request = buy.copy(lotsHundredths = 200))
        ledger.reconcileTerminal(a, empty) { _, _ -> null }
        assertTrue(ledger.hasUnsettled(a, empty, "NQH7"))
        assertFalse(ledger.hasUnsettled(a, empty, "MNQH7"))
        assertEquals(200L, ledger.outstanding(a, empty))
        ledger.reconcileTerminal(a, empty) { _, _ -> 100L }
        assertEquals(200L, ledger.outstanding(a, empty))
        val fills = empty.copy(executions = listOf(fill("partial", Side.BUY, 100L, "new")))
        ledger.reconcileTerminal(a, fills) { _, _ -> 100L }
        assertEquals(200L, ledger.outstanding(a, fills))
        val position = Position("position", buy.symbol, Side.BUY, 100L, 5000L, 0, marginMicros = 0)
        val book = fills.copy(positions = listOf(position))
        val resting = PendingOrder("new", buy.copy(lotsHundredths = 200), 0, filledLotsHundredths = 100)
        assertEquals(0L, ledger.outstanding(a, book.copy(orders = listOf(resting))))
        assertEquals(200L, ledger.outstanding(a, book))
        ledger.reconcileTerminal(a, book) { _, _ -> 0L }
        assertEquals(200L, ledger.outstanding(a, book))
        ledger.reconcileTerminal(a, book) { symbol, id ->
            assertEquals("NQH7", symbol)
            assertEquals("new", id)
            100L
        }
        assertEquals(0L, ledger.outstanding(a, book))
        assertEquals(900L, ledger.room(a, book, quotas, buy))
        accepted(ledger)
        ledger.reconcileTerminal(a, empty) { _, _ -> 0L }
        assertEquals(0L, ledger.outstanding(a, empty))
    }

    @Test fun staleCancelEvidenceNeverClearsAReplacementWithTheSameId() = runBlocking {
        val ledger = CopyReservations()
        accepted(ledger)
        ledger.reconcileTerminal(a, empty) { _, _ ->
            ledger.settled(a, "new")
            accepted(ledger)
            0L
        }
        assertEquals(100L, ledger.outstanding(a, empty))
    }

    @Test fun suspendedLegFreezesOnlyThatDeliveryAndRechecksAtLastWrite() {
        val leader = Sandbox(a, tdv, BrokerEnvironment.REMOTE_DEMO)
        val child = Sandbox(b, rith, BrokerEnvironment.RITHMIC_PAPER)
        val cap = CopyCapacity(10, "custom", 1)
        val view = MutableStateFlow(CopyView(groups = listOf(group), active = setOf(group.id),
            runningFollowers = mapOf(group.id to setOf(b)), trialSetups = mapOf(group.id to setup),
            capacities = mapOf(a to cap, b to cap)))
        val policy = DesktopCopyPolicy(BrokerRegistry(listOf(leader, child)), view, { _, _, _ -> }, { _, _, _ -> })
        val before = assertNotNull(policy.reserve(leader, leader, RiskCheck.Place(buy)))
        assertTrue(before.validForSend())
        view.value = view.value.copy(routes = mapOf(CopyRouteKey(b, "NQH27") to CopyRouteState(CopyRouteMode.STOPPED)))
        assertFalse(before.validForSend())
        before.finish(TradeResult(false, "not sent", outcome = CommandOutcome.NOT_SENT))
        assertEquals(0L, policy.room(leader, leader, buy))
        assertFails { policy.reserve(leader, leader, RiskCheck.Place(buy)) }
        assertContains(assertNotNull(policy.entryRefusal(leader, leader, RiskCheck.Place(buy))), "恢复")
        val micro = buy.copy(symbol = "MNQH7")
        assertNull(policy.entryRefusal(leader, leader, RiskCheck.Place(micro)))
        assertTrue(assertNotNull(policy.room(leader, leader, micro)) > 0)
        leader.fill(100)
        val exit = buy.copy(side = Side.SELL)
        assertTrue(assertNotNull(policy.reserve(leader, leader, RiskCheck.Place(exit))).validForSend())
        assertFails { policy.reserve(leader, leader, RiskCheck.Place(exit.copy(lotsHundredths = 200))) }
        assertNull(policy.entryRefusal(leader, leader, RiskCheck.PositionStop("p", leader.price, null)))
        view.value = view.value.copy(routes = emptyMap())
        assertNull(policy.entryRefusal(leader, leader, RiskCheck.Place(buy)))
    }

    @Test fun tradingDayBoundaryUsesCmeSessionNotCivilMidnight() {
        fun at(s: String) = Instant.parse(s).toEpochMilli()
        val monday = CopyCapacity(10, "test", at("2026-12-27T23:15:00Z"))
        assertFalse(monday.crossedTradingDay("NQH7", at("2026-12-28T15:00:00Z")))
        assertTrue(monday.crossedTradingDay("NQH7", at("2026-12-28T23:15:00Z")))
        val summer = CopyCapacity(10, "test", at("2026-06-01T15:00:00Z"))
        assertFalse(summer.crossedTradingDay("NQU6", at("2026-06-01T21:59:00Z")))
        assertTrue(summer.crossedTradingDay("NQU6", at("2026-06-01T22:01:00Z")))
    }

    @Test fun editedReservationsTrackJustTheLatestQuantityIncludingImmediateRoundTrip() = runBlocking {
        val key = CopyAccount("tdv","A")
        val empty = AccountSnapshot("A", 10000000L)
        val quotas = listOf(CopyQuota(10,10000))
        val order = OrderRequest("NQH7", Side.BUY, OrderKind.LIMIT, 200L, 10000L)
        for (later in listOf(100L,300L)) {
            val entries = CopyReservations()
            entries.reserve(key,empty,quotas,RiskCheck.Place(order)) {}!!.finish(TradeResult(true,"ok","entry"))
            val working = empty.copy(orders = listOf(PendingOrder("entry",order,0)))
            assertEquals(800L,entries.room(key,working,quotas,order))
            val change = RiskCheck.Change("entry",10000L,later)
            entries.reserve(key,working,quotas,change) {}!!.finish(TradeResult(false,"no"))
            assertEquals(800L,entries.room(key,working,quotas,order))
            entries.reserve(key,working,quotas,change) {}!!.finish(TradeResult(true,"ok","entry"))
            assertEquals(1000L - maxOf(200L,later),entries.room(key,working,quotas,order))
            val edited = working.copy(orders = listOf(PendingOrder("entry",order.copy(lotsHundredths=later),0,2)))
            val stale = edited.copy(orders = listOf(edited.orders.single().copy(version = 1)))
            assertTrue(entries.outstanding(key,stale) > 0L)
            assertEquals(1000L-later,entries.room(key,edited,quotas,order))
            assertEquals(0L,entries.outstanding(key,edited))
            val entry = Execution("trade1","NQH7",Side.BUY,later,10000L,1,"entry")
            val exit = entry.copy(id="trade2",orderId="exit",side=Side.SELL,timeMs=2)
            val flat = empty.copy(executions=listOf(entry,exit))
            assertEquals(1000L,entries.room(key,flat,quotas,order))
        }
    }

    @Test fun unknownReceiptUsesVerifiedIdOnlyAndNeverExpiresOnItsOwn() = runBlocking {
        val key = CopyAccount("tdv","A")
        val empty = AccountSnapshot("A",10000000)
        val ledger = CopyReservations()
        val order = OrderRequest("NQH7",Side.BUY,OrderKind.MARKET,100)
        for (id in listOf("known",null)) {
            ledger.reserve(key,empty,listOf(CopyQuota(10,10000)),RiskCheck.Place(order)) {}!!
                .finish(TradeResult(false,"timeout",id,CommandOutcome.UNKNOWN))
        }
        ledger.reconcileTerminal(key,empty) { _,_ -> null }
        assertEquals(200L, ledger.outstanding(key,empty))
        ledger.reconcileTerminal(key,empty) { _,id -> assertEquals("known",id); 0L }
        assertEquals(100L, ledger.outstanding(key,empty))
        assertTrue(ledger.uncertain(key,empty).single().contains("编号未知"))
    }

    @Test fun liveNewOrderTrialDoesNotSubtractTheHeldQuantityTwice() = runBlocking {
        val source = Sandbox(CopyAccount("tdv","A"),tdv,BrokerEnvironment.LIVE)
        val setup = CopyTrialSetup(tdv.symbol,mapOf(source.key to 10))
        val hints = OrderCapacityCache(MemorySnapshotStore())
        source.capacity = 1000L
        val first = probeCopyLimit(source.key,source,source,hints,null,tdv,setup)
        source.fill(400)
        source.capacity = 600L
        source.state.value = source.state.value.copy(balanceMicros=source.state.value.balanceMicros-1000)
        val live = probeCopyLimit(source.key,source,source,hints,first,tdv,setup,liveRefresh=true)
        val quota = assertNotNull(live.value.quota(tdv.symbol,10))
        assertEquals(600L,quota.available(false,CopyLots(400)))
        assertEquals(1000L,quota.available(false,CopyLots()))
        source.capacity = 1000L
        val capped = probeCopyLimit(source.key,source,source,hints,first,tdv,setup,liveRefresh=true)
        assertEquals(10,capped.value.max)
    }
}
