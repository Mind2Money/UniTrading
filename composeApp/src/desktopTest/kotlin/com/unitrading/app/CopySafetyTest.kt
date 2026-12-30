package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import kotlin.test.*

/** End-to-end desktop flows with local broker doubles. No connections or real orders. */
class CopySafetyTest {
    private class Team(live: Boolean, liveChild: Boolean) {
        val leader = Sandbox(CopyAccount("tdv", "A"), tdv,
            if (live) BrokerEnvironment.LIVE else BrokerEnvironment.REMOTE_DEMO)
        val child = Sandbox(CopyAccount("rith", "B"), rith,
            if (liveChild) BrokerEnvironment.RITHMIC_LIVE else BrokerEnvironment.RITHMIC_PAPER)
        val group = CopyGroup("pair", "pair", leader.key, followers = listOf(CopyFollower(child.key, maxContracts = 100)))
        val setup = CopyTrialSetup(tdv.symbol, group.members().associateWith { 10 })
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, listOf(leader, child))
        private val lock = Files.createTempFile("pair", ".lock")
        var controller = CopyController(runtime, store, lock)
        val state get() = controller.state
        val key = CopyRouteKey(child.key, rith.symbol)
        suspend fun start() {
            controller.start(group.id, setup)
            state.first { group.id in it.active && it.routes.size == 2 }
        }
        suspend fun open() {
            leader.fill(100)
            child.state.first { s -> s.positions.any { it.symbol == rith.symbol } }
            state.first { it.status[child.key]?.contains("同步 · 1 张") == true }
        }
        // Exercise explicit recovery with a real ledger error. A known child
        // stop alone no longer requires a manual restart.
        fun requireReview(code: String = tdv.symbol) {
            val before = leader.state.value
            val original = before.executions.last { it.symbol == code }
            leader.state.value = before.copy(executions = before.executions.map {
                if (it.id == original.id) it.copy(timeMs = it.timeMs + 1) else it
            })
        }
        fun addOrder(symbol: String, id: String) {
            val entry = PendingOrder(id, OrderRequest(symbol, Side.BUY, OrderKind.LIMIT, 100, leader.price), 0)
            leader.state.value = leader.state.value.let { it.copy(orders = it.orders + entry) }
        }
        suspend fun flatten() {
            val logs = state.value.logs
            controller.flatten(group.id, true)
            val done = state.first { it.logs != logs && it.logs.any { msg -> msg !in logs && "整组核对" in msg } }
            assertTrue(group.id in done.active, done.message)
            assertFalse("未确认，请人工核对" in done.message, done.message)
        }
        fun close() { controller.close(); Files.deleteIfExists(lock) }
    }

    private fun scenario(live: Boolean = false, liveChild: Boolean = live, run: suspend Team.() -> Unit) = runBlocking {
        val team = Team(live, liveChild)
        try {
            withTimeout(15000) {
                with(team) {
                    state.first { it.accounts.size == 2 }
                    controller.save(group)
                    state.first { group in it.groups }
                    run()
                }
            }
        } catch (e: TimeoutCancellationException) {
            fail("Timeout. ${team.state.value.status} ${team.state.value.logs.take(6)}")
        } finally { team.close() }
    }

    @Test fun lateLeaderCancelClearsOnlyTheStaleWarningAndNeverRestartsCopy() = scenario {
        start()
        val policy = runtime.accountRisk.copyPolicy.value as DesktopCopyPolicy
        val order = OrderRequest(tdv.symbol, Side.BUY, OrderKind.LIMIT, 100, leader.price)
        assertNotNull(policy.reserve(leader, leader, RiskCheck.Place(order)))
            .finish(TradeResult(true, "accepted", "entry"))
        leader.rest(leader.price)
        controller.pause(group.id)
        state.first { group.id !in it.active && it.message.contains("已暂停") }
        leader.cancelOrder("cancel", "entry")
        controller.start(group.id, setup)
        val blocked = state.first { it.message.startsWith("操作未完成") }
        assertContains(blocked.message, "NQH7 · entry · 1 张")
        assertContains(blocked.message, "同步账户")
        assertTrue(blocked.active.isEmpty())
        assertEquals(100L, policy.reservations.outstanding(leader.key, leader.state.value))
        assertTrue(child.sent.isEmpty())

        policy.reservations.reconcileTerminal(leader.key, leader.state.value) { _, id ->
            assertEquals("entry", id)
            0L
        }
        val resolved = withTimeoutOrNull(4500) { state.first { it.message != blocked.message } }
        assertNotNull(resolved, "settled cancellation left the old in-flight warning on screen")
        assertEquals("", resolved.message)
        assertTrue(resolved.active.isEmpty())
        assertTrue(blocked.logs.first() in resolved.logs)
        assertEquals(0, resolved.limits.getValue(group.id).pending)
        start()
        assertTrue(child.sent.isEmpty())
        assertEquals(1, leader.probes.size)
    }

    @Test fun settlingOneOrderKeepsTheOtherIdAndDoesNotDismissANewerMessage() = scenario {
        start()
        val ledger = (runtime.accountRisk.copyPolicy.value as DesktopCopyPolicy).reservations
        val order = OrderRequest(tdv.symbol, Side.BUY, OrderKind.LIMIT, 100, leader.price)
        for (id in listOf("first", "second")) ledger.submitted(leader.key, id, order, 0L)
        controller.pause(group.id)
        state.first { group.id !in it.active && it.message.contains("已暂停") }
        controller.start(group.id, setup)
        val blocked = state.first { "first" in it.message && "second" in it.message }
        ledger.reconcileTerminal(leader.key, leader.state.value) { _, id -> if (id == "first") 0L else null }
        val partial = state.first { "first" !in it.message && "second" in it.message }
        assertEquals(100L, ledger.outstanding(leader.key, leader.state.value))
        assertTrue(blocked.logs.first() in partial.logs)
        controller.preferences(partial.preferences)
        val newer = state.first { it.message.contains("设置已保存") }
        ledger.reconcileTerminal(leader.key, leader.state.value) { _, _ -> 0L }
        val updated = leader.state.value.balanceMicros + 1L
        leader.state.value = leader.state.value.copy(balanceMicros = updated)
        val refreshed = state.first { view -> view.accounts.any { it.account == leader.key && it.balanceMicros == updated } }
        assertEquals(newer.message, refreshed.message)
        assertTrue(refreshed.active.isEmpty())
        assertTrue(child.sent.isEmpty())
    }

    @Test fun flattenKeepsBothLeaderEntriesThenCopiesSubsequentFills() = scenario {
        start()
        open()
        addOrder("NQH7", "next")
        addOrder("MNQH7", "micro")
        addOrder("ESH7", "outside")
        flatten()
        assertEquals(setOf("next", "micro", "outside"), leader.state.value.orders.map { it.id }.toSet())
        assertTrue(leader.state.value.positions.isEmpty() && child.state.value.positions.isEmpty())
        assertTrue(state.value.logs.any { "范围外" in it && "ESH7" in it })
        assertEquals(1, child.sent.size)
        leader.fill(100, id = "next")
        child.state.first { it.positions.size == 1 }
        leader.fill(100, id = "micro", symbol = "MNQH7")
        child.state.first { it.positions.size == 2 }
        assertEquals(listOf("NQH27", "NQH27", "MNQH27"), child.sent.map { it.symbol })
        assertEquals(1, leader.probes.size)
        assertEquals(1, child.probes.size)
    }

    @Test fun flattenWithNoEntriesKeepsFollowingAndDoesNotDuplicateTheExit() = scenario {
        start()
        open()
        flatten()
        assertEquals(2, child.state.value.executions.size)
        assertTrue(child.state.value.positions.isEmpty())
        leader.fill(-100)
        child.state.first { it.positions.singleOrNull()?.side == Side.SELL }
        assertEquals(2, child.sent.size)
    }

    @Test fun retainedEntryCanFillDuringGroupCloseWithoutASecondLiquidation() = scenario {
        start()
        open()
        addOrder("NQH7", "working")
        leader.afterClose = { leader.fill(100, id = "working") }
        controller.flatten(group.id, true)
        state.first { view -> view.logs.any { "整组核对" in it } }
        child.state.first { it.executions.size >= 3 }
        assertEquals(listOf(Side.BUY, Side.SELL, Side.BUY), child.state.value.executions.map { it.side })
        assertEquals(100L, leader.net)
        assertEquals(100L, child.net)
        assertTrue(group.id in state.value.active)
        leader.afterClose = {}
        controller.flatten(group.id, true)
        child.state.first { it.positions.isEmpty() }
        assertEquals(0L, leader.net)
        assertEquals(2, child.state.value.executions.count { it.orderId == "liquidate" })
    }

    @Test fun onlyAnUnfilledLeaderOrderSurvivesGroupFlatten() = scenario {
        start()
        addOrder("MNQH7", "waiting")
        flatten()
        assertEquals("waiting", leader.state.value.orders.single().id)
        assertTrue(child.sent.isEmpty())
        leader.fill(100, id = "waiting", symbol = "MNQH7")
        child.state.first { it.positions.singleOrNull()?.symbol == "MNQH27" }
    }

    @Test fun partialStopKeepsManagingResidualUntilLeaderFlatAndContinues() = scenario {
        start()
        leader.fill(200)
        state.first { it.status[child.key]?.contains("同步 · 2 张") == true }
        child.fill(100, "sl")
        state.first { it.routes[key]?.mode == CopyRouteMode.MANAGE }
        assertEquals(100L, child.net)
        val trials = leader.probes.size + child.probes.size
        addOrder(tdv.symbol, "keep-me")
        leader.fill(0)
        state.first { it.routes[key]?.mode == CopyRouteMode.READY && child.net == 0L }
        assertEquals(1, child.state.value.executions.count { it.orderId == "liquidate" })
        assertEquals("keep-me", leader.state.value.orders.single().id)
        leader.fill(-100, "keep-me")
        child.state.first { child.net == -100L }
        assertFalse(state.value.groups.single().followers.single().paused)
        assertEquals(trials, leader.probes.size + child.probes.size)
    }

    @Test fun thirdPartyTradesBeforeAndDuringCopyUseOnlyVerifiedSurplusAndNeverPause() = scenario {
        start()
        val trials = leader.probes.size + child.probes.size
        child.closeOrderId = "liquidate"
        repeat(5) { n ->
            child.fill(if (n % 2 == 0) 100 else -100, "outside-$n")
            child.state.first { it.positions.isEmpty() }
        }
        leader.fill(200)
        state.first { it.status[child.key]?.contains("同步 · 2 张") == true }
        child.fill(300, "website")
        child.state.first { child.net == 200L }
        assertEquals(100L, child.sent.last().lotsHundredths)
        assertEquals(Side.SELL, child.sent.last().side)
        leader.fill(0)
        child.state.first { it.positions.isEmpty() }
        assertEquals(6, child.state.value.executions.count { it.orderId == "liquidate" })
        assertEquals(setOf(child.key), state.value.runningFollowers[group.id])
        assertEquals(trials, leader.probes.size + child.probes.size)
    }

    @Test fun exitInSameFrameAsFirstFillDoesNotReopenOrDisableNextCycle() = scenario {
        start()
        child.onSend = { _, id ->
            child.fill(100, id)
            child.fill(0, "sl")
            TradeResult(true, "ok", id)
        }
        leader.fill(100)
        state.first { key in it.waitingRoutes }
        assertEquals(0L, child.net)
        child.onSend = null
        leader.fill(0)
        leader.fill(-100)
        child.state.first { child.net == -100L }
        assertEquals(2, child.sent.size)
        assertEquals(setOf(child.key), state.value.runningFollowers[group.id])
    }

    @Test fun accountRestrictionStillBlocksGrowthOnAllDeliveriesAfterFlat() = scenario {
        start()
        child.result = TradeResult(false, "HTTP 429", outcome = CommandOutcome.REJECTED)
        leader.fill(100)
        state.first { it.routes[key]?.mode == CopyRouteMode.MANAGE }
        leader.fill(0)
        val restricted = state.first { it.logs.any { line -> "已核对空仓" in line } && it.limits[group.id]?.remaining == 0 }
        assertEquals(CopyRouteMode.MANAGE, restricted.routes[key]?.mode)
        assertTrue(restricted.alerts.any { it.key == key })
        for (code in listOf(tdv.symbol, "MNQH7"))
            assertNotNull(runtime.accountRisk.copyRefusal(leader, leader,
                RiskCheck.Place(OrderRequest(code, Side.BUY, OrderKind.MARKET, 100))))
        assertEquals(1, child.sent.size)
    }

    @Test fun leaderClosesOneSpecWhileOtherSpecKeepsRunning() = scenario {
        start()
        open()
        leader.fill(200, symbol = "MNQH7")
        child.state.first { it.positions.size == 2 }
        leader.fill(0)
        child.state.first { it.positions.singleOrNull()?.symbol == "MNQH27" }
        state.first { v -> v.logs.any { "已核对空仓" in it && "NQH27" in it } }
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        leader.fill(100)
        child.state.first { it.positions.size == 2 }
        assertEquals(3, child.sent.size)
    }

    @Test fun checkRecoversFlatFollowerWithoutChasingOldPositionEvenWhenCloseAndReopenCoalesce() = scenario {
        start()
        open()
        child.fill(0, id = "sl")
        requireReview()
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        controller.checkGroup(group.id).join()
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        assertContains(state.value.message, "空仓已恢复")
        assertFalse("A 已核对" in state.value.message)
        leader.fill(200)
        leader.fill(100)
        state.first { it.status[child.key]?.contains("等待主账户平仓") == true }
        controller.checkGroup(group.id).join()
        assertEquals(0L, child.net)
        assertEquals(1, child.sent.size)
        // The second open can come through in the same snapshot as the old close.
        val prior = leader.state.value
        val old = prior.executions.first()
        leader.state.value = prior.copy(executions = prior.executions + listOf(
            old.copy(id = "close-old", side = Side.SELL), old.copy(id = "fresh", side = Side.BUY)))
        child.state.first { it.positions.isNotEmpty() }
        assertEquals(2, child.sent.size)
        assertEquals(100L, child.net)
    }

    @Test fun checkRecoversOnlyCleanRoutesAndNeverRestartsAPausedGroup() = scenario {
        start()
        open()
        leader.fill(100, symbol = "MNQH7")
        child.state.first { it.positions.size == 2 }
        child.fill(0, id = "sl")
        requireReview()
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        leader.fill(0)
        child.state.value = child.state.value.copy(holdingsComplete = false)
        controller.checkGroup(group.id).join()
        assertEquals(CopyRouteMode.STOPPED, state.value.routes[key]?.mode)
        assertContains(state.value.message, "持仓或委托未确认")
        child.state.value = child.state.value.copy(holdingsComplete = true)
        controller.checkGroup(group.id).join()
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        assertEquals(2, child.sent.size)
        assertEquals("MNQH27", child.state.value.positions.single().symbol)
        leader.fill(100)
        child.state.first { it.positions.size == 2 }
        assertEquals(3, child.sent.size)
        controller.pause(group.id)
        state.first { it.active.isEmpty() }
        controller.checkGroup(group.id).join()
        assertTrue(state.value.active.isEmpty())
        assertEquals(3, child.sent.size)
    }

    @Test fun flatWithResidualProtectionIsNotEligibleForCheckRecovery() = scenario {
        start()
        open()
        val protection = child.state.value.orders
        child.fill(0, id = "sl")
        requireReview()
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        child.state.value = child.state.value.copy(orders = protection)
        controller.checkGroup(group.id).join()
        assertContains(state.value.message, "保护单")
        assertEquals(CopyRouteMode.STOPPED, state.value.routes[key]?.mode)
        assertEquals(1, child.sent.size)
        child.state.value = child.state.value.copy(orders = emptyList())
        leader.fill(0)
        controller.checkGroup(group.id).join()
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        assertEquals(1, child.sent.size)
    }

    @Test fun checkingOnlyTheDisplayedFailureCannotArmALaterFailure() = scenario {
        start()
        open()
        val healthy = state.value
        child.fill(0, id = "sl")
        requireReview()
        val failure = state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        controller.checkGroup(group.id, healthy).join()
        assertEquals(CopyRouteMode.STOPPED, state.value.routes[key]?.mode)
        leader.fill(0)
        controller.checkGroup(group.id, failure).join()
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        open()
        child.fill(0, id = "sl")
        requireReview()
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        controller.checkGroup(group.id, failure).join()
        assertEquals(CopyRouteMode.STOPPED, state.value.routes[key]?.mode)
        assertEquals(2, child.sent.size)
    }

    @Test fun oneCheckRecoversBothCleanContractsWhileSkippingTheirOldCycles() = scenario {
        start()
        open()
        val peer = CopyRouteKey(child.key, "MNQH27")
        leader.fill(100, symbol = "MNQH7")
        child.state.first { it.positions.size == 2 }
        state.first { it.status[child.key]?.contains("MNQH7 · 同步") == true }
        child.fill(0, id = "sl")
        requireReview()
        child.fill(0, id = "sl-MNQH27", symbol = "MNQH27")
        requireReview("MNQH7")
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED && it.routes[peer]?.mode == CopyRouteMode.STOPPED }
        controller.checkGroup(group.id).join()
        assertEquals(CopyRouteMode.READY, state.value.routes[key]?.mode)
        assertEquals(CopyRouteMode.READY, state.value.routes[peer]?.mode)
        assertEquals(2, child.sent.size)
        leader.fill(0, symbol = "MNQH7")
        leader.fill(-100, symbol = "MNQH7")
        child.state.first { it.positions.singleOrNull()?.symbol == "MNQH27" }
        assertEquals(3, child.sent.size)
        assertEquals(0L, child.net)
    }

    @Test fun protectiveStopAndReviewedRecoveryAreScopedToOneContract() = scenario {
        start()
        open()
        leader.fill(200, symbol = "MNQH7")
        child.state.first { it.positions.size == 2 }
        child.fill(0, id = "sl")
        requireReview()
        val stopped = state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        assertTrue(group.id in stopped.active)
        assertFalse(stopped.groups.single().followers.single().paused)
        controller.resumeRoute(group.id, key)
        state.first { it.routes[key]?.mode == CopyRouteMode.READY }
        leader.fill(200)
        state.first { it.status[child.key]?.contains("等待主账户平仓") == true }
        assertEquals(0L, child.net)
        leader.fill(0)
        state.first { it.status[child.key]?.contains("同步 · 空仓") == true }
        assertEquals(2, child.sent.size)
        assertEquals("MNQH27", child.state.value.positions.single().symbol)
        leader.fill(100)
        child.state.first { it.positions.size == 2 }
        leader.fill(0, symbol = "MNQH7")
        child.state.first { it.positions.singleOrNull()?.symbol == rith.symbol }
        assertEquals(3, child.sent.size)
    }

    @Test fun stoppedContractStillDetectsAnExternalReentry() = scenario {
        start()
        open()
        child.fill(0, id = "sl")
        requireReview()
        state.first { it.routes[key]?.mode == CopyRouteMode.STOPPED }
        child.fill(100, id = "external")
        state.first { it.groups.single().followers.single().paused }
        assertEquals(100L, child.net)
    }

    @Test fun missingPeerQuoteIsCancellableAndDoesNotCostATrial() = scenario {
        val market = child.market.value
        child.market.value = market.copy(quotes = market.quotes - "MNQH27")
        controller.start(group.id, setup)
        state.first { group.id in it.preparing && "等待报价" in it.message }
        controller.pause(group.id)
        state.first { it.preparing.isEmpty() && "取消启动" in it.message }
        assertTrue(child.probes.isEmpty() && leader.probes.isEmpty())
        child.market.value = market
        start()
        assertEquals(listOf("NQH7"), leader.probes)
        assertEquals(listOf("NQH27"), child.probes)
    }

    @Test fun reviewAfterEditAndRestartUsesTheActualBrokerBook() = scenario {
        start()
        open()
        controller.pause(group.id)
        state.first { group.id !in it.active }
        val edited = group.copy(name = "edited")
        controller.save(edited)
        state.first { edited in it.groups && it.bound.isEmpty() }
        controller.close()
        controller = CopyController(runtime, store, Files.createTempFile("reopen", ".lock").also { it.toFile().deleteOnExit() })
        controller.checkGroup(group.id).join()
        assertTrue(state.value.active.isEmpty())
        assertContains(state.value.message, "NQH27")
        assertEquals(setOf("NQH27"), state.value.reviewSymbols(child.key))
        controller.flatten(group.id, false)
        child.state.first { it.positions.isEmpty() }
        assertEquals(100L, leader.net)
    }

    @Test fun approvedFlattenDoesNotTouchAChangedPosition() = scenario {
        start()
        open()
        controller.checkGroup(group.id).join()
        val old = state.value.books
        leader.fill(200)
        controller.flatten(group.id, true, approved = old)
        state.first { view -> view.logs.any { "持仓或挂单已变化" in it } }
        assertEquals(200L, leader.net)
        assertTrue(group.id in state.value.active)
    }

    @Test fun changedLiveCashRefreshesOnlyTheAffectedAccountBeforeGrowth() = scenario(live = true) {
        start()
        val policy = runtime.accountRisk.copyPolicy.value as CopyGrowthPreflight
        val action = RiskCheck.Place(OrderRequest(tdv.symbol, Side.BUY, OrderKind.MARKET, 100))
        suspend fun check() = assertNotNull(policy.beforeGrowth(leader, leader, action)).invoke()
        assertTrue(check())
        leader.state.value = leader.state.value.let { it.copy(equityMicros = it.equityMicros - 10L) }
        assertTrue(check())
        assertEquals(1, leader.probes.size)
        child.capacity = 500
        child.state.value = child.state.value.let { it.copy(balanceMicros = it.balanceMicros - 10L) }
        child.onCheck = { delay(60) }
        coroutineScope { List(5) { async { check() } }.awaitAll().forEach { assertTrue(it) } }
        assertEquals(1, leader.probes.size)
        assertEquals(2, child.probes.size)
        assertEquals(5, state.value.limits[group.id]?.max)
        leader.state.value = leader.state.value.let { it.copy(balanceMicros = it.balanceMicros + 1L) }
        assertTrue(check())
        assertTrue(check())
        assertEquals(2, leader.probes.size)
        assertEquals(2, child.probes.size)
        child.state.value = child.state.value.let { it.copy(balanceMicros = it.balanceMicros - 1L) }
        open() // an external leader fill still checks this follower
        assertEquals(3, child.probes.size)
    }

    @Test fun demoBalanceChangeDoesNotRetrialEvenWithALiveLeader() = scenario(live = true, liveChild = false) {
        start()
        child.state.value = child.state.value.let { it.copy(balanceMicros = it.balanceMicros + 7) }
        open()
        assertEquals(1, child.probes.size)
        assertEquals(1, leader.probes.size)
    }
}
