package com.unitrading.ui

import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CloseProtectionTest {
    private val broker = RiskFixture()
    private val raw = broker.openSession("100")
    private val state = broker.snapshots.getValue("100")
    private val guard = AccountRiskController(MemorySnapshotStore()).guard(broker, raw)
    private val held = riskPosition(Side.BUY, 200, stop = 548000, target = 554000)
        .copy(stopLossOrderId = "sl", takeProfitOrderId = "tp")
    private val stop = riskOrder("sl", Side.SELL, OrderKind.STOP, 200, 548000, OrderRole.STOP_LOSS, group = "oco")
        .copy(positionId = held.id)
    private val target = riskOrder("tp", Side.SELL, OrderKind.LIMIT, 200, 554000, OrderRole.TAKE_PROFIT, group = "oco")
        .copy(positionId = held.id)
    private val pair = listOf(stop, target)
    private fun hold(orders: List<PendingOrder> = pair) = broker.hold("100", listOf(held), orders)
    private suspend fun close() = guard.closeReviewedPosition("close", held)

    @Test fun closesBeforeCancellingBothOrphanedLegsAndLeavesUnrelatedOrders() = runTest {
        val entry = riskOrder("entry", Side.SELL, OrderKind.LIMIT, 200, 554000)
        val pending = entry.copy(id = "pending", stopLossOrderId = "waiting")
        val waiting = stop.copy(id = "waiting", positionId = null)
        val other = stop.copy(id = "other", request = stop.request.copy(symbol = "OTHER"))
        val keep = listOf(entry, pending, waiting, other)
        hold(pair + keep)
        broker.hold("200", listOf(held), pair)
        broker.onClose = {
            broker.hold("100", orders = pair.map { it.copy(positionId = null, version = 2, editable = false) } + keep)
            TradeResult(true, "sent")
        }
        assertEquals(CommandOutcome.ACCEPTED, close().outcome)
        assertEquals(listOf("close:held", "cancel:sl", "cancel:tp"), broker.events)
        assertEquals(keep, state.value.orders)
        assertEquals(listOf("sl", "tp"), broker.orderIds("200"))
    }

    @Test fun onlyAcknowledgedCopyShrinkCanChangeTheOriginalQuantityDuringCleanup() = runTest {
        for (mode in listOf("no-ack", "price", "ok")) {
            broker.events.clear()
            val large = stop.copy(request = stop.request.copy(lotsHundredths = 600))
            hold(listOf(large))
            val gate = if (mode == "no-ack") CopyReadiness.READY else
                CopyReadiness(true, listOf(CopyReadiness.Wait("change", "100", "sl")))
            val exit = CopyLiquidation("100", held, listOf(large), gate)
            val cleanup = CloseProtection(broker, raw, state.value, held, exit)
            val after = if (mode == "price") stop.copy(request = stop.request.copy(entryPrice = 547000)) else stop
            broker.hold("100", orders = listOf(after.copy(positionId = null, version = 2)))
            val result = cleanup.settle(TradeResult(true, "accepted"))
            if (mode == "ok") {
                assertEquals(CommandOutcome.ACCEPTED, result.outcome)
                assertEquals(listOf("cancel:sl"), broker.events)
            } else {
                assertEquals(CommandOutcome.UNKNOWN, result.outcome)
                assertTrue(broker.events.isEmpty())
            }
        }
    }

    @Test fun aLateProtectionRowRequiresThePreCloseIdAndMatchingOrderTerms() = runTest {
        hold(emptyList())
        broker.onClose = {
            broker.hold("100", orders = listOf(stop.copy(positionId = null),
                target.copy(positionId = null, request = target.request.copy(entryPrice = 556000))))
            TradeResult(true, "done")
        }
        val receipt = close()
        assertEquals(CommandOutcome.UNKNOWN, receipt.outcome)
        assertContains(receipt.message, "tp")
        assertEquals(listOf("close:held", "cancel:sl"), broker.events)
    }

    @Test fun unresolvedTargetReclassifiedAsAnEntryAfterCloseOnlyPromptsReview() = runTest {
        val manual = target.copy(id = "unlinked", positionId = null, role = OrderRole.UNRESOLVED)
        hold(listOf(manual))
        broker.onClose = {
            broker.hold("100", orders = listOf(manual.copy(role = OrderRole.ENTRY)))
            TradeResult(true, "done")
        }
        val receipt = close()
        assertEquals(CommandOutcome.UNKNOWN, receipt.outcome)
        assertContains(receipt.message, "unlinked")
        assertEquals(listOf("close:held"), broker.events)
    }

    @Test fun attachedIdsAndAllExplicitSplitLegsAreRecognized() = runTest {
        val extra = target.copy(id = "second")
        hold(listOf(stop.copy(positionId = null), target.copy(positionId = null), extra))
        assertEquals(CommandOutcome.ACCEPTED, close().outcome)
        assertEquals(listOf("close:held", "cancel:sl", "cancel:tp", "cancel:second"), broker.events)
    }

    @Test fun waitsForFlatAndTradingReadyAndThenForTheCancelAcknowledgement() = runTest {
        hold()
        broker.onClose = { TradeResult(true, "queued") }
        broker.onCancel = { TradeResult(true, "queued") }
        val job = async { close() }
        runCurrent()
        broker.hold("100", listOf(held.copy(lotsHundredths = 100)), pair)
        advanceTimeBy(500)
        broker.source.market.value = broker.market.value.copy(tradingReady = false)
        broker.hold("100", orders = pair)
        advanceTimeBy(500)
        assertEquals(listOf("close:held"), broker.events)
        broker.source.market.value = broker.market.value.copy(tradingReady = true)
        advanceTimeBy(500)
        assertEquals(listOf("close:held", "cancel:sl"), broker.events)
        broker.hold("100", orders = listOf(target.copy(role = OrderRole.UNRESOLVED, ocoGroup = null, positionId = null)))
        advanceTimeBy(500)
        assertEquals(listOf("close:held", "cancel:sl", "cancel:tp"), broker.events)
        broker.hold("100")
        assertEquals(CommandOutcome.ACCEPTED, job.await().outcome)
    }

    @Test fun serverLiquidationOrOcoRemovingBothNeverCausesADuplicateCancel() = runTest {
        hold()
        broker.onClose = { broker.hold("100"); TradeResult(true, "done") }
        assertEquals(CommandOutcome.ACCEPTED, close().outcome)
        assertEquals(listOf("close:held"), broker.events)
        hold()
        broker.onClose = null
        broker.onCancel = { broker.hold("100"); TradeResult(true, "done") }
        assertEquals(CommandOutcome.ACCEPTED, close().outcome)
        assertEquals(listOf("close:held", "close:held", "cancel:sl"), broker.events)
    }

    @Test fun staleReviewRefusalUnknownAndPartialCloseCannotStripProtection() = runTest {
        hold()
        assertFalse(guard.closeReviewedPosition("stale", held.copy(lotsHundredths = 100)).accepted)
        assertTrue(broker.events.isEmpty())
        for (outcome in listOf(CommandOutcome.REJECTED, CommandOutcome.UNKNOWN)) {
            broker.onClose = { TradeResult(false, "error", outcome = outcome) }
            assertEquals(outcome, close().outcome)
        }
        broker.onClose = {
            broker.hold("100", listOf(held.copy(lotsHundredths = 100)), pair)
            TradeResult(true, "accepted")
        }
        val result = close()
        assertEquals(CommandOutcome.UNKNOWN, result.outcome)
        assertContains(result.message, "尚未确认平仓")
        assertEquals(pair, state.value.orders)
        assertEquals(listOf("close:held", "close:held", "close:held"), broker.events)
    }

    @Test fun unmappedBrokerPositionsNeverCountAsFlat() = runTest {
        hold()
        broker.onClose = {
            state.value = state.value.copy(positions = emptyList(), holdingsComplete = false)
            TradeResult(true, "queued")
        }
        assertEquals(CommandOutcome.UNKNOWN, close().outcome)
        assertEquals(listOf("close:held"), broker.events)
    }

    @Test fun disconnectedSwitchedOrReopenedAccountStopsCleanup() = runTest {
        for (case in 0..3) {
            broker.source.market.value = broker.market.value.copy(connected = true)
            state.value = AccountSnapshot("100", 0, positions = listOf(held), orders = pair)
            broker.onClose = {
                when (case) {
                    0 -> broker.source.market.value = broker.market.value.copy(connected = false)
                    1 -> state.value = state.value.copy(positions = emptyList(), accountId = "200")
                    2 -> broker.hold("100", listOf(held.copy(side = Side.SELL)), pair)
                    else -> broker.hold("100", listOf(held.copy(id = "reopened")), pair)
                }
                TradeResult(true, "queued")
            }
            assertEquals(CommandOutcome.UNKNOWN, close().outcome)
        }
        assertEquals(List(4) { "close:held" }, broker.events)
    }

    @Test fun neverGuessesFromStopPriceAloneOrCancelsReplacedOrders() = runTest {
        val possible = stop.copy(id = "manual", role = OrderRole.UNRESOLVED, positionId = null)
        hold(listOf(possible))
        val result = close()
        assertEquals(CommandOutcome.UNKNOWN, result.outcome)
        assertContains(result.message, "manual")
        for (changed in listOf(stop.copy(positionId = "other"), stop.copy(createdAtMs = 200),
            stop.copy(request = stop.request.copy(entryPrice = 547000)), stop.copy(filledLotsHundredths = 100))) {
            hold()
            broker.onClose = { broker.hold("100", orders = listOf(changed)); TradeResult(true, "done") }
            assertEquals(CommandOutcome.UNKNOWN, close().outcome)
        }
        assertTrue(broker.events.none { it.startsWith("cancel:") })
    }

    @Test fun unknownRefusedOrUnacknowledgedCancelStopsWithoutRetries() = runTest {
        for (response in listOf(TradeResult(false, "unknown", outcome = CommandOutcome.UNKNOWN),
            TradeResult(false, "denied"), TradeResult(true, "sent"))) {
            hold()
            broker.onCancel = { response }
            val result = close()
            assertTrue(result.accepted)
            assertEquals(CommandOutcome.UNKNOWN, result.outcome)
            assertContains(result.message, "sl")
            assertContains(result.message, "tp")
        }
        assertEquals(List(3) { listOf("close:held", "cancel:sl") }.flatten(), broker.events)
    }

    @Test fun aNewPositionDuringCancellationStopsTheSecondWrite() = runTest {
        hold()
        broker.onCancel = {
            broker.hold("100", listOf(held.copy(id = "new")), listOf(target))
            TradeResult(true, "sent")
        }
        assertEquals(CommandOutcome.UNKNOWN, close().outcome)
        assertEquals(listOf("close:held", "cancel:sl"), broker.events)
    }

    @Test fun offsettingKeyboardMarketOrderWaitsForTheNetExit() = runTest {
        hold()
        val order = broker.request.copy(side = Side.SELL, lotsHundredths = 200)
        val exit = KeyboardExit(held) { fail("market orders cannot rest") }
        assertFalse(guard.placeReviewedOrder("small", order.copy(lotsHundredths = 100), null, exit).accepted)
        val job = async { guard.placeReviewedOrder("market", order, null, exit) }
        runCurrent()
        assertEquals(listOf("place:100"), broker.events)
        broker.hold("100", orders = pair)
        assertEquals(CommandOutcome.ACCEPTED, job.await().outcome)
        assertEquals(listOf("place:100", "cancel:sl", "cancel:tp"), broker.events)
        assertEquals(listOf(order), broker.placed)
    }

    @Test fun restingLimitUsesItsOwnFillAndDoesNotHoldTheCommandLock() = runTest {
        hold()
        val order = riskOrder("exit", Side.SELL, OrderKind.LIMIT, 200, 555000)
        val session = AccountRiskController(MemorySnapshotStore()).guard(broker, object : AccountSession by raw {
            override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                hold(pair + order)
                return TradeResult(true, "resting", order.id)
            }
        })
        lateinit var follow: Deferred<TradeResult?>
        val exit = KeyboardExit(held) { follow = async { it() } }
        assertTrue(session.placeReviewedOrder("limit", order.request, null, exit).accepted)
        advanceTimeBy(300_000)
        assertFalse(follow.isCompleted)
        assertTrue(session.cancelOrder("cancel", order.id).accepted)
        assertNull(follow.await())
        assertEquals(pair, state.value.orders)
        assertTrue(session.placeReviewedOrder("second", order.request, null, exit).accepted)
        runCurrent()
        val fill = Execution("execution", held.symbol, Side.SELL, 200, 555000, 2000, order.id)
        state.value = state.value.copy(executions = listOf(fill), positions = emptyList())
        advanceTimeBy(100)
        assertEquals(listOf("cancel:exit"), broker.events)
        broker.hold("100", orders = pair)
        assertEquals(CommandOutcome.ACCEPTED, follow.await()?.outcome)
        assertEquals(listOf("cancel:exit", "cancel:sl", "cancel:tp"), broker.events)
    }
}
