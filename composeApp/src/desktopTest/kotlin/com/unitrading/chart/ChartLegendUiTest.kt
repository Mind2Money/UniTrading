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

    @Test fun anEmptyChartCanRetryAndKeepRecoveredBarsVisibleWhileLiveUpdatesAreUnavailable() =
        runDesktopComposeUiTest(width = 720, height = 460) {
            val actions = ChartOrderActions({ it to OrderPreview(null) }, {}, { _, _ -> }, false,
                { _, _ -> OrderPreview(null) }, { _, _ -> }, false, { _, _, _ -> OrderPreview(null) },
                { _, _, _ -> }, { _, _, _ -> })
            val attempts = androidx.compose.runtime.mutableStateOf(0)
            setContent {
                TradingTheme {
                    val step = attempts.value
                    val bars = if (step == 0) emptyList() else listOf(Candle(time, 10000, 10050, 9975, 10025))
                    val notice = when (step) {
                        0 -> ChartHistoryIssue.UNAVAILABLE.message
                        1 -> ChartHistoryIssue.LIVE_UNAVAILABLE.message
                        else -> null
                    }
                    TradingChart("history", feed.spec, null, bars, Timeframe.M1, {}, emptyList(), emptyList(),
                        null, null, null, null, emptyList(), actions, modifier = Modifier.fillMaxSize(),
                        chrome = ChartChrome(sharedToolbar = true, sessionNotice = notice, historyNotice = notice,
                            onHistoryRetry = if (notice != null) ({ attempts.value++ }) else null))
                }
            }
            onNodeWithText("历史行情服务暂不可用，请稍后重试").assertIsDisplayed()
            onNodeWithText("交易商拒绝了历史行情请求，请检查行情权限").assertDoesNotExist()
            onNodeWithTag("chart-history-retry").performClick()
            onNodeWithTag("trading-chart").assertExists()
            onNodeWithTag("older-history-notice").assertExists()
            onNodeWithTag("chart-history-retry").performClick()
            onNodeWithTag("chart-history-retry").assertDoesNotExist()
            onNodeWithTag("trading-chart").assertExists()
            assertEquals(2, attempts.value)
        }

    @Test fun calendarBadgeShowsLiveReopeningAndOptionalDetailsWithoutSendingAnOrder() =
        runDesktopComposeUiTest(width = 540, height = 350) {
            val spec = Instrument("@MNQ", "Micro Nasdaq", "连续合约", 2, tickValueMicrosPerLot = 1000,
                isContinuous = true, tradeSymbol = "MNQH7")
            var action: Side? = null
            val state = androidx.compose.runtime.mutableStateOf(MarketSessionState.CLOSED)
            val now = androidx.compose.runtime.mutableLongStateOf(Instant.parse("2026-12-27T14:16:00Z").toEpochMilliseconds())
            setContent {
                TradingTheme {
                    ChartLegend(spec, Timeframe.M5, null, null, null, true, false, {}, { action = it },
                        marketState = state.value,
                        calendarContext = CalendarContext(now.longValue, BrokerEnvironment.RITHMIC_PAPER, null))
                }
            }
            onNodeWithTag("chart-market-session").performClick()
            onNodeWithTag("cme-calendar-info").assertIsDisplayed()
            onNodeWithText("休市").assertIsDisplayed()
            onNodeWithTag("market-closed-countdown").assertTextEquals("市场已关闭，它将在8小时44分钟后重新开放。")
            onNodeWithText("周日").assertIsDisplayed()
            onNodeWithText("18:00").assertIsDisplayed()
            onNodeWithText("交易所时区：纽约 (UTC-5)").assertIsDisplayed()
            onNodeWithText("Rithmic  ·  @MNQ  ·  MNQH7").assertDoesNotExist()
            runOnIdle { now.longValue += 60_000 }
            onNodeWithTag("market-closed-countdown").assertTextEquals("市场已关闭，它将在8小时43分钟后重新开放。")
            onNodeWithTag("market-calendar-details").performClick()
            onNodeWithText("Rithmic  ·  @MNQ  ·  MNQH7").assertExists()
            onNodeWithText("备用 · 本地时段规则").assertExists()
            onNodeWithTag("market-zone-chicago").performScrollTo().performClick()
            onNodeWithText("交易所时区：芝加哥 (UTC-6)").assertExists()
            onNodeWithText("17:00").assertExists()
            runOnIdle {
                now.longValue = Instant.parse("2026-12-27T23:00:00Z").toEpochMilliseconds()
                state.value = MarketSessionState.OPEN
            }
            onNodeWithTag("cme-calendar-info").assertDoesNotExist()
            onNodeWithTag("chart-market-session").performClick()
            onNodeWithTag("market-closed-countdown").assertDoesNotExist()
            onNodeWithText("一切良好 — 市场开启。").assertIsDisplayed()
            onNodeWithTag("market-open-countdown").assertTextEquals("它将会在23小时后关闭。")
            onNodeWithText("Rithmic  ·  @MNQ  ·  MNQH7").assertDoesNotExist()
            runOnIdle { now.longValue += (4 * 60 + 9) * 60_000L }
            onNodeWithTag("market-open-countdown").assertTextEquals("它将会在18小时和51分钟后关闭。")
            onNodeWithTag("market-calendar-details").performClick()
            onNodeWithText("Rithmic  ·  @MNQ  ·  MNQH7").assertExists()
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
