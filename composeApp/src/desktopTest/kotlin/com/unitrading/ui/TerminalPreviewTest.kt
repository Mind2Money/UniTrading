package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.OrderTagButtons
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class TerminalPreviewTest {
    private val spec = Instrument("@MCL", "Micro WTI", "期货", 2, tickSize = 1, tickValueMicrosPerLot = 1_000_000L,
        minStopTicks = 1L, isContinuous = true, tradeSymbol = "MCLG7")

    @Test fun verticalStopDragUsesContractTicksAndNeverSuppliesAnImplicitStop() {
        assertNull(draggedTicketStop(spec, Side.BUY, 8069, null, 0))
        assertNull(draggedTicketStop(spec, Side.BUY, 8069, null, -12))
        assertNull(draggedTicketStop(spec, Side.SELL, 8068, null, 4))
        assertEquals(8057L, draggedTicketStop(spec, Side.BUY, 8069, null, 12))
        assertEquals(8080L, draggedTicketStop(spec, Side.SELL, 8068, null, -12))
        assertEquals(8078L, draggedTicketStop(spec, Side.SELL, 8068, 8080, 2))
        assertNull(draggedTicketStop(spec, Side.SELL, Long.MAX_VALUE, null, -12))
        val grid = spec.copy(tickSize = 25, minStopTicks = 3)
        assertEquals(7925L, draggedTicketStop(grid, Side.BUY, 8000, null, 1))
        assertNull(draggedTicketStop(grid, Side.BUY, 8001, null, 1))
        assertNull(draggedTicketStop(grid, Side.BUY, 50, null, 1))
    }

    private fun exerciseDrag(side: Side, fromChart: Boolean, env: BrokerEnvironment) =
        runDesktopComposeUiTest(width = 1570, height = 1080) {
            val broker = OfflineOrderBroker()
            val fixture = object : BrokerPlugin by broker {
                override val descriptor = broker.descriptor.copy(environment = env)
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(fixture)).apply { paused.value = true }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingScreen(runtime)
                }
            }
            if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
            val buy = side == Side.BUY
            onNodeWithTag(if (buy) "legend-buy" else "legend-sell").performClick()
            onNodeWithTag("order-sl-enabled").assertIsOff()
            onNodeWithTag("review-order").assertIsEnabled()
            if (fromChart) {
                onNodeWithTag("order-sl-unit").performScrollTo().performClick()
                onNodeWithTag("order-sl-PRICE").performClick()
                onNodeWithTag("order-sl-enabled").assertIsOn()
                assertEquals("", onNodeWithTag("order-sl").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            }
            onNodeWithTag("order-tp-unit").performScrollTo().performClick()
            onNodeWithTag("order-tp-R").performClick()
            val preview = onNodeWithTag("ticket-preview-sl").performScrollTo()
            onNodeWithTag("review-order").assertIsNotEnabled()
            onNodeWithTag("ticket-preview-sl-price").assertTextEquals("—")
            val chart = onNodeWithTag("trading-chart")
            fun buttons() = chart.fetchSemanticsNode().config[OrderTagButtons]
            assertTrue("拖动设置止损" in buttons())
            assertFalse("提交买入订单" in buttons())
            onNodeWithTag("ticket-preview-visibility").performClick()
            assertFalse("拖动设置止损" in buttons())
            onNodeWithTag("ticket-preview-visibility").performClick()
            val handle = assertNotNull(buttons()["拖动设置止损"]).center
            val delta = Offset(0f, if (buy) 64f else -64f)
            if (!fromChart) {
                preview.performMouseInput { click(center) }
                onNodeWithTag("ticket-preview-sl-price").assertTextEquals("—")
                preview.performMouseInput {
                    moveTo(center)
                    press()
                    moveBy(Offset(0f, 24f))
                    moveBy(Offset(0f, 16f))
                    release()
                }
                onNodeWithTag("ticket-preview-sl-price").assertTextEquals("—")
                onNodeWithTag("review-order").assertIsNotEnabled()
            }
            (if (fromChart) chart else preview).performMouseInput {
                moveTo(if (fromChart) handle else center)
                press()
                moveBy(delta / 4f)
                moveBy(delta * .75f)
                release()
            }
            val input = onNodeWithTag("order-sl").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            val stop = assertNotNull(broker.spec.parsePrice(input))
            val entry = if (buy) 550025L else 550000L
            assertTrue(if (buy) stop < entry else stop > entry)
            assertEquals(0L, stop % broker.spec.tickSize)
            val target = entry + 2L * (entry - stop)
            onNodeWithTag("ticket-preview-tp").assertTextEquals("TP  " + broker.spec.formatPrice(target))
            onNodeWithTag("review-order").assertIsEnabled()
            onNodeWithTag("confirm-action").assertDoesNotExist()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun blankPriceAndTwoRHaveADraggableChartStop() = exerciseDrag(Side.BUY, true, BrokerEnvironment.REMOTE_DEMO)
    @Test fun shortUsesTheTicketHandleAndRecalculatesTwoR() = exerciseDrag(Side.SELL, false, BrokerEnvironment.RITHMIC_PAPER)

    @Test fun switchingContractsDuringADragDiscardsTheGesture() = runDesktopComposeUiTest(width = 336, height = 300) {
        val broker = OfflineOrderBroker()
        val editor = TicketEditor(RiskPresets(MemorySnapshotStore()), broker, broker.accounts.single(), AccountBrackets())
        val original = OrderDraft(quantity = "1")
        var visible by mutableStateOf(spec)
        var draft by mutableStateOf(original)
        setContent {
            TradingTheme {
                TicketTradePreview(TicketChartControl(true, true) {}, editor, visible, draft, 8069L, null, false) { draft = it }
            }
        }
        val handle = onNodeWithTag("ticket-preview-sl")
        handle.performMouseInput { moveTo(center); press(); moveBy(Offset(0f, 30f)); moveBy(Offset(0f, 20f)) }
        runOnIdle {
            assertEquals(original, draft)
            visible = spec.copy(tradeSymbol = "MCLH7")
        }
        handle.performMouseInput { moveBy(Offset(0f, 10f)); release() }
        runOnIdle { assertEquals(original, draft) }
        onNodeWithTag("ticket-preview-sl-price").assertTextEquals("—")
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun sessionClockUsesBoundMonthAndEndsAtFirstBreak() {
        fun ms(time: String) = Instant.parse("2026-12-28T${time}:00Z").toEpochMilliseconds()
        val windows = listOf(CmeElectronicSession(ms("12:00"), ms("16:10")), CmeElectronicSession(ms("16:45"), ms("18:00")))
        val calendar = MarketSessionCalendar(true, mapOf("MCLG7" to windows))
        for (env in listOf(BrokerEnvironment.REMOTE_DEMO, BrokerEnvironment.RITHMIC_PAPER)) {
            val now = CalendarContext(ms("15:30"), env, calendar)
            fun close(at: CalendarContext) = marketClosing(spec, at, CmeTradingCalendars.snapshots.value)
            val current = assertNotNull(close(now))
            assertEquals(ms("16:10"), current.closeMs)
            assertEquals(2, assertNotNull(current.day).sessions.size)
            assertEquals("它将会在40分钟后关闭。", marketCloseCountdown(current.closeMs - now.timeMs, false))
            assertNull(close(now.copy(timeMs = ms("16:10"))))
            assertNull(close(now.copy(brokerCalendar = calendar.copy(ready = false))))
        }
        assertEquals("It will close in less than a minute.", marketCloseCountdown(30_000, true))
        assertEquals("本段收盘时间待确认。", marketCloseCountdown(null, false))
    }

    @Test fun rithmicDoesNotBorrowTradovateNumbersOrFabricateZeros() =
        runDesktopComposeUiTest(width = 1230, height = 520) {
            setContent {
                TradingTheme {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.BottomCenter) {
                        AccountStrip(AccountSnapshot("one", 0, balanceKnown = false, equityKnown = false),
                            environment = BrokerEnvironment.RITHMIC_PAPER)
                    }
                }
            }
            onNodeWithTag("funds-channel").assertTextEquals("Rithmic")
            for (tag in listOf("funds-equity", "api-percent", "api-dryrun-percent"))
                onNodeWithTag(tag).assertTextEquals("—")
            onNodeWithTag("funds-details-toggle").performClick()
            onNodeWithText("通道用量").assertIsDisplayed()
            onNodeWithText("未提供的统计显示为「—」。").assertIsDisplayed()
            onNodeWithTag("funds-close").performClick()
            onNodeWithTag("funds-detail-popup").assertDoesNotExist()
        }
}
