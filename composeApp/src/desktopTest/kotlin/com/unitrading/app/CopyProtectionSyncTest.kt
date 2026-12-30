package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.*

class CopyProtectionSyncTest {
    private val master = Sandbox(CopyAccount("tdv", "A"), tdv, BrokerEnvironment.REMOTE_DEMO)
    private val follower = Sandbox(CopyAccount("rith", "B"), rith, BrokerEnvironment.RITHMIC_PAPER)
    private val notes = mutableListOf<String>()
    private val events = mutableListOf<String>()
    private val stop = master.price - 20 * tdv.tickSize
    private val take = master.price + 30 * tdv.tickSize

    private fun link(a: Sandbox = master, b: Sandbox = follower, session: AccountSession = b,
                     strict: Boolean = false, cancelProof: suspend (CopyEndpoint, String) -> Boolean = { _, _ -> true },
                     seen: Long? = null): CopyLink {
        val end = CopyEndpoint(b, session, b.spec, b.endpoint.queue) { true }
        return CopyLink(a.endpoint, end, CopyPlan(a.spec, b.spec, CopyFollower(b.key, b.spec.symbol)),
            a.endpoint.frame(), end.frame(), { true }, { notes += it }, { events += it },
            firstSeen = { seen }, requireStop = strict, cancelledLeg = cancelProof)
    }

    private fun Sandbox.levels(sl: Long?, tp: Long?, generation: String = "") {
        val old = state.value
        val p = old.positions.single()
        val stopId = sl?.let { "sl$generation" }
        val takeId = tp?.let { "tp$generation" }
        val side = if (p.side == Side.BUY) Side.SELL else Side.BUY
        fun leg(id: String, price: Long?, role: OrderRole, kind: OrderKind) =
            PendingOrder(id, OrderRequest(p.symbol, side, kind, p.lotsHundredths, price), 0,
                role = role, positionId = p.id, ocoGroup = "oco")
        state.value = old.copy(positions = listOf(p.copy(stopLoss = sl, stopLossOrderId = stopId, takeProfit = tp,
            takeProfitOrderId = takeId, version = p.version + 1)), orders = listOfNotNull(
            stopId?.let { leg(it, sl, OrderRole.STOP_LOSS, OrderKind.STOP) },
            takeId?.let { leg(it, tp, OrderRole.TAKE_PROFIT, OrderKind.LIMIT) }))
    }

    @Test fun newAndExistingGroupsDefaultToOptionalAndStrictPersists() {
        val g = CopyGroup(name = "sim", master = master.key, followers = listOf(CopyFollower(follower.key)))
        val saved = Json.encodeToString(CopyGroup.serializer(), g)
        assertFalse("requireStop" in saved)
        assertFalse(Json.decodeFromString(CopyGroup.serializer(), saved).requireStop)
        val strict = g.copy(requireStop = true)
        assertEquals(strict, Json.decodeFromString(CopyGroup.serializer(), Json.encodeToString(CopyGroup.serializer(), strict)))
    }

    @Test fun independentEntryLegsAndDirectionAcrossBothDestinations() = runBlocking {
        for (src in listOf(tdv, rith)) for (dst in listOf(tdv, rith)) for (side in listOf(1L, -1L))
            for (sl in listOf(true, false)) for (tp in listOf(true, false)) {
                fun account(spec: Instrument, id: String) = Sandbox(CopyAccount(if (spec == tdv) "tdv" else "rith", id),
                    spec, if (spec == tdv) BrokerEnvironment.REMOTE_DEMO else BrokerEnvironment.RITHMIC_PAPER)
                val a = account(src, "a")
                val b = account(dst, "b")
                val engine = link(a, b)
                a.fill(100 * side, withStop = sl, tp = (a.price + 9 * side * src.tickSize).takeIf { tp })
                repeat(3) { engine.step() }
                val order = b.sent.single()
                assertEquals((b.price - 20 * side * dst.tickSize).takeIf { sl }, order.stopLoss)
                assertEquals((b.price + 9 * side * dst.tickSize).takeIf { tp }, order.takeProfit)
                assertEquals(100 * side, b.net)
                a.fill(0)
                engine.step()
                assertTrue(b.endpoint.frame().clean())
            }
    }

    @Test fun bareAddReduceAndManualExitKeepFollowing() = runBlocking {
        val engine = link()
        for (size in listOf(100L, 300L, 200L, 0L, -100L)) {
            master.fill(size, withStop = false)
            repeat(3) { engine.step() }
            assertEquals(size, follower.net)
            assertTrue(follower.state.value.orders.isEmpty())
        }
        assertEquals(4, follower.sent.size)
        assertTrue(events.any { "无止损" in it })
        assertTrue(notes.none { "仅管理" in it })
    }

    @Test fun optionalNeverConvertsAmbiguityOrAnUndersizedTargetToBare() = runBlocking {
        val engine = link()
        master.fill(200, tp = take, withStop = false)
        val good = master.state.value
        val leg = good.orders.single()
        for (orders in listOf(emptyList(), listOf(leg.copy(positionId = "other")),
            listOf(leg.copy(request = leg.request.copy(lotsHundredths = 100))),
            listOf(leg.copy(role = OrderRole.UNRESOLVED)), listOf(leg, leg))) {
            master.state.value = good.copy(orders = orders)
            engine.step()
            assertTrue(follower.sent.isEmpty())
        }
        master.state.value = good
        engine.step()
        assertNull(follower.sent.single().stopLoss)
        assertEquals(follower.price + 30 * rith.tickSize, follower.sent.single().takeProfit)
    }

    @Test fun requiredStopAndExistingDelayAndDriftLimitsAreIndependent() = runBlocking {
        val engine = link(strict = true)
        master.fill(100, withStop = false, tp = take)
        engine.step()
        assertContains(notes.last(), "未设置止损")
        assertTrue(follower.sent.isEmpty())
        master.levels(stop, take)
        engine.step()
        assertEquals(100L, follower.net)
        for (late in listOf(true, false)) {
            val a = Sandbox(master.key, tdv, BrokerEnvironment.REMOTE_DEMO)
            val b = Sandbox(follower.key, rith, BrokerEnvironment.RITHMIC_PAPER)
            val blocked = link(a, b, seen = if (late) System.nanoTime() - 2_100_000_000L else null)
            if (!late) b.market.value = MarketSnapshot(mapOf(rith.symbol to Quote(b.price, b.price + rith.tickSize * 5, 1)))
            a.fill(100, withStop = false)
            blocked.step()
            assertContains(notes.last(), if (late) "2 秒" else "4 跳")
            assertTrue(b.sent.isEmpty())
        }
    }

    private val cancelled = mutableListOf<String>()
    private val edits = mutableListOf<Pair<Long?, Long?>>()
    private var failReplace = false
    private var removeSibling = false
    private var moveLeader = false
    private var generation = ""

    private fun nativeSession(): AccountSession {
        follower.capabilities = follower.capabilities.copy(addProtection = false, removeProtection = false,
            atomicProtectionEdit = false, ocoProtection = true)
        return object : AccountSession by follower {
            override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult {
                assertNotNull(currentCoroutineContext()[CopyOrderOrigin.Key])
                assertTrue(currentCoroutineContext()[CopyWriteFence]!!.allowsSend("cancel"))
                val p = state.value.positions.single()
                assertTrue(orderId in p.copyLegs.toList())
                cancelled += orderId
                follower.levels(p.stopLoss.takeUnless { removeSibling || orderId == p.stopLossOrderId },
                    p.takeProfit.takeUnless { removeSibling || orderId == p.takeProfitOrderId }, generation)
                return TradeResult(true, "cancelled", orderId)
            }
            override suspend fun modifyProtection(requestId: String, positionId: String, expectedVersion: Long,
                                                  stopLoss: Long?, takeProfit: Long?): TradeResult {
                val p = state.value.positions.single()
                assertEquals(p.version, expectedVersion)
                val fence = currentCoroutineContext()[CopyWriteFence]!!
                if ((p.stopLoss == null) != (p.takeProfit == null) && stopLoss != null && takeProfit != null) {
                    assertTrue(fence.allowsSend("cancel"))
                    follower.levels(null, null)
                    assertFalse(fence.allowsSend("cancel"))
                    if (moveLeader) master.fill(0)
                    if (failReplace || !fence.allowsSend("protect"))
                        return TradeResult(false, "replacement blocked", outcome = CommandOutcome.NOT_SENT)
                    generation = "-new"
                }
                assertTrue(fence.allowsSend("protect"))
                edits += stopLoss to takeProfit
                follower.levels(stopLoss, takeProfit, generation)
                return TradeResult(true, "ok")
            }
        }
    }

    @Test fun addEachLineRepriceBothAndRemoveByExactId() = runBlocking {
        val engine = link(session = nativeSession())
        master.fill(100, withStop = false)
        repeat(2) { engine.step() }
        master.levels(null, take)
        repeat(3) { engine.step() }
        master.levels(stop, take)
        repeat(3) { engine.step() }
        master.levels(stop + tdv.tickSize, take + tdv.tickSize)
        repeat(4) { engine.step() }
        assertEquals(4, edits.size)
        assertEquals(follower.price - 19 * rith.tickSize to follower.price + 31 * rith.tickSize, edits.last())
        master.levels(stop + tdv.tickSize, null)
        repeat(3) { engine.step() }
        assertEquals(listOf("tp-new"), cancelled)
        assertNotNull(follower.endpoint.frame().position?.stopLoss)
        master.levels(null, null)
        repeat(3) { engine.step() }
        assertEquals(listOf("tp-new", "sl-new"), cancelled)
        assertEquals(100L, follower.net)
        assertTrue(follower.state.value.orders.isEmpty())
        assertEquals(1, follower.sent.size)
    }

    @Test fun ocoSiblingGoneRebuildsTheStillRequiredLegOnce() = runBlocking {
        removeSibling = true
        val engine = link(session = nativeSession())
        master.fill(100, tp = take)
        repeat(3) { engine.step() }
        master.levels(null, take)
        repeat(5) { engine.step() }
        assertEquals(listOf("sl"), cancelled)
        assertEquals(null to follower.price + 30 * rith.tickSize, edits.single())
        assertEquals(100L, follower.net)
    }

    @Test fun absenceAloneCannotCancelAnExistingStop() = runBlocking {
        val engine = link(session = nativeSession(), cancelProof = { _, _ -> false })
        master.fill(100)
        repeat(3) { engine.step() }
        master.levels(null, null)
        repeat(4) { engine.step() }
        assertTrue(cancelled.isEmpty())
        assertNotNull(follower.state.value.positions.single().stopLoss)
        master.fill(0)
        engine.step()
        assertTrue(follower.endpoint.frame().clean())
    }

    @Test fun neitherARejectedRebuildNorAChangedLeaderCanResubmitOrPreventExit() = runBlocking {
        failReplace = true
        val engine = link(session = nativeSession())
        master.fill(100)
        repeat(3) { engine.step() }
        master.levels(stop, take)
        repeat(5) { engine.step() }
        assertTrue(edits.isEmpty())
        assertTrue(notes.any { "仅管理持仓" in it })
        master.fill(0)
        engine.step()
        assertTrue(follower.endpoint.frame().clean())
        failReplace = false
        moveLeader = true
        master.fill(100)
        repeat(2) { engine.step() }
        master.levels(stop, take)
        repeat(4) { engine.step() }
        assertTrue(edits.isEmpty())
        assertTrue(follower.endpoint.frame().clean())
    }

    @Test fun delayedOversizedStopRequestsOneRepairAndDoesNotPreventExit() = runBlocking {
        var repairs = 0
        val plugin = object : BrokerPlugin by follower, CopyTradingAccess {
            override var copyReadiness = CopyReadiness.READY
            override fun previewCopy(account: String, request: OrderRequest) = follower.preview(request)
            override suspend fun shrinkCopyProtection(account: String, position: Position, fence: CopyWriteFence): Boolean {
                assertTrue(fence.allowsSend())
                assertEquals(100L, position.lotsHundredths)
                repairs++
                return true
            }
        }
        val endpoint = CopyEndpoint(plugin, follower, rith, follower.endpoint.queue) { true }
        val engine = CopyLink(master.endpoint, endpoint, CopyPlan(tdv, rith, CopyFollower(follower.key, rith.symbol)),
            master.endpoint.frame(), endpoint.frame(), { true }, { notes += it }, { events += it })
        master.fill(300)
        repeat(2) { engine.step() }
        val original = follower.state.value.orders.single()
        master.fill(100)
        engine.step()
        val reduced = follower.state.value
        val pending = reduced.positions.single().copy(stopLoss = null, stopLossOrderId = null, protectionEditable = false)
        follower.state.value = reduced.copy(positions = listOf(pending), orders = emptyList())
        engine.step()
        assertEquals(0, repairs)
        follower.state.value = follower.state.value.copy(orders = listOf(original))
        repeat(5) { engine.step() }
        assertEquals(1, repairs)
        plugin.copyReadiness = CopyReadiness(true,
            listOf(CopyReadiness.Wait("resize", follower.key.account, original.id)))
        master.fill(0)
        engine.step()
        assertTrue(endpoint.frame().clean())
        assertEquals(1, follower.state.value.executions.count { it.orderId == "liquidate" })
    }

    @Test fun lateOriginalBracketIsNeverSubmittedTwice() = runBlocking {
        val engine = link(session = nativeSession())
        master.fill(100, tp = take)
        engine.step()
        val expected = follower.state.value
        follower.levels(null, null)
        repeat(3) { engine.step() }
        assertTrue(edits.isEmpty())
        follower.state.value = expected
        repeat(3) { engine.step() }
        assertTrue(edits.isEmpty())
        assertEquals(1, follower.sent.size)
    }

    @Test fun ambiguousCleanupWithLinkedOrderWaitsForFillsAndBothExits() = runTest {
        var writes = 0
        val session = object : AccountSession by follower {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                writes++
                val before = state.value
                assertEquals(2, before.orders.size)
                backgroundScope.launch {
                    delay(40)
                    follower.fill(0, "liquidate")
                    val flat = state.value
                    follower.state.value = flat.copy(orders = before.orders, executions = before.executions)
                    delay(500)
                    follower.state.value = flat.copy(orders = before.orders)
                    delay(300)
                    follower.state.value = flat
                }
                return TradeResult(true, "cleanup not yet confirmed", "liquidate", CommandOutcome.UNKNOWN)
            }
        }
        val engine = link(session = session)
        master.fill(100, tp = take)
        repeat(3) { engine.step() }
        master.fill(0)
        master.rest(master.price - tdv.tickSize)
        repeat(3) { engine.step() }
        assertEquals(1, writes)
        assertTrue(follower.endpoint.frame().clean())
        assertTrue(events.any { "平仓已复核" in it })
        assertTrue(events.any { "继续复制" in it })
        assertEquals("entry", master.state.value.orders.single().id)
        master.fill(100, id = "entry", withStop = false)
        repeat(3) { engine.step() }
        assertEquals(2, follower.sent.size)
        assertEquals(100L, follower.net)
        assertEquals(1, writes)
    }

    @Test fun unknownCloseWithFlatSnapshotButMissingFillOrLeftoverOrderNeverRetries() = runTest {
        for (missing in listOf(true, false)) {
            val a = Sandbox(master.key, tdv, BrokerEnvironment.REMOTE_DEMO)
            val b = Sandbox(follower.key, rith, BrokerEnvironment.RITHMIC_PAPER)
            var count = 0
            val session = object : AccountSession by b {
                override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                    count++
                    val before = state.value
                    b.fill(0, "close")
                    b.state.value = if (missing) state.value.copy(executions = before.executions)
                        else state.value.copy(orders = before.orders)
                    return TradeResult(false, "unknown", outcome = CommandOutcome.UNKNOWN)
                }
            }
            val engine = link(a, b, session)
            a.fill(100)
            repeat(2) { engine.step() }
            a.fill(0)
            assertFails { engine.step() }
            assertEquals(1, count)
            assertFalse(events.any { "已核对空仓" in it })
        }
    }

    @Test fun sameTdvLoginMclControllerWaitsForReviewAfterUnattributedExit() = runBlocking {
        val spec = tdv.copy(symbol = "MCLH7")
        val a = Sandbox(CopyAccount("tdv", "master"), spec, BrokerEnvironment.REMOTE_DEMO)
        val b = Sandbox(CopyAccount("tdv", "follower"), spec, BrokerEnvironment.REMOTE_DEMO)
        a.loadContract("CLH7")
        var closes = 0
        val account = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                closes++
                b.fill(0, "liquidate")
                return TradeResult(false, "unknown", outcome = CommandOutcome.UNKNOWN)
            }
        }
        val plugin = object : BrokerPlugin by a {
            override val accounts = listOf(a.account, b.account)
            override val catalog = kotlinx.coroutines.flow.MutableStateFlow(BrokerCatalog(a.instruments, accounts))
            override fun openSession(accountId: String): AccountSession = if (accountId == a.account.id) a else account
        }
        val store = MemorySnapshotStore()
        val lock = Files.createTempFile("copy-stop", ".lock")
        val ctl = CopyController(TradingRuntime(store, listOf(plugin)), store, lock)
        val group = CopyGroup(name = "test", master = a.key, followers = listOf(CopyFollower(b.key)))
        try {
            withTimeout(8000) {
                ctl.state.first { it.accounts.size == 2 }
                ctl.save(group)
                ctl.state.first { group in it.groups }
                ctl.start(group.id, CopyTrialSetup(spec.symbol, group.members().associateWith { 10 }))
                ctl.state.first { group.id in it.active }
                a.fill(100, withStop = false)
                ctl.state.first { it.logs.any { s -> "全部成交" in s } }
                assertNull(b.sent.single().stopLoss)
                a.fill(0)
                val route = CopyRouteKey(b.key, spec.symbol)
                val view = ctl.state.first { it.routes[route]?.mode == CopyRouteMode.STOPPED }
                assertContains(view.routes.getValue(route).note, "来源待核对")
                assertTrue(group.id in view.active)
                assertEquals(1, b.sent.size)
                assertFalse(view.logs.any { "继续复制" in it })
                ctl.resumeRoute(group.id, route, view)
                ctl.state.first { it.routes[route]?.mode == CopyRouteMode.READY }
                a.fill(100, tp = take)
                b.state.first { it.positions.isNotEmpty() }
                assertEquals(2, b.sent.size)
                assertEquals(1, closes)
            }
        } finally { ctl.close(); Files.deleteIfExists(lock) }
    }
}
