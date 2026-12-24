package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TicketWorkflowTest {
    @Test fun mobileRiskTicksAndRReviewedOnce() = runDesktopComposeUiTest(width = 390, height = 844) {
        val broker = RiskFixture(children = listOf(AccountInfo("100", "模拟主账户"), AccountInfo("200", "模拟子账户")))
        broker.hold("200", listOf(riskPosition(Side.BUY, 200)), listOf(PendingOrder("limit", broker.request.copy(kind = OrderKind.LIMIT, entryPrice = 549000), 0)))
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker))
        runBlocking { assertTrue(runtime.tradingPreferences.setOrderPanelLayout(OrderPanelLayout.DOCKED)) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(390.dp, 844.dp)) { TradingScreen(runtime) }
            }
        }
        fun shot(name: String) {
            waitForIdle()
            val out = File("../artifacts/ticket-$name.png")
            out.parentFile.mkdirs()
            ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", out)
        }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("account-balance-100", useUnmergedTree = true).assertExists()
        onNodeWithText("持仓 1", useUnmergedTree = true).assertExists()
        onNodeWithText("挂单 1", useUnmergedTree = true).assertExists()
        shot("accounts")
        onNodeWithTag("quick-account-100").performClick()
        onNodeWithTag("open-order").performClick()
        onNodeWithTag("ticket-mode-size").assertIsSelected()
        onNodeWithTag("order-sl-enabled").assertIsOff()
        onNodeWithTag("order-tp-enabled").assertIsOff()
        shot("manual")
        onNodeWithTag("ticket-mode-risk").performScrollTo().performClick()
        onNodeWithTag("risk-presets-edit").performScrollTo().performClick()
        onNodeWithTag("risk-level-0").performScrollTo().performTextReplacement("125")
        onNodeWithTag("risk-presets-save").performScrollTo()
        shot("presets")
        onNodeWithTag("risk-presets-save").performClick()
        waitUntil(timeoutMillis = 5000) { onAllNodesWithTag("risk-presets-save").fetchSemanticsNodes().isEmpty() }
        onNodeWithTag("risk-preset-0").performScrollTo().performClick()
        onNodeWithTag("ticket-limit").performScrollTo().performTextReplacement("10")
        onNodeWithTag("review-order").assertIsNotEnabled()
        onNodeWithTag("order-sl-unit").performScrollTo().performClick()
        onNodeWithTag("order-sl-TICKS").performClick()
        onNodeWithTag("order-sl").performScrollTo().performTextReplacement("20")
        onNodeWithTag("order-tp-unit").performScrollTo().performClick()
        onNodeWithTag("order-tp-R").performClick()
        onNodeWithTag("order-tp").performScrollTo()
        onNodeWithText("TP 5510.25").performScrollTo()
        shot("ticks")
        onNodeWithTag("review-order").performClick()
        assertTrue(broker.placed.isEmpty())
        shot("confirm")
        onNodeWithTag("confirm-action").performClick()
        waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
        assertEquals(500L, broker.placed.single().lotsHundredths)
        assertEquals(549525L, broker.placed.single().stopLoss)
        assertEquals(551025L, broker.placed.single().takeProfit)
    }

    @Test fun desktopManualCashAndSwitchToTicks() = runDesktopComposeUiTest(width = 1440, height = 960) {
        val broker = RiskFixture(children = listOf(AccountInfo("100", "模拟主账户"), AccountInfo("200", "模拟子账户")))
        broker.hold("200", listOf(riskPosition(Side.BUY, 200)), listOf(PendingOrder("o", broker.request.copy(kind = OrderKind.LIMIT, entryPrice = 549000), 0)))
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
        runBlocking { runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING) }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1440.dp, 960.dp)) { TradingScreen(runtime) }
            }
        }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        onNodeWithTag("rail-order").performClick()
        onNodeWithTag("ticket-mode-size").assertIsSelected()
        onNodeWithTag("order-quantity-preset-200").performScrollTo().performClick()
        for ((leg, amount) in listOf("sl" to "100", "tp" to "200")) {
            onNodeWithTag("order-$leg-unit").performScrollTo().performClick()
            onNodeWithTag("order-$leg-CASH").performClick()
            onNodeWithTag("order-$leg").performScrollTo().performTextReplacement(amount)
        }
        onNodeWithText("40 跳 · 5490.25").assertExists()
        onNodeWithText("80 跳 · 5520.25").assertExists()
        onNodeWithTag("quick-account-picker").performClick()
        onNodeWithTag("account-balance-200", useUnmergedTree = true).assertIsDisplayed()
        val out = File("../artifacts/ticket-desktop.png")
        out.parentFile.mkdirs()
        ImageIO.write(onAllNodes(isRoot()).onLast().captureToImage().toAwtImage(), "png", out)
        onNodeWithTag("quick-account-100").performClick()
        onNodeWithTag("ticket-mode-risk").performScrollTo().performClick()
        onNodeWithTag("ticket-risk").assertTextContains("100")
        onNodeWithTag("order-risk-sizing-sl").assertTextContains("5490.25")
        onNodeWithTag("ticket-limit").assertTextContains("2")
        onNodeWithTag("order-risk-sized-quantity").assertTextContains("2 张")
        onNodeWithTag("review-order").assertIsEnabled()
        assertTrue(broker.placed.isEmpty())
        onNodeWithTag("order-sl-unit").performScrollTo().performClick()
        onNodeWithTag("order-sl-CASH").assertDoesNotExist()
        onNodeWithTag("order-sl-TICKS").performClick()
        onNodeWithTag("order-sl").performScrollTo().performTextReplacement("20")
        onNodeWithTag("risk-preset-1").performScrollTo().performClick()
        onNodeWithTag("ticket-limit").assertIsDisplayed().performTextReplacement("10")
        onNodeWithTag("review-order").assertIsEnabled().performClick()
        assertTrue(broker.placed.isEmpty())
        onNodeWithTag("confirm-action").performClick()
        waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
        val result = broker.placed.single()
        assertEquals(400L, result.lotsHundredths)
        assertEquals(549525L, result.stopLoss)
        assertEquals(551025L, result.takeProfit)
    }

    @Test fun mnqLimitLocksVisibleStopAndRecalculatesSizeLocally() {
        val broker = OfflineOrderBroker()
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker))
        val spec = broker.spec.copy(symbol = "@MNQ", tradeSymbol = "MNQH7", isContinuous = true,
            tickValueMicrosPerLot = 500000L, maxLotsHundredths = 2000L)
        val session = broker.openSession("100")
        val editor = TicketEditor(runtime, broker, session.account, AccountBrackets())
        var draft = OrderDraft(kind = OrderKind.LIMIT, entry = "28132.25", quantity = "5")
        fun calculate(): OrderRequest {
            val base = draft.request(spec, if (editor.terms.risk == null) null else spec.minLotsHundredths)!!
            return editor.terms.price(base, spec, "USD", null, AccountRiskRule(), session.state.value, false, null)
        }
        editor.terms = TicketTerms(sl = TicketUnit.CASH, stop = "300", tp = TicketUnit.R, target = "2")
        val manual = calculate()
        assertEquals(2810225L, manual.stopLoss)
        assertEquals(2819225L, manual.takeProfit)
        editor.switch(true, spec, draft, manual) { draft = it }
        assertEquals("300", editor.terms.risk)
        assertEquals("5", editor.terms.ceiling)
        assertEquals("28102.25", draft.stopLoss)
        assertEquals(manual, calculate())
        editor.terms = editor.terms.copy(ceiling = "10")
        draft = draft.copy(stopLoss = "28117.25")
        assertEquals(1000L, calculate().lotsHundredths)
        draft = draft.copy(stopLoss = "28087.25")
        assertEquals(300L, calculate().lotsHundredths)
        assertEquals(2822225L, calculate().takeProfit)
        editor.switch(false, spec, draft, calculate()) { draft = it }
        assertEquals("3", draft.quantity)
        assertTrue(draft.stopLossEnabled)
        assertEquals(2808725L, calculate().stopLoss)
        editor.terms = TicketTerms(sl = TicketUnit.CASH, stop = "invalid")
        editor.switch(true, spec, draft, null) { draft = it }
        assertTrue(draft.stopLoss.isEmpty())
        assertEquals("", editor.terms.risk)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun expiredTdvCapacityDoesNotDisableRiskPreviewOrTriggerSearch() =
        runDesktopComposeUiTest(width = 1440, height = 960) {
            val fake = OfflineOrderBroker()
            var checks = 0
            var valid = true
            val broker = object : BrokerPlugin by fake {
                override val descriptor = fake.descriptor.copy(id = "tradovate-localtest")
                override fun openSession(accountId: String): AccountSession {
                    val base = fake.openSession(accountId)
                    return object : AccountSession by base {
                        override val quantityChecks = object : QuantityChecks {
                            override fun reference(order: OrderRequest) =
                                kotlinx.coroutines.flow.flowOf(CapacityReference("EMPTY",""))
                            override suspend fun firstDeniedCheck(order: OrderRequest, hint: Long?) = error("unexpected fallback")
                            override suspend fun preflight(order: OrderRequest, hint: Long?): OrderCapacity {
                                checks++
                                return OrderCapacity(200L)
                            }
                            override suspend fun check(check: QuantityCheck) = error("unexpected quantity check")
                            override fun remainingMs(order: OrderRequest, proof: OrderCapacity) = if (valid) 15000L else 0L
                            override fun remainingMs(order: OrderRequest, result: QuantityCheckResult) = 0L
                        }
                        override fun capacityCurrent(request: OrderRequest, result: OrderCapacity) = valid
                        override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                            assertNull(kotlinx.coroutines.currentCoroutineContext()[ReviewedCapacity])
                            return base.placeOrder(requestId,request)
                        }
                    }
                }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true }
            runBlocking { runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING) }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingScreen(runtime)
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            onNodeWithTag("rail-order").performClick()
            onNodeWithTag("ticket-mode-risk").performClick()
            onNodeWithTag("risk-preset-1").performClick()
            onNodeWithTag("ticket-limit").performTextReplacement("10")
            onNodeWithTag("order-sl-unit").performClick()
            onNodeWithTag("order-sl-TICKS").performClick()
            onNodeWithTag("order-sl").performTextReplacement("20")
            mainClock.advanceTimeBy(1200)
            waitForIdle()
            onNodeWithTag("capacity-confirm-status").assertTextContains("当前最多 2 张")
            onNodeWithTag("order-risk-sized-quantity").assertTextContains("4 张")
            onNodeWithTag("review-order").assertIsNotEnabled()
            runOnIdle { valid = false }
            mainClock.advanceTimeBy(15001)
            waitForIdle()
            onNodeWithTag("capacity-confirm-status").assertTextContains("历史参考 2 张")
            onNodeWithTag("order-risk-sized-quantity").assertTextContains("4 张")
            onNodeWithTag("order-sl").performTextReplacement("40")
            onNodeWithTag("order-risk-sized-quantity").assertTextContains("2 张")
            onNodeWithTag("ticket-risk").performTextReplacement("50")
            onNodeWithTag("order-risk-sized-quantity").assertTextContains("1 张")
            mainClock.advanceTimeBy(1000)
            assertEquals(1, checks)
            onNodeWithTag("review-order").assertIsEnabled().performClick()
            assertTrue(fake.placed.isEmpty())
            onNodeWithTag("confirm-action").performClick()
            waitUntil(timeoutMillis = 5000) { fake.placed.size == 1 }
            assertEquals(100L, fake.placed.single().lotsHundredths)
            assertEquals(549025L, fake.placed.single().stopLoss)
            assertEquals(1, checks)
        }

    @Test fun optionalStopOnlyOmitsBlankValuesAndNeverSuppliesADistanceForR() {
        val broker = OfflineOrderBroker()
        val session = broker.openSession("100")
        val spec = broker.spec
        val quote = broker.market.value.quotes.getValue(spec.symbol)
        var count = 0
        for (side in Side.entries) for (kind in OrderKind.entries) {
            val entry = if (kind != OrderKind.MARKET) 550000L else if (side == Side.BUY) quote.ask else quote.bid
            val target = entry + (if (side == Side.BUY) 1000L else -1000L)
            for (stopUnit in TicketUnit.entries.filter { it != TicketUnit.R }) {
                val base = OrderRequest(spec.symbol, side, kind, 300, entry.takeUnless { kind == OrderKind.MARKET })
                fun price(terms: TicketTerms, order: OrderRequest = base) =
                    terms.price(order, spec, "USD", quote, AccountRiskRule(), session.state.value, false, null)
                val terms = TicketTerms(sl = stopUnit)
                assertEquals(base, price(terms))
                assertEquals(target, price(terms, base.copy(takeProfit = target)).takeProfit)
                for ((unit, value) in listOf(TicketUnit.TICKS to "40", TicketUnit.CASH to "150")) {
                    val result = price(terms.copy(tp = unit, target = value))
                    assertEquals(base.copy(takeProfit = target), result)
                }
                assertFailsWith<IllegalArgumentException> { price(terms.copy(tp = TicketUnit.R, target = "2")) }
                assertFailsWith<IllegalArgumentException> { price(terms.copy(risk = "100", ceiling = "5")) }
                if (stopUnit != TicketUnit.PRICE) {
                    for (invalid in listOf("0", "-1", "oops", "1.0.0")) {
                        assertFailsWith<IllegalArgumentException> { price(terms.copy(stop = invalid)) }
                    }
                    assertNull(price(terms, base.copy(stopLoss = 549000)).stopLoss)
                }
                count++
            }
        }
        assertEquals(18, count)
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun marketOrderWithOnlyATargetAndNoCashStop() =
        runDesktopComposeUiTest(width = 1440, height = 960) {
            val broker = OfflineOrderBroker()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            runBlocking { runtime.tradingPreferences.setDesktopOrderMode(DesktopOrderMode.FLOATING) }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingScreen(runtime)
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            onNodeWithTag("rail-order").performClick()
            onNodeWithTag("order-quantity-preset-300").performClick()
            fun unit(leg: String, name: String) {
                onNodeWithTag("order-$leg-unit").performClick()
                onNodeWithTag("order-$leg-$name").performClick()
            }
            unit("sl","CASH")
            onNodeWithText("不带止损").assertIsDisplayed()
            onNodeWithTag("review-order").assertIsEnabled()
            unit("tp","R")
            onNodeWithTag("review-order").assertIsNotEnabled()
            onNodeWithTag("order-error").assertTextContains("止损", substring = true)
            onNodeWithTag("order-sl").performTextReplacement("150")
            onNodeWithTag("review-order").assertIsEnabled()
            onNodeWithTag("order-sl").performTextReplacement("")
            onNodeWithTag("review-order").assertIsNotEnabled()
            unit("tp","PRICE")
            onNodeWithTag("order-tp").performTextReplacement("5540.75")
            for (sl in listOf("PRICE","TICKS","CASH")) {
                unit("sl",sl)
                onNodeWithTag("review-order").assertIsEnabled()
                onNodeWithTag("order-sl").performTextReplacement("0")
                onNodeWithTag("review-order").assertIsNotEnabled()
                onNodeWithTag("order-sl").performTextReplacement("")
                onNodeWithTag("review-order").assertIsEnabled()
            }
            onNodeWithTag("order-summary").assertTextContains("3 张")
            onNodeWithTag("review-order").performClick()
            assertTrue(broker.placed.isEmpty())
            onNodeWithTag("confirm-action").performClick()
            waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
            val result = broker.placed.single()
            assertEquals(OrderKind.MARKET, result.kind)
            assertEquals(300L, result.lotsHundredths)
            assertNull(result.stopLoss)
            assertEquals(554075L, result.takeProfit)
        }
}
