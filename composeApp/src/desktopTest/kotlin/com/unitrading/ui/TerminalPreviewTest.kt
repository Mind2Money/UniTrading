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
            onNodeWithTag("ticket-preview-sl").assertDoesNotExist()
            onNodeWithTag("ticket-trade-preview").assertDoesNotExist()
            onNodeWithTag("review-order").assertIsNotEnabled()
            val chart = onNodeWithTag("trading-chart")
            val buttons = chart.fetchSemanticsNode().config[OrderTagButtons]
            val handle = assertNotNull(buttons["拖动设置止损"]).center
            val delta = Offset(0f, if (buy) 64f else -64f)
            chart.performMouseInput {
                moveTo(handle)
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
            onNodeWithTag("ticket-preview-tp").assertDoesNotExist()
            onNodeWithTag("order-tp-enabled").assertIsOn()
            onNodeWithTag("review-order").assertIsEnabled()
            onNodeWithTag("confirm-action").assertDoesNotExist()
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun blankPriceAndTwoRHaveADraggableChartStop() = exerciseDrag(Side.BUY, true, BrokerEnvironment.REMOTE_DEMO)
    @Test fun shortUsesTheChartHandleAndRecalculatesTwoR() = exerciseDrag(Side.SELL, false, BrokerEnvironment.RITHMIC_PAPER)

    @Test fun chartPreviewUsesTheRoutedMonthAndConfirmedAccountOnly() {
        val position = Position("open", "MCLG7", Side.SELL, 100, 8025, 100, marginMicros = 0)
        val snapshot = AccountSnapshot("a", 10000000L, positions = listOf(position))
        assertFalse(snapshot.flatForTicket("a", spec))
        assertTrue(snapshot.flatForTicket("a", spec.copy(tradeSymbol = "MCLH7")))
        assertFalse(snapshot.flatForTicket("b", spec.copy(tradeSymbol = "MCLH7")))
        assertFalse(snapshot.copy(holdingsComplete = false).flatForTicket("a", spec.copy(tradeSymbol = "MCLH7")))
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
