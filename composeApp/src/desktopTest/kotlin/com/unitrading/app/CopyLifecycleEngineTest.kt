package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class CopyLifecycleEngineTest {
    private val a = Sandbox(CopyAccount("tdv", "a"), tdv, BrokerEnvironment.REMOTE_DEMO)
    private val b = Sandbox(CopyAccount("rith", "b"), rith, BrokerEnvironment.RITHMIC_PAPER)
    private val reports = mutableListOf<String>()
    private val reservations = mutableSetOf<String>()
    private val rejections = mutableListOf<String>()
    private var active = true
    private var guard: String? = null
    private var sourceTime: Long? = null
    private var interference = false

    private val audits = mutableListOf<String>()
    private val protected = mutableListOf<String>()
    private val limited = mutableListOf<String>()
    private val stopped = mutableListOf<CopyFrame>()
    private val terminal = mutableMapOf<String, Long>()
    private var reconciled = 0
    private var preflight: suspend (OrderRequest) -> Unit = {}

    private fun link(max: Int = 10, child: CopyEndpoint = b.endpoint) = CopyLink(
        a.endpoint, child, CopyPlan(tdv, rith, CopyFollower(b.key, symbol = rith.symbol, maxContracts = max)),
        a.endpoint.frame(), child.frame(), { active }, { reports.add(it) }, { audits.add(it) },
        guardGrowth = { guard },
        submitted = { id, _ -> assertTrue(reservations.add(id)) },
        rejected = { rejections.add(it) },
        firstSeen = { sourceTime },
        settledOrder = { assertTrue(reservations.remove(it)) },
        interference = { interference = true },
        protectedExit = { protected.add(it) },
        onlyManage = { limited.add(it) },
        confirmedTerminal = { id, filled -> terminal[id] == filled },
        preflightGrowth = { preflight(it) },
        reconciledFlat = { reconciled++ },
        stoppedSnapshot = { stopped.add(it) },
    )

    @Test fun noRepeatedTrialsAndNoChaseAfterSizeRejection() = runBlocking {
        val link = link()
        b.onCheck = { fail("capacity discovery belongs to startup") }
        a.fill(100)
        link.step()
        assertEquals(setOf("copy-1"), reservations)
        link.step()
        assertTrue(reservations.isEmpty())
        guard = "已达整组上限"
        a.fill(200)
        link.step()
        assertEquals(100L, b.net)
        guard = null
        repeat(3) { link.step() }
        assertEquals(1, b.sent.size)
        assertTrue(reports.last().contains("仅管理持仓"))
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
    }

    @Test fun planCeilingDoesNotAbandonOwnedPosition() = runBlocking {
        val link = link(max = 1)
        a.fill(100)
        link.step()
        a.fill(200)
        link.step()
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
        assertEquals(1, b.sent.size)
    }

    @Test fun partialGrowthCancelsOnlyItsOwnRemainderBeforeClose() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        b.onSend = { order, id ->
            b.fill(200, id)
            b.state.value = b.state.value.copy(orders = b.state.value.orders +
                PendingOrder(id, order, 0, filledLotsHundredths = 100))
            TradeResult(true, "partial", id)
        }
        a.fill(300)
        repeat(3) { link.step() }
        assertEquals(200L, b.net)
        assertEquals(setOf("copy-2"), reservations)
        assertEquals(2, b.sent.size)
        a.fill(0)
        link.step()
        assertTrue(b.endpoint.frame().entries.isEmpty())
        assertEquals(200L, b.net)
        terminal["copy-2"] = 100L
        repeat(2) { link.step() }
        assertTrue(b.endpoint.frame().clean())
        assertTrue(reservations.isEmpty())
        assertEquals(2, b.sent.size)
    }

    @Test fun rejectedAddNeverReplaysAndExistingExitStillWorks() = runBlocking {
        val link = link()
        a.fill(200)
        repeat(2) { link.step() }
        a.fill(300)
        b.result = TradeResult(false, "额度不足")
        repeat(3) { link.step() }
        assertEquals(listOf("额度不足"), rejections)
        assertEquals(2, b.sent.size)
        b.result = null
        a.fill(100)
        repeat(2) { link.step() }
        assertEquals(100L, b.net)
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
    }

    @Test fun closeAndReopenBetweenTwoSnapshotsCannotReuseTheOldChildPosition() = runBlocking {
        val link = link()
        a.fill(100)
        link.step()
        a.fill(0)
        a.fill(100)
        link.step()
        assertEquals(0L, b.net)
        repeat(2) { link.step() }
        assertEquals(100L, b.net)
        assertEquals(3, b.state.value.executions.size)
    }

    @Test fun lateGrowthCannotBlockFollowingAnExit() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        sourceTime = System.nanoTime() - 6_000_000_000L
        a.fill(200)
        link.step()
        assertTrue(reports.last().contains("延迟"))
        assertEquals(100L, b.net)
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
    }

    @Test fun priceDriftCannotBeChasedWhenTheQuoteReturns() = runBlocking {
        val link = link()
        val old = b.market.value
        val ask = b.price + 5 * rith.tickSize
        b.market.value = MarketSnapshot(mapOf(rith.symbol to Quote(ask, ask, 100)))
        a.fill(100)
        link.step()
        b.market.value = old
        repeat(3) { link.step() }
        assertTrue(b.sent.isEmpty())
        assertTrue(reports.any { "偏离" in it })
    }

    @Test fun noAddWhenTheLeaderStopOnlyCoversTheOldQuantity() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        val old = a.state.value.orders
        a.fill(200)
        a.state.value = a.state.value.copy(orders = old)
        link.step()
        assertEquals(100L, b.net)
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
    }

    @Test fun moveStopBeforeAddingOrRemovingTargetWhenAtomicEditingIsSupported() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        a.modifyProtection("m", "p", 1, a.price - 3 * tdv.tickSize, a.price + 10 * tdv.tickSize)
        link.step()
        assertEquals(b.price - 3 * rith.tickSize, b.endpoint.frame().position?.stopLoss)
        assertNull(b.endpoint.frame().position?.takeProfit)
        repeat(2) { link.step() }
        assertEquals(b.price + 10 * rith.tickSize, b.endpoint.frame().position?.takeProfit)
        a.modifyProtection("m", "p", 1, a.price - 3 * tdv.tickSize, null)
        repeat(2) { link.step() }
        assertNull(b.endpoint.frame().position?.takeProfit)
        a.fill(0)
        link.step()
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun nonAtomicTargetChangeCannotDeleteStopOrOrphanTheExit() = runBlocking {
        b.capabilities = b.capabilities.copy(atomicProtectionEdit = false, addProtection = false, removeProtection = false)
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        a.modifyProtection("m", "p", 1, a.price - 3 * tdv.tickSize, a.price + 10 * tdv.tickSize)
        repeat(3) { link.step() }
        assertEquals(b.price - 3 * rith.tickSize, b.endpoint.frame().position?.stopLoss)
        assertNull(b.endpoint.frame().position?.takeProfit)
        assertTrue(reports.any { "已保留止损" in it })
        a.fill(0)
        link.step()
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun nativeResizeCanTemporarilyHideLevelsWithoutDisablingExit() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        val originalOrders = b.state.value.orders
        a.fill(200)
        link.step()
        val increased = b.state.value
        b.state.value = increased.copy(orders = originalOrders, positions = increased.positions.map {
            it.copy(protectionEditable = false, stopLoss = null, stopLossOrderId = null)
        })
        link.step()
        assertFalse(interference)
        a.fill(0)
        link.step()
        assertEquals(0L, b.net)
    }

    @Test fun replacingTheStopAtTheSamePriceIsExternalIntervention() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        val current = b.state.value
        b.state.value = current.copy(positions = current.positions.map { it.copy(stopLossOrderId = "other") },
            orders = current.orders.map { it.copy(id = "other") })
        assertFails { link.step() }
        assertTrue(interference)
    }

    @Test fun latePartialFillCannotBeRefreshedByAnAdditionalFill() = runBlocking {
        val link = link()
        sourceTime = System.nanoTime() - 6_000_000_000L
        a.fill(100)
        a.state.value = a.state.value.copy(orders = emptyList())
        link.step()
        sourceTime = System.nanoTime()
        a.fill(200)
        link.step()
        assertTrue(reports.any { "延迟" in it })
        assertTrue(b.sent.isEmpty())
    }

    @Test fun unknownReceiptRequestsAccountIsolation() = runBlocking {
        val link = link()
        a.fill(100)
        b.result = TradeResult(false, "", outcome = CommandOutcome.UNKNOWN)
        assertFails { link.step() }
        assertTrue(interference)
        assertTrue("不明" in rejections.single())
    }

    @Test fun unknownDirectionNeverCreatesAnOrder() = runBlocking {
        val link = link()
        a.fill(100)
        a.state.value = a.state.value.copy(executions = a.state.value.executions.map { it.copy(sideKnown = false) })
        assertFails { link.step() }
        assertTrue(b.sent.isEmpty())
    }

    @Test fun externalEntryWaitsWithoutCopyingOrCancellingIt() = runBlocking {
        val link = link()
        b.rest(b.price)
        repeat(3) { link.step() }
        assertFalse(interference)
        assertEquals("entry", b.endpoint.frame().entries.single().id)
        b.fill(100, "entry")
        repeat(3) { link.step() }
        assertTrue(b.endpoint.frame().clean())
        assertTrue(b.sent.isEmpty())
    }

    @Test fun pauseInTheBrokerQueueInvalidatesTheWrite() = runBlocking {
        val link = link()
        b.beforeSend = { active = false }
        a.fill(100)
        link.step()
        assertTrue(b.sent.isEmpty())
    }

    private fun partialEntry(resting: Boolean = false) {
        b.onSend = { order, id ->
            b.fill(100, id)
            if (resting) b.state.value = b.state.value.let { book ->
                book.copy(orders = book.orders + PendingOrder(id, order, 0, filledLotsHundredths = 100))
            }
            TradeResult(true, "partial", id)
        }
        a.fill(200)
    }

    @Test fun missingRemainderKeepsReservationUntilTerminalQuantityAgrees() = runBlocking {
        val link = link()
        partialEntry()
        repeat(3) { link.step() }
        assertEquals(setOf("copy-1"), reservations)
        assertEquals(1, audits.count { "余单未确认" in it })
        assertTrue(reports.last().contains("剩余净仓 1 张"))
        a.fill(0)
        terminal["copy-1"] = 0L
        repeat(2) { link.step() }
        assertEquals(100L, b.net)
        assertEquals(setOf("copy-1"), reservations)
        assertEquals(1, b.sent.size)
        terminal["copy-1"] = 100L
        repeat(3) { link.step() }
        assertEquals(0L, b.net)
        assertTrue(reservations.isEmpty())
        assertEquals(1, reconciled)
        assertFalse(interference)
    }

    @Test fun missingRemainderCannotBeHiddenByDelayedPositionUpdates() = runBlocking {
        val link = link()
        partialEntry()
        link.step()
        val filled = b.state.value
        b.state.value = filled.copy(positions = emptyList())
        terminal["copy-1"] = 100L
        repeat(2) { link.step() }
        assertTrue(reports.last().contains("剩余净仓待确认"))
        assertTrue(reservations.isNotEmpty())
        a.fill(0)
        link.step()
        assertEquals(1, b.sent.size)
        b.state.value = filled
        repeat(3) { link.step() }
        assertTrue(reservations.isEmpty())
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun lateFinalFillAfterLeaderCloseExitsAllOwnedLotsOnlyOnce() = runBlocking {
        val link = link()
        partialEntry()
        repeat(2) { link.step() }
        a.fill(0)
        link.step()
        assertEquals(100L, b.net)
        b.fill(200, "copy-1")
        repeat(3) { link.step() }
        assertEquals(listOf(100L, 100L, 200L), b.state.value.executions.map { it.lotsHundredths })
        assertEquals(1, b.sent.size)
        assertTrue(reservations.isEmpty())
        assertTrue(b.endpoint.frame().clean())
        assertEquals(1, audits.count { "已核对空仓" in it })
    }

    @Test fun unknownCancelIsNotRepeatedAndNeverReleasesTheOrderByItself() = runBlocking {
        var cancels = 0
        val broker = object : AccountSession by b {
            override suspend fun cancelOrder(requestId: String, orderId: String): TradeResult {
                cancels++
                return TradeResult(false, "unknown", outcome = CommandOutcome.UNKNOWN)
            }
        }
        val link = link(child = CopyEndpoint(b, broker, rith, b.endpoint.queue) { true })
        partialEntry(resting = true)
        repeat(2) { link.step() }
        a.fill(0)
        repeat(4) { link.step() }
        assertEquals(1, cancels)
        assertEquals(setOf("copy-1"), reservations)
        assertContains(limited.single(), "撤单结果未确认")
        b.cancelOrder("outside", "copy-1")
        repeat(2) { link.step() }
        assertEquals(100L, b.net)
        terminal["copy-1"] = 100L
        repeat(2) { link.step() }
        assertTrue(reservations.isEmpty())
        assertTrue(b.endpoint.frame().clean())
        assertEquals(1, cancels)
        assertEquals(1, reconciled)
    }

    @Test fun acceptedCancelIsNotTerminalEvidence() = runBlocking {
        val link = link()
        partialEntry(resting = true)
        repeat(2) { link.step() }
        a.fill(0)
        repeat(4) { link.step() }
        assertTrue(b.endpoint.frame().entries.isEmpty())
        assertEquals(100L, b.net)
        assertEquals(setOf("copy-1"), reservations)
        assertTrue(audits.none { "已核对空仓" in it })
        terminal["copy-1"] = 100L
        repeat(2) { link.step() }
        assertTrue(reservations.isEmpty())
        assertTrue(b.endpoint.frame().clean())
        assertTrue(limited.isEmpty())
        assertEquals(1, audits.count { it == "主账户平仓 · 复制订单的未成交部分已撤销并核对 · copy-1" })
    }

    @Test fun reconciledPartialExitCanFollowTheNextLeaderEntryWithoutCatchUp() = runBlocking {
        val link = link()
        partialEntry(resting = true)
        repeat(2) { link.step() }
        a.fill(0)
        link.step()
        a.fill(-100)
        repeat(3) { link.step() }
        assertEquals(100L, b.net)
        assertEquals(1, b.sent.size)
        b.onSend = null
        terminal["copy-1"] = 100L
        repeat(4) { link.step() }
        assertEquals(-100L, b.net)
        assertEquals(listOf(Side.BUY, Side.SELL, Side.SELL), b.state.value.executions.map { it.side })
        assertTrue(reservations.isEmpty())
        assertFalse(interference)
    }

    @Test fun partialReductionIsNotRepeatedButAnotherReductionOrFullCloseIsAllowed() = runBlocking {
        val link = link()
        a.fill(400)
        repeat(2) { link.step() }
        b.onSend = { _, id ->
            b.fill(300, id)
            TradeResult(true, "partial", id)
        }
        a.fill(200)
        link.step()
        terminal["copy-2"] = 100L
        repeat(3) { link.step() }
        assertEquals(300L, b.net)
        assertEquals(2, b.sent.size)
        assertEquals(1, limited.size)
        b.onSend = null
        a.fill(100)
        repeat(2) { link.step() }
        assertEquals(100L, b.net)
        a.fill(0)
        repeat(2) { link.step() }
        assertTrue(b.endpoint.frame().clean())
        assertEquals(1, reconciled)
    }

    @Test fun knownStopWaitsForNextCycleWithoutReopening() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        b.fill(0, "sl")
        link.step()
        assertFalse(interference)
        assertTrue(audits.any { "止损 已成交" in it })
        assertTrue(link.waitingForNextEntry && stopped.isEmpty())
        a.fill(200)
        repeat(2) { link.step() }
        assertEquals(1, b.sent.size)
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun knownTargetEvenOnAShortPositionIsAnIsolatedProtectionFill() = runBlocking {
        val link = link()
        a.fill(-200, tp = a.price - 20 * tdv.tickSize)
        repeat(2) { link.step() }
        b.fill(0, "tp")
        repeat(3) { link.step() }
        assertFalse(interference)
        assertTrue(link.waitingForNextEntry && stopped.isEmpty())
        assertTrue(audits.any { "止盈 已成交" in it })
        assertEquals(1, b.sent.size)
    }

    @Test fun protectionDuringPartialEntryKeepsUncertainReservationAndShowsResidual() = runBlocking {
        val link = link()
        partialEntry(resting = true)
        repeat(2) { link.step() }
        b.fill(0, "sl")
        repeat(2) { link.step() }
        assertEquals(1, audits.count { it.startsWith("撤销复制订单的未成交部分 · ") })
        assertTrue(stopped.isEmpty())
        assertTrue(b.endpoint.frame().entries.isEmpty())
        assertEquals(setOf("copy-1"), reservations)
        assertFalse(interference)
        assertEquals(1, b.sent.size)
    }

    @Test fun anOpeningTradeCannotClaimToBeAnOwnedStop() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        b.fill(200, "sl")
        repeat(3) { link.step() }
        assertFalse(interference)
        assertEquals(100L, b.net)
        assertTrue(audits.any { "独立开仓" in it })
        assertTrue(protected.isEmpty())
    }

    @Test fun liveCheckComesBeforeTheGrowthGuardAndRunsOutsideTheWriterQueue() = runBlocking {
        val link = link()
        var checks = 0
        guard = "stale"
        preflight = {
            assertFalse(b.endpoint.queue.isLocked)
            checks++
            guard = null
        }
        a.fill(200)
        repeat(2) { link.step() }
        assertEquals(200L, b.net)
        a.fill(100)
        repeat(2) { link.step() }
        a.fill(0)
        repeat(2) { link.step() }
        assertEquals(1, checks)
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun failedLiveCheckDoesNotPreventProtectionEditsOrExits() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        preflight = { error("stale balance") }
        a.fill(200)
        repeat(2) { link.step() }
        assertContains(limited.single(), "额度核对失败")
        assertEquals(100L, b.net)
        a.modifyProtection("edit", "p", 1L, a.price - 4 * tdv.tickSize, null)
        repeat(2) { link.step() }
        assertEquals(b.price - 4 * rith.tickSize, b.endpoint.frame().position?.stopLoss)
        a.fill(0)
        repeat(2) { link.step() }
        assertTrue(b.endpoint.frame().clean())
        assertEquals(1, reconciled)
    }

    @Test fun receiptLogsAllSixTimestampsOnEntryAndExit() = runBlocking {
        val link = link()
        a.fill(100)
        repeat(2) { link.step() }
        a.fill(0)
        repeat(2) { link.step() }
        val rows = audits.filter { it.startsWith("复制耗时") }
        assertEquals(2, rows.size)
        for (row in rows) {
            for (label in listOf("主成交", "本机首见", "入队", "提交通道", "受理回报", "跟随成交",
                "额度核对", "排队及预检", "等待受理", "首见至成交回报")) assertContains(row, label)
        }
    }

    @Test fun workingLeaderEntrySurvivesCloseAndCanTriggerTheNextCopy() = runBlocking {
        var closes = 0
        val broker = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                closes++
                return b.closePosition(requestId, positionId)
            }
        }
        val link = link(child = CopyEndpoint(b, broker, rith, b.endpoint.queue) { true })
        a.fill(100)
        repeat(2) { link.step() }
        a.fill(0)
        a.rest(a.price - tdv.tickSize)
        repeat(2) { link.step() }
        assertEquals("entry", a.state.value.orders.single().id)
        assertTrue(b.endpoint.frame().clean())
        a.fill(200, "entry")
        repeat(5) { link.step() }
        assertEquals(1, closes)
        assertEquals(200L, b.net)
        assertEquals(2, b.sent.size)
        assertEquals(1, audits.count { "已核对空仓" in it })
    }

    @Test fun unknownExitCannotBeRetriedAgainstAnUnchangedPosition() = runBlocking {
        var closes = 0
        val broker = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                closes++
                return TradeResult(false, "unconfirmed", outcome = CommandOutcome.UNKNOWN)
            }
        }
        val link = link(child = CopyEndpoint(b, broker, rith, b.endpoint.queue) { true })
        a.fill(100)
        repeat(2) { link.step() }
        a.fill(0)
        assertFails { link.step() }
        assertFails { link.step() }
        assertEquals(1, closes)
        assertEquals(100L, b.net)
        assertTrue(audits.none { "已核对空仓" in it })
    }
}
