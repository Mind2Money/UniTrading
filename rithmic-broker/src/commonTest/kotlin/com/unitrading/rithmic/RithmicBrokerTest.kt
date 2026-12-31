package com.unitrading.rithmic

import com.unitrading.broker.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.*
import kotlin.test.*
import kotlin.time.Instant

private fun credentials(environment: RithmicEnvironment = RithmicEnvironment.TEST) =
    RithmicCredentials(environment, FAKE_GATEWAY, environment.defaultSystemName, "tester@example.com", "test-password")

@OptIn(ExperimentalCoroutinesApi::class)
class RithmicBrokerTest {
    @Test fun aRiskClockNeedsDatedPacketsAndIgnoresOlderUpdates() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val first = assertNotNull(broker.exchangeTimeMs.value)
        fun send(time: Long?) = server.plant(RithmicEnums.INFRA_PNL).push {
            int32(Rf.TEMPLATE_ID, Rt.ACCOUNT_PNL_UPDATE)
            string(Rf.ACCOUNT_ID, "ACC1")
            if (time != null) int32(Rf.SSBOE, (time / 1000L).toInt())
        }
        val later = FAKE_TIME + 60_000L
        assertTrue(later > first)
        send(later)
        runCurrent()
        assertEquals(later, broker.exchangeTimeMs.value)
        send(null)
        send(first)
        runCurrent()
        assertEquals(later, broker.exchangeTimeMs.value)
    }

    @Test fun lateCopyStopShrinksAndDoesNotBlockAConfirmedExit() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(-2, 5500.0) }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        server.notifyOrder("S", "open") {
            string(Rf.ACCOUNT_ID, "ACC1")
            string(Rf.SYMBOL, "MESZ6")
            string(Rf.EXCHANGE, "CME")
            int32(Rf.TRANSACTION_TYPE, RithmicEnums.BUY)
            int32(Rf.QUANTITY, 6)
            int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_STOP_MARKET)
            double(Rf.TRIGGER_PRICE, 5510.0)
            string(Rf.ORIGINAL_BASKET_ID, "E")
        }
        runCurrent()
        val frame = session.state.value
        val p = frame.positions.single()
        assertTrue(frame.orders.single().isProtection)
        assertFalse(broker.shrinkCopyProtection("ACC1", p, CopyWriteFence { false }))
        assertTrue(broker.shrinkCopyProtection("ACC1", p, CopyWriteFence { true }))
        advanceTimeBy(600)
        runCurrent()
        assertEquals(2, server.requests(Rt.REQUEST_MODIFY_ORDER).single().int(Rf.QUANTITY))
        val exit = CopyLiquidation("ACC1", p, frame.orders)
        assertFalse(broker.market.value.tradingReady)
        assertFalse(broker.copyReady("ACC1"))
        assertTrue(broker.copyReady("ACC1", exit))
        assertFalse(session.closePosition("normal", p.id).accepted)
        withContext(CopyOrderOrigin + exit + CopyWriteFence { true }) {
            val result = session.closePosition("copy", p.id)
            assertTrue(result.accepted, result.message)
            assertFalse(session.closePosition("again", p.id).accepted)
        }
        assertEquals(1, server.requests(Rt.REQUEST_EXIT_POSITION).size)
    }

    @Test fun sameLoginPendingCopyCommandDoesNotBlockOtherAccount() = runTest {
        val server = FakeRithmicServer().apply { accounts = listOf("ACC1", "ACC2") }
        val broker = ready(server)
        val first = broker.openSession("ACC1")
        val second = broker.openSession("ACC2")
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        server.orderReply = FakeRithmicServer.OrderReply.SILENT
        assertEquals(CommandOutcome.UNKNOWN, first.placeOrder("first", order).outcome)
        server.orderReply = FakeRithmicServer.OrderReply.ACCEPT
        assertFalse(broker.market.value.tradingReady)
        assertFalse(second.placeOrder("normal", order).accepted)
        withContext(CopyOrderOrigin + CopyWriteFence { true }) {
            assertFalse(first.placeOrder("blocked", order).accepted)
            val result = second.placeOrder("other", order)
            assertTrue(result.accepted, result.message)
        }
        assertEquals(listOf("ACC1", "ACC2"), server.requests(Rt.REQUEST_NEW_ORDER).map { it.str(Rf.ACCOUNT_ID) })
    }

    @Test fun optionalCopyEntryUsesPlainMarketOrTargetOnlyBracket() = runTest {
        for (tp in listOf(null, 551000L)) {
            val server = FakeRithmicServer()
            val account = ready(server).openSession("ACC1")
            val result = withContext(CopyOrderOrigin + CopyWriteFence { true }) {
                account.placeOrder("optional", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, takeProfit = tp))
            }
            assertTrue(result.accepted, result.message)
            val sent = server.requests(if (tp == null) Rt.REQUEST_NEW_ORDER else Rt.REQUEST_BRACKET_ORDER).single()
            assertEquals(RithmicEnums.PLACEMENT_AUTO, sent.int(Rf.MANUAL_OR_AUTO))
            assertEquals(RithmicEnums.PRICE_MARKET, sent.int(Rf.PRICE_TYPE))
            assertNull(sent.int(Rf.STOP_TICKS))
            assertEquals(if (tp == null) null else 2, sent.int(Rf.BRACKET_TYPE))
        }
    }

    @Test fun copyRemovalNeedsCancelledProtectionOnTheCorrectAccountAndSymbol() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += taggedStop("S1")
        }
        val broker = ready(server)
        suspend fun cancelled() = broker.copyProtectionCancelled("ACC1", "MESZ6", "S1")
        assertFalse(cancelled())
        server.notifyOrder("S1", "cancelled") { string(Rf.COMPLETION_REASON, "Cancelled") }
        runCurrent()
        assertTrue(cancelled())
        assertFalse(broker.copyProtectionCancelled("ACC2", "MESZ6", "S1"))
        assertFalse(broker.copyProtectionCancelled("ACC1", "MESH7", "S1"))
        server.fill("S1", "F9", RithmicEnums.SELL, 1, 5490.0, priceType = RithmicEnums.PRICE_STOP_MARKET)
        runCurrent()
        assertFalse(cancelled())
    }

    @Test fun copyCanExpandOnlyMatchedFullCoverageAfterBothFillAndPnl() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(2, 5500.0)
            openOrders += limitEntry("S", RithmicEnums.SELL, 2, 5490.0, originalBasket = "E", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T", RithmicEnums.SELL, 2, 5510.0, originalBasket = "E")
        }
        val broker = ready(server)
        val account = broker.openSession("ACC1")
        val before = account.state.value
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        val receipt = withContext(CopyOrderOrigin) { account.placeOrder("copy-add", request) }
        assertTrue(receipt.accepted, receipt.message)
        val id = assertNotNull(receipt.entityId)
        suspend fun confirm() = broker.confirmCopiedGrowth("ACC1", before, "MESZ6", id)
        server.position(3, 5500.0)
        runCurrent()
        assertFalse(confirm(), "PnL alone is not proof of a copied increase")
        server.fill(id, "new-fill", RithmicEnums.BUY, 1, 5500.0)
        runCurrent()
        assertFalse(broker.confirmCopiedGrowth("ACC1", before, "MESZ6", "foreign"))
        assertTrue(confirm())
        assertFalse(confirm(), "same basket and cumulative fill cannot enqueue another resize")
        advanceTimeBy(500)
        runCurrent()
        val stop = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("S", stop.str(Rf.BASKET_ID))
        assertEquals(3, stop.int(Rf.QUANTITY))
        assertEquals(RithmicEnums.PLACEMENT_AUTO, stop.int(Rf.MANUAL_OR_AUTO))
        server.notifyOrder("S", "modified") { int32(Rf.QUANTITY, 3); int64(Rf.QUANTITY_64, 3) }
        advanceTimeBy(500)
        runCurrent()
        val target = server.requests(Rt.REQUEST_MODIFY_ORDER).last()
        assertEquals("T", target.str(Rf.BASKET_ID))
        assertEquals(3, target.int(Rf.QUANTITY))
        server.notifyOrder("T", "modified") { int32(Rf.QUANTITY, 3); int64(Rf.QUANTITY_64, 3) }
        advanceTimeBy(500)
        runCurrent()
        assertTrue(account.state.value.positions.single().protectionEditable)
        assertEquals(2, server.requests(Rt.REQUEST_MODIFY_ORDER).size)
    }

    @Test fun partialCopyAddsExpandProtectionBeforeTheLastFillAndRespectPause() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += limitEntry("S", RithmicEnums.SELL, 1, 5490.0, originalBasket = "E", priceType = RithmicEnums.PRICE_STOP_MARKET)
        }
        val broker = ready(server)
        val account = broker.openSession("ACC1")
        val before = account.state.value
        val receipt = withContext(CopyOrderOrigin) {
            account.placeOrder("add-three", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 300))
        }
        val id = assertNotNull(receipt.entityId)
        var active = true
        for (n in 2..4) {
            server.fill(id, "copy-fill-$n", RithmicEnums.BUY, 1, 5500.0)
            server.position(n, 5500.0)
            runCurrent()
            assertTrue(broker.confirmCopiedGrowth("ACC1", before, "MESZ6", id, CopyWriteFence { active }))
            if (n == 4) active = false
            advanceTimeBy(500)
            runCurrent()
            val edits = server.requests(Rt.REQUEST_MODIFY_ORDER)
            if (active) {
                assertEquals(n - 1, edits.size)
                assertEquals(n, edits.last().int(Rf.QUANTITY))
                server.notifyOrder("S", "modified") { int32(Rf.QUANTITY, n); int64(Rf.QUANTITY_64, n.toLong()) }
                advanceTimeBy(500)
                runCurrent()
            } else assertEquals(2, edits.size)
        }
    }

    @Test fun withdrawnCopyCloseDoesNotReachThePlant() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0) }
        val account = ready(server).openSession("ACC1")
        val result = withContext(CopyOrderOrigin + CopyWriteFence { false }) {
            account.closePosition("paused-copy", account.state.value.positions.single().id)
        }
        assertEquals(CommandOutcome.NOT_SENT, result.outcome)
        assertTrue(server.requests(Rt.REQUEST_EXIT_POSITION).isEmpty())
    }

    @Test fun manualMarketAddResizesItsStopWithoutAuthorizingCopyGrowth() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(2, 5500.0)
            openOrders += limitEntry("S", RithmicEnums.SELL, 2, 5490.0, originalBasket = "E", priceType = RithmicEnums.PRICE_STOP_MARKET)
        }
        val broker = ready(server)
        val account = broker.openSession("ACC1")
        val before = account.state.value
        val receipt = account.placeOrder("manual-add", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        val id = assertNotNull(receipt.entityId)
        server.fill(id, "manual-fill", RithmicEnums.BUY, 1, 5500.0)
        server.position(3, 5500.0)
        runCurrent()
        assertFalse(broker.confirmCopiedGrowth("ACC1", before, "MESZ6", id))
        advanceTimeBy(1000)
        runCurrent()
        val edit = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("S", edit.str(Rf.BASKET_ID))
        assertEquals(3, edit.int(Rf.QUANTITY))
        assertEquals(5490.0, edit.double(Rf.TRIGGER_PRICE))
        assertEquals(RithmicEnums.PLACEMENT_MANUAL, server.requests(Rt.REQUEST_NEW_ORDER).single().int(Rf.MANUAL_OR_AUTO))
        assertEquals(RithmicEnums.PLACEMENT_AUTO, edit.int(Rf.MANUAL_OR_AUTO))
    }

    private fun protectedMarket(short: Boolean = false, coverage: Int = 2) = FakeRithmicServer().apply {
        val exit = if (short) RithmicEnums.BUY else RithmicEnums.SELL
        positions += positionRow(if (short) -2 else 2, 5500.0)
        openOrders += limitEntry("S", exit, coverage, if (short) 5510.0 else 5490.0,
            originalBasket = "E", priceType = RithmicEnums.PRICE_STOP_MARKET)
        openOrders += limitEntry("T", exit, coverage, if (short) 5490.0 else 5510.0, originalBasket = "E")
    }

    private fun FakeRithmicServer.resized(id: String, qty: Int) = notifyOrder(id, "modified") {
        int32(Rf.QUANTITY, qty)
        int64(Rf.QUANTITY_64, qty.toLong())
    }

    private fun FakeRithmicServer.edits() = requests(Rt.REQUEST_MODIFY_ORDER).map {
        it.str(Rf.BASKET_ID) to it.int(Rf.QUANTITY)
    }

    @Test fun manualShortMarketAddWaitsForBothStreamsAndTheStopReceipt() = runTest {
        val server = protectedMarket(short = true)
        val account = ready(server).openSession("ACC1")
        val order = OrderRequest("MESZ6", Side.SELL, OrderKind.MARKET, 300)
        val id = assertNotNull(account.placeOrder("short-add", order).entityId)
        server.position(-5, 5498.0)
        advanceTimeBy(600)
        assertTrue(server.edits().isEmpty())
        server.fill(id, "short-add", RithmicEnums.SELL, 3, 5498.0)
        advanceTimeBy(1000)
        assertEquals(listOf("S" to 5), server.edits())
        val stop = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals(5510.0, stop.double(Rf.TRIGGER_PRICE))
        assertEquals(5L, stop.long(Rf.QUANTITY_64))
        server.resized("S", 5)
        advanceTimeBy(500)
        assertEquals(listOf("S" to 5, "T" to 5), server.edits())
        assertEquals(5490.0, server.requests(Rt.REQUEST_MODIFY_ORDER).last().double(Rf.PRICE))
        server.resized("T", 5)
        server.position(-5, 5498.0)
        server.fill(id, "short-add", RithmicEnums.SELL, 3, 5498.0)
        advanceTimeBy(1000)
        assertEquals(2, server.edits().size)
        assertTrue(account.state.value.positions.single().protectionEditable)
        assertTrue(server.requests(Rt.REQUEST_CANCEL_ORDER).isEmpty())
    }

    @Test fun partialManualMarketFillsUpdateBothLegsAfterEachVerifiedNet() = runTest {
        val server = protectedMarket()
        val account = ready(server).openSession("ACC1")
        val id = assertNotNull(account.placeOrder("add-two", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 200)).entityId)
        for (n in 3..4) {
            val count = server.edits().size
            server.fill(id, "fill-$n", RithmicEnums.BUY, 1, 5501.0)
            advanceTimeBy(500)
            assertEquals(count, server.edits().size)
            server.position(n, 5500.0)
            advanceTimeBy(500)
            assertEquals("S" to n, server.edits().last())
            server.resized("S", n)
            advanceTimeBy(500)
            assertEquals("T" to n, server.edits().last())
            server.resized("T", n)
            advanceTimeBy(500)
        }
        assertEquals(4, server.edits().size)
    }

    @Test fun twoOrdinaryAddsCanSettleTogetherAndOnlyEditTheLegNotUpdatedByTheBroker() = runTest {
        val server = protectedMarket()
        val account = ready(server).openSession("ACC1")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        val a = assertNotNull(account.placeOrder("first", request).entityId)
        runCurrent()
        val b = assertNotNull(account.placeOrder("second", request).entityId)
        server.fill(b, "second", RithmicEnums.BUY, 1, 5500.0)
        server.position(4, 5500.0)
        server.resized("S", 4)
        advanceTimeBy(500)
        assertTrue(server.edits().isEmpty())
        server.fill(a, "first", RithmicEnums.BUY, 1, 5500.0)
        advanceTimeBy(500)
        assertEquals(listOf("T" to 4), server.edits())
        server.resized("T", 4)
        advanceTimeBy(500)
        assertTrue(account.state.value.positions.single().protectionEditable)
    }

    @Test fun ordinaryAddWithJustATargetNeverCreatesAnotherOrder() = runTest {
        val server = protectedMarket().apply { openOrders.removeAt(0) }
        val account = ready(server).openSession("ACC1")
        val id = assertNotNull(account.placeOrder("add", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).entityId)
        server.fill(id, "one", RithmicEnums.BUY, 1, 5500.0)
        server.position(3, 5500.0)
        advanceTimeBy(500)
        assertEquals(listOf("T" to 3), server.edits())
        server.resized("T", 3)
        advanceTimeBy(500)
        assertEquals(1, server.requests(Rt.REQUEST_NEW_ORDER).size)
        assertTrue(server.requests(Rt.REQUEST_CANCEL_ORDER).isEmpty())
        assertTrue(account.state.value.positions.single().protectionEditable)
    }

    @Test fun manualAddDoesNotGuessOrAdoptAChangedPosition() = runTest {
        for (scenario in listOf("partial", "foreign", "other-exit", "none", "limit", "native", "reverse", "replay", "sync", "copied")) {
            val server = protectedMarket(coverage = if (scenario == "partial") 1 else 2)
            if (scenario == "none") server.openOrders.clear()
            if (scenario == "other-exit") server.openOrders += limitEntry("U", RithmicEnums.SELL, 1, 5520.0)
            val broker = ready(server)
            val account = broker.openSession("ACC1")
            val request = if (scenario == "limit") OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 100, 549500)
                else OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
            val receipt = if (scenario == "copied") withContext(CopyOrderOrigin) { account.placeOrder("copy-add", request) }
                else account.placeOrder("ordinary", request)
            val id = assertNotNull(receipt.entityId)
            if (scenario == "sync") broker.resynchronize()
            if (scenario == "reverse") {
                server.position(0, 0.0)
                runCurrent()
            }
            server.fill(if (scenario == "foreign") "other" else id, "F", RithmicEnums.BUY, 1, 5500.0)
            if (scenario == "replay") server.plant(RithmicEnums.INFRA_PNL).push {
                int32(Rf.TEMPLATE_ID, Rt.INSTRUMENT_PNL_UPDATE)
                string(Rf.ACCOUNT_ID, "ACC1")
                string(Rf.SYMBOL, "MESZ6")
                int32(Rf.NET_QUANTITY, 3)
                double(Rf.AVG_OPEN_FILL_PRICE, 5500.0)
                bool(Rf.IS_SNAPSHOT, true)
            } else server.position(3, 5500.0)
            if (scenario == "native") {
                server.resized("S", 3)
                server.resized("T", 3)
            }
            advanceTimeBy(12_000)
            assertTrue(server.edits().isEmpty(), scenario)
        }
    }

    @Test fun ordinaryFillAndNetBeforeReceiptWaitForTheBasketAndNeverResend() = runTest {
        val server = protectedMarket().apply {
            beforeEntryReceipt = { basket ->
                fill(basket, "early", RithmicEnums.BUY, 1, 5500.0)
                position(3, 5500.0)
            }
        }
        val account = ready(server).openSession("ACC1")
        assertTrue(account.placeOrder("early", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).accepted)
        advanceTimeBy(12_000)
        assertEquals(listOf("S" to 3), server.edits())
        assertTrue(account.state.value.events.any { "止损" in it.message && "缺 1 张" in it.message })
    }

    @Test fun lateStopEditAfterImmediateReductionIsTrimmedBackToTheCurrentNet() = runTest {
        val server = protectedMarket()
        val account = ready(server).openSession("ACC1")
        val id = assertNotNull(account.placeOrder("add", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).entityId)
        server.fill(id, "add", RithmicEnums.BUY, 1, 5500.0)
        server.position(3, 5500.0)
        advanceTimeBy(500)
        assertEquals(listOf("S" to 3), server.edits())
        server.fill("reduce", "reduce", RithmicEnums.SELL, 1, 5500.0)
        advanceTimeBy(200)
        server.position(2, 5500.0)
        advanceTimeBy(500)
        assertEquals(1, server.edits().size)
        server.resized("S", 3)
        advanceTimeBy(500)
        assertEquals(listOf("S" to 3, "S" to 2), server.edits())
        server.resized("S", 2)
        advanceTimeBy(500)
        assertTrue(account.state.value.positions.single().protectionEditable)
        assertEquals(2, server.edits().size)
    }

    @Test fun rapidPartialsWaitForTheFirstStopEditBeforeAdoptingTheLastNet() = runTest {
        val server = protectedMarket()
        val account = ready(server).openSession("ACC1")
        val id = assertNotNull(account.placeOrder("add", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 300)).entityId)
        for (net in 3..5) {
            server.fill(id, "fill-$net", RithmicEnums.BUY, 1, 5500.0)
            server.position(net, 5500.0)
            advanceTimeBy(500)
        }
        assertEquals(listOf("S" to 3), server.edits())
        server.resized("S", 3)
        advanceTimeBy(500)
        assertEquals(listOf("S" to 3, "S" to 5), server.edits())
        server.resized("S", 5)
        advanceTimeBy(500)
        assertEquals("T" to 5, server.edits().last())
        server.resized("T", 5)
        advanceTimeBy(500)
        assertEquals(3, server.edits().size)
        assertTrue(account.state.value.positions.single().protectionEditable)
    }

    @Test fun rejectedManualResizeShowsShortfallAndNeverResends() = runTest {
        val server = protectedMarket().apply { rejectQuantityEdit = true }
        val account = ready(server).openSession("ACC1")
        val id = assertNotNull(account.placeOrder("buy", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 300)).entityId)
        server.fill(id, "F", RithmicEnums.BUY, 3, 5501.0)
        server.position(5, 5500.0)
        advanceTimeBy(12_000)
        assertEquals(listOf("S" to 5), server.edits())
        assertTrue(account.state.value.events.any { "止损" in it.message && "缺 3 张" in it.message })
        // The original 2-lot exits are now partial. A new order cannot reuse the failed plan.
        server.rejectQuantityEdit = false
        val next = assertNotNull(account.placeOrder("later", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).entityId)
        server.fill(next, "later", RithmicEnums.BUY, 1, 5501.0)
        server.position(6, 5500.0)
        advanceTimeBy(500)
        assertEquals(listOf("S" to 5), server.edits())
    }

    @Test fun copyFenceStopsThePlantBeforeSendAndLeavesNoPendingWrite() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        val result = withContext(CopyOrderOrigin + CopyWriteFence { false }) {
            session.placeOrder("copy-stale", order)
        }
        assertEquals(CommandOutcome.NOT_SENT, result.outcome)
        assertTrue(server.requests(Rt.REQUEST_NEW_ORDER).isEmpty())
        assertTrue(broker.market.value.tradingReady)
        assertTrue(session.placeOrder("manual-next", order).accepted)
        assertEquals(RithmicEnums.PLACEMENT_MANUAL, server.requests(Rt.REQUEST_NEW_ORDER).single().int(Rf.MANUAL_OR_AUTO))
    }

    @Test fun copyMarksTheBracketAndPreservesTheBasketId() = runTest {
        val server = FakeRithmicServer()
        val session = ready(server).openSession("ACC1")
        val order = OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 200, 549900, 549500, 550500)
        val result = withContext(CopyOrderOrigin + CopyWriteFence { true }) { session.placeOrder("copy-entry", order) }
        assertTrue(result.accepted, result.message)
        assertEquals("B1", result.entityId)
        assertEquals(result, withContext(CopyOrderOrigin + CopyWriteFence { true }) { session.placeOrder("copy-entry", order) })
        assertEquals(RithmicEnums.PLACEMENT_AUTO, server.requests(Rt.REQUEST_BRACKET_ORDER).single().int(Rf.MANUAL_OR_AUTO))
    }

    @Test fun copyRepriceDoesNotChangeTheNextManualCancelOnTheSameAccount() = runTest {
        val server = FakeRithmicServer().apply { openOrders += limitEntry("E1", RithmicEnums.BUY, 1, 5490.0) }
        val session = ready(server).openSession("ACC1")
        val order = session.state.value.orders.single()
        val changed = withContext(CopyOrderOrigin) { session.modifyOrder("copy-edit", "E1", order.version, 549100) }
        assertTrue(changed.accepted, changed.message)
        assertEquals(RithmicEnums.PLACEMENT_AUTO, server.requests(Rt.REQUEST_MODIFY_ORDER).single().int(Rf.MANUAL_OR_AUTO))
        server.notifyOrder("E1", "modified") { double(Rf.PRICE, 5491.0) }
        runCurrent()
        assertTrue(session.cancelOrder("manual-cancel", "E1").accepted)
        assertEquals(RithmicEnums.PLACEMENT_MANUAL, server.requests(Rt.REQUEST_CANCEL_ORDER).single().int(Rf.MANUAL_OR_AUTO))
    }

    @Test fun copyMarksBothOcoLegs() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0) }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        val result = withContext(CopyOrderOrigin) { session.modifyProtection("copy-protect", p.id, p.version, 549000, 551000) }
        assertTrue(result.accepted, result.message)
        assertEquals(List(2) { RithmicEnums.PLACEMENT_AUTO }, server.requests(Rt.REQUEST_OCO_ORDER).single().ints(Rf.MANUAL_OR_AUTO))
    }

    @Test fun copyLiquidationIsAutomated() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0) }
        val session = ready(server).openSession("ACC1")
        val result = withContext(CopyOrderOrigin) { session.closePosition("copy-close", session.state.value.positions.single().id) }
        assertTrue(result.accepted, result.message)
        assertEquals(RithmicEnums.PLACEMENT_AUTO, server.requests(Rt.REQUEST_EXIT_POSITION).single().int(Rf.MANUAL_OR_AUTO))
    }

    @Test fun sameSideReductionShrinksBracketInSequenceWithoutRepeatingNativeEdits() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(5,5500.0)
            openOrders += limitEntry("S",RithmicEnums.SELL,5,5490.0,originalBasket="E",priceType=RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T",RithmicEnums.SELL,5,5510.0,originalBasket="E")
        }
        val b = ready(server)
        val account = b.openSession("ACC1")
        fun edits() = server.requests(Rt.REQUEST_MODIFY_ORDER)
        fun update(id: String, quantity: Int) = server.notifyOrder(id,"modified") {
            int32(Rf.QUANTITY,quantity); int64(Rf.QUANTITY_64,quantity.toLong())
        }
        server.position(4,5500.0); runCurrent(); server.position(3,5500.0)
        advanceTimeBy(600); runCurrent()
        val stop = edits().single()
        assertEquals("S",stop.str(Rf.BASKET_ID))
        assertEquals(5490.0,stop.double(Rf.TRIGGER_PRICE))
        assertEquals(3,stop.int(Rf.QUANTITY))
        assertEquals(3L,stop.long(Rf.QUANTITY_64))
        assertEquals(2,stop.int(Rf.MANUAL_OR_AUTO))
        update("S",5)
        advanceTimeBy(600); runCurrent()
        assertEquals(1,edits().size)
        update("S",3)
        advanceTimeBy(500); runCurrent()
        assertEquals(2,edits().size)
        assertEquals("T",edits().last().str(Rf.BASKET_ID))
        assertEquals(5510.0,edits().last().double(Rf.PRICE))
        assertEquals(3,edits().last().int(Rf.QUANTITY))
        update("T",3); runCurrent()
        assertTrue(account.state.value.positions.single().protectionEditable)
        assertTrue(b.market.value.tradingReady)
        server.position(2,5500.0); update("S",2); update("T",2)
        advanceTimeBy(600); runCurrent()
        server.position(1,5500.0); runCurrent(); server.position(-1,5500.0)
        advanceTimeBy(600); runCurrent()
        assertEquals(2,edits().size)
        assertTrue(server.requests(Rt.REQUEST_CANCEL_ORDER).isEmpty())
    }

    @Test fun reductionOfShortIgnoresOrdinaryOrdersAndKeepsPartialStopFills() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(-5,5500.0)
            openOrders += limitEntry("S",RithmicEnums.BUY,5,5510.0,originalBasket="E",priceType=RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("independent",RithmicEnums.BUY,5,5470.0)
        }
        ready(server)
        server.notifyOrder("S","partial") { int32(Rf.TOTAL_FILL_SIZE,2) }
        runCurrent()
        server.position(-3,5500.0)
        advanceTimeBy(500); runCurrent()
        assertTrue(server.requests(Rt.REQUEST_MODIFY_ORDER).isEmpty())
        server.position(-2,5500.0)
        advanceTimeBy(500); runCurrent()
        val only = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("S",only.str(Rf.BASKET_ID))
        assertEquals(4,only.int(Rf.QUANTITY))
        assertEquals(5510.0,only.double(Rf.TRIGGER_PRICE))
    }


    /** Drives the actual adapter over its in-memory protocol before and after a seven-minute gap. */
    suspend fun capturePineReconnect(scope: TestScope, symbol: String, anchor: Long,
        capture: (String, BrokerPlugin, Long) -> Unit) = with(scope) {
        var missedTime = 0L
        val clock = { anchor + 20_000L + testScheduler.currentTime + missedTime }
        val server = FakeRithmicServer().apply {
            historyNow = clock
            replayOverride = { request ->
                val seconds = request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND
                val step = (request.int(Rf.BAR_PERIOD) ?: 1) * if (seconds) 1_000L else Timeframe.M1.millis
                val start = requireNotNull(request.int(Rf.START_INDEX)).toLong() * 1_000L
                val end = requireNotNull(request.int(Rf.FINISH_INDEX)).toLong() * 1_000L
                val lastClose = clock() / step * step
                List(180) { lastClose - (180 - it) * step }.filter { it + step in start..end }.map { time ->
                    // Provide the finer replay prefix needed to trust a forming bar after reconnect.
                    val close = if (!seconds && time in anchor until anchor + Timeframe.M5.millis) 550_150L else 550_025L
                    Candle(time, 550_000L, 550_200L, 549_900L, close, 5L)
                }
            }
        }
        val broker = RithmicBroker(credentials(), server, backgroundScope, clock, candleCacheStore = MemoryCandleStore(), chartCacheBars = 120)
        try {
            broker.connect()
            broker.watchAll(listOf(symbol to Timeframe.M1, symbol to Timeframe.M5))
            advanceTimeBy(2_100); runCurrent()
            capture("before", broker, clock())
            val oldTicker = server.plant(RithmicEnums.INFRA_TICKER)
            oldTicker.drop(); runCurrent()
            assertFalse(broker.market.value.connected, "The market socket must go offline")
            missedTime = 7 * Timeframe.M1.millis
            advanceTimeBy(5_100); runCurrent()
            assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
            val ticker = server.plant(RithmicEnums.INFRA_TICKER)
            assertNotSame(oldTicker, ticker)
            capture("recovered", broker, clock())

            fun publishTrade(price: Double) = ticker.push {
                int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
                double(Rf.TRADE_PRICE, price); int32(Rf.TRADE_SIZE, 1); int32(Rf.SSBOE, (clock() / 1_000L).toInt())
            }
            publishTrade(5500.50); runCurrent()
            capture("first tick", broker, clock())
            advanceTimeBy(1_000)
            publishTrade(5501.75); runCurrent()
            capture("second tick", broker, clock())
        } finally {
            broker.disconnect(); runCurrent()
        }
    }

    @Test fun cmeRevisionRegroupsExistingRithmicBarsDuringSilenceWithoutResubscribing() = runTest {
        val original = CmeTradingCalendars.snapshots.value
        val symbol = "MESZ6"
        val fourHours = Timeframe.ofMinutes(240)
        val hour = Timeframe.H1.millis
        val open = Instant.parse("2026-12-01T23:00:00Z").toEpochMilliseconds()
        val source = (0..3).map { Candle(open + it * hour, 550000, 550100, 549900, 550050, 10) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                val from = request.int(Rf.START_INDEX)!!.toLong() * 1_000L
                val until = request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000L
                source.filter { it.timeMs + hour in from..until }
            }
        }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { open + 5 * hour })
        try {
            broker.connect()
            broker.watchAll(listOf(symbol to fourHours, symbol to Timeframe.H1))
            runCurrent()
            assertEquals(40L, broker.history(symbol, fourHours).last().volume)
            val requests = server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size
            // Test a change from a 17:00 to an 18:00 CT opening on the same chart.
            val products = """["CME:ES","CME:MES","CME:NQ","CME:MNQ","CME:RTY","CME:M2K","CME:6A","CME:6B","CME:6C","CME:6E","CME:6J","CME:6N","CME:6S","CBOT:YM","CBOT:MYM","CBOT:ZC","CBOT:ZN","NYMEX:CL","NYMEX:QM","NYMEX:MCL","COMEX:GC","COMEX:MGC","COMEX:SI","COMEX:SIL"]"""
            val days = (0..150).mapNotNull { i ->
                if (i % 7 >= 5) return@mapNotNull null
                val midnight = Instant.parse("2026-08-31T00:00:00Z").toEpochMilliseconds() + i * 86_400_000L
                val label = Instant.fromEpochMilliseconds(midnight).toString().take(10).replace("-", "")
                "[$label,$midnight,${midnight + 22 * hour}]"
            }
            CmeTradingCalendars.install(CmeTradingCalendars.parse("b".repeat(64),
                """{"schema":1,"groups":[{"products":$products,"days":$days}]}"""))
            advanceTimeBy(1500)
            runCurrent()
            assertEquals(open + hour, broker.history(symbol, fourHours).last().timeMs)
            assertEquals(30L, broker.history(symbol, fourHours).last().volume)
            assertEquals(4, broker.history(symbol, Timeframe.H1).size)
            assertEquals(requests, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        } finally {
            CmeTradingCalendars.install(original)
            broker.disconnect()
        }
    }

    @Test fun electronicChartsShareHourlyQuotesAndRestartAtTheExchangeOpen() = runTest {
        val symbol = "MESZ6"
        val twoHours = Timeframe.ofMinutes(120)
        val fourHours = Timeframe.ofMinutes(240)
        val open = Instant.parse("2026-12-01T23:00:00Z").toEpochMilliseconds()
        val hour = Timeframe.H1.millis
        val clock = open + 5 * hour
        val tail = open - 4 * hour
        fun hourly(time: Long, openPrice: Long, high: Long, low: Long, close: Long) =
            Candle(time, openPrice, high, low, close, 10)
        val source = listOf(hourly(tail, 550000, 550100, 549900, 550050),
            hourly(tail + hour, 550050, 550200, 550000, 550100),
            hourly(tail + 2 * hour, 550100, 550150, 549850, 550050),
            hourly(tail + 3 * hour, 559000, 560000, 550000, 559000),
            hourly(open, 550500, 550600, 550400, 550550),
            hourly(open + hour, 550550, 550800, 550475, 550600),
            hourly(open + 2 * hour, 550600, 551000, 550500, 550700),
            hourly(open + 3 * hour, 550700, 550800, 550200, 550300))
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_PERIOD) == 60 && request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE) {
                    val from = request.int(Rf.START_INDEX)!!.toLong() * 1_000L
                    val until = request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000L
                    source.filter { it.timeMs + hour in from..until }
                } else emptyList()
            }
        }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { clock })
        broker.connect()
        broker.watchAll(listOf(symbol to fourHours, symbol to twoHours, symbol to Timeframe.H1))
        runCurrent()
        val expected = listOf(Candle(tail, 550000, 550200, 549850, 550050, 30),
            Candle(open, 550500, 551000, 550200, 550300, 40))
        assertEquals(expected, broker.history(symbol, fourHours))
        assertEquals(listOf(open, open + 2 * hour), broker.history(symbol, twoHours).takeLast(2).map { it.timeMs })
        assertEquals(listOf(1), server.requests(Rt.REQUEST_TIME_BAR_UPDATE).map { it.int(Rf.BAR_PERIOD) })
        assertEquals(expected, broker.historicalRange(symbol, fourHours, tail, open + hour).candles)

        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, "CME")
            int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "3600")
            int32(Rf.BAR_MARKER, ((open + 4 * hour) / 1_000L).toInt())
            double(Rf.OPEN_PRICE, 5507.0); double(Rf.HIGH_PRICE, 5511.0); double(Rf.LOW_PRICE, 5501.0)
            double(Rf.CLOSE_PRICE, 5503.25); int64(Rf.BAR_VOLUME, 15)
        }
        runCurrent()
        assertEquals(listOf(expected.first(), expected.last().copy(high = 551100, low = 550100, close = 550325, volume = 45)),
            broker.history(symbol, fourHours))
        assertEquals(2, broker.history(symbol, twoHours).count { it.timeMs >= open })
        broker.disconnect(); runCurrent()
    }

    @Test fun clearingOneSymbolResetsEveryOpenPeriodAndRangeWithoutClearingOtherCharts() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["MNQZ6"] = "CME" }
        val store = MemoryCandleStore()
        val broker = RithmicBroker(credentials(), server, backgroundScope, { FAKE_TIME }, candleCacheStore = store)
        broker.connect()
        broker.searchInstruments("MNQZ6")
        val five = "MESZ6" to Timeframe.M5
        val hour = "MESZ6" to Timeframe.H1
        val other = "MNQZ6" to Timeframe.M5
        val range = RangeSeries("MESZ6", 4)
        broker.watchAll(listOf(five, hour, other))
        broker.watchRangeCharts(setOf(range))
        runCurrent()
        assertTrue(broker.history(five.first, five.second).isNotEmpty())
        assertTrue(broker.history(hour.first, hour.second).isNotEmpty())
        val otherBefore = broker.history(other.first, other.second)
        assertTrue(otherBefore.isNotEmpty())
        assertTrue(broker.rangeCharts.value.getValue(range).candles.isNotEmpty())
        store.values.keys.removeAll { "-4d45535a36-" in it }
        server.silentTimeReplay = { it.str(Rf.SYMBOL) == "MESZ6" }
        server.silentRangeReplay = { true }
        broker.clearChartHistory(setOf("MESZ6"))
        runCurrent()
        assertTrue(broker.history(five.first, five.second).isEmpty())
        assertTrue(broker.history(hour.first, hour.second).isEmpty())
        assertEquals(otherBefore, broker.history(other.first, other.second))
        assertTrue(broker.rangeCharts.value[range]?.candles.orEmpty().isEmpty())
        server.silentTimeReplay = null
        server.silentRangeReplay = null
        broker.clearChartHistory(setOf("MESZ6"))
        runCurrent()
        // Canceled local readers cannot release server slots before the old replies terminate.
        assertTrue(broker.history(five.first, five.second).isEmpty())
        server.finishHeldReplays(); runCurrent()
        assertTrue(broker.history(five.first, five.second).isNotEmpty())
        assertTrue(broker.history(hour.first, hour.second).isNotEmpty())
        assertTrue(broker.rangeCharts.value.getValue(range).candles.isNotEmpty())
        broker.disconnect(); runCurrent()
    }
    private fun TestScope.broker(server: FakeRithmicServer, environment: RithmicEnvironment = RithmicEnvironment.TEST) =
        RithmicBroker(credentials(environment), server, backgroundScope, { FAKE_TIME })

    private suspend fun TestScope.ready(server: FakeRithmicServer = FakeRithmicServer(), symbol: String = "MESZ6"): RithmicBroker {
        val broker = broker(server)
        val progress = mutableListOf<String>()
        broker.connect { progress += it }
        assertTrue(progress.isNotEmpty())
        broker.watch(symbol, Timeframe.M5)
        runCurrent()
        assertTrue(broker.market.value.quotes.containsKey("MESZ6"), broker.market.value.statusMessage)
        return broker
    }

    private suspend fun TestScope.verifiedCharts(server: FakeRithmicServer, series: List<Pair<String, Timeframe>>): RithmicBroker {
        val origin = testScheduler.currentTime
        val clock = { FAKE_TIME + testScheduler.currentTime - origin }
        server.historyNow = clock
        server.bars = 120
        val broker = RithmicBroker(credentials(), server, backgroundScope, clock)
        broker.connect()
        for (symbol in series.map { it.first }.distinct()) broker.searchInstruments(symbol)
        broker.watchAll(series)
        runCurrent()
        advanceTimeBy(62_000); runCurrent()
        return broker
    }

    @Test fun quoteChangeUsesTradeSnapshotsAndPreservesReferenceAcrossBidAskUpdates() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val ticker = server.plant(RithmicEnums.INFRA_TICKER)
        fun trade(price: Double?, change: Double?, clear: Int = 0, snapshot: Boolean = false) = ticker.push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6")
            int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt()); int32(Rf.CLEAR_BITS, clear)
            bool(Rf.IS_SNAPSHOT, snapshot)
            price?.let { double(Rf.TRADE_PRICE, it) }
            change?.let { double(Rf.NET_CHANGE, it) }
        }
        trade(5500.0, 25.0, snapshot = true); runCurrent()
        assertEquals(550000L, broker.market.value.quotes["MESZ6"]?.lastTrade)
        assertEquals(547500L, broker.market.value.quotes["MESZ6"]?.settlement)
        trade(5501.0, 26.0); runCurrent()
        assertEquals(550100L, broker.market.value.quotes["MESZ6"]?.lastTrade)
        assertEquals(547500L, broker.market.value.quotes["MESZ6"]?.settlement)
        ticker.push {
            int32(Rf.TEMPLATE_ID, Rt.BEST_BID_OFFER); string(Rf.SYMBOL, "MESZ6")
            uint32(Rf.PRESENCE_BITS, 3); double(Rf.BID_PRICE, 5501.0); double(Rf.ASK_PRICE, 5501.25)
            int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
        }
        runCurrent()
        assertEquals(547500L, broker.market.value.quotes["MESZ6"]?.settlement)
        trade(null, null, clear = RithmicEnums.PRESENCE_NET_CHANGE); runCurrent()
        assertNull(broker.market.value.quotes["MESZ6"]?.settlement)
        trade(5490.0, -10.0); runCurrent()
        assertEquals(550000L, broker.market.value.quotes["MESZ6"]?.settlement)
        trade(null, null, clear = RithmicEnums.PRESENCE_LAST_TRADE); runCurrent()
        assertNull(broker.market.value.quotes["MESZ6"]?.lastTrade)
        assertNull(broker.market.value.quotes["MESZ6"]?.settlement)
        broker.disconnect(); runCurrent()
    }

    @Test fun dailyWeekRequestsFullElectronicSessionsAndOnlyEmitsReportedDates() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        try {
            val monday = Instant.parse("2025-09-01T00:00:00Z").toEpochMilliseconds()
            val reported = listOf(1, 2, 4).map { monday + it * 86_400_000L }
            server.replayOverride = { message ->
                if (message.int(Rf.BAR_TYPE) == RithmicEnums.BAR_DAILY) error("unexpected daily replay")
                reported.reversed().map { Candle(it - 2 * Timeframe.H1.millis, 550000, 550050, 549950, 550025) }
            }
            val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
            val result = broker.historicalRange("MESZ6", Timeframe.D1, monday, monday + 7 * 86_400_000L)
            val sent = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(before).single()
            assertEquals(RithmicEnums.BAR_MINUTE, sent.int(Rf.BAR_TYPE))
            assertEquals(60, sent.int(Rf.BAR_PERIOD))
            assertEquals((monday - 2 * Timeframe.H1.millis) / 1000, sent.int(Rf.START_INDEX)?.toLong())
            assertEquals(reported, result.candles.map { it.timeMs })
        } finally { broker.disconnect() }
    }

    @Test fun fiveMinuteElectronicWeekSurvivesPageOverlapAndBothDstChanges() = runTest {
        val server = FakeRithmicServer().apply { frontMonthAlias = true }
        val broker = ready(server, "@MES")
        try {
            val step = Timeframe.M5.millis
            server.replayOverride = { msg ->
                val from = requireNotNull(msg.int(Rf.START_INDEX)) * 1000L
                val until = requireNotNull(msg.int(Rf.FINISH_INDEX)) * 1000L
                (from until until step step).filter { cmeElectronicSessionAt(it) != null }
                    .map { Candle(it, 550000, 550050, 549950, 550025) }
            }
            for ((opening, next) in listOf(
                "2025-03-02T23:00:00Z" to "2025-03-09T22:00:00Z",
                "2025-07-06T22:00:00Z" to "2025-07-13T22:00:00Z",
                "2024-10-27T22:00:00Z" to "2024-11-03T23:00:00Z"
            )) {
                val start = Instant.parse(opening).toEpochMilliseconds()
                val end = Instant.parse(next).toEpochMilliseconds()
                val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
                val rows = broker.historicalRange("@MES", Timeframe.M5, start, end).candles
                val pages = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(before)
                assertEquals(3, pages.size)
                assertTrue(pages.all { it.str(Rf.SYMBOL) == "MES" })
                assertEquals(5 * 23 * 12, rows.size)
                assertEquals((start until end step step).filter { cmeElectronicSessionAt(it) != null }, rows.map { it.timeMs })
            }
        } finally { broker.disconnect() }
    }

    @Test fun replayHistoryRequestsTheEntireRangeInBoundedWindows() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        server.bars = 2_000; server.filterHistoryRange = true
        val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        val end = FAKE_TIME / Timeframe.M1.millis * Timeframe.M1.millis
        val start = end - 1_801 * Timeframe.M1.millis
        val result = broker.historicalRange("MESZ6", Timeframe.M1, start, end)
        val requests = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(before)
        assertEquals(3, requests.size)
        assertEquals((start / 1_000).toInt(), requests.first().int(Rf.START_INDEX))
        assertEquals((FAKE_TIME / 1_000).toInt(), requests.last().int(Rf.FINISH_INDEX))
        assertTrue(requests.zipWithNext().all { (a, b) -> a.int(Rf.FINISH_INDEX)!! >= b.int(Rf.START_INDEX)!! })
        assertEquals(1_801, result.candles.size)
        assertTrue(result.candles.all { it.timeMs in start until end })
    }

    @Test fun regionalGatewayIsUsedForDiscoveryAndAllFourPlantLogins() = runTest {
        val server = FakeRithmicServer(gateway = "wss://rprotocol-hk.rithmic.com:443")
        val credentials = RithmicCredentials(RithmicEnvironment.PAPER, RithmicGateway.HONG_KONG.url,
            "Rithmic Paper Trading", "test-user", "test-password")
        val broker = RithmicBroker(credentials, server, backgroundScope, { FAKE_TIME })
        try {
            broker.connect()
            assertEquals(listOf(0, RithmicEnums.INFRA_ORDER, RithmicEnums.INFRA_PNL,
                RithmicEnums.INFRA_TICKER, RithmicEnums.INFRA_HISTORY), server.sockets.map { it.infra })
            assertEquals(listOf("ACC1"), broker.accounts.map { it.id })
        } finally {
            broker.disconnect()
        }
    }

    @Test fun connectLogsEveryPlantInAndLoadsAccountsRoutesSpecsQuotesAndBars() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        // Probe for system names first, then order, PnL, ticker and history plants.
        assertEquals(listOf(0, RithmicEnums.INFRA_ORDER, RithmicEnums.INFRA_PNL, RithmicEnums.INFRA_TICKER, RithmicEnums.INFRA_HISTORY), server.sockets.map { it.infra })
        assertTrue(server.sockets[0].closedByClient)
        val login = server.requests(Rt.REQUEST_LOGIN).first()
        assertEquals("tester@example.com", login.str(Rf.USER))
        assertEquals("test-password", login.str(Rf.PASSWORD))
        assertEquals("Rithmic Test", login.str(Rf.SYSTEM_NAME))
        assertEquals(RithmicCredentials.DEFAULT_APP_NAME, login.str(Rf.APP_NAME))
        assertEquals("5.55", login.str(Rf.TEMPLATE_VERSION))
        assertEquals(listOf(AccountInfo("ACC1", "Account ACC1", "USD")), broker.accounts)
        assertEquals(BrokerEnvironment.RITHMIC_TEST, broker.descriptor.environment)
        assertTrue(broker.descriptor.simulated)
        // Account-scoped requests carry the FCM/IB ids from the login info.
        server.requests(Rt.REQUEST_SUBSCRIBE_ORDER_UPDATES).single().let { assertEquals("FCM1", it.str(Rf.FCM_ID)); assertEquals("IB1", it.str(Rf.IB_ID)); assertEquals("ACC1", it.str(Rf.ACCOUNT_ID)) }
        val spec = broker.instruments.single { it.symbol == "MESZ6" }
        assertEquals(25, spec.tickSize)
        assertEquals(1_250_000, spec.tickValueMicrosPerLot)
        assertEquals(Quote(550000, 550025, FAKE_TIME + 250), broker.market.value.quotes["MESZ6"])
        server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).single().let { assertEquals("CME", it.str(Rf.EXCHANGE)); assertEquals(3, it.long(Rf.UPDATE_BITS)); assertEquals(RithmicEnums.REQUEST_SUBSCRIBE, it.int(Rf.REQUEST)) }
        server.requests(Rt.REQUEST_TIME_BAR_UPDATE).single().let { assertEquals(RithmicEnums.BAR_MINUTE, it.int(Rf.BAR_TYPE)); assertEquals(1, it.int(Rf.BAR_PERIOD)) }
        val replay = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first()
        assertEquals(RithmicEnums.TIME_ORDER_FORWARDS, replay.int(Rf.TIME_ORDER))
        assertEquals(((FAKE_TIME + Timeframe.M5.millis) / 1_000).toInt(), replay.int(Rf.FINISH_INDEX))
        val bars = broker.history("MESZ6", Timeframe.M5)
        assertEquals(3, bars.size)
        val lastClose = FAKE_TIME / 1_000 / 300 * 300 * 1_000
        assertEquals(lastClose - 300_000, bars.last().timeMs)
        assertEquals(Candle(lastClose - 300_000, 549900, 550100, 549850, 550000, 100), bars.last())
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        val account = broker.openSession("ACC1").state.value
        assertEquals(25_000_000_000, account.balanceMicros)
        assertTrue(account.balanceKnown)
        assertEquals(12_500_000, account.dailyPnl?.totalMicros)
        // Day P&L comes without the trading day it belongs to, so the P&L lock is not offered here.
        assertNull(account.dailyPnl?.tradingDay)
        assertFalse(broker.capabilities.tradingDayPnl)
        assertEquals("H1", account.executions.single().id)
        assertEquals(Side.BUY, account.executions.single().side)
    }

    @Test fun marketOrderGoesOutOnTheExchangeRouteAndFillsBecomeExecutionsAndSounds() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val fills = mutableListOf<TradeFill>()
        backgroundScope.launch { broker.tradeFills.collect { fills += it } }
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        val preview = session.preview(request)
        assertTrue(preview.valid, preview.errors.joinToString())
        assertEquals(550025, preview.entryPrice)
        assertFalse(preview.marginKnown)
        val result = session.placeOrder("req-1", request)
        assertTrue(result.accepted, result.message)
        assertEquals("B1", result.entityId)
        val sent = server.requests(Rt.REQUEST_NEW_ORDER).single()
        assertEquals("MESZ6", sent.str(Rf.SYMBOL)); assertEquals("CME", sent.str(Rf.EXCHANGE)); assertEquals("simulator", sent.str(Rf.TRADE_ROUTE))
        assertEquals(1, sent.int(Rf.QUANTITY)); assertEquals(1L, sent.long(Rf.QUANTITY_64)); assertEquals(RithmicEnums.PRICE_MARKET, sent.int(Rf.PRICE_TYPE)); assertEquals(RithmicEnums.BUY, sent.int(Rf.TRANSACTION_TYPE))
        assertEquals(RithmicEnums.DURATION_DAY, sent.int(Rf.DURATION)); assertEquals(RithmicEnums.PLACEMENT_MANUAL, sent.int(Rf.MANUAL_OR_AUTO)); assertEquals("UT-req-1", sent.str(Rf.USER_TAG))
        assertEquals("ACC1", sent.str(Rf.ACCOUNT_ID)); assertEquals("FCM1", sent.str(Rf.FCM_ID))
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        server.fill("B1", "F1", RithmicEnums.BUY, 1, 5500.25)
        server.position(1, 5500.25, "0")
        runCurrent()
        val account = session.state.value
        assertEquals(listOf("H1", "F1"), account.executions.map { it.id })
        assertEquals(550025, account.executions.last().price)
        assertTrue(account.orders.isEmpty())
        val position = account.positions.single()
        assertEquals("ACC1:MESZ6", position.id); assertEquals(Side.BUY, position.side); assertEquals(100, position.lotsHundredths); assertEquals(550025, position.entryPrice)
        val notification = fills.single()
        assertEquals(TradeFill("ACC1", "B1", "F1", OrderRole.ENTRY),
            notification.copy(symbol = null, side = null, kind = null, opensPosition = false, partial = null))
        assertEquals("MESZ6", notification.symbol)
        assertEquals(Side.BUY, notification.side)
        // Same request id with the same command is idempotent; a different command is refused.
        assertEquals(result, session.placeOrder("req-1", request))
        assertFalse(session.placeOrder("req-1", request.copy(side = Side.SELL)).accepted)
        assertEquals(1, server.requests(Rt.REQUEST_NEW_ORDER).size)
    }

    @Test fun marketableLimitsKeepTheUserPriceAndWireType() = runTest {
        for ((side, opposite) in listOf(Side.BUY to 550_025L, Side.SELL to 550_000L)) {
            val server = FakeRithmicServer()
            val session = ready(server).openSession("ACC1")
            val limit = opposite + if (side == Side.BUY) 50 else -50
            val request = OrderRequest("MESZ6", side, OrderKind.LIMIT, 100, limit)
            val atQuote = session.preview(request.copy(entryPrice = opposite))
            assertTrue(atQuote.valid, atQuote.errors.toString())
            assertContains(atQuote.warnings, MARKETABLE_LIMIT_WARNING)
            assertFalse(session.placeOrder("wrong-stop", request.copy(kind = OrderKind.STOP, entryPrice = opposite)).accepted)
            assertFalse(session.placeOrder("off-grid", request.copy(entryPrice = limit + 1)).accepted)

            val preview = session.preview(request)
            assertTrue(preview.valid, preview.errors.toString())
            assertEquals(limit, preview.entryPrice)
            assertContains(preview.warnings, MARKETABLE_LIMIT_WARNING)
            val placed = session.placeOrder("crossing-limit", request)
            assertTrue(placed.accepted, placed.message)
            val sent = server.requests(Rt.REQUEST_NEW_ORDER).single()
            assertEquals(RithmicEnums.PRICE_LIMIT, sent.int(Rf.PRICE_TYPE))
            assertEquals(if (side == Side.BUY) RithmicEnums.BUY else RithmicEnums.SELL, sent.int(Rf.TRANSACTION_TYPE))
            assertEquals(limit / 100.0, sent.double(Rf.PRICE))
            assertNull(sent.double(Rf.TRIGGER_PRICE))
        }
    }

    @Test fun limitOrderWithProtectionBecomesAStaticBracketInTicks() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.LIMIT, 200, entryPrice = 549900, stopLoss = 549500, takeProfit = 550500)
        val preview = session.preview(request)
        assertTrue(preview.valid, preview.errors.joinToString())
        // Two contracts: 16 ticks × 1.25 USD × 2 and 24 ticks × 1.25 USD × 2, gross.
        assertEquals(-40_000_000, preview.stopLossPnlMicros)
        assertEquals(60_000_000, preview.takeProfitPnlMicros)
        val result = session.placeOrder("req-2", request)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_BRACKET_ORDER).single()
        assertEquals(RithmicEnums.BRACKET_TARGET_AND_STOP_STATIC, sent.int(Rf.BRACKET_TYPE))
        assertEquals(16, sent.int(Rf.STOP_TICKS)); assertEquals(2, sent.int(Rf.STOP_QUANTITY)); assertEquals(2L, sent.long(Rf.STOP_QUANTITY_64))
        assertEquals(24, sent.int(Rf.TARGET_TICKS)); assertEquals(2, sent.int(Rf.TARGET_QUANTITY)); assertEquals(2L, sent.long(Rf.TARGET_QUANTITY_64))
        assertEquals(2L, sent.long(Rf.QUANTITY_64))
        assertEquals(5499.0, sent.double(Rf.PRICE)); assertEquals(RithmicEnums.PRICE_LIMIT, sent.int(Rf.PRICE_TYPE)); assertEquals(RithmicEnums.USER_TYPE_TRADER, sent.int(Rf.USER_TYPE))
        assertTrue(server.requests(Rt.REQUEST_NEW_ORDER).isEmpty())
        runCurrent()
        val pending = session.state.value.orders.single()
        assertEquals("B1", pending.id); assertEquals(OrderRole.ENTRY, pending.role); assertEquals(OrderKind.LIMIT, pending.request.kind); assertEquals(549900, pending.request.entryPrice)
        // Stop entries use the trigger price field; a stop with protection on the sell side measures ticks the other way.
        val stop = OrderRequest("MESZ6", Side.SELL, OrderKind.STOP, 100, entryPrice = 549000, stopLoss = 549500)
        assertTrue(session.preview(stop).valid, session.preview(stop).errors.joinToString())
        server.orderReply = FakeRithmicServer.OrderReply.ACCEPT
        assertTrue(session.placeOrder("req-3", stop).accepted)
        val bracket = server.requests(Rt.REQUEST_BRACKET_ORDER).last()
        assertEquals(RithmicEnums.PRICE_STOP_MARKET, bracket.int(Rf.PRICE_TYPE)); assertEquals(5490.0, bracket.double(Rf.TRIGGER_PRICE)); assertNull(bracket.double(Rf.PRICE))
        assertEquals(RithmicEnums.BRACKET_STOP_ONLY_STATIC, bracket.int(Rf.BRACKET_TYPE)); assertEquals(20, bracket.int(Rf.STOP_TICKS)); assertNull(bracket.int(Rf.TARGET_TICKS))
    }

    @Test fun serverRejectionIsReportedAsRejectionAndKeepsTradingOpen() = runTest {
        val server = FakeRithmicServer().apply { orderReply = FakeRithmicServer.OrderReply.REJECT }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val result = session.placeOrder("req-4", OrderRequest("MESZ6", Side.SELL, OrderKind.MARKET, 100))
        assertFalse(result.accepted)
        assertEquals(CommandOutcome.REJECTED, result.outcome)
        assertTrue(result.message.contains("quantity exceeds limit"), result.message)
        assertTrue(broker.market.value.tradingReady)
        assertTrue(session.state.value.events.any { it.message.contains("quantity exceeds limit") })
    }

    @Test fun silentServerLeavesTheCommandUnknownAndPausesWritesUntilTheOrderAppears() = runTest {
        val server = FakeRithmicServer().apply { orderReply = FakeRithmicServer.OrderReply.SILENT }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val result = session.placeOrder("req-5", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertEquals(CommandOutcome.UNKNOWN, result.outcome)
        assertFalse(broker.market.value.tradingReady)
        assertTrue(broker.market.value.statusMessage.contains("核对"))
        server.orderReply = FakeRithmicServer.OrderReply.ACCEPT
        val blocked = session.placeOrder("req-6", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertFalse(blocked.accepted)
        assertEquals(1, server.requests(Rt.REQUEST_NEW_ORDER).size)
        // The late order notification carries the client tag; that settles the unknown command without any resend.
        server.notifyOrder("B77", "open") { string(Rf.USER_TAG, "UT-req-5"); string(Rf.ACCOUNT_ID, "ACC1"); string(Rf.SYMBOL, "MESZ6"); string(Rf.EXCHANGE, "CME"); int32(Rf.TRANSACTION_TYPE, RithmicEnums.BUY); int32(Rf.QUANTITY, 1); int32(Rf.PRICE_TYPE, RithmicEnums.PRICE_MARKET) }
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        assertEquals(1, server.requests(Rt.REQUEST_NEW_ORDER).size)
        assertTrue(session.placeOrder("req-7", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).accepted)
    }

    @Test fun exitPositionResolvesWhenTheServerReportsFlat() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(2, 5500.0, "-25") }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val position = session.state.value.positions.single()
        assertEquals(200, position.lotsHundredths); assertEquals(Side.BUY, position.side); assertEquals(550000, position.entryPrice)
        assertEquals(25_000_000_000, session.state.value.balanceMicros)
        val result = session.closePosition("req-8", position.id)
        assertTrue(result.accepted, result.message)
        val exit = server.requests(Rt.REQUEST_EXIT_POSITION).single()
        assertEquals("MESZ6", exit.str(Rf.SYMBOL)); assertEquals("CME", exit.str(Rf.EXCHANGE)); assertEquals(RithmicEnums.PLACEMENT_MANUAL, exit.int(Rf.MANUAL_OR_AUTO))
        runCurrent()
        assertFalse(broker.market.value.tradingReady)
        server.position(0, 0.0)
        runCurrent()
        assertTrue(session.state.value.positions.isEmpty())
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
    }

    /** The live server left a resting bracket entry on a status outside the old list, which locked its price and protection. */
    @Test fun onlyACommandInFlightLocksAPendingEntry() = runTest {
        val server = FakeRithmicServer().apply { openOrders += limitEntry("E1", RithmicEnums.BUY, 1, 5490.0) }
        val session = ready(server).openSession("ACC1")
        assertTrue(session.state.value.orders.single().editable)
        for (status in listOf("order sent to exch", "open pending", "Open", "trigger pending")) {
            server.notifyOrder("E1", status)
            runCurrent()
            assertTrue(session.state.value.orders.single().editable, status)
        }
        server.notifyOrder("E1", "modify pending")
        runCurrent()
        val locked = session.state.value.orders.single()
        assertFalse(locked.editable)
        assertTrue("modify pending" in locked.note.orEmpty(), locked.note)
    }

    @Test fun unfilledEntrySizeAndPriceChangeInOneCommand() = runTest {
        val server = FakeRithmicServer().apply { openOrders += limitEntry("E1", RithmicEnums.BUY, 1, 5490.0) }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val order = session.state.value.orders.single()
        assertTrue(order.editableEntrySize)
        assertFalse(session.previewOrderChange("E1", 549100, 150).valid)
        assertFalse(session.changeOrder("old", "E1", order.version + 1, 549100, 300).accepted)
        assertTrue(server.requests(Rt.REQUEST_MODIFY_ORDER).isEmpty())
        val result = session.changeOrder("change-size", "E1", order.version, 549100, 300)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals(3, sent.int(Rf.QUANTITY))
        assertEquals(5491.0, sent.double(Rf.PRICE))
        assertFalse(broker.orderCancellationConfirmed("ACC1", order.request.symbol, order.id))
    }

    @Test fun pendingEntryCanBeRepricedAndCancelled() = runTest {
        val server = FakeRithmicServer().apply { openOrders += limitEntry("E1", RithmicEnums.BUY, 1, 5490.0) }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val order = session.state.value.orders.single()
        assertEquals("E1", order.id); assertEquals(OrderRole.ENTRY, order.role); assertTrue(order.editable); assertEquals(549000, order.request.entryPrice)
        assertNull(order.request.stopLoss)
        assertTrue(session.previewOrderModification("E1", 549100).valid)
        val modify = session.modifyOrder("req-9", "E1", order.version, 549100)
        assertTrue(modify.accepted, modify.message)
        val sent = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("E1", sent.str(Rf.BASKET_ID)); assertEquals(5491.0, sent.double(Rf.PRICE)); assertEquals(1, sent.int(Rf.QUANTITY)); assertEquals(RithmicEnums.PRICE_LIMIT, sent.int(Rf.PRICE_TYPE))
        server.notifyOrder("E1", "modified") { double(Rf.PRICE, 5491.0) }
        runCurrent()
        assertEquals(549100, session.state.value.orders.single().request.entryPrice)
        assertTrue(broker.market.value.tradingReady)
        val stale = session.modifyOrder("req-10", "E1", order.version, 549200)
        assertFalse(stale.accepted)
        val current = session.state.value.orders.single()
        val cancel = session.cancelOrder("req-11", current.id)
        assertTrue(cancel.accepted, cancel.message)
        assertEquals("E1", server.requests(Rt.REQUEST_CANCEL_ORDER).single().str(Rf.BASKET_ID))
        server.notifyOrder("E1", "complete") { string(Rf.COMPLETION_REASON, "C") }
        runCurrent()
        assertTrue(session.state.value.orders.isEmpty())
        assertTrue(broker.market.value.tradingReady)
    }

    @Test fun aRestingEntryCanBeRepricedToACrossingLimit() = runTest {
        val server = FakeRithmicServer().apply { openOrders += limitEntry("E1", RithmicEnums.BUY, 1, 5490.0) }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val order = session.state.value.orders.single()
        val price = 550_075L
        val preview = session.previewOrderModification(order.id, price)
        assertTrue(preview.valid, preview.errors.toString())
        assertEquals(price, preview.entryPrice)
        assertContains(preview.warnings, MARKETABLE_LIMIT_WARNING)
        val result = session.modifyOrder("crossing-modify", order.id, order.version, price)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals(order.id, sent.str(Rf.BASKET_ID))
        assertEquals(RithmicEnums.PRICE_LIMIT, sent.int(Rf.PRICE_TYPE))
        assertEquals(5500.75, sent.double(Rf.PRICE))

        server.fill(order.id, "F1", RithmicEnums.BUY, 1, 5500.25, priceType = RithmicEnums.PRICE_LIMIT)
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        assertTrue(session.state.value.orders.isEmpty())
    }

    /** PnL updates arrive all the time on the real server; one must not invalidate a protection edit the user has open. */
    @Test fun aPnlUpdateKeepsThePositionVersionSoProtectionStaysEditable() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += limitEntry("S1", RithmicEnums.SELL, 1, 5490.0, originalBasket = "E1", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T1", RithmicEnums.SELL, 1, 5510.0, originalBasket = "E1")
        }
        val session = ready(server).openSession("ACC1")
        val before = session.state.value.positions.single()
        server.position(1, 5500.0, pnl = "25")
        runCurrent()
        val after = session.state.value.positions.single()
        assertEquals(before.version, after.version)
        assertEquals(before.openedAtMs, after.openedAtMs)
        val result = session.modifyProtection("req-50", before.id, before.version, 549000, 551500)
        assertTrue(result.accepted, result.message)
        assertEquals("T1", server.requests(Rt.REQUEST_MODIFY_ORDER).single().str(Rf.BASKET_ID))
    }

    @Test fun bracketChildrenOfANetPositionAreItsProtectionAndModifyThatChild() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += limitEntry("S1", RithmicEnums.SELL, 1, 5490.0, originalBasket = "E1", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T1", RithmicEnums.SELL, 1, 5510.0, originalBasket = "E1")
        }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val position = session.state.value.positions.single()
        assertEquals(549000, position.stopLoss); assertEquals(551000, position.takeProfit)
        assertEquals("S1", position.stopLossOrderId); assertEquals("T1", position.takeProfitOrderId); assertTrue(position.protectionEditable)
        val roles = session.state.value.orders.associate { it.id to it.role }
        assertEquals(mapOf("S1" to OrderRole.STOP_LOSS, "T1" to OrderRole.TAKE_PROFIT), roles)
        assertTrue(session.state.value.orders.all { it.positionId == position.id })
        assertFalse(session.modifyProtection("req-12", position.id, position.version, 548500, 551500).accepted)
        val result = session.modifyProtection("req-13", position.id, position.version, 548500, 551000)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("S1", sent.str(Rf.BASKET_ID)); assertEquals(5485.0, sent.double(Rf.TRIGGER_PRICE)); assertEquals(RithmicEnums.PRICE_STOP_MARKET, sent.int(Rf.PRICE_TYPE)); assertNull(sent.double(Rf.PRICE))
        server.notifyOrder("S1", "modified") { double(Rf.TRIGGER_PRICE, 5485.0) }
        runCurrent()
        assertEquals(548500, session.state.value.positions.single().stopLoss)
        assertTrue(broker.market.value.tradingReady)
        // A second stop child makes the relation ambiguous: the position becomes read-only instead of guessing.
        server.plant(RithmicEnums.INFRA_ORDER).push { int32(Rf.TEMPLATE_ID, Rt.EXCHANGE_ORDER_NOTIFICATION); string(Rf.ACCOUNT_ID, "ACC1"); limitEntry("S2", RithmicEnums.SELL, 1, 5480.0, originalBasket = "E9", priceType = RithmicEnums.PRICE_STOP_MARKET)() }
        runCurrent()
        assertFalse(session.state.value.positions.single().protectionEditable)
        // Both stops are still this position's protection for display, but neither can be edited as the stop.
        val stops = session.state.value.orders.filter { it.role == OrderRole.STOP_LOSS }
        assertEquals(setOf("S1", "S2"), stops.map { it.id }.toSet())
        assertTrue(stops.all { it.positionId == position.id && !it.editable && it.note != null })
    }

    /** Two stops leave the position's protection locked; each leg still changes on its own, by its basket id, its price only. */
    @Test fun bracketLegsLockedByTheirPositionChangeOnTheirOwn() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += limitEntry("S1", RithmicEnums.SELL, 1, 5490.0, originalBasket = "E1", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("S2", RithmicEnums.SELL, 1, 5480.0, originalBasket = "E9", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T1", RithmicEnums.SELL, 1, 5510.0, originalBasket = "E1")
        }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        assertFalse(session.state.value.positions.single().protectionEditable)
        val orders = session.state.value.orders.associateBy { it.id }
        assertTrue(listOf("S1", "S2", "T1").all { orders.getValue(it).standaloneEditable }, "the lone target is locked with the position too")
        // The legs of one bracket name its entry's basket, and the server cancels the others when one fills: S1 and T1 are one
        // group, S2 the only leg left of its own.
        assertEquals(mapOf("S1" to "E1", "S2" to "E9", "T1" to "E1"), orders.mapValues { it.value.ocoGroup })
        assertFalse(broker.capabilities.modifyOrderQuantity)
        assertEquals(listOf(CROSSED_ORDER_PRICE), session.previewOrderChange("S2", 550000, 100).errors, "a sell stop at the bid would trigger at once")
        assertEquals(listOf(CROSSED_ORDER_PRICE), session.previewOrderChange("T1", 550000, 100).errors, "a take-profit edit still must rest")
        assertFalse(session.previewOrderChange("S2", 548500, 200).valid, "the size stays")
        assertTrue(session.previewOrderChange("S2", 548500, 100).valid)
        val result = session.changeOrder("req-70", "S2", orders.getValue("S2").version, 548500, 100)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_MODIFY_ORDER).single()
        assertEquals("S2", sent.str(Rf.BASKET_ID)); assertEquals(5485.0, sent.double(Rf.TRIGGER_PRICE))
        assertEquals(RithmicEnums.PRICE_STOP_MARKET, sent.int(Rf.PRICE_TYPE)); assertEquals(1, sent.int(Rf.QUANTITY))
    }

    private fun ProtoMessage.ints(field: Int) = values(field).map { (it as ProtoValue.Varint).value.toInt() }
    private fun ProtoMessage.doubles(field: Int) = values(field).map { Double.fromBits((it as ProtoValue.Fixed64).value) }
    private fun taggedStop(basket: String, tag: String = "${PROTECTION_TAG_PREFIX}first"): ProtoWriter.() -> Unit =
        { limitEntry(basket, RithmicEnums.SELL, 1, 5490.0, priceType = RithmicEnums.PRICE_STOP_MARKET)(); string(Rf.USER_TAG, tag) }

    @Test fun aStopAddedToABarePositionIsOnePlainTaggedStop() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0) }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        assertTrue(p.protectionEditable)
        val result = session.modifyProtection("req-80", p.id, p.version, 549000, null)
        assertTrue(result.accepted, result.message)
        assertTrue(server.requests(Rt.REQUEST_OCO_ORDER).isEmpty())
        val sent = server.requests(Rt.REQUEST_NEW_ORDER).single()
        assertEquals("${PROTECTION_TAG_PREFIX}req-80", sent.str(Rf.USER_TAG)); assertEquals(RithmicEnums.SELL, sent.int(Rf.TRANSACTION_TYPE))
        assertEquals(RithmicEnums.PRICE_STOP_MARKET, sent.int(Rf.PRICE_TYPE)); assertEquals(5490.0, sent.double(Rf.TRIGGER_PRICE)); assertNull(sent.double(Rf.PRICE))
        assertEquals(1, sent.int(Rf.QUANTITY)); assertEquals("simulator", sent.str(Rf.TRADE_ROUTE))
        runCurrent()
        val after = session.state.value.positions.single()
        assertEquals(549000, after.stopLoss); assertTrue(after.protectionEditable)
        assertEquals(OrderRole.STOP_LOSS, session.state.value.orders.single().role)
        assertEquals(after.id, session.state.value.orders.single().positionId)
    }

    @Test fun aStopAndTargetAddedTogetherAreOneOcoRequestWithAFieldSlotPerLeg() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0) }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        val result = session.modifyProtection("req-81", p.id, p.version, 549000, 551000)
        assertTrue(result.accepted, result.message)
        assertTrue(server.requests(Rt.REQUEST_NEW_ORDER).isEmpty())
        val oco = server.requests(Rt.REQUEST_OCO_ORDER).single()
        assertEquals(List(2) { "${PROTECTION_TAG_PREFIX}req-81" }, oco.strings(Rf.USER_TAG))
        assertEquals(listOf("MESZ6", "MESZ6"), oco.strings(Rf.SYMBOL)); assertEquals(listOf("CME", "CME"), oco.strings(Rf.EXCHANGE))
        assertEquals(listOf(1, 1), oco.ints(Rf.QUANTITY))
        assertEquals(listOf(0.0, 5510.0), oco.doubles(Rf.PRICE)); assertEquals(listOf(5490.0, 0.0), oco.doubles(Rf.TRIGGER_PRICE))
        assertEquals(listOf(RithmicEnums.PRICE_STOP_MARKET, RithmicEnums.PRICE_LIMIT), oco.ints(Rf.PRICE_TYPE))
        assertEquals(listOf(RithmicEnums.SELL, RithmicEnums.SELL), oco.ints(Rf.TRANSACTION_TYPE))
        assertEquals(listOf(RithmicEnums.DURATION_DAY, RithmicEnums.DURATION_DAY), oco.ints(Rf.DURATION))
        assertEquals(listOf("simulator", "simulator"), oco.strings(Rf.TRADE_ROUTE))
        assertEquals(listOf("ACC1"), oco.strings(Rf.ACCOUNT_ID))
        runCurrent()
        val after = session.state.value.positions.single()
        assertEquals(549000, after.stopLoss); assertEquals(551000, after.takeProfit); assertTrue(after.protectionEditable)
        assertEquals(setOf(OrderRole.STOP_LOSS, OrderRole.TAKE_PROFIT), session.state.value.orders.map { it.role }.toSet())
    }

    @Test fun addingTheSecondLineCancelsTheFirstThenSendsBothAsAnOcoPair() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0); openOrders += taggedStop("S1") }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        assertEquals(549000, p.stopLoss); assertEquals("S1", p.stopLossOrderId); assertTrue(p.protectionEditable)
        assertEquals(OrderRole.STOP_LOSS, session.state.value.orders.single().role)
        server.onCancel = { basket -> server.notifyOrder(basket, "cancelled") { string(Rf.COMPLETION_REASON, "Cancelled") } }
        val result = session.modifyProtection("req-82", p.id, p.version, p.stopLoss, 551000)
        assertTrue(result.accepted, result.message)
        assertEquals("S1", server.requests(Rt.REQUEST_CANCEL_ORDER).single().str(Rf.BASKET_ID))
        val oco = server.requests(Rt.REQUEST_OCO_ORDER).single()
        assertEquals(listOf(0.0, 5510.0), oco.doubles(Rf.PRICE)); assertEquals(listOf(5490.0, 0.0), oco.doubles(Rf.TRIGGER_PRICE))
        assertTrue(server.requests.indexOf(server.requests(Rt.REQUEST_CANCEL_ORDER).single()) < server.requests.indexOf(oco))
        runCurrent()
        val after = session.state.value.positions.single()
        assertEquals(549000, after.stopLoss); assertEquals(551000, after.takeProfit); assertTrue(after.protectionEditable)
        assertNotEquals("S1", after.stopLossOrderId)
    }

    @Test fun aFirstLineThatFilledWhileBeingCancelledIsNotReplaced() = runTest {
        val server = FakeRithmicServer().apply { positions += positionRow(1, 5500.0); openOrders += taggedStop("S1") }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        server.onCancel = { basket -> server.fill(basket, "F9", RithmicEnums.SELL, 1, 5490.0, priceType = RithmicEnums.PRICE_STOP_MARKET) }
        val result = session.modifyProtection("req-83", p.id, p.version, p.stopLoss, 551000)
        assertFalse(result.accepted)
        assertTrue("已成交" in result.message, result.message)
        assertTrue(server.requests(Rt.REQUEST_OCO_ORDER).isEmpty())
    }

    /** Two tagged legs from different requests were never placed as one OCO: neither moves with the position. */
    @Test fun aStopAndTargetOfDifferentFamiliesAreNotPairedProtection() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5500.0)
            openOrders += taggedStop("S1")
            openOrders += { limitEntry("T1", RithmicEnums.SELL, 1, 5510.0)(); string(Rf.USER_TAG, "${PROTECTION_TAG_PREFIX}second") }
        }
        val session = ready(server).openSession("ACC1")
        val p = session.state.value.positions.single()
        assertFalse(p.protectionEditable)
        assertTrue("互不关联" in p.protectionNote.orEmpty(), p.protectionNote)
        assertEquals(549000, p.stopLoss); assertEquals(551000, p.takeProfit)
        val orders = session.state.value.orders
        assertTrue(orders.all { !it.editable && it.standaloneEditable && "互不关联" in it.note.orEmpty() }, "$orders")
        assertFalse(session.modifyProtection("req-84", p.id, p.version, 548500, p.takeProfit).accepted)
    }

    /** The quote is 5500.00 / 5500.25 against a 5490 entry, and the target has been reached without filling. */
    @Test fun aStopMovesToBreakEvenAndPastItButNotThroughTheMarket() = runTest {
        val server = FakeRithmicServer().apply {
            positions += positionRow(1, 5490.0)
            openOrders += limitEntry("S1", RithmicEnums.SELL, 1, 5480.0, originalBasket = "E1", priceType = RithmicEnums.PRICE_STOP_MARKET)
            openOrders += limitEntry("T1", RithmicEnums.SELL, 1, 5500.0, originalBasket = "E1")
        }
        val session = ready(server).openSession("ACC1")
        val position = session.state.value.positions.single()
        assertFalse(session.modifyProtection("req-60", position.id, position.version, 550000, position.takeProfit).accepted, "A stop at the bid would trigger at once")
        assertTrue(server.requests(Rt.REQUEST_MODIFY_ORDER).isEmpty())
        val even = session.modifyProtection("req-61", position.id, position.version, 549000, position.takeProfit)
        assertTrue(even.accepted, even.message)
        assertEquals(5490.0, server.requests(Rt.REQUEST_MODIFY_ORDER).single().double(Rf.TRIGGER_PRICE))
        server.notifyOrder("S1", "modified") { double(Rf.TRIGGER_PRICE, 5490.0) }
        runCurrent()
        val moved = session.state.value.positions.single()
        assertEquals(549000, moved.stopLoss)
        val past = session.modifyProtection("req-62", moved.id, moved.version, 549500, moved.takeProfit)
        assertTrue(past.accepted, past.message)
    }

    @Test fun aMarketOrderTargetMustClearItsFillPrice() = runTest {
        val session = ready(FakeRithmicServer()).openSession("ACC1")
        fun target(side: Side, price: Long) = session.preview(OrderRequest("MESZ6", side, OrderKind.MARKET, 100, takeProfit = price))
        assertFalse(target(Side.BUY, 550025).valid, "A buy fills at the ask")
        assertTrue(target(Side.BUY, 550050).valid)
        assertFalse(target(Side.SELL, 550000).valid, "A sell fills at the bid")
        assertTrue(target(Side.SELL, 549975).valid)
    }

    @Test fun pendingEntryBracketLevelsShowAsProtectionAndMoveByTicks() = runTest {
        val server = FakeRithmicServer().apply {
            openOrders += limitEntry("E2", RithmicEnums.BUY, 1, 5490.0)
            bracketStops["E2"] = 20L to 1L
            bracketTargets["E2"] = 40L to 1L
        }
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        val order = session.state.value.orders.single()
        assertEquals(548500, order.request.stopLoss); assertEquals(550000, order.request.takeProfit); assertTrue(order.protectionEditable)
        assertNull(order.ocoGroup, "an entry is no leg")
        assertTrue(session.previewOrderProtection("E2", 548000, 550000).valid)
        assertFalse(session.modifyOrderProtection("req-14", "E2", order.version, 548000, 550500).accepted)
        val result = session.modifyOrderProtection("req-15", "E2", order.version, 548000, 550000)
        assertTrue(result.accepted, result.message)
        val sent = server.requests(Rt.REQUEST_UPDATE_STOP_LEVEL).single()
        assertEquals("E2", sent.str(Rf.BASKET_ID)); assertEquals(20, sent.int(Rf.LEVEL)); assertEquals(40, sent.int(Rf.STOP_TICKS))
        assertTrue(server.requests(Rt.REQUEST_UPDATE_TARGET_LEVEL).isEmpty())
        runCurrent()
        assertEquals(548000, session.state.value.orders.single().request.stopLoss)
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
        val target = session.modifyOrderProtection("req-16", "E2", session.state.value.orders.single().version, 548000, 550025)
        assertTrue(target.accepted, target.message)
        assertEquals(41, server.requests(Rt.REQUEST_UPDATE_TARGET_LEVEL).single().int(Rf.TARGET_TICKS))
    }

    /** The app's risk check moves a pending entry's stop and target with it on this broker, which is what the broker does. */
    @Test fun aRepricedEntryTakesItsBracketAlongByItsTicks() = runTest {
        val server = FakeRithmicServer().apply {
            openOrders += limitEntry("E2", RithmicEnums.BUY, 1, 5490.0)
            bracketStops["E2"] = 20L to 1L
            bracketTargets["E2"] = 40L to 1L
        }
        val broker = ready(server)
        assertTrue(broker.capabilities.bracketsFollowEntry)
        val session = broker.openSession("ACC1")
        val modify = session.modifyOrder("req-9", "E2", session.state.value.orders.single().version, 549100)
        assertTrue(modify.accepted, modify.message)
        assertEquals(5491.0, server.requests(Rt.REQUEST_MODIFY_ORDER).single().double(Rf.PRICE))
        server.notifyOrder("E2", "modified") { double(Rf.PRICE, 5491.0) }
        runCurrent()
        val moved = session.state.value.orders.single().request
        assertEquals(549100, moved.entryPrice)
        assertEquals(548600, moved.stopLoss, "still 20 ticks under it")
        assertEquals(550100, moved.takeProfit, "still 40 ticks over it")
    }

    /** Rithmic Test answers the front-month request with "no data"; the nearest unexpired contract found by product code stands in. */
    @Test fun continuousSymbolFallsBackToTheNearestExpiryWhenTheServerHasNoFrontMonth() = runTest {
        val server = FakeRithmicServer().apply { frontMonthNoData = true }
        val broker = broker(server)
        broker.connect()
        broker.searchInstruments("MES")
        runCurrent()
        val series = broker.instruments.single { it.isContinuous }
        assertEquals("MESZ6", series.tradeSymbol)
        assertEquals(null, series.tradeSymbolStatus)
        assertTrue(server.requests(Rt.REQUEST_SEARCH_SYMBOLS).any { it.str(Rf.PRODUCT_CODE) == "MES" && it.str(Rf.EXCHANGE) == "CME" })
    }

    /** A product search spans every exchange: the login's front month lives on the exchange it can route, whatever row comes first. */
    @Test fun continuousSymbolUsesTheExchangeTheLoginCanRouteNotTheFirstListing() = runTest {
        val server = FakeRithmicServer().apply { foreignListings = mapOf("MES2" to "XEX"); deniedExchanges = setOf("XEX"); frontMonthAlias = true }
        val broker = broker(server)
        broker.connect()
        broker.searchInstruments("@MES")
        runCurrent()
        val series = broker.instruments.single { it.isContinuous }
        assertEquals("MESZ6", series.tradeSymbol)
        assertEquals(null, series.tradeSymbolStatus)
        assertEquals(setOf("CME"), server.requests(Rt.REQUEST_FRONT_MONTH).map { it.str(Rf.EXCHANGE) }.toSet())
        assertTrue(server.requests(Rt.REQUEST_REFERENCE_DATA).none { it.str(Rf.EXCHANGE) == "XEX" || it.str(Rf.SYMBOL) == "MES" })
        assertFalse(broker.instruments.any { it.symbol == "MES" || it.symbol == "MES2" })
    }

    @Test fun continuousSymbolTriesTheNextExchangeWhenOneIsRefused() = runTest {
        val server = FakeRithmicServer().apply { foreignListings = mapOf("MES2" to "XEX"); deniedExchanges = setOf("XEX"); tradeRoutesListed = false }
        val broker = broker(server)
        broker.connect()
        broker.searchInstruments("@MES")
        runCurrent()
        assertEquals("MESZ6", broker.instruments.single { it.isContinuous }.tradeSymbol)
        assertEquals(listOf("XEX", "CME"), server.requests(Rt.REQUEST_FRONT_MONTH).map { it.str(Rf.EXCHANGE) })
        // A later refresh asks the exchange that answered, not the refused one.
        broker.searchInstruments("@MES")
        runCurrent()
        assertEquals(listOf("XEX", "CME", "CME"), server.requests(Rt.REQUEST_FRONT_MONTH).map { it.str(Rf.EXCHANGE) })
    }

    @Test fun refusedFrontMonthNamesEveryExchangeItTried() = runTest {
        val server = FakeRithmicServer().apply { foreignListings = mapOf("MES2" to "XEX"); deniedExchanges = setOf("XEX", "CME") }
        val broker = broker(server)
        broker.connect()
        broker.searchInstruments("@MES")
        runCurrent()
        val status = broker.market.value.statusMessage
        assertTrue("CME：permission denied" in status && "XEX：permission denied" in status, status)
    }

    /** The add-symbol list should show what the login can trade without a search; a refused product is left out quietly. */
    @Test fun connectFillsTheInstrumentListFromTheProductsOfRoutableExchanges() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["ESZ6"] = "CME"; productCodes = mapOf("CME" to listOf("MES", "ES", "XX"), "XEX" to listOf("YY")) }
        val broker = broker(server)
        broker.connect()
        runCurrent()
        val es = broker.instruments.single { it.symbol == "@ES" }
        assertEquals("ESZ6", es.tradeSymbol)
        assertEquals("ES future 连续合约", es.name)
        assertTrue(broker.instruments.any { it.symbol == "ESZ6" })
        assertFalse(broker.instruments.any { "XX" in it.symbol || "YY" in it.symbol })
        val request = server.requests(Rt.REQUEST_PRODUCT_CODES).single()
        assertEquals("CME", request.str(Rf.EXCHANGE))
        assertEquals(true, request.bool(Rf.GIVE_TOI_PRODUCTS_ONLY))
        assertTrue(broker.market.value.statusMessage.startsWith("已连接"), broker.market.value.statusMessage)
    }

    /** Product RMS rows name what the account may trade, and they carry no exchange. */
    @Test fun theAccountsProductRowsDriveTheInstrumentList() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["ESZ6"] = "CME"; productMaxOrder = mapOf("ES" to 3, "NO" to 3); productCodes = mapOf("CME" to listOf("ZZ")) }
        val broker = broker(server)
        broker.connect()
        runCurrent()
        assertEquals("ESZ6", broker.instruments.single { it.symbol == "@ES" }.tradeSymbol)
        assertTrue(server.requests(Rt.REQUEST_FRONT_MONTH).any { it.str(Rf.SYMBOL) == "ES" && it.str(Rf.EXCHANGE) == "CME" })
        assertFalse(broker.instruments.any { it.symbol == "@NO" })
        assertTrue(server.requests(Rt.REQUEST_PRODUCT_CODES).isEmpty())
    }

    @Test fun thePreviewShowsTheProductsCommissionForBothFills() = runTest {
        val server = FakeRithmicServer().apply { productMaxOrder = mapOf("MES" to 3); productCommission = mapOf("MES" to 0.75) }
        val session = ready(server).openSession("ACC1")
        val preview = session.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 200))
        assertTrue(preview.feesKnown)
        assertEquals(3_000_000, preview.feesMicros)
    }

    @Test fun theBalanceIsTheServersAccountBalanceNotTheOpeningCash() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        accountUpdate(server, balance = "24930.50", cash = "25000.00", closed = "-68.00", open = "0.00")
        runCurrent()
        val account = broker.openSession("ACC1").state.value
        assertEquals(24_930_500_000, account.balanceMicros)
        assertEquals(24_930_500_000, account.equityMicros)
    }

    /** The dev kit does not say which of these two the server sends; floating P&L is equity minus balance in both. */
    @Test fun openPnlCountsOnceWhicheverWayTheBalanceIsReported() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val session = broker.openSession("ACC1")
        for (reported in listOf("25100.00", "25000.00")) {
            accountUpdate(server, balance = reported, cash = "25000.00", closed = "0.00", open = "100.00")
            runCurrent()
            assertEquals(25_000_000_000, session.state.value.balanceMicros)
            assertEquals(25_100_000_000, session.state.value.equityMicros)
            assertEquals(100_000_000, session.state.value.floatingPnlMicros)
        }
    }

    /** On the real server the basket id comes on a part before the terminal one; this left the session paused. */
    @Test fun aBasketIdOnAnEarlierReplyPartConfirmsTheOrder() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val result = broker.openSession("ACC1").placeOrder("req-40", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertTrue(result.accepted, result.message)
        assertEquals("B1", result.entityId)
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
    }

    @Test fun anOrderNotificationConfirmsAReplyWithoutABasketId() = runTest {
        val server = FakeRithmicServer().apply { orderReply = FakeRithmicServer.OrderReply.ACCEPT_WITHOUT_BASKET }
        val broker = ready(server)
        val result = broker.openSession("ACC1").placeOrder("req-41", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertTrue(result.accepted, result.message)
        runCurrent()
        assertTrue(broker.market.value.tradingReady, broker.market.value.statusMessage)
    }

    /** The real trade this was found on: a short entry, then its bracket stop. */
    @Test fun aBracketStopFillPairsWithItsEntryInTheHistory() = runTest {
        val server = FakeRithmicServer().apply { fillHistoryListed = false; productMaxOrder = mapOf("MES" to 3); productCommission = mapOf("MES" to 0.75) }
        val session = ready(server).openSession("ACC1")
        server.fill("E1", "F1", RithmicEnums.SELL, 1, 5500.0)
        server.position(-1, 5500.0)
        runCurrent()
        assertTrue(session.state.value.trades.isEmpty())
        server.fill("E3", "F2", RithmicEnums.BUY, 1, 5510.0, originalBasket = "E1", origPriceType = RithmicEnums.PRICE_STOP_MARKET)
        server.position(0, 5500.0)
        runCurrent()
        val trade = session.state.value.trades.single()
        assertEquals(Side.SELL, trade.side)
        assertEquals(550000, trade.entryPrice)
        assertEquals(551000, trade.exitPrice)
        assertEquals("止损", trade.reason)
        assertEquals(-50_000_000, trade.grossPnlMicros)
        assertEquals(1_500_000, trade.feesMicros)
        assertEquals(-51_500_000, trade.netPnlMicros)
        assertEquals("ACC1:MESZ6", trade.positionId)
    }

    /** A triggered stop reports as a market order, so its sound comes from the original type. */
    @Test fun aTriggeredStopPlaysAsAStopLoss() = runTest {
        val server = FakeRithmicServer().apply { fillHistoryListed = false }
        val broker = ready(server)
        val fills = mutableListOf<TradeFill>()
        val collector = launch(UnconfinedTestDispatcher(testScheduler)) { broker.tradeFills.collect { fills += it } }
        server.fill("E3", "F2", RithmicEnums.BUY, 1, 5510.0, originalBasket = "E1", origPriceType = RithmicEnums.PRICE_STOP_MARKET)
        runCurrent()
        assertEquals(OrderRole.STOP_LOSS, fills.single().role)
        collector.cancel()
    }

    private fun accountUpdate(server: FakeRithmicServer, balance: String, cash: String, closed: String, open: String) = server.plant(RithmicEnums.INFRA_PNL).push {
        int32(Rf.TEMPLATE_ID, Rt.ACCOUNT_PNL_UPDATE); string(Rf.ACCOUNT_ID, "ACC1"); string(Rf.ACCOUNT_BALANCE, balance); string(Rf.CASH_ON_HAND, cash)
        string(Rf.CLOSED_POSITION_PNL, closed); string(Rf.OPEN_POSITION_PNL, open); int32(Rf.SSBOE, (FAKE_TIME / 1_000).toInt())
    }

    @Test fun aProductLimitTightensTheAccountWideLimit() = runTest {
        val server = FakeRithmicServer().apply { maxOrderQuantity = 10; productMaxOrder = mapOf("MES" to 3, "ES" to 1) }
        val session = ready(server).openSession("ACC1")
        assertEquals(300, session.orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).maximumLotsHundredths)
        assertFalse(session.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 400)).valid)
        assertTrue(session.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 300)).valid)
    }

    @Test fun fillHistoryCoversTheLastSevenDays() = runTest {
        val server = FakeRithmicServer()
        ready(server)
        assertEquals((FAKE_TIME / 1_000 - 7 * 86_400).toInt(), server.requests(Rt.REQUEST_SHOW_FILL_HISTORY).single().int(Rf.START_INDEX))
    }

    /** Without this the app stops on its manual search page after every login. */
    @Test fun connectLoadsAStarterInstrumentSoTheAppOpensOnItsWorkbench() = runTest {
        val broker = broker(FakeRithmicServer().apply { fillHistoryListed = false })
        broker.connect()
        assertEquals("MESZ6", broker.instruments.single { it.symbol == "@MES" }.tradeSymbol)
    }

    @Test fun connectStillSucceedsWhenTheStarterInstrumentIsUnavailable() = runTest {
        val broker = broker(FakeRithmicServer().apply { knownSymbols.clear(); fillHistoryListed = false })
        broker.connect()
        assertTrue(broker.market.value.connected)
        assertTrue(broker.instruments.isEmpty())
    }

    /** Pushes name the dated contract; a continuous chart must follow them. */
    @Test fun continuousChartFollowsTradesAndBarsOfItsDatedContract() = runTest {
        val server = FakeRithmicServer()
        val broker = verifiedCharts(server, listOf("@MES" to Timeframe.M5))
        val tradeTime = FAKE_TIME + testScheduler.currentTime + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 5502.0); int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (tradeTime / 1_000).toInt()) }
        runCurrent()
        val live = broker.history("@MES", Timeframe.M5).last()
        assertEquals(550200L, live.close)
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "MESZ6"); int32(Rf.BAR_MARKER, ((live.timeMs + 300_000) / 1_000).toInt())
            double(Rf.OPEN_PRICE, 5501.0); double(Rf.HIGH_PRICE, 5503.0); double(Rf.LOW_PRICE, 5500.0); double(Rf.CLOSE_PRICE, 5502.5); int64(Rf.BAR_VOLUME, 40)
        }
        runCurrent()
        assertEquals(live, broker.history("@MES", Timeframe.M5).last(), "an unverified server push cannot replace the joined bar")
    }

    @Test fun aContinuousContractRollInvalidatesTheOldLiveBarAndResubscribes() = runTest {
        val server = FakeRithmicServer()
        val broker = verifiedCharts(server, listOf("@MES" to Timeframe.M5))
        server.frontMonthSuffix = "H7"
        broker.refreshContinuous("@MES"); runCurrent()
        val requests = server.requests(Rt.REQUEST_TIME_BAR_UPDATE)
        assertTrue(requests.any { it.int(Rf.REQUEST) == RithmicEnums.REQUEST_UNSUBSCRIBE && it.str(Rf.SYMBOL) == "MESZ6" })
        assertTrue(requests.any { it.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE && it.str(Rf.SYMBOL) == "MESH7" })
        val current = barStart(FAKE_TIME + testScheduler.currentTime, Timeframe.M5)
        assertTrue(broker.history("@MES", Timeframe.M5).none { it.timeMs >= current })
        assertTrue(broker.market.value.statusMessage.contains("补齐"))
    }

    private class MemoryCandleStore : CandleCacheStore {
        val values = mutableMapOf<String, String>()
        override suspend fun read(key: String) = values[key]
        override suspend fun write(key: String, value: String) { values[key] = value }
    }

    @Test fun onDemandChartsSkipUnopenedPeriodsAndRefetchWhenReopened() = runTest {
        val series = "MESZ6" to Timeframe.M5
        val start = barStart(FAKE_TIME, series.second) - series.second.millis
        var candle = Candle(start, 549900, 550100, 549850, 550000, 100)
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_PERIOD) == 5 && request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE) listOf(candle)
                else emptyList()
            }
        }
        val broker = broker(server)
        val range = RangeSeries("MESZ6", 4)
        broker.connect()
        broker.preloadHistory(listOf(series))
        broker.watchRegularHistory(emptyList(), listOf(series))
        runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).isEmpty())
        assertTrue(broker.history(series.first, series.second).isEmpty())

        broker.watchAll(listOf(series))
        broker.watchRangeCharts(setOf(range))
        runCurrent()
        assertEquals(candle, broker.history(series.first, series.second).last())
        assertTrue(broker.rangeCharts.value.getValue(range).candles.isNotEmpty())
        val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        val rangeBefore = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size
        broker.watchAll(emptyList())
        broker.watchRangeCharts(emptySet())
        runCurrent()

        candle = candle.copy(open = 549950, high = 550150, volume = 180)
        broker.watchAll(listOf(series))
        broker.watchRangeCharts(setOf(range))
        runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size > before)
        assertTrue(server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size > rangeBefore)
        assertEquals(candle, broker.history(series.first, series.second).last())
        broker.cacheHistory(series.first, series.second, CandleHistorySpan(start, start + series.second.millis), listOf(candle))
        assertTrue(broker.cachedHistory(series.first, series.second).candles.isEmpty())
        assertTrue(broker.cachedHistory(series.first, series.second, regular = true).candles.isEmpty())
        broker.disconnect()
        runCurrent()
    }

    /** The original wire fixture scales volume by distance from the last close, independently
     * on each period. Supply matching 1m records for tests that require durable history. */
    private fun FakeRithmicServer.matchingMinutes(minutes: Int) {
        replayOverride = { request ->
            if (request.int(Rf.BAR_PERIOD) != 1 || request.int(Rf.BAR_TYPE) != RithmicEnums.BAR_MINUTE) null
            else {
                val from = request.int(Rf.START_INDEX)!!.toLong() * 1000
                val until = request.int(Rf.FINISH_INDEX)!!.toLong() * 1000
                val width = minutes * 60_000L
                val end = FAKE_TIME / width * width
                (from / 60_000L * 60_000L until minOf(until, end) step 60_000L).map { t ->
                    val start = t / width * width
                    val n = (end - start) / width
                    val v = 100L * n
                    Candle(t, 549900, 550100, 549850, 550000, v / minutes + if (start == t) v % minutes else 0L)
                }
            }
        }
    }

    /** Recovery tests start from a trusted checkpoint. Legacy unmarked snapshots are tested separately. */
    private suspend fun seedVerified(store: CandleCacheStore, capacity: Int, key: Pair<String, Timeframe>, rows: List<Candle>) {
        val id = credentials().brokerId
        CandleCache(store, "rithmic-v4-$id", capacity).write(key, rows)
        if (key.second.composedFromMinutes()) {
            val checks = RithmicCloseChecks(store, id, capacity)
            checks.accept(key, rows.map { CheckedClose(it, it, FAKE_TIME) })
            checks.save(key, checks.capture(key))
        }
    }

    @Test fun existingTwoThousandBarCacheCanGrowToTheNewChartDepth() = runTest {
        val store = MemoryCandleStore()
        val span = Timeframe.M5.millis
        val latest = FAKE_TIME / span * span - span
        val old = List(2000) { i -> Candle(latest - (1999 - i) * span, 549900, 550100, 549850, 550000, 100) }
        seedVerified(store, RITHMIC_CHART_BARS, "MESZ6" to Timeframe.M5, old)
        val server = FakeRithmicServer().apply { bars = 3000; filterHistoryRange = true }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val bars = broker.history("MESZ6", Timeframe.M5)
        assertEquals(RITHMIC_CHART_BARS, bars.size)
        assertEquals(latest, bars.last().timeMs)
        assertEquals(latest - (RITHMIC_CHART_BARS - 1) * span, bars.first().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == span })
        val replay = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).filter { it.int(Rf.BAR_PERIOD) == 5 }
        assertTrue(replay.isNotEmpty())
        assertTrue(replay.all { it.int(Rf.FINISH_INDEX)!!.toLong() <= (old.first().timeMs + span) / 1_000 },
            "the verified cache should be skipped while fetching older bars")
    }

    @Test fun desktopPreloadExpandsAStoredHistoryWithoutOpeningTheChart() = runTest {
        val store = MemoryCandleStore()
        val span = Timeframe.M5.millis
        val latest = FAKE_TIME / span * span - span
        val old = List(2000) { i -> Candle(latest - (1999 - i) * span, 549900, 550100, 549850, 550000, 100) }
        seedVerified(store, 3000, "MESZ6" to Timeframe.M5, old)
        val server = FakeRithmicServer().apply { matchingMinutes(5); bars = 4000; filterHistoryRange = true; maxHistoryReplyBars = 1000 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3000)
        broker.connect(); broker.searchInstruments("MES"); broker.preloadHistory(listOf("MESZ6" to Timeframe.M5)); runCurrent()
        val result = broker.history("MESZ6", Timeframe.M5)
        assertEquals(3000, result.size)
        assertEquals(latest, result.last().timeMs)
        assertTrue(result.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == span })
        advanceTimeBy(6_000); runCurrent()
        assertEquals(result, broker.cachedHistory("MESZ6", Timeframe.M5).candles)
    }

    @Test fun backgroundDepthStaysAtMinimumAndExplicitHistoryCanGrowToCapacity() = runTest {
        val store = MemoryCandleStore()
        val span = Timeframe.M5.millis
        val latest = FAKE_TIME / span * span - span
        val old = List(2000) { i -> Candle(latest - (1999 - i) * span, 549900, 550100, 549850, 550000, 100) }
        seedVerified(store, 4000, "MESZ6" to Timeframe.M5, old)
        val server = FakeRithmicServer().apply { matchingMinutes(5); bars = 4500; filterHistoryRange = true; maxHistoryReplyBars = 1000 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 3000, chartCacheCapacity = 4000)
        broker.connect()
        broker.searchInstruments("MES")
        broker.preloadHistory(listOf("MESZ6" to Timeframe.M5))
        runCurrent()
        advanceTimeBy(6_000); runCurrent()
        val saved = broker.cachedHistory("MESZ6", Timeframe.M5)
        assertEquals(3000, saved.candles.size)
        val first = saved.candles.first().timeMs
        val older = List(500) { i -> old.first().copy(timeMs = first - (500 - i) * span) }
        broker.cacheHistory("MESZ6", Timeframe.M5, CandleHistorySpan(older.first().timeMs, first), older)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(3500, broker.cachedHistory("MESZ6", Timeframe.M5).candles.size)
        broker.preloadHistory(listOf("MESZ6" to Timeframe.M5))
        runCurrent()
        assertEquals(3500, broker.cachedHistory("MESZ6", Timeframe.M5).candles.size)
    }

    @Test fun pagedChartHistoryReachesTheNewestBarsOnABusySeries() = runTest {
        val server = FakeRithmicServer().apply { bars = 7200; filterHistoryRange = true; maxHistoryReplyBars = 1000 }
        val broker = broker(server)
        broker.connect(); broker.watch("MESZ6", Timeframe.M1); runCurrent()
        val bars = broker.history("MESZ6", Timeframe.M1)
        val span = Timeframe.M1.millis
        val latest = FAKE_TIME / span * span - span
        assertEquals(RITHMIC_CHART_BARS, bars.size)
        assertEquals(latest, bars.last().timeMs)
        assertTrue(bars.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == span })
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size >= 3)
    }

    private suspend fun TestScope.chart(server: FakeRithmicServer, store: CandleCacheStore): RithmicBroker {
        // disconnect() cancels the broker's scope, and these tests go on with a second broker.
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store)
        broker.connect()
        broker.searchInstruments("MES")
        runCurrent()
        broker.watch("@MES", Timeframe.M5)
        runCurrent()
        return broker
    }

    /** Expired months have no bars on the real server, so history across rolls exists only under the bare product code. */
    @Test fun continuousChartReplaysTheFrontMonthAliasAndStaysLiveOnItsDatedContract() = runTest {
        val server = FakeRithmicServer().apply { frontMonthAlias = true }
        val broker = chart(server, MemoryCandleStore())
        assertEquals(5, broker.history("@MES", Timeframe.M5).size)
        val replay = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).all { it.str(Rf.SYMBOL) == "MES" })
        assertEquals("MES", replay.str(Rf.SYMBOL))
        assertEquals("CME", replay.str(Rf.EXCHANGE))
        assertEquals("MESZ6", server.requests(Rt.REQUEST_TIME_BAR_UPDATE).single().str(Rf.SYMBOL))
    }

    @Test fun continuousChartWithoutAnAliasShowsItsDatedContractAndKeepsThatOutOfTheCache() = runTest {
        val store = MemoryCandleStore()
        val server = FakeRithmicServer()
        val first = chart(server, store)
        assertEquals(3, first.history("@MES", Timeframe.M5).size)
        assertTrue("MESZ6" in first.market.value.statusMessage, first.market.value.statusMessage)
        first.watch("@MES", Timeframe.M15)
        runCurrent()
        // Back on a series that fell back in this session: straight to the dated contract, so its tail still loads.
        first.watch("@MES", Timeframe.M5)
        runCurrent()
        val replaySources = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).map { it.str(Rf.SYMBOL) }
        assertEquals(listOf("MES", "MES"), replaySources.filter { it == "MES" })
        assertTrue(replaySources.first() == "MES" && replaySources.last() == "MESZ6")
        first.disconnect()
        runCurrent()
        assertTrue(store.values.isEmpty(), store.values.keys.joinToString())

        // A later run asks the alias again, with nothing cached to hold it back to the tail.
        val restored = FakeRithmicServer().apply { frontMonthAlias = true }
        assertEquals(5, chart(restored, store).history("@MES", Timeframe.M5).size)
    }

    /** A series cached before the alias holds one dated contract, and a cached series only grows at its end. */
    @Test fun continuousChartIgnoresASeriesCachedBeforeTheAlias() = runTest {
        val store = MemoryCandleStore()
        val old = Candle(FAKE_TIME - 86_400_000, 550000, 550000, 550000, 550000, 1)
        CandleCache(store, "rithmic-${credentials().brokerId}", RITHMIC_CHART_BARS).write("@MES" to Timeframe.M5, listOf(old))
        val broker = chart(FakeRithmicServer().apply { frontMonthAlias = true }, store)
        assertEquals(5, broker.history("@MES", Timeframe.M5).size)
        assertFalse(old in broker.history("@MES", Timeframe.M5))
    }

    @Test fun cachedContinuousChartExtendsFromTheAliasWithoutFallingBack() = runTest {
        val store = MemoryCandleStore()
        val server = FakeRithmicServer().apply { matchingMinutes(5); frontMonthAlias = true }
        val first = chart(server, store)
        advanceTimeBy(3_200); runCurrent()
        assertEquals(5, first.cachedHistory("@MES",Timeframe.M5).candles.size)
        first.disconnect()
        runCurrent()
        assertTrue(store.values.isNotEmpty())

        // Nothing newer than the cache: an empty alias reply is no reason to replay the dated contract.
        val later = FakeRithmicServer().apply { frontMonthAlias = true; aliasBars = 0 }
        val broker = chart(later, store)
        assertEquals(5, broker.history("@MES", Timeframe.M5).size)
        assertTrue(later.requests(Rt.REQUEST_TIME_BAR_REPLAY).all { it.str(Rf.SYMBOL) == "MES" })
    }

    /** The watch list's history is read whole in the background, so a chart opens from the cache and asks only for the bars since. */
    @Test fun listedSeriesAreReadInTheBackgroundAndOpenFromTheCache() = runTest {
        val store = MemoryCandleStore()
        val server = FakeRithmicServer().apply { frontMonthAlias = true }
        val broker = chart(server, store)
        broker.preloadHistory(listOf("@MES" to Timeframe.M5, "@MES" to Timeframe.M15, "MESZ6" to Timeframe.H1))
        runCurrent()
        assertEquals(5, broker.history("@MES", Timeframe.M15).size)
        assertEquals(3, broker.history("MESZ6", Timeframe.H1).size)
        // The shown series stays the chart's; a continuous one replays its alias, as it does on the chart.
        assertEquals(listOf("MES" to 5, "MES" to 15, "MESZ6" to 60), server.requests(Rt.REQUEST_TIME_BAR_REPLAY).map { it.str(Rf.SYMBOL) to it.int(Rf.BAR_PERIOD) }.distinct())
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        assertEquals(3, store.values.keys.count { it.startsWith("candles-v1-rithmic-v5-eth-index-") })
        assertTrue(store.values.keys.none { it.startsWith("candles-v1-rithmic-v4-") })
        // Inspect this in-memory store on the test dispatcher. A switch to Dispatchers.Default
        // can advance virtual time through the 3-second audit before the server has its 1m rows.
        val journal = RithmicCloseChecks(store, credentials().brokerId, RITHMIC_CHART_BARS)
        val series = "@MES" to Timeframe.M15
        assertTrue(journal.inspect(series, FAKE_TIME).rows.isEmpty())
        server.matchingMinutes(15)
        advanceTimeBy(3_500); runCurrent()
        assertEquals(5, journal.inspect(series, FAKE_TIME).rows.size)
        val previousReplays = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        val saved = broker.history("@MES", Timeframe.M15)
        broker.watch("@MES", Timeframe.M15)
        runCurrent()
        assertEquals(saved, broker.history("@MES", Timeframe.M15))
        // Only older pages are still missing. No backfill may reach the verified tail.
        val older = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(previousReplays)
        assertTrue(older.isNotEmpty())
        assertTrue(older.all { it.str(Rf.SYMBOL) == "MES" && it.int(Rf.BAR_PERIOD) == 15 &&
            it.int(Rf.FINISH_INDEX)!!.toLong() * 1_000 <= saved.first().timeMs + Timeframe.M15.millis })
        assertEquals(saved, broker.cachedHistory("@MES", Timeframe.M15).candles)
    }

    @Test fun cachedSeriesComeFromTheDiskAndAFailedOneStaysOffTheStatusLine() = runTest {
        val store = MemoryCandleStore()
        val saved = listOf(Candle(barStart(FAKE_TIME, Timeframe.H1) - 3_600_000, 550000, 550100, 549900, 550000, 7))
        seedVerified(store, RITHMIC_CHART_BARS, "MESZ6" to Timeframe.H1, saved)
        val server = FakeRithmicServer()
        val broker = chart(server, store)
        val replays = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        val status = broker.market.value.statusMessage
        broker.preloadHistory(listOf("MESZ6" to Timeframe.H1, "NOPE9" to Timeframe.H1))
        runCurrent()
        assertEquals(saved, broker.history("MESZ6", Timeframe.H1))
        assertTrue(broker.history("NOPE9", Timeframe.H1).isEmpty())
        assertEquals(replays, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size)
        assertEquals(status, broker.market.value.statusMessage)
    }

    @Test fun continuousSymbolTradesTheFrontMonthContractTheServerNames() = runTest {
        val server = FakeRithmicServer()
        val broker = broker(server)
        broker.connect()
        broker.searchInstruments("MES")
        runCurrent()
        val series = broker.instruments.single { it.isContinuous }
        assertEquals("@MES", series.symbol); assertEquals("MESZ6", series.tradeSymbol); assertEquals("MESZ6", series.priceSymbol)
        assertTrue(broker.instruments.any { it.symbol == "MESH7" })
        broker.watch("@MES", Timeframe.M5)
        runCurrent()
        assertEquals(3, broker.history("@MES", Timeframe.M5).size)
        assertEquals(listOf("MES", "MESZ6"), server.requests(Rt.REQUEST_TIME_BAR_REPLAY).map { it.str(Rf.SYMBOL) }.distinct())
        assertTrue(broker.market.value.quotes.containsKey("MESZ6"))
        val session = broker.openSession("ACC1")
        assertFalse(session.preview(OrderRequest("@MES", Side.BUY, OrderKind.MARKET, 100)).valid)
        val routed = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100, sourceSymbol = "@MES")
        assertTrue(session.preview(routed).valid, session.preview(routed).errors.joinToString())
        assertFalse(session.preview(routed.copy(symbol = "MESH7")).valid)
    }

    @Test fun rejectedLoginFailsConnectWithTheServerReasonAndClosesEverySocket() = runTest {
        val server = FakeRithmicServer().apply { loginRejection = "invalid credentials" }
        val broker = broker(server)
        val error = assertFailsWith<RithmicRemoteException> { broker.connect() }
        assertTrue(error.message!!.contains("invalid credentials"), error.message)
        assertFalse(broker.market.value.connected)
        assertTrue(server.sockets.all { it.closedByClient })
        assertTrue(server.requests.none { it.templateId == Rt.REQUEST_ACCOUNT_LIST })
    }

    @Test fun unknownSystemNameIsRefusedBeforeAnyCredentialIsSent() = runTest {
        val server = FakeRithmicServer().apply { systemNames = listOf("Rithmic Paper Trading") }
        val broker = broker(server)
        assertFailsWith<RithmicRemoteException> { broker.connect() }
        assertTrue(server.requests.none { it.templateId == Rt.REQUEST_LOGIN })
    }

    @Test fun droppedPlantReconnectsAndResubscribesWithoutReplayingCommands() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        assertTrue(broker.openSession("ACC1").placeOrder("req-17", OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).accepted)
        runCurrent()
        val before = server.sockets.size
        server.plant(RithmicEnums.INFRA_TICKER).drop()
        runCurrent()
        assertFalse(broker.market.value.connected)
        assertFalse(broker.market.value.tradingReady)
        advanceTimeBy(3_100); runCurrent()
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        assertEquals(before + 5, server.sockets.size)
        assertEquals(2, server.requests(Rt.REQUEST_LOGIN).count { it.int(Rf.INFRA_TYPE) == RithmicEnums.INFRA_TICKER })
        assertEquals(2, server.requests(Rt.REQUEST_MARKET_DATA_UPDATE).count { it.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE })
        assertEquals(2, server.requests(Rt.REQUEST_TIME_BAR_UPDATE).size)
        assertEquals(1, server.requests(Rt.REQUEST_NEW_ORDER).size)
        assertTrue(broker.market.value.quotes.containsKey("MESZ6"))
    }

    @Test fun heartbeatSendFailureClosesTheSilentSocketAndReconnects() = runTest {
        val server = FakeRithmicServer()
        val broker = ready(server)
        val ticker = server.plant(RithmicEnums.INFRA_TICKER)
        ticker.failHeartbeatSend = true
        advanceTimeBy(15_001); runCurrent()
        assertTrue(ticker.closedByClient)
        assertFalse(broker.market.value.connected)
        advanceTimeBy(3_100); runCurrent()
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        assertNotSame(ticker, server.plant(RithmicEnums.INFRA_TICKER))
        broker.disconnect(); runCurrent()
    }

    @Test fun aPlantLostDuringLoginCannotProduceAConnectedState() = runTest {
        val server = FakeRithmicServer()
        server.afterPlantLogin = { if (it == RithmicEnums.INFRA_HISTORY) server.plant(RithmicEnums.INFRA_TICKER).drop() }
        val broker = broker(server)
        assertFailsWith<IllegalStateException> { broker.connect() }
        runCurrent()
        assertFalse(broker.market.value.connected)
        assertFalse(broker.market.value.tradingReady)
        broker.disconnect(); runCurrent()
    }

    @Test fun aLiveBarDoesNotBecomeTrustedJustBecauseTheDisconnectWasDetectedLate() = runTest {
        var clockJump = 0L
        val clock = { FAKE_TIME + testScheduler.currentTime + clockJump }
        val server = FakeRithmicServer().apply { bars = 120; filterHistoryRange = true; historyNow = clock }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store, chartCacheBars = 200)
        broker.connect(); broker.watchAll(listOf("MESZ6" to Timeframe.H1, "MESZ6" to Timeframe.M5)); runCurrent()
        advanceTimeBy(62_000); runCurrent()
        val start = barStart(clock(), Timeframe.H1)
        val fiveStart = barStart(clock(), Timeframe.M5)
        val tradeAt = clock()
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6")
            double(Rf.TRADE_PRICE, 5600.0); int32(Rf.TRADE_SIZE, 2); int32(Rf.SSBOE, (tradeAt / 1_000).toInt())
        }
        runCurrent()
        assertEquals(560000L, broker.history("MESZ6", Timeframe.H1).last { it.timeMs == start }.high)
        assertEquals(560000L, broker.history("MESZ6", Timeframe.M5).last { it.timeMs == fiveStart }.high)
        // Simulate a connection that was silent for two hours before its socket finally closed.
        clockJump += 2 * Timeframe.H1.millis
        server.plant(RithmicEnums.INFRA_TICKER).drop(); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start },
            "an unverified live bar must not become complete merely because wall time advanced")
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        assertTrue(broker.history("MESZ6", Timeframe.M5).none { it.timeMs == fiveStart })
        val repaired = listOf(
            Candle(start, 550000, 561000, 535000, 552000, 321),
            Candle(start + Timeframe.H1.millis, 552000, 568000, 538000, 553000, 654),
        )
        val basis = repaired.flatMap { c ->
            List(60) { i -> c.copy(timeMs = c.timeMs + i * 60_000L,
                volume = c.volume!! / 60 + if (i == 0) c.volume!! % 60 else 0L) }
        }
        val five = basis.filter { it.timeMs in fiveStart until fiveStart + 300_000L }.reduce(Candle::addLater)
        server.replayOverride = { request -> when (request.int(Rf.BAR_PERIOD)) {
            60 -> repaired
            5 -> listOf(five)
            1 -> basis
            else -> null
        } }
        advanceTimeBy(12_000); runCurrent()
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        for (bar in repaired) {
            assertEquals(bar, broker.history("MESZ6", Timeframe.H1).single { it.timeMs == bar.timeMs })
            assertEquals(bar, broker.cachedHistory("MESZ6", Timeframe.H1).candles.single { it.timeMs == bar.timeMs })
        }
        assertEquals(five, broker.history("MESZ6", Timeframe.M5).single { it.timeMs == fiveStart })
        assertEquals(five, broker.cachedHistory("MESZ6", Timeframe.M5).candles.single { it.timeMs == fiveStart })
        broker.disconnect(); runCurrent()
    }

    @Test fun aLateHistoryReplyFromBeforeTheDisconnectCannotUpdateTheCache() = runTest {
        val frame = Timeframe.H1
        val anchor = barStart(FAKE_TIME, frame) - 3 * frame.millis
        val old = listOf(Candle(anchor, 549900, 550100, 549850, 550000, 100))
        val store = MemoryCandleStore()
        seedVerified(store, 200, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { silentTimeReplay = { it.int(Rf.BAR_PERIOD) == 60 } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 200)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        val replay = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).last { it.int(Rf.BAR_PERIOD) == 60 }
        val requestId = requireNotNull(replay.userMsg())
        server.plant(RithmicEnums.INFRA_TICKER).drop(); runCurrent()
        assertFalse(broker.market.value.connected)
        val hist = server.plant(RithmicEnums.INFRA_HISTORY)
        for (time in listOf(anchor, anchor + frame.millis)) hist.push {
            int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TIME_BAR_REPLAY); string(Rf.USER_MSG, requestId)
            string(Rf.RQ_HANDLER_RP_CODE, "0"); int32(Rf.BAR_MARKER, ((time + frame.millis) / 1_000).toInt())
            double(Rf.OPEN_PRICE, 5500.0); double(Rf.HIGH_PRICE, 5501.0)
            double(Rf.LOW_PRICE, 5499.0); double(Rf.CLOSE_PRICE, 5500.0)
        }
        hist.push { int32(Rf.TEMPLATE_ID, Rt.RESPONSE_TIME_BAR_REPLAY); string(Rf.USER_MSG, requestId); strings(Rf.RP_CODE, listOf("0")) }
        runCurrent()
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles, "a reply from the old connection cannot certify the gap")
        assertTrue(broker.history("MESZ6", frame).none { it.timeMs == anchor + frame.millis })
        broker.disconnect(); runCurrent()
    }

    @Test fun reconnectInsideTheSameHourRebuildsExtremesFromTheMissingMinutes() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        val initial = start + 10 * 60_000L + 10_000L
        var clockJump = 0L
        val clock = { initial + testScheduler.currentTime + clockJump }
        val minutes = List(31) { i -> Candle(start + i * 60_000L,
            if (i == 0) 550000 else 550100, if (i == 15) 560000 else 550200,
            if (i == 15) 540000 else 549900, 550000, 5) }
        val server = FakeRithmicServer().apply {
            bars = 120; filterHistoryRange = true; historyNow = clock
            replayOverride = { request -> if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1) minutes else null }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store, chartCacheBars = 200)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        advanceTimeBy(2_100); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).any { it.timeMs == start })
        server.plant(RithmicEnums.INFRA_TICKER).drop(); runCurrent()
        clockJump += 10 * 60_000L
        advanceTimeBy(5_100); runCurrent()
        assertTrue(broker.market.value.connected, broker.market.value.statusMessage)
        val bar = broker.history("MESZ6", Timeframe.H1).last { it.timeMs == start }
        assertEquals(550000L, bar.open)
        assertEquals(560000L, bar.high)
        assertEquals(540000L, bar.low)
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start },
            "the reconstructed current hour remains display-only until it has closed and been replayed")
        broker.disconnect(); runCurrent()
    }

    @Test fun staleOrClearedQuotesNeverAllowTrading() = runTest {
        val server = FakeRithmicServer()
        var clock = FAKE_TIME
        val broker = RithmicBroker(credentials(), server, backgroundScope, { clock })
        broker.connect(); broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val session = broker.openSession("ACC1")
        val request = OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)
        assertTrue(session.preview(request).valid)
        clock += 16_000
        assertFalse(session.preview(request).valid)
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.BEST_BID_OFFER); string(Rf.SYMBOL, "MESZ6"); uint32(Rf.PRESENCE_BITS, 2); double(Rf.ASK_PRICE, 5501.0); int32(Rf.SSBOE, (clock / 1_000).toInt()) }
        runCurrent()
        assertEquals(Quote(550000, 550100, clock / 1_000 * 1_000), broker.market.value.quotes["MESZ6"])
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.BEST_BID_OFFER); string(Rf.SYMBOL, "MESZ6"); uint32(Rf.CLEAR_BITS, 1); int32(Rf.SSBOE, (clock / 1_000).toInt()) }
        runCurrent()
        assertNull(broker.market.value.quotes["MESZ6"])
        assertFalse(session.preview(request).valid)
    }

    @Test fun switchingToAnHourRebuildsItsFullPrefixAndNeverCachesTheFormingBar() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val boundary = barStart(clock, Timeframe.M1) + 60_000
        val source = (0..42).map { i -> Candle(start + i * 60_000,
            if (i == 0) 2717600 else 2717500, if (i == 4) 2718200 else 2718000,
            if (i == 7) 2711675 else 2717000, 2717500, 10) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request -> if (request.int(Rf.BAR_PERIOD) == 1 && request.int(Rf.START_INDEX)?.toLong() == start / 1_000) source else null }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start }, "an unverified active bar is hidden")

        // The live trade arrives while the historical prefix is still being joined.
        clock = boundary + 500
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 27173.0)
            int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (boundary / 1_000).toInt())
        }
        runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start })
        advanceTimeBy(boundary - (start + 42 * 60_000 + 10_000) + 1_001); runCurrent()
        val expected = Candle(start, 2717600, 2718200, 2711675, 2717300, 433)
        assertEquals(expected, broker.history("MESZ6", Timeframe.H1).last())

        // A later, partial native time-bar update must not erase the verified opening or low.
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "MESZ6"); int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE)
            string(Rf.BAR_PERIOD, "60"); int32(Rf.BAR_MARKER, ((start + 3_600_000) / 1_000).toInt())
            double(Rf.OPEN_PRICE, 27177.25); double(Rf.HIGH_PRICE, 27182.0); double(Rf.LOW_PRICE, 27172.75)
            double(Rf.CLOSE_PRICE, 27173.0); int64(Rf.BAR_VOLUME, 353)
        }
        runCurrent()
        assertEquals(expected, broker.history("MESZ6", Timeframe.H1).last())
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        broker.disconnect(); runCurrent()
        assertTrue(CandleCache(store, "rithmic-v4-${credentials().brokerId}", RITHMIC_CHART_BARS)
            .read("MESZ6" to Timeframe.H1, clock).none { it.timeMs == start })
    }

    @Test fun secondHistoryJoinsAnHourWithoutWaitingForTheNextMinute() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val initial = clock
        val boundary = barStart(clock, Timeframe.ofSeconds(1)) + 1_000
        val minuteStart = start + 42 * 60_000
        val minutes = (0 until 42).map { i -> Candle(start + i * 60_000, 2717600, 2718200, 2711675, 2717500, 10) }
        val seconds = (0..10).map { i -> Candle(minuteStart + i * 1_000L, 2717500, 2718000, 2717000, 2717500, 2) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request -> when {
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1 &&
                    request.int(Rf.START_INDEX)?.toLong() == start / 1_000 -> minutes
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND && request.int(Rf.BAR_PERIOD) == 1 &&
                    request.int(Rf.START_INDEX)?.toLong() == minuteStart / 1_000 -> seconds
                else -> null
            } }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock })
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock = boundary + 500
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 27173.0)
            int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (boundary / 1_000).toInt())
        }
        runCurrent(); advanceTimeBy(boundary - initial + 1_001); runCurrent()
        assertEquals(Candle(start, 2717600, 2718200, 2711675, 2717300, 445), broker.history("MESZ6", Timeframe.H1).last())
        assertTrue(testScheduler.currentTime < 60_000)
        broker.disconnect(); runCurrent()
    }

    @Test fun aGapInSecondHistoryFallsBackToCompletedMinutes() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val initial = clock
        val boundary = barStart(clock, Timeframe.M1) + 60_000
        val minutes = (0..42).map { i -> Candle(start + i * 60_000, 2717600, 2718200, 2711675, 2717500, 10) }
        val seconds = (0..10).filter { it != 5 }.map { i -> Candle(start + 42 * 60_000 + i * 1_000L, 2717500, 2718000, 2717000, 2717500, 2) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request -> when {
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1 -> minutes
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND && request.int(Rf.BAR_PERIOD) == 1 -> seconds
                else -> null
            } }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock })
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock = initial + 5_000
        advanceTimeBy(5_000); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start }, "missing seconds cannot produce a verified candle")
        clock = boundary + 500
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 27173.0)
            int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (boundary / 1_000).toInt())
        }
        runCurrent(); advanceTimeBy(boundary - initial - 5_000 + 1_001); runCurrent()
        assertEquals(Candle(start, 2717600, 2718200, 2711675, 2717300, 433), broker.history("MESZ6", Timeframe.H1).last())
        broker.disconnect(); runCurrent()
    }

    @Test fun silentSecondHistoryDoesNotBlockTheMinuteFallback() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        val initial = start + 42 * 60_000 + 10_000
        val origin = testScheduler.currentTime
        val clock = { initial + testScheduler.currentTime - origin }
        val minutes = (0..42).map { i -> Candle(start + i * 60_000, 2717600, 2718200, 2711675, 2717500, 10) }
        val server = FakeRithmicServer().apply {
            silentSecondReplay = true
            historyNow = clock
            replayOverride = { request -> if (request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1) minutes else null }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        advanceTimeBy(61_001); runCurrent()
        assertEquals(Candle(start, 2717600, 2718200, 2711675, 2717500, 430), broker.history("MESZ6", Timeframe.H1).last())
        broker.disconnect(); runCurrent()
    }

    @Test fun missingPrefixStaysHiddenEvenWhenLiveBarsAndTradesArrive() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val initial = clock
        val boundary = barStart(clock, Timeframe.M1) + 60_000
        val server = FakeRithmicServer().apply {
            replayOverride = { request -> if (request.int(Rf.BAR_PERIOD) == 1 && request.int(Rf.START_INDEX)?.toLong() == start / 1_000) emptyList() else null }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock = boundary + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 5502.0)
            int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (boundary / 1_000).toInt())
        }
        runCurrent(); advanceTimeBy(boundary - initial + 1_001); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start })
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        assertTrue(broker.market.value.statusMessage.contains("补齐"))
        broker.disconnect(); runCurrent()
    }

    @Test fun aMissingMinuteInsideTheHourCannotProduceOrCacheAnIncompleteCandle() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        val initial = start + 42 * 60_000 + 10_000
        val origin = testScheduler.currentTime
        val clock = { initial + testScheduler.currentTime - origin }
        val minutes = (0..42).filter { it != 7 }.map { i -> Candle(start + i * 60_000, 2717600, 2718200, 2717000, 2717500, 10) }
        val seconds = (0..10).map { i -> Candle(start + 42 * 60_000 + i * 1_000L, 2717500, 2718000, 2717000, 2717500, 2) }
        val server = FakeRithmicServer().apply {
            historyNow = clock
            replayOverride = { request -> when {
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_MINUTE && request.int(Rf.BAR_PERIOD) == 1 -> minutes
                request.int(Rf.BAR_TYPE) == RithmicEnums.BAR_SECOND && request.int(Rf.BAR_PERIOD) == 1 -> seconds
                else -> null
            } }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        advanceTimeBy(61_001); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).none { it.timeMs == start })
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        assertTrue(broker.market.value.statusMessage.contains("补齐"))
        broker.disconnect(); runCurrent()
    }

    @Test fun rapidPeriodChangesCancelTheOldJoinAndRebuildTheReopenedHour() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val initial = clock
        val boundary = barStart(clock, Timeframe.M1) + 60_000
        val source = (0..42).map { i -> Candle(start + i * 60_000,
            if (i == 0) 2717600 else 2717500, if (i == 4) 2718200 else 2718000,
            if (i == 7) 2711675 else 2717000, 2717500, 10) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_PERIOD) == 1) source.filter {
                    it.timeMs / 1_000 >= (request.int(Rf.START_INDEX) ?: 0) &&
                        it.timeMs / 1_000 < (request.int(Rf.FINISH_INDEX) ?: Int.MAX_VALUE)
                } else null
            }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock += 2_000; broker.watch("MESZ6", Timeframe.M5); runCurrent()
        clock += 2_000; broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock = boundary + 500
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 27173.0)
            int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (boundary / 1_000).toInt())
        }
        runCurrent(); advanceTimeBy(boundary - initial + 1_001); runCurrent()
        assertEquals(Candle(start, 2717600, 2718200, 2711675, 2717300, 433), broker.history("MESZ6", Timeframe.H1).last())
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        broker.disconnect(); runCurrent()
    }

    @Test fun legacyCacheWithAnUnverifiedFormingBarIsNotReused() = runTest {
        val store = MemoryCandleStore()
        val start = barStart(FAKE_TIME, Timeframe.H1)
        val partial = Candle(start, 2717725, 2718200, 2717275, 2717300, 353)
        for (oldVersion in listOf("v2", "v3"))
            CandleCache(store, "rithmic-$oldVersion-${credentials().brokerId}", RITHMIC_CHART_BARS).write("MESZ6" to Timeframe.H1, listOf(partial))
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), FakeRithmicServer(), scope, { FAKE_TIME }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        assertFalse(partial in broker.history("MESZ6", Timeframe.H1))
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        broker.disconnect(); runCurrent()
    }

    @Test fun aClosedLiveBarIsNotCachedWhenItsAuthoritativeReplayIsUnavailable() = runTest {
        val start = barStart(FAKE_TIME, Timeframe.H1)
        var clock = start + 42 * 60_000 + 10_000
        val initial = clock
        val boundary = barStart(clock, Timeframe.M1) + 60_000
        val source = (0..42).map { i -> Candle(start + i * 60_000, 2717600, 2718200, 2711675, 2717500, 10) }
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                when {
                    request.int(Rf.BAR_PERIOD) == 1 && request.int(Rf.START_INDEX)?.toLong() == start / 1_000 -> source
                    request.int(Rf.BAR_PERIOD) == 60 && request.int(Rf.START_INDEX)?.toLong() == (start - Timeframe.H1.millis) / 1_000 -> emptyList()
                    else -> null
                }
            }
        }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { clock }, candleCacheStore = store)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        clock = boundary + 1_000
        advanceTimeBy(boundary - initial + 1_001); runCurrent()
        assertEquals(start, broker.history("MESZ6", Timeframe.H1).last().timeMs)
        clock = start + 3_600_000 + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 27190.0)
            int32(Rf.TRADE_SIZE, 1); int32(Rf.SSBOE, (clock / 1_000).toInt())
        }
        runCurrent(); advanceTimeBy(2_001); runCurrent()
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.none { it.timeMs == start })
        broker.disconnect(); runCurrent()
        assertTrue(CandleCache(store, "rithmic-v4-${credentials().brokerId}", RITHMIC_CHART_BARS)
            .read("MESZ6" to Timeframe.H1, clock).none { it.timeMs == start })
    }

    @Test fun cachedTimeChartShowsLatestTwoThousandBeforeJoiningALargeGap() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 3_200 * frame.millis
        val old = List(10) { i -> Candle(anchor - (9 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val store = MemoryCandleStore()
        seedVerified(store, 6_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 5 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } >= 4 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 5_000, chartCacheCapacity = 6_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        val visible = broker.history("MESZ6", frame)
        assertEquals(latest, visible.last().timeMs)
        assertTrue(visible.all { it.timeMs > anchor }, "a disconnected old cache must not look joined")
        assertTrue(visible.count { it.timeMs > anchor } >= 1_999)
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles, "an unjoined gap must not overwrite the cache")
        broker.disconnect(); runCurrent()
    }

    @Test fun automaticTimeHistoryStopsAtTheDesktopLimitWithoutSavingAnUnjoinedTail() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 3_200 * frame.millis
        val old = listOf(Candle(anchor, 549900, 550100, 549850, 550000, 100))
        val store = MemoryCandleStore()
        val cache = CandleCache(store, "rithmic-v4-${credentials().brokerId}", 6_000)
        seedVerified(store, 6_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 2_000, chartCacheCapacity = 6_000, automaticHistoryLimit = 2_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        val visible = broker.history("MESZ6", frame)
        assertTrue(visible.isNotEmpty() && visible.size <= 2_001)
        assertTrue(visible.all { it.timeMs > anchor })
        assertEquals(old, cache.read("MESZ6" to frame, FAKE_TIME))
        val oldestRequest = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).filter { it.int(Rf.BAR_PERIOD) == 5 }
            .minOf { it.int(Rf.START_INDEX)!! }
        assertTrue(oldestRequest > anchor / 1_000)
        broker.disconnect(); runCurrent()
    }

    @Test fun joinedRecentGapIsCachedBeforeSlowOlderHistoryCompletes() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 100 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val store = MemoryCandleStore()
        seedVerified(store, 3_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { matchingMinutes(5); bars = 5_000; filterHistoryRange = true }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 5 &&
            request.int(Rf.START_INDEX)!!.toLong() < old.first().timeMs / 1_000 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } >= 2)
        advanceTimeBy(9_000); runCurrent()
        val saved = broker.cachedHistory("MESZ6", frame).candles
        assertEquals(old.first().timeMs, saved.first().timeMs)
        assertEquals(latest, saved.last().timeMs)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == frame.millis })
        broker.disconnect(); runCurrent()
    }

    @Test fun aGapLargerThanTheInitialChartDepthIsSavedThroughTheCachedAnchor() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 3_200 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val store = MemoryCandleStore()
        seedVerified(store, 6_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { matchingMinutes(5); bars = 5_000; filterHistoryRange = true }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 2_500, chartCacheCapacity = 6_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        advanceTimeBy(9_000); runCurrent()
        val saved = broker.cachedHistory("MESZ6", frame).candles
        assertEquals(old.first().timeMs, saved.first().timeMs)
        assertEquals(latest, saved.last().timeMs)
        assertTrue(saved.size > 3_200)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == frame.millis })
        broker.disconnect(); runCurrent()
    }

    @Test fun cachedTimeChartDoesNotInventBarsAfterAnEarlyMarketClose() = runTest {
        val frame = Timeframe.M5
        val anchor = barStart(FAKE_TIME, frame) - 12 * 3_600_000L
        val old = listOf(Candle(anchor, 549900, 550100, 549850, 550000, 100))
        val store = MemoryCandleStore()
        seedVerified(store, 3_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { bars = 0; filterHistoryRange = true }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        assertEquals(old, broker.history("MESZ6", frame))
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles)
        val first = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first { it.int(Rf.BAR_PERIOD) == 5 }
        assertEquals(((anchor + frame.millis) / 1_000 + 1).toInt(), first.int(Rf.START_INDEX))
        broker.disconnect(); runCurrent()
    }

    @Test fun backgroundRefreshFillsAStaleCacheWithoutCachingTheFormingCandle() = runTest {
        val frame = Timeframe.ofMinutes(3)
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 100 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val store = MemoryCandleStore()
        seedVerified(store, 3_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { matchingMinutes(3); bars = 1_000; filterHistoryRange = true }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        advanceTimeBy(9_000); runCurrent()
        val saved = broker.cachedHistory("MESZ6", frame).candles
        assertTrue(saved.any { it.timeMs == old.first().timeMs }, "the previous cache remains connected")
        assertEquals(latest, saved.last().timeMs)
        assertTrue(saved.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == frame.millis })
        assertTrue(saved.none { it.timeMs > FAKE_TIME - frame.millis })
        broker.disconnect(); runCurrent()
    }

    @Test fun oneBackgroundRequestReservesTheOtherSlotForTheVisibleChart() = runTest {
        val server = FakeRithmicServer().apply { bars = 20; filterHistoryRange = true }
        val m3 = Timeframe.ofMinutes(3)
        val m10 = Timeframe.ofMinutes(10)
        server.silentTimeReplay = { it.int(Rf.BAR_PERIOD) in listOf(3, 10) }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = MemoryCandleStore(), chartCacheBars = 20)
        broker.connect(); broker.preloadHistory(listOf("MESZ6" to m3, "MESZ6" to m10, "MESZ6" to Timeframe.M15)); runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).any { it.int(Rf.BAR_PERIOD) == 3 })
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).none { it.int(Rf.BAR_PERIOD) == 10 })
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).none { it.int(Rf.BAR_PERIOD) == 15 }, "one background slot is reserved")
        broker.watch("MESZ6", Timeframe.M5); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.M5).isNotEmpty(), "the open chart uses the reserved slot")
        broker.disconnect(); runCurrent()
    }

    @Test fun allRecentTimeframesStartBeforeDeepBackgroundBackfill() = runTest {
        val frames = listOf(3, 5, 10).map(Timeframe::ofMinutes)
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true }
        server.silentTimeReplay = { request ->
            val period = request.int(Rf.BAR_PERIOD)
            period in listOf(3, 5) && server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == period } >= 4
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = MemoryCandleStore(), chartCacheBars = 3_000)
        broker.connect(); broker.preloadHistory(frames.map { "MESZ6" to it }); runCurrent()
        assertTrue(broker.history("MESZ6", frames[2]).size >= 2_000, "the third interval gets its recent bars before deep pages wait")
        broker.disconnect(); runCurrent()
    }

    @Test fun interruptedBackgroundGapKeepsThePreviousCache() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val anchor = latest - 3_200 * frame.millis
        val old = List(5) { i -> Candle(anchor - (4 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val store = MemoryCandleStore()
        seedVerified(store, 6_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true }
        server.silentTimeReplay = { it.int(Rf.BAR_PERIOD) == 5 && server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { q -> q.int(Rf.BAR_PERIOD) == 5 } >= 4 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 2_500, chartCacheCapacity = 6_000)
        broker.connect(); broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } >= 4)
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles)
        broker.disconnect(); runCurrent()
    }

    @Test fun backgroundRefreshDoesNotCreateBarsAfterAnEarlyClose() = runTest {
        val frame = Timeframe.M5
        val old = listOf(Candle(barStart(FAKE_TIME, frame) - 12 * 3_600_000L, 549900, 550100, 549850, 550000, 100))
        val store = MemoryCandleStore()
        seedVerified(store, 3_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { bars = 0; filterHistoryRange = true }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.preloadHistory(listOf("MESZ6" to frame)); runCurrent()
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles)
        val count = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        advanceTimeBy(60_000); runCurrent()
        assertEquals(count, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size, "an empty session is not polled continuously")
        broker.disconnect(); runCurrent()
    }

    @Test fun malformedReplayIsNotTreatedAsAnEmptyMarketGapOrSaved() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val old = listOf(Candle(latest - 100 * frame.millis, 549900, 550100, 549850, 550000, 100))
        val store = MemoryCandleStore()
        seedVerified(store, 3_000, "MESZ6" to frame, old)
        val server = FakeRithmicServer().apply { malformedTimeReplay = { it.int(Rf.BAR_PERIOD) == 5 } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).any { it.int(Rf.BAR_PERIOD) == 5 })
        assertEquals(old, broker.cachedHistory("MESZ6", frame).candles, "a malformed row must not certify the gap")
        broker.disconnect(); runCurrent()
        assertEquals(old, CandleCache(store, "rithmic-v4-${credentials().brokerId}", 3_000)
            .read("MESZ6" to frame, FAKE_TIME))
    }

    @Test fun restoredContinuousSymbolIsResolvedEvenWhenDatedSpecsAlreadyExist() = runTest {
        val server = FakeRithmicServer().apply { frontMonthAlias = true }
        val broker = broker(server)
        broker.connect()
        assertTrue(broker.instruments.any { it.symbol == "MESZ6" })
        assertTrue(broker.instruments.none { it.symbol == "@MES" })
        broker.watch("@MES", Timeframe.M5); runCurrent()
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
        assertTrue(server.requests(Rt.REQUEST_FRONT_MONTH).any { it.str(Rf.SYMBOL) == "MES" })
        broker.disconnect(); runCurrent()
    }

    @Test fun defaultLoginDoesNotWaitForUnrelatedContractSpecifications() = runTest {
        val server = FakeRithmicServer().apply {
            frontMonthAlias = true
            fillHistoryListed = false
            silentReferenceData = { it.str(Rf.SYMBOL) == "MESH7" }
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME })
        val login = async { broker.connect() }
        runCurrent()
        assertTrue(login.isCompleted, "a slow unrelated contract must not hold up login")
        assertTrue(broker.instruments.any { it.symbol == "@MES" })
        broker.watch("@MES", Timeframe.M5); runCurrent()
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun newestTwoThousandBarsArriveBeforeBackfillAndOtherChartsAreNotBlocked() = runTest {
        val origin = testScheduler.currentTime
        val clock = { FAKE_TIME + testScheduler.currentTime - origin }
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true; historyNow = clock }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 60 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 } >= 4 }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect()
        val hour = "MESZ6" to Timeframe.H1
        val five = "MESZ6" to Timeframe.M5
        broker.watchAll(listOf(hour)); runCurrent()
        assertEquals(2_000, broker.history(hour.first, hour.second).size)
        val before = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 }
        assertEquals(4, before, "the older backfill is waiting for the server")
        val first = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).first { it.int(Rf.BAR_PERIOD) == 60 }
        assertEquals(321 * 3_600, first.int(Rf.FINISH_INDEX)!! - first.int(Rf.START_INDEX)!!)
        broker.watchAll(listOf(hour, five)); broker.watchAll(listOf(hour, five)); runCurrent()
        assertEquals(before, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 },
            "repeated focus notifications must not restart the ongoing backfill")
        assertTrue(broker.history(five.first, five.second).isNotEmpty(), "another chart must not wait for this backfill")
        assertTrue(broker.cachedHistory(hour.first, hour.second).candles.isEmpty(), "unfinished history is not a cache checkpoint")
        broker.disconnect(); runCurrent()
    }

    @Test fun emptySessionGapNearTwoThousandDoesNotPreventFindingTheOlderBars() = runTest {
        val frame = Timeframe.M5
        val latest = FAKE_TIME / frame.millis * frame.millis - frame.millis
        val recent = List(1_999) { i -> Candle(latest - (1_998 - i) * frame.millis, 549900, 550100, 549850, 550000, 100) }
        val older = recent.first().copy(timeMs = recent.first().timeMs - 1_000 * frame.millis)
        val source = listOf(older) + recent
        val server = FakeRithmicServer().apply {
            replayOverride = { request -> if (request.int(Rf.BAR_PERIOD) == 5) {
                val from = request.int(Rf.START_INDEX)!!.toLong() * 1_000
                val until = request.int(Rf.FINISH_INDEX)!!.toLong() * 1_000
                source.filter { it.timeMs + frame.millis in from..until }
            } else null }
        }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 5 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } >= 7 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, chartCacheBars = 10_000)
        broker.connect(); broker.watch("MESZ6", frame); runCurrent()
        assertEquals(2_000, broker.history("MESZ6", frame).size)
        assertEquals(older.timeMs, broker.history("MESZ6", frame).first().timeMs)
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } < 30,
            "after an empty narrow window the search must widen across the session break")
        broker.disconnect(); runCurrent()
    }

    @Test fun olderBackfillTimeoutDoesNotStopAnAlreadyVerifiedLiveCandle() = runTest {
        val origin = testScheduler.currentTime
        val clock = { FAKE_TIME + testScheduler.currentTime - origin }
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true; historyNow = clock }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 60 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 } >= 4 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, chartCacheBars = 3_000)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        advanceTimeBy(62_000); runCurrent()
        val tradeTime = clock() + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6")
            double(Rf.TRADE_PRICE, 5504.0); int32(Rf.TRADE_SIZE, 2); int32(Rf.SSBOE, (tradeTime / 1_000).toInt())
        }
        runCurrent()
        assertEquals(550400L, broker.history("MESZ6", Timeframe.H1).last().close)
        broker.disconnect(); runCurrent()
    }

    @Test fun mobileHistoryShowsTheRecentTwoThousandBeforeTheOlderBackfillCompletes() = runTest {
        val origin = testScheduler.currentTime
        val clock = { FAKE_TIME + testScheduler.currentTime - origin }
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true; historyNow = clock }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 5 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 } >= 4 }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store,
            chartCacheBars = 10_000)
        broker.connect(); broker.watch("MESZ6", Timeframe.M5); runCurrent()
        val visible = broker.history("MESZ6", Timeframe.M5)
        assertEquals(2_000, visible.size)
        assertTrue(visible.zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == Timeframe.M5.millis })
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.M5).candles.isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun unavailableContinuousAliasFallsBackWithoutScanningEveryHistoricalWindow() = runTest {
        val server = FakeRithmicServer()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, chartCacheBars = 3_000)
        broker.connect(); broker.searchInstruments("MES"); broker.watch("@MES", Timeframe.M5); runCurrent()
        assertTrue(broker.history("@MES", Timeframe.M5).isNotEmpty())
        assertEquals(1, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.str(Rf.SYMBOL) == "MES" })
        assertTrue(broker.cachedHistory("@MES", Timeframe.M5).candles.isEmpty())
        broker.disconnect(); runCurrent()
    }

    @Test fun aFirstPageIsNotCachedWhileTheRemainingHistoryIsUnconfirmed() = runTest {
        val origin = testScheduler.currentTime
        val clock = { FAKE_TIME + testScheduler.currentTime - origin }
        val server = FakeRithmicServer().apply { bars = 5_000; filterHistoryRange = true; historyNow = clock }
        server.silentTimeReplay = { request -> request.int(Rf.BAR_PERIOD) == 60 &&
            server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 } >= 2 }
        val store = MemoryCandleStore()
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, clock, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watch("MESZ6", Timeframe.H1); runCurrent()
        assertTrue(broker.history("MESZ6", Timeframe.H1).isNotEmpty(), "the first page may be displayed")
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 60 } >= 2)
        advanceTimeBy(6_000); runCurrent()
        assertTrue(broker.cachedHistory("MESZ6", Timeframe.H1).candles.isEmpty(), "an unfinished replay is not a cache checkpoint")
        broker.disconnect(); runCurrent()
    }

    @Test fun tradesExtendTheVerifiedFormingBarAndPartialServerUpdatesCannotReplaceIt() = runTest {
        val server = FakeRithmicServer()
        val broker = verifiedCharts(server, listOf("MESZ6" to Timeframe.M5))
        val tradeTime = FAKE_TIME + testScheduler.currentTime + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 5502.0); int32(Rf.TRADE_SIZE, 3); int32(Rf.SSBOE, (tradeTime / 1_000).toInt()) }
        runCurrent()
        val forming = broker.history("MESZ6", Timeframe.M5).last()
        assertEquals(550200L, forming.close)
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "MESZ6"); int32(Rf.BAR_MARKER, ((forming.timeMs + 300_000) / 1_000).toInt())
            double(Rf.OPEN_PRICE, 5501.0); double(Rf.HIGH_PRICE, 5503.0); double(Rf.LOW_PRICE, 5500.0); double(Rf.CLOSE_PRICE, 5502.5); int64(Rf.BAR_VOLUME, 40)
        }
        runCurrent()
        assertEquals(forming, broker.history("MESZ6", Timeframe.M5).last())
    }

    @Test fun theNativeMinuteCloseUpdatesTheChartBeforeHistoricalReplay() = runTest {
        val symbol = "MESZ6"
        val frame = Timeframe.M5
        val fiveHours = Timeframe.ofMinutes(300)
        val start = barStart(FAKE_TIME, frame)
        val end = start + frame.millis
        var clock = end - 30_000L
        val server = FakeRithmicServer().apply { replayOverride = { emptyList() } }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { clock })
        broker.connect()
        broker.watchAll(listOf(symbol to frame, symbol to fiveHours))
        runCurrent()

        val historyPlant = server.plant(RithmicEnums.INFRA_HISTORY)
        fun nativeClose(exchange: String = "CME", snapshot: Boolean = false) = historyPlant.push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, symbol); string(Rf.EXCHANGE, exchange)
            int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "300")
            int32(Rf.BAR_MARKER, (end / 1_000).toInt()); bool(Rf.IS_SNAPSHOT, snapshot)
            double(Rf.OPEN_PRICE, 7417.75); double(Rf.HIGH_PRICE, 7419.25); double(Rf.LOW_PRICE, 7416.75)
            double(Rf.CLOSE_PRICE, 7418.5); int64(Rf.BAR_VOLUME, 579)
        }
        nativeClose(); runCurrent()
        assertTrue(broker.history(symbol, frame).isEmpty(), "a client must not publish a forming snapshot as a close")
        clock = end - 1_200L
        nativeClose(exchange = "CBOT"); nativeClose(snapshot = true); runCurrent()
        assertTrue(broker.history(symbol, frame).isEmpty())
        nativeClose(); runCurrent()
        val closed = Candle(start, 741775, 741925, 741675, 741850, 579)
        assertEquals(listOf(closed), broker.history(symbol, frame))
        assertTrue(broker.history(symbol, fiveHours).isEmpty(), "the native 300 seconds are not 300 minutes")
        assertTrue(broker.cachedHistory(symbol, frame).candles.isEmpty())

        val ticker = server.plant(RithmicEnums.INFRA_TICKER)
        fun trade(at: Long) = ticker.push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, symbol); int32(Rf.SSBOE, (at / 1_000).toInt())
            double(Rf.TRADE_PRICE, 7419.0); int32(Rf.TRADE_SIZE, 2)
        }
        trade(end - 1_000L); runCurrent()
        assertEquals(listOf(closed), broker.history(symbol, frame), "a late trade cannot rewrite the native close")
        clock = end
        trade(end); runCurrent()
        assertEquals(listOf(closed, Candle(end, 741900, 741900, 741900, 741900, 2)), broker.history(symbol, frame))
        val minuteRequests = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 }
        advanceTimeBy(6_000); runCurrent()
        assertEquals(minuteRequests, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).count { it.int(Rf.BAR_PERIOD) == 5 })
        broker.disconnect(); runCurrent()
    }

    @Test fun theFirstTradeStartsTheNewBucketWhileTheMissedCloseIsRetried() = runTest {
        val symbol = "MESZ6"
        val frame = Timeframe.M5
        val start = barStart(FAKE_TIME, frame)
        val end = start + frame.millis
        var clock = end - 3_000L
        val closed = Candle(start, 741775, 741925, 741675, 741850, 579)
        var retries = 0
        val server = FakeRithmicServer().apply {
            replayOverride = { request ->
                if (request.int(Rf.BAR_PERIOD) == 5 && request.int(Rf.START_INDEX)?.toLong() == (start - frame.millis) / 1_000 &&
                    ++retries == 3) listOf(closed) else emptyList()
            }
        }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { clock })
        broker.connect(); broker.watch(symbol, frame); runCurrent()
        assertTrue(broker.history(symbol, frame).isEmpty())
        clock = end + 1_000L
        server.plant(RithmicEnums.INFRA_TICKER).push {
            int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, symbol); int32(Rf.SSBOE, (clock / 1_000).toInt())
            double(Rf.TRADE_PRICE, 7419.0); int32(Rf.TRADE_SIZE, 2)
        }
        runCurrent()
        val forming = Candle(end, 741900, 741900, 741900, 741900, 2)
        assertEquals(listOf(forming), broker.history(symbol, frame))
        advanceTimeBy(5_001); runCurrent()
        assertEquals(2, retries)
        assertEquals(listOf(forming), broker.history(symbol, frame))
        advanceTimeBy(10_000); runCurrent()
        assertEquals(listOf(closed, forming), broker.history(symbol, frame))
        advanceTimeBy(40_000); runCurrent()
        assertEquals(3, retries)
        broker.disconnect(); runCurrent()
    }

    /** Each open chart keeps its own live bars: a bar names its interval, and a trade extends every intraday chart of its contract. */
    @Test fun severalChartsStayLiveAtOnceAndEachGetsItsOwnBars() = runTest {
        val server = FakeRithmicServer()
        val m15 = Timeframe.M15
        val s30 = Timeframe.ofSeconds(30)
        val broker = verifiedCharts(server, listOf("MESZ6" to Timeframe.M5, "MESZ6" to m15, "MESZ6" to s30))
        fun updates() = server.requests(Rt.REQUEST_TIME_BAR_UPDATE).map { Triple(it.int(Rf.REQUEST), it.int(Rf.BAR_TYPE), it.int(Rf.BAR_PERIOD)) }
        assertEquals(listOf(Triple(RithmicEnums.REQUEST_SUBSCRIBE, RithmicEnums.BAR_MINUTE, 1)),
            updates(), "three local charts share a single native M1 close feed")
        assertTrue(broker.history("MESZ6", m15).isNotEmpty())
        assertTrue(broker.history("MESZ6", s30).isNotEmpty())
        assertTrue(broker.history("MESZ6", s30).zipWithNext().all { (a, b) -> b.timeMs - a.timeMs == 30_000L }, "second bars are timed by their own period")

        // A native update with unknown coverage must not overwrite either verified chart.
        val before5 = broker.history("MESZ6", Timeframe.M5)
        val before15 = broker.history("MESZ6", m15)
        val close15 = before15.last().timeMs + m15.millis
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TIME_BAR); string(Rf.SYMBOL, "MESZ6"); int32(Rf.BAR_TYPE, RithmicEnums.BAR_MINUTE); string(Rf.BAR_PERIOD, "15")
            int32(Rf.BAR_MARKER, (close15 / 1_000).toInt())
            double(Rf.OPEN_PRICE, 5501.0); double(Rf.HIGH_PRICE, 5503.0); double(Rf.LOW_PRICE, 5500.0); double(Rf.CLOSE_PRICE, 5502.5); int64(Rf.BAR_VOLUME, 40)
        }
        runCurrent()
        assertEquals(before15, broker.history("MESZ6", m15))
        assertEquals(before5, broker.history("MESZ6", Timeframe.M5))

        // A trade extends the forming bar of every intraday chart of the contract.
        val tradeTime = FAKE_TIME + testScheduler.currentTime + 1_000
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 5504.0); int32(Rf.TRADE_SIZE, 2); int32(Rf.SSBOE, (tradeTime / 1_000).toInt()) }
        runCurrent()
        assertEquals(550400L, broker.history("MESZ6", Timeframe.M5).last().close)
        assertEquals(550400L, broker.history("MESZ6", m15).last().close)
        broker.history("MESZ6", s30).last().let { bar ->
            assertEquals(tradeTime / 30_000 * 30_000, bar.timeMs, "the trade lands in its own thirty seconds")
            assertEquals(550400L to 550400L, bar.high to bar.close)
        }

        // Closing a window ends only its own subscription; the charts that stay are not asked for again.
        val replays = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        broker.watchAll(listOf("MESZ6" to Timeframe.M5, "MESZ6" to s30))
        runCurrent()
        assertEquals(listOf(Triple(RithmicEnums.REQUEST_SUBSCRIBE, RithmicEnums.BAR_MINUTE, 1)),
            updates(), "closing one period must not unsubscribe the remaining charts")
        val closed = broker.history("MESZ6", m15)
        server.plant(RithmicEnums.INFRA_TICKER).push { int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, "MESZ6"); double(Rf.TRADE_PRICE, 5505.0); int32(Rf.TRADE_SIZE, 1); int32(Rf.SSBOE, (tradeTime / 1_000).toInt() + 1) }
        runCurrent()
        assertEquals(550500L, broker.history("MESZ6", s30).last().close)
        assertEquals(closed, broker.history("MESZ6", m15), "a chart that is closed keeps what it had and takes no more trades")
        assertTrue(server.requests(Rt.REQUEST_TIME_BAR_REPLAY).drop(replays).none { it.int(Rf.BAR_PERIOD) == 15 },
            "the closed chart must not be read again")
    }

    @Test fun threeSymbolsStayLiveWhenTheFocusedTabChanges() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["MNQZ6"] = "CME"; knownSymbols["MCLF7"] = "CME" }
        val series = listOf("MESZ6" to Timeframe.M5, "MNQZ6" to Timeframe.M1, "MCLF7" to Timeframe.M15)
        val broker = verifiedCharts(server, series)
        assertTrue(series.all { (symbol, frame) -> broker.history(symbol, frame).isNotEmpty() })
        broker.watchAll(listOf(series[1], series[0], series[2])); runCurrent()
        series.forEachIndexed { index, (symbol, frame) ->
            val tradeTime = FAKE_TIME + testScheduler.currentTime + 1_000
            server.plant(RithmicEnums.INFRA_TICKER).push {
                int32(Rf.TEMPLATE_ID, Rt.LAST_TRADE); string(Rf.SYMBOL, symbol)
                double(Rf.TRADE_PRICE, 5501.0 + index); int32(Rf.TRADE_SIZE, 1); int32(Rf.SSBOE, (tradeTime / 1_000).toInt())
            }
        }
        runCurrent()
        series.forEachIndexed { index, (symbol, frame) -> assertEquals(550100L + index * 100L, broker.history(symbol, frame).last().close) }
        broker.watchAll(listOf(series[1], series[0])); runCurrent()
        val removals = server.requests(Rt.REQUEST_TIME_BAR_UPDATE).filter { it.int(Rf.REQUEST) == RithmicEnums.REQUEST_UNSUBSCRIBE }
        assertTrue(removals.any { it.str(Rf.SYMBOL) == "MCLF7" && it.int(Rf.BAR_PERIOD) == 1 })
        assertTrue(removals.none { it.str(Rf.SYMBOL) == "MNQZ6" || it.str(Rf.SYMBOL) == "MESZ6" })
    }

    @Test fun rapidlySwitchingAlreadyOpenTabsDoesNotRestartBarReplay() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["MNQZ6"] = "CME" }
        val five = "MESZ6" to Timeframe.M5
        val one = "MNQZ6" to Timeframe.M1
        val series = listOf(five, one)
        val broker = verifiedCharts(server, series)
        val replays = server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size
        val history = series.map { (symbol, frame) -> broker.history(symbol, frame) }
        assertTrue(history.all { it.isNotEmpty() })
        repeat(12) { index ->
            broker.watchAll(if (index % 2 == 0) series.asReversed() else series)
            runCurrent()
        }
        assertEquals(replays, server.requests(Rt.REQUEST_TIME_BAR_REPLAY).size, "Changing focus requested new bar replay")
        assertEquals(history, series.map { (symbol, frame) -> broker.history(symbol, frame) })
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeReplaysOnlyTheGapAndBridgesMoreThanTwoThousandBars() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val nowSeconds = (FAKE_TIME / 1_000).toInt()
        val anchor = nowSeconds - 3_200
        val old = (anchor - 2..anchor).map { seconds ->
            RangeCandle("seq:$seconds:0:s$seconds", seconds * 1_000L, 550000, 550300, 549900, 550075, 120)
        }
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 6_000)
        cache.writeVerified(series, old, FAKE_TIME)
        val server = FakeRithmicServer().apply { rangeReplayRows = (anchor..nowSeconds - 1).map { it to "s$it" } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 5_000, chartCacheCapacity = 6_000)
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        val requests = server.requests(Rt.REQUEST_TICK_BAR_REPLAY)
        assertTrue(requests.size >= 2)
        assertTrue(requests.all { it.int(Rf.START_INDEX) == anchor && it.int(Rf.USER_MAX_COUNT) == 2_000 })
        val shown = broker.rangeCharts.value.getValue(series).candles
        assertEquals(old.first().key, shown.first().key)
        assertEquals("seq:${nowSeconds - 1}:0:s${nowSeconds - 1}", shown.last().key)
        assertEquals(shown.size, shown.map { it.key }.distinct().size)
        val saved = cache.read(series, FAKE_TIME)
        assertEquals(old.first().key, saved.first().key)
        assertEquals("seq:${nowSeconds - 2}:0:s${nowSeconds - 2}", saved.last().key)
        broker.disconnect(); runCurrent()
    }

    @Test fun rangeAutomaticLimitLeavesTheCheckpointIntactUntilTheUserRequestsOlderBars() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val nowSeconds = (FAKE_TIME / 1_000).toInt()
        val anchor = nowSeconds - 3_200
        val old = listOf(RangeCandle("seq:$anchor:0:s$anchor", anchor * 1_000L, 550000, 550300, 549900, 550075, 120))
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 6_000)
        cache.writeVerified(series, old, FAKE_TIME)
        val server = FakeRithmicServer().apply { rangeReplayRows = (anchor..nowSeconds - 1).map { it to "s$it" } }
        val broker = RithmicBroker(credentials(), server, backgroundScope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 2_000, chartCacheCapacity = 6_000, automaticHistoryLimit = 2_000)
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        val visible = broker.rangeCharts.value.getValue(series).candles
        assertTrue(visible.size <= 2_000)
        assertTrue(visible.none { it.key == old.first().key })
        assertEquals(old, cache.read(series, FAKE_TIME))
        val count = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size
        val older = broker.olderRange(series, visible.take(2))
        assertEquals(count + 1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        assertEquals(old.first().key, older.first().key)
        assertEquals(old, cache.read(series, FAKE_TIME), "manual display must not turn an unjoined range into a cache checkpoint")
        broker.disconnect(); runCurrent()
    }

    @Test fun rangeTradingDayUsesOnlyRequestedSessionAndConfirmsEveryJoin() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val server = FakeRithmicServer()
        val broker = RithmicBroker(credentials(), server, backgroundScope, { FAKE_TIME })
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        val recent = broker.rangeCharts.value.getValue(series).candles
        val open = Instant.parse("2025-11-03T23:00:00Z").toEpochMilliseconds()
        val close = Instant.parse("2025-11-04T22:00:00Z").toEpochMilliseconds()
        val data = List(4_100) { (open / 1_000).toInt() + it }
        server.rangeReplayRows = (listOf(data.first() - 1) + data + (close / 1_000).toInt()).map { it to "s$it" }
        val count = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size
        val result = broker.rangeDay(series, recent.take(2), CmeElectronicSession(open, close))
        assertEquals(data.map { it * 1_000L }, result?.map { it.timeMs })
        val sent = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).drop(count)
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.int(Rf.START_INDEX)!! * 1_000L == open && it.int(Rf.FINISH_INDEX)!! * 1_000L in open until close })
        assertEquals(recent, broker.rangeCharts.value.getValue(series).candles)
        broker.watchRangeCharts(emptySet()); runCurrent()
        assertNull(broker.rangeDay(series, recent.take(2), CmeElectronicSession(open, close)))
        assertEquals(3, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size - count)
        broker.disconnect(); runCurrent()
    }

    @Test fun openRangeChartsReplayOneAtATimeWithoutStoppingTheirLiveSubscriptions() = runTest {
        val server = FakeRithmicServer()
        server.silentRangeReplay = { server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size == 1 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME })
        broker.connect(); broker.watchRangeCharts(linkedSetOf(RangeSeries("MESZ6", 4), RangeSeries("MESZ6", 8))); runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        assertEquals(2, server.requests(Rt.REQUEST_TICK_BAR_UPDATE).count { it.int(Rf.REQUEST) == RithmicEnums.REQUEST_SUBSCRIBE })
        advanceTimeBy(45_001); runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size, "a timeout does not cancel the server replay")
        server.silentRangeReplay = null
        server.finishHeldReplays(); runCurrent()
        assertEquals(2, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        broker.disconnect(); runCurrent()
    }

    @Test fun closingAWaitingRangeChartReleasesTheNextReplay() = runTest {
        val server = FakeRithmicServer()
        server.silentRangeReplay = { server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size == 1 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME })
        val first = RangeSeries("MESZ6", 4)
        val second = RangeSeries("MESZ6", 8)
        broker.connect(); broker.watchRangeCharts(linkedSetOf(first, second)); runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        broker.watchRangeCharts(setOf(second)); runCurrent()
        assertEquals(1, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        server.silentRangeReplay = null
        server.finishHeldReplays(); runCurrent()
        assertEquals(2, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        assertTrue(broker.rangeCharts.value.getValue(second).historyBars != null)
        assertFalse(first in broker.rangeCharts.value)
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeCanReuseUnsequencedBarsWhenOpeningTimesAreUnique() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val end = (FAKE_TIME / 1_000).toInt()
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 3_000)
        val firstServer = FakeRithmicServer().apply { rangeReplayRows = (end - 30..end - 10).map { it to "" } }
        val firstScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val first = RithmicBroker(credentials(), firstServer, firstScope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        first.connect(); first.watchRangeCharts(setOf(series)); runCurrent()
        val old = cache.read(series, FAKE_TIME)
        assertTrue(old.size >= 2 && old.all { it.key.startsWith("bar:") })
        first.disconnect(); runCurrent()
        val server = FakeRithmicServer().apply { rangeReplayRows = (end - 30..end - 1).map { it to "" } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val second = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        second.connect(); second.watchRangeCharts(setOf(series)); runCurrent()
        val request = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).first()
        assertEquals((old[old.lastIndex - 1].timeMs / 1_000).toInt(), request.int(Rf.START_INDEX))
        val saved = cache.read(series, FAKE_TIME)
        assertTrue(saved.size > old.size)
        assertTrue(saved.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
        second.disconnect(); runCurrent()
    }

    @Test fun activeRangePeriodicallyVerifiesClosedBarsWithoutPollingAClosedMarket() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val end = (FAKE_TIME / 1_000).toInt()
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 3_000)
        val server = FakeRithmicServer().apply { rangeReplayRows = (end - 30..end - 10).map { it to "s$it" } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        val old = cache.read(series, FAKE_TIME)
        val requests = server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size
        advanceTimeBy(300_001); runCurrent()
        assertEquals(requests, server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size)
        server.rangeReplayRows = (end - 30..end - 1).map { it to "s$it" }
        server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TICK_BAR)
            rangeTestBar("MESZ6", "1.00", end - 1, 0, "s${end - 1}", 5500.75)
        }
        runCurrent(); advanceTimeBy(300_001); runCurrent()
        assertTrue(cache.read(series, FAKE_TIME).size > old.size)
        broker.disconnect(); runCurrent()
    }

    @Test fun rangeCacheIsNotJoinedWhenTheSameIdHasDifferentPrices() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val end = (FAKE_TIME / 1_000).toInt()
        val anchor = end - 20
        val old = listOf(RangeCandle("seq:$anchor:0:s$anchor", anchor * 1_000L, 550000, 550300, 549900, 550025, 120))
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 3_000)
        cache.writeVerified(series, old, FAKE_TIME)
        val server = FakeRithmicServer().apply { rangeReplayRows = (anchor..end - 1).map { it to "s$it" } }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store, chartCacheBars = 3_000)
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        assertEquals(old, cache.read(series, FAKE_TIME))
        assertNotNull(broker.rangeCharts.value.getValue(series).issue)
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeDoesNotSaveAnUnjoinedGap() = runTest {
        val series = RangeSeries("MESZ6", 4)
        val nowSeconds = (FAKE_TIME / 1_000).toInt()
        val anchor = nowSeconds - 3_200
        val old = listOf(RangeCandle("seq:$anchor:0:s$anchor", anchor * 1_000L, 550000, 550300, 549900, 550075, 120))
        val store = MemoryCandleStore()
        val cache = RangeHistoryCache(store, "rithmic-${credentials().brokerId}", 6_000)
        cache.writeVerified(series, old, FAKE_TIME)
        val server = FakeRithmicServer().apply { rangeReplayRows = (anchor..nowSeconds - 1).map { it to "s$it" } }
        server.silentRangeReplay = { server.requests(Rt.REQUEST_TICK_BAR_REPLAY).size >= 2 }
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val broker = RithmicBroker(credentials(), server, scope, { FAKE_TIME }, candleCacheStore = store,
            chartCacheBars = 5_000, chartCacheCapacity = 6_000)
        broker.connect(); broker.watchRangeCharts(setOf(series)); runCurrent()
        val visible = broker.rangeCharts.value.getValue(series).candles
        assertTrue(visible.size >= 2_000)
        assertTrue(visible.none { it.key == old.last().key }, "a disconnected old cache must not look joined")
        assertEquals(old, cache.read(series, FAKE_TIME))
        broker.disconnect(); runCurrent()
    }

    @Test fun nativeRangeUsesPriceWidthsAndResubscribesAllOpenSeriesAfterADrop() = runTest {
        val server = FakeRithmicServer().apply { knownSymbols["MNQZ6"] = "CME" }
        val broker = ready(server)
        broker.searchInstruments("MNQZ6")
        val mes4 = RangeSeries("MESZ6", 4)
        val mes8 = RangeSeries("MESZ6", 8)
        val mnq12 = RangeSeries("MNQZ6", 12)
        broker.watchRangeCharts(linkedSetOf(mes4, mes8, mnq12))
        runCurrent()
        fun updates() = server.requests(Rt.REQUEST_TICK_BAR_UPDATE)
        assertEquals(listOf("1.00", "2.00", "3.00"), updates().map { it.str(RangeBarFields.SPECIFIER) })
        assertTrue(broker.rangeCharts.value.values.all { it.subscribed && it.historyBars == 2 && it.candles.map { bar -> bar.timeMs }.distinct().size == 1 })
        assertEquals(3, broker.rangeCharts.value.size)
        broker.watchRangeCharts(linkedSetOf(mnq12, mes8, mes4))
        runCurrent()
        assertEquals(3, updates().size)
        fun sendRange(series: RangeSeries, width: String, close: Double) = server.plant(RithmicEnums.INFRA_HISTORY).push {
            int32(Rf.TEMPLATE_ID, Rt.TICK_BAR)
            rangeTestBar(series.symbol, width, (FAKE_TIME / 1_000).toInt(), 25, "live1", close)
        }
        sendRange(mes4, "1.000000", 5501.0)
        sendRange(mes8, "2", 5502.0)
        sendRange(mnq12, "3.0", 5503.0)
        runCurrent()
        assertEquals(listOf(550100L, 550200L, 550300L),
            listOf(mes4, mes8, mnq12).map { broker.rangeCharts.value.getValue(it).candles.last().close })
        assertTrue(broker.rangeCharts.value.values.all { it.liveUpdates == 1 })
        broker.watchRangeCharts(setOf(mes8, mnq12))
        runCurrent()
        assertEquals(RithmicEnums.REQUEST_UNSUBSCRIBE, updates().last().int(Rf.REQUEST))
        assertEquals("1.00", updates().last().str(RangeBarFields.SPECIFIER))
        assertFalse(mes4 in broker.rangeCharts.value)
        server.plant(RithmicEnums.INFRA_HISTORY).drop()
        runCurrent()
        assertTrue(broker.rangeCharts.value.values.all { it.issue == RangeChartIssue.DISCONNECTED && !it.subscribed })
        advanceTimeBy(3_001)
        runCurrent()
        assertEquals(setOf(mes8, mnq12), broker.rangeCharts.value.keys)
        assertTrue(broker.rangeCharts.value.values.all { it.subscribed && it.historyBars == 2 })
        assertEquals(listOf("2.00", "3.00"), updates().takeLast(2).map { it.str(RangeBarFields.SPECIFIER) })
    }

    @Test fun orderCapacityComesFromServerRmsLimits() = runTest {
        val broker = ready(FakeRithmicServer().apply { maxOrderQuantity = 3 })
        val session = broker.openSession("ACC1")
        assertEquals(300, session.orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100)).maximumLotsHundredths)
        assertFalse(session.preview(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 400)).valid)
        val unknown = ready(FakeRithmicServer().apply { maxOrderQuantity = null }).openSession("ACC1").orderCapacity(OrderRequest("MESZ6", Side.BUY, OrderKind.MARKET, 100))
        assertNull(unknown.maximumLotsHundredths)
        assertNotNull(unknown.message)
    }

    @Test fun liveEnvironmentIsNotSimulatedAndDisconnectLogsOut() = runTest {
        val server = FakeRithmicServer().apply { systemNames = listOf("Rithmic 01") }
        val broker = RithmicBroker(credentials(RithmicEnvironment.LIVE), server, backgroundScope, { FAKE_TIME })
        broker.connect()
        assertFalse(broker.descriptor.simulated)
        assertEquals(BrokerEnvironment.RITHMIC_LIVE, broker.descriptor.environment)
        assertTrue(broker.descriptor.environment.live)
        broker.disconnect()
        runCurrent()
        assertTrue(server.sockets.drop(1).all { it.closedByClient })
        assertEquals(4, server.requests(Rt.REQUEST_LOGOUT).size)
        assertTrue(server.closed)
    }
}
