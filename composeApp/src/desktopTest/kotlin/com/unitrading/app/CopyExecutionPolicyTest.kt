package com.unitrading.app

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlin.test.*

class CopyExecutionPolicyTest {
    private val a = Sandbox(CopyAccount("tdv", "a"), tdv, BrokerEnvironment.REMOTE_DEMO)
    private val b = Sandbox(CopyAccount("rith", "b"), rith, BrokerEnvironment.RITHMIC_PAPER)
    private val skipped = mutableListOf<Pair<String?, String>>()
    private val receipts = mutableListOf<CopyReceipt>()
    private val stopped = mutableListOf<String>()
    private val interference = mutableListOf<String>()
    private val managed = mutableListOf<String>()
    private val busy = mutableListOf<Boolean>()
    private var seen: Long? = null
    private var active = true
    private var beforeWrite: (String, String, Boolean) -> Unit = { _, _, _ -> }

    private fun link(session: AccountSession = b, delay: Int = 2000, drift: Int = 4): CopyLink {
        val child = CopyEndpoint(b, session, rith, b.endpoint.queue) { true }
        return CopyLink(a.endpoint, child, CopyPlan(tdv, rith, CopyFollower(b.key, symbol = rith.symbol)),
            a.endpoint.frame(), child.frame(), { active }, {}, {}, firstSeen = { seen },
            protectedExit = { stopped.add(it) }, interference = { interference.add(it) },
            onlyManage = { managed.add(it) }, onReceipt = { receipts.add(it) },
            onSkipped = { id, reason -> skipped.add(id to reason) }, busyChanged = { busy.add(it) },
            onIntent = { id, label, growth -> beforeWrite(id, label, growth) },
            maxDelayMs = delay, maxDriftTicks = drift)
    }

    @Test fun rejectedReductionKeepsOwnedPositionManagedUntilFlat() = runBlocking {
        val engine = link()
        a.fill(500)
        repeat(2) { engine.step() }
        b.result = TradeResult(false, "reject")
        a.fill(300)
        repeat(3) { engine.step() }
        assertEquals(2, b.sent.size)
        assertContains(managed.single(), "减仓未通过")
        assertTrue(interference.isEmpty())
        b.result = null
        // A stop edit must neither replay the refused reduction nor relinquish the position.
        a.modifyProtection("edit", "p", 1, a.price - 5 * tdv.tickSize, null)
        repeat(2) { engine.step() }
        assertEquals(b.price - 5 * rith.tickSize, b.endpoint.frame().position?.stopLoss)
        assertEquals(2, b.sent.size)
        a.fill(0)
        repeat(2) { engine.step() }
        assertTrue(b.endpoint.frame().clean())
        a.fill(100)
        repeat(2) { engine.step() }
        assertEquals(100L, b.net)
        assertTrue(skipped.isEmpty())
    }

    @Test fun invalidReductionPreviewBlocksRepeatButPermitsSmallerTarget() = runBlocking {
        var invalid = false
        var previews = 0
        val session = object : AccountSession by b {
            override fun preview(request: OrderRequest): OrderPreview {
                previews++
                return if (invalid) OrderPreview(null, errors = listOf("invalid")) else b.preview(request)
            }
        }
        val engine = link(session)
        a.fill(-500)
        repeat(2) { engine.step() }
        invalid = true
        a.fill(-300)
        repeat(3) { engine.step() }
        assertEquals(2, previews)
        assertEquals(-500L, b.net)
        invalid = false
        a.fill(-100)
        repeat(2) { engine.step() }
        assertEquals(-100L, b.net)
        a.fill(-200)
        repeat(2) { engine.step() }
        assertEquals(-100L, b.net)
        a.fill(0)
        engine.step()
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun unknownReductionDoesNotBecomeAConfirmedRefusal() = runBlocking {
        val engine = link()
        a.fill(300)
        repeat(2) { engine.step() }
        b.result = TradeResult(false, "timeout", outcome = CommandOutcome.UNKNOWN)
        a.fill(100)
        assertFails { engine.step() }
        assertTrue(managed.isEmpty())
        assertEquals(1, interference.size)
    }

    @Test fun exitOrderMismatchIsInterferenceEvenIfTheNetIsCorrect() = runBlocking {
        val session = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                b.fill(0, "external")
                return TradeResult(false, "timeout", "expected", CommandOutcome.UNKNOWN)
            }
        }
        val engine = link(session)
        a.fill(200)
        repeat(2) { engine.step() }
        a.fill(0)
        assertFails { engine.step() }
        assertContains(interference.single(), "编号")
        assertEquals(1, receipts.size)
    }

    @Test fun unknownExitWithOnlySymbolAsEvidenceStopsUntilReview() = runBlocking {
        val session = object : AccountSession by b {
            override suspend fun closePosition(requestId: String, positionId: String): TradeResult {
                b.fill(0, rith.symbol)
                return TradeResult(true, "cleanup", rith.symbol, CommandOutcome.UNKNOWN)
            }
        }
        val engine = link(session)
        a.fill(200)
        repeat(2) { engine.step() }
        a.fill(0)
        engine.step()
        a.fill(100)
        repeat(2) { engine.step() }
        assertContains(stopped.single(), "来源待核对")
        assertEquals(1, b.sent.size)
        assertEquals(1, receipts.size)
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun coalescedFillsWithGoodLastPriceButBadAverageDoNotChase() = runBlocking {
        val engine = link()
        a.fill(300)
        a.fill(400)
        a.state.value = a.state.value.copy(executions = a.state.value.executions.mapIndexed { i, e ->
            if (i == 0) e.copy(price = a.price - tdv.tickSize * 8) else e
        })
        repeat(3) { engine.step() }
        assertTrue(b.sent.isEmpty())
        assertEquals("fill0", skipped.single().first)
        assertContains(skipped.single().second, "均价")
    }

    @Test fun aReductionConsumesPendingLotsBeforeAReversalStartsANewPriceBasis() {
        val growth = CopyGrowth(CopyPlan(tdv, rith, CopyFollower(b.key, symbol = rith.symbol)))
        fun change(before: Long, after: Long, offset: Long) {
            a.fill(after)
            val fill = a.state.value.executions.last().copy(price = a.price + tdv.tickSize * offset)
            growth.observe(before, after, CopyTrigger(fill, System.nanoTime()))
        }
        change(0, 200, 0)
        change(200, 400, 6)
        change(400, 300, 0)
        assertEquals((b.price + 2 * rith.tickSize), growth.average()?.longValueExact())
        change(300, -100, -4)
        assertEquals((b.price - 4 * rith.tickSize), growth.average()?.longValueExact())
        change(-100, 0, 0)
        assertNull(growth.trigger)
        assertNull(growth.average())
    }

    @Test fun weightedDriftAndReceiptUseTheSameCrossChannelBasis() = runBlocking {
        val engine = link(drift = 2)
        a.fill(100)
        a.fill(400)
        a.state.value = a.state.value.copy(executions = a.state.value.executions.mapIndexed { i, e ->
            if (i == 0) e.copy(price = a.price - tdv.tickSize * 8) else e
        })
        engine.step()
        assertEquals(listOf(true), busy)
        engine.step()
        assertEquals(listOf(true, false), busy)
        val row = receipts.single()
        assertEquals(2.0, row.driftTicks)
        assertEquals(400L, row.requested)
        assertEquals(400L, row.cumulative)
        assertEquals("copy-1", row.orderId)
        assertNotNull(row.latencyMs)
        assertEquals(row, Json.decodeFromString(CopyReceipt.serializer(), Json.encodeToString(CopyReceipt.serializer(), row)))
    }

    @Test fun strictDelayAndDriftNeverApplyToReductionsOrCloses() = runBlocking {
        val engine = link(delay = 250, drift = 0)
        a.fill(300)
        repeat(2) { engine.step() }
        seen = System.nanoTime() - 500_000_000L
        val bad = b.price - rith.tickSize * 20
        b.market.value = MarketSnapshot(mapOf(rith.symbol to Quote(bad, bad, 100)))
        a.fill(400)
        repeat(2) { engine.step() }
        assertContains(skipped.single().second, "250 毫秒")
        a.fill(200)
        repeat(2) { engine.step() }
        assertEquals(200L, b.net)
        a.fill(0)
        engine.step()
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun durableIntentFailureDoesNotAbandonAnExistingPosition() = runBlocking {
        val engine = link()
        a.fill(100)
        repeat(2) { engine.step() }
        beforeWrite = { _, _, growing -> if (growing) error("storage failed") }
        a.fill(200)
        repeat(2) { engine.step() }
        assertEquals(100L, b.net)
        assertContains(skipped.single().second, "无法保存")
        a.fill(0)
        engine.step()
        assertTrue(b.endpoint.frame().clean())
    }

    @Test fun pauseDuringIntentPersistenceStopsTheActualWrite() = runBlocking {
        val engine = link()
        beforeWrite = { request, note, growing ->
            assertTrue(request.isNotBlank())
            assertEquals("开仓", note)
            assertTrue(growing)
            active = false
        }
        a.fill(100)
        engine.step()
        assertTrue(b.sent.isEmpty())
        assertEquals(listOf(true, false), busy)
    }

    @Test fun priorityIsFifoWithinClassAndCancelledTicketsCannotBlockAHandOff() = runBlocking {
        val queue = CopyWriteQueue()
        val seen = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.withLock(CopyPriority.ADD) { gate.await(); seen += "current" }
        }
        fun offer(priority: CopyPriority, label: String) = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.withLock(priority) { seen += label }
        }
        val jobs = listOf(offer(CopyPriority.ADD, "add"), offer(CopyPriority.ENTRY, "first"),
            offer(CopyPriority.CANCEL, "cancel"), offer(CopyPriority.STOP, "stop"),
            offer(CopyPriority.TARGET, "tp"), offer(CopyPriority.ENTRY, "second"),
            offer(CopyPriority.REDUCE, "reduce"), offer(CopyPriority.CLOSE, "close"))
        offer(CopyPriority.CLOSE, "cancelled").cancelAndJoin()
        assertTrue(seen.isEmpty())
        gate.complete(Unit)
        withTimeout(2000) { owner.join(); jobs.joinAll() }
        assertEquals(listOf("current", "close", "cancel", "stop", "reduce", "tp", "first", "second", "add"), seen)
        assertFalse(queue.isLocked)
    }

    @Test fun oldGroupsKeepDefaultsAndCustomLimitsAreValidated() {
        val g = CopyGroup(name = "desk", master = a.key, followers = listOf(CopyFollower(b.key)))
        val json = Json.encodeToString(CopyGroup.serializer(), g)
        assertFalse("maxDelayMs" in json)
        val restored = Json.decodeFromString(CopyGroup.serializer(), json)
        assertEquals(2000, restored.maxDelayMs)
        assertEquals(4, restored.maxDriftTicks)
        assertFails { g.copy(maxDelayMs = -1).validate(emptyList()) }
        assertFails { g.copy(maxDriftTicks = -1).validate(emptyList()) }
        g.copy(maxDelayMs = 100, maxDriftTicks = 0).validate(emptyList())
    }
}
