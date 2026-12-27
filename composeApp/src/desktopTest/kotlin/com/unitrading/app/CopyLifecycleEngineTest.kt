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

    private fun link(max: Int = 10) = CopyLink(
        a.endpoint, b.endpoint, CopyPlan(tdv, rith, CopyFollower(b.key, symbol = rith.symbol, maxContracts = max)),
        a.endpoint.frame(), b.endpoint.frame(), { active }, { reports.add(it) }, {},
        guardGrowth = { guard },
        submitted = { id, _ -> assertTrue(reservations.add(id)) },
        rejected = { rejections.add(it) },
        firstSeen = { sourceTime },
        settledOrder = { assertTrue(reservations.remove(it)) },
        interference = { interference = true },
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

    @Test fun externalEntryOnBoundSymbolPausesTheAccount() = runBlocking {
        val link = link()
        b.rest(b.price)
        assertFails { link.step() }
        assertTrue(interference)
        assertTrue(b.sent.isEmpty())
    }

    @Test fun pauseInTheBrokerQueueInvalidatesTheWrite() = runBlocking {
        val link = link()
        b.beforeSend = { active = false }
        a.fill(100)
        link.step()
        assertTrue(b.sent.isEmpty())
    }
}
