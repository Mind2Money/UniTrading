package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.OrderTagButtons
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopTradeStabilityTest {
    private fun ComposeUiTest.mount(plugin: BrokerPlugin) {
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(plugin)).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingScreen(runtime)
            }
        }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.buttons() = onNodeWithTag("trading-chart").fetchSemanticsNode().config[OrderTagButtons]

    @Test fun switchingAnOrderPresetChangesTheDraftWithoutSendingIt() =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            mount(broker)
            onNodeWithTag("legend-buy").performClick()
            onNodeWithTag("order-quantity-preset-200").performScrollTo().performClick()
            onNodeWithTag("ticket-manage-presets").performScrollTo().performClick()
            onNodeWithTag("ticket-preset-name").performTextInput("日内")
            onNodeWithTag("ticket-preset-save").assertIsEnabled().performClick()
            waitUntil(timeoutMillis = 5_000L) { onAllNodesWithTag("ticket-preset-日内").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("order-quantity-preset-300").performScrollTo().performClick()
            onNodeWithTag("order-quantity").assertTextContains("3")
            onNodeWithTag("ticket-preset-日内").performScrollTo().performClick()
            onNodeWithTag("order-quantity").assertTextContains("2")
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun onlyTheChartShowsTheFlatPreviewAndOnlyForTheCurrentPosition() =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            val raw = broker.openSession(broker.accounts.single().id)
            val reports = MutableStateFlow(raw.state.value)
            val session = object : AccountSession by raw { override val state = reports }
            mount(object : BrokerPlugin by broker {
                override fun openSession(accountId: String) = session
            })
            fun checkLines(visible: Boolean) {
                waitForIdle()
                onNodeWithTag("ticket-trade-preview").assertDoesNotExist()
                onNodeWithTag("ticket-preview-visibility").assertDoesNotExist()
                onNodeWithText("交易预览").assertDoesNotExist()
                assertEquals(visible, "关闭下单预览" in buttons())
            }
            val flat = reports.value
            val position = Position("fixture", broker.spec.symbol, Side.BUY, 200, 550000, broker.time, marginMicros = 0)
            checkLines(true)
            runOnIdle { reports.value = flat.copy(positions = listOf(position)) }
            checkLines(false)
            onNodeWithTag("order-quantity-preset-200").performScrollTo().performClick()
            checkLines(false)
            runOnIdle { reports.value = flat.copy(positions = listOf(position.copy(symbol = broker.other.symbol))) }
            checkLines(true)
            runOnIdle { reports.value = flat.copy(holdingsComplete = false) }
            checkLines(false)
            runOnIdle { reports.value = flat }
            checkLines(true)
            onNodeWithTag("rail-order").performClick()
            checkLines(false)
            onNodeWithTag("rail-order").performClick()
            checkLines(true)
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun tdvDragAndAcceptedOrderLeaveANewDefaultDraftAtTheSameScale() =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            mount(broker)
            val chart = onNodeWithTag("trading-chart")
            onNodeWithTag("legend-buy").performClick()
            val bounds = chart.fetchSemanticsNode().boundsInRoot
            val axis = chart.chartAxis(1f)
            onNodeWithTag("order-quantity-preset-200").performScrollTo().performClick()
            onNodeWithTag("order-tp-unit").performScrollTo().performClick()
            onNodeWithTag("order-tp-R").performClick()
            val handle = buttons().getValue("拖动设置止损").center
            chart.performMouseInput {
                moveTo(handle)
                press()
                moveBy(Offset(0f, 30f))
                moveBy(Offset(0f, 176f))
            }
            assertEquals(axis, chart.chartAxis(1f))
            chart.performMouseInput { release() }
            assertEquals(axis, chart.chartAxis(1f))
            onNodeWithTag("review-order").assertIsEnabled().performClick()
            onNodeWithTag("confirm-action").performClick()
            waitUntil(timeoutMillis = 5000) { broker.placed.size == 1 }
            waitForIdle()
            val sent = broker.placed.single()
            assertEquals(200L, sent.lotsHundredths)
            assertNotNull(sent.stopLoss)
            assertNotNull(sent.takeProfit)
            assertTrue("拖动设置止损" in buttons())
            onNodeWithTag("order-sl-enabled").assertIsOff()
            onNodeWithTag("order-tp-enabled").assertIsOff()
            onNodeWithTag("ticket-trade-preview").assertDoesNotExist()
            onNodeWithTag("ticket-preview-tp").assertDoesNotExist()
            assertEquals("1", onNodeWithTag("order-quantity").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals(bounds, chart.fetchSemanticsNode().boundsInRoot)
            assertEquals(axis, chart.chartAxis(1f))
            assertEquals(1, broker.placed.size)
        }

    @Test fun rithmicPositionAndProtectionUpdatesDoNotRescaleTheLiveChart() =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            val raw = broker.openSession("100")
            val snapshots = MutableStateFlow(raw.state.value)
            val session = object : AccountSession by raw { override val state = snapshots }
            mount(object : BrokerPlugin by broker {
                override val descriptor = broker.descriptor.copy(environment = BrokerEnvironment.RITHMIC_PAPER)
                override fun openSession(accountId: String) = session
            })
            val chart = onNodeWithTag("trading-chart")
            val axis = chart.chartAxis(1f)
            val flat = snapshots.value
            val position = Position("100:200", broker.spec.symbol, Side.BUY, 100, 550000L, broker.time,
                stopLoss = 540000L, takeProfit = 570000L, marginMicros = 0)
            for (positions in listOf(listOf(position), listOf(position.copy(stopLoss = 549000, takeProfit = 551000)), emptyList())) {
                runOnIdle { snapshots.value = flat.copy(positions = positions) }
                waitForIdle()
                assertEquals(axis, chart.chartAxis(1f))
            }
            assertTrue(broker.placed.isEmpty())
        }

    private fun moveStopWithQuotes(environment: BrokerEnvironment, limit: Boolean = false) =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            mount(object : BrokerPlugin by broker {
                override val descriptor = broker.descriptor.copy(environment = environment)
            })
            onNodeWithTag("legend-buy").performClick()
            if (limit) {
                onNodeWithTag("order-kind-LIMIT").performClick()
                onNodeWithTag("order-entry").performTextReplacement("5499.00")
            }
            onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
            onNodeWithTag("order-sl").performScrollTo().performTextReplacement("5494.00")
            onNodeWithTag("order-tp-unit").performScrollTo().performClick()
            onNodeWithTag("order-tp-R").performClick()
            val chart = onNodeWithTag("trading-chart")
            val scale = chart.chartAxis(1f)
            val start = Offset(chart.fetchSemanticsNode().size.width * .36f, scale.y(549400L))
            chart.performMouseInput {
                moveTo(start)
                press()
                moveBy(Offset(0f, 24f))
            }
            onNodeWithTag("chart-readout").assertTextContains("止损预览", substring = true)
            for (i in 1..5) {
                runOnIdle {
                    val tick = broker.spec.tickSize * i
                    val m = broker.market.value
                    broker.market.value = m.copy(revision = m.revision + 1, quotes = m.quotes +
                        (broker.spec.symbol to Quote(550000L + tick, 550025L + tick, broker.time + i)))
                }
                waitForIdle()
                chart.performMouseInput { moveBy(Offset(0f, 12f)) }
                onNodeWithTag("chart-readout").assertTextContains("止损预览", substring = true)
                assertEquals(scale, chart.chartAxis(1f))
            }
            chart.performMouseInput { release() }
            val stopText = onNodeWithTag("order-sl").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            val stop = assertNotNull(broker.spec.parsePrice(stopText))
            assertEquals(scale.price(start.y + 84f, broker.spec.tickSize), stop)
            onNodeWithTag("ticket-preview-tp").assertDoesNotExist()
            onNodeWithTag("order-tp-enabled").assertIsOn()
            onNodeWithTag("review-order").assertIsEnabled()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun tdvMarketStopDragSurvivesRepricedTargets() = moveStopWithQuotes(BrokerEnvironment.REMOTE_DEMO)
    @Test fun rithmicMarketStopDragSurvivesRepricedTargets() = moveStopWithQuotes(BrokerEnvironment.RITHMIC_PAPER)
    @Test fun limitDragKeepsTheLimitAsItsReference() = moveStopWithQuotes(BrokerEnvironment.REMOTE_DEMO, limit = true)

    private fun preservesDraft(outcome: CommandOutcome) = runDesktopComposeUiTest(width = 1570, height = 1080) {
        val broker = OfflineOrderBroker()
        val raw = broker.openSession("100")
        val session = object : AccountSession by raw {
            override suspend fun placeOrder(requestId: String, request: OrderRequest): TradeResult {
                broker.placed += request
                return TradeResult(false, "离线回执", outcome = outcome)
            }
        }
        mount(object : BrokerPlugin by broker {
            override val descriptor = broker.descriptor.copy(environment = BrokerEnvironment.RITHMIC_PAPER)
            override fun openSession(accountId: String) = session
        })
        onNodeWithTag("legend-buy").performClick()
        onNodeWithTag("order-quantity-preset-200").performScrollTo().performClick()
        for ((leg, price) in listOf("sl" to "5492.00", "tp" to "5515.00")) {
            onNodeWithTag("order-$leg-enabled").performScrollTo().performClick()
            onNodeWithTag("order-$leg").performScrollTo().performTextReplacement(price)
        }
        val prior = buttons().keys
        onNodeWithTag("review-order").performClick()
        onNodeWithTag("confirm-action").performClick()
        waitUntil(timeoutMillis = 5000) { broker.placed.isNotEmpty() }
        waitForIdle()
        assertEquals(1, broker.placed.size)
        assertEquals(prior, buttons().keys)
        fun field(name: String) = onNodeWithTag("order-$name").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("2", field("quantity"))
        assertEquals("5492.00", field("sl"))
        assertEquals("5515.00", field("tp"))
    }

    @Test fun rejectionDoesNotResetTheTicket() = preservesDraft(CommandOutcome.REJECTED)
    @Test fun unknownDoesNotResetOrRetryTheTicket() = preservesDraft(CommandOutcome.UNKNOWN)

    @Test fun defaultsAreRelativeAndALateReceiptCannotClearNewInput() = runBlocking {
        val broker = OfflineOrderBroker()
        val presets = RiskPresets(MemorySnapshotStore())
        val editor = TicketEditor(presets, broker, broker.accounts.single(), AccountBrackets())
        val session = MobileOrderSession(broker.spec).also { it.editor = editor }
        val defaults = TicketTerms(tp = TicketUnit.R, target = "2")
        assertTrue(presets.defaults.save(editor.id, defaults))
        val old = OrderDraft(Side.SELL, OrderKind.LIMIT, "4", "5510", "5515", "5500")
        session.draft.value = old
        val terms = editor.terms
        val later = old.copy(stopLoss = "5520")
        session.draft.value = later
        session.startNextTicket(old, editor, terms)
        assertEquals(later, session.draft.value)
        session.startNextTicket(later, editor, terms)
        assertEquals(OrderDraft(quantity = "1"), session.draft.value)
        assertEquals(defaults, editor.terms)
        assertFalse(session.previewVisible.value) // No desktop ticket is mounted in this unit test.
    }
}
