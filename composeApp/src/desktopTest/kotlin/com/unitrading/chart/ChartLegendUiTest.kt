package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.broker.*
import com.unitrading.ui.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ChartLegendUiTest {
    private val feed = OfflineOrderBroker()
    private val time = Instant.parse("2026-12-16T06:00:00Z").toEpochMilliseconds()

    @Test fun calendarBadgeOpensFeedDetailsWithoutSendingAnOrder() =
        runDesktopComposeUiTest(width = 540, height = 350) {
            val spec = Instrument("@MNQ", "Micro Nasdaq", "连续合约", 2, tickValueMicrosPerLot = 1000,
                isContinuous = true, tradeSymbol = "MNQH7")
            var action: Side? = null
            setContent {
                TradingTheme {
                    ChartLegend(spec, Timeframe.M5, null, null, null, true, false, {}, { action = it },
                        marketState = MarketSessionState.CLOSED,
                        calendarContext = CalendarContext(Instant.parse("2026-12-26T12:31:22Z").toEpochMilliseconds(),
                            BrokerEnvironment.RITHMIC_PAPER, null))
                }
            }
            onNodeWithTag("chart-market-session").performClick()
            onNodeWithTag("cme-calendar-info").assertExists()
            onNodeWithText("Rithmic  ·  @MNQ  ·  MNQH7").assertExists()
            onNodeWithText("备用 · 本地时段规则").assertExists()
            assertNull(action)
        }

    @Test fun emptyAreasPreserveCandleAndPlotPixelsWhileClockAndControlsRemainUsable() =
        runDesktopComposeUiTest(width = 830, height = 340) {
            val bar = Candle(time, 2628325, 2630675, 2626075, 2627500)
            var chosen: Side? = null
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme(ThemeSettings(preset = ThemePreset.LIGHT)) {
                        Box(Modifier.fillMaxSize().testTag("plot").background(Color.White).drawBehind {
                            drawRect(Color.Black, Offset(385f, 0f), Size(11f, size.height))
                            drawRect(Color.Blue, Offset(0f, 80f), Size(size.width, 2f))
                        }) {
                            ChartLegend(feed.spec, Timeframe.H1, bar, null, Quote(2627550, 2627600, time), true,
                                false, {}, { chosen = it }, modifier = Modifier.width(755.dp), zoneId = "Asia/Shanghai")
                        }
                    }
                }
            }
            val legend = onNodeWithTag("chart-legend").fetchSemanticsNode().boundsInRoot
            assertTrue(legend.contains(Offset(390f, 80f)))
            val image = onNodeWithTag("plot").captureToImage().toPixelMap()
            assertEquals(Color.Black, image[390, 76])
            assertEquals(Color.Blue, image[390, 80])
            assertEquals(Color.White, image[410, 85])
            onNodeWithTag("legend-bar-time").assertTextEquals("2026-12-16 14:00")
            onNodeWithTag("legend-sell").performClick()
            assertEquals(Side.SELL, chosen)
            onNodeWithTag("legend-buy").performClick()
            assertEquals(Side.BUY, chosen)
        }

    @Test fun compactRowsKeepTheSameHeightWhenActionsAppear() = runDesktopComposeUiTest(width = 600, height = 300) {
        val configs = listOf(IndicatorConfig("a", IndicatorKind.MA), IndicatorConfig("b", IndicatorKind.MACD))
        var edit: String? = null
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme {
                    ChartIndicatorControls(configs, emptyList(), 0, feed.spec,
                        ChartChrome(onEditIndicator = { id, _ -> edit = id }), false, Timeframe.M1, false, 200.dp) {}
                }
            }
        }
        fun top(id: String) = onNodeWithTag("indicator-row-$id").fetchSemanticsNode().boundsInRoot.top
        assertEquals(24f, top("b") - top("a"))
        onNodeWithTag("indicator-row-b").performMouseInput { moveTo(center) }
        onNodeWithTag("indicator-row-settings-b").performClick()
        assertEquals("b", edit)
        assertEquals(24f, top("b") - top("a"))
    }
}
