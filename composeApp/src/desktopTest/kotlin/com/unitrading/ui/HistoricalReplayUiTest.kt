package com.unitrading.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.sp
import java.io.File
import javax.imageio.ImageIO
import com.unitrading.app.UiLanguage
import com.unitrading.app.ThemeSettings
import com.unitrading.app.ThemePreset
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.OrderTagButtons
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertEquals

// 14:12 Chicago time. Ordinary order scenarios must finish before the default 15:59 close.
internal val replayOrderStartMs = java.time.Instant.parse("2026-11-23T20:12:00Z").toEpochMilli()

@OptIn(ExperimentalTestApi::class)
class HistoricalReplayUiTest {
    @get:Rule val compose = createComposeRule()
    private fun openReplayFromToolbar() {
        if (compose.onAllNodesWithTag("chart-tools-more").fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag("chart-tools-more").assertIsDisplayed().performClick()
            compose.onNodeWithTag("chart-tools-popup").assertIsDisplayed()
        }
        compose.onNodeWithTag("open-historical-replay").assertIsDisplayed().performClick()
    }

    private fun chartButtons() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[OrderTagButtons]
    private fun clickChartButton(hint: String) {
        val at = assertNotNull(chartButtons()[hint], "Missing chart button $hint; available: ${chartButtons().keys}").center
        compose.onNodeWithTag("trading-chart").performMouseInput { click(at) }
    }
    private fun hasPosition() = chartButtons().keys.any { it.startsWith("平仓 ") }
    private fun closePosition() = clickChartButton(chartButtons().keys.first { it.startsWith("平仓 ") })
    private fun awaitReplay() {
        try { compose.waitUntil(10_000) { compose.onAllNodesWithTag("review-order").fetchSemanticsNodes().isNotEmpty() } }
        catch (error: Throwable) {
            val dialog = compose.onAllNodesWithTag("historical-replay").fetchSemanticsNodes().size
            val loading = compose.onAllNodesWithText("正在准备历史数据…").fetchSemanticsNodes().size
            val missing = compose.onAllNodesWithText("当前图表没有足够的历史 K 线，请等待数据加载后重试。").fetchSemanticsNodes().size
            throw AssertionError("Replay not ready: dialog=$dialog loading=$loading missing=$missing", error)
        }
    }

    @Test fun desktopReplayContextMenuResetsToOneHundredTwentyBars() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..200).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .6f)); scroll(-3f) }
        chart.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .6f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-reset").performClick()
        val state = chart.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertEquals("120.0", state.split(';').associate { it.substringBefore(':') to it.substringAfter(':') }["bars"])
    }

    @Test fun secondStepLoadsSupportedHistoryAtTheCurrentReplayTime() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val start = 1_700_000_040_000L
        val bars = (0..3).map { Candle(start + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        val seconds = (0..240).map { Candle(start + it * 1_000L, 10_000, 10_025, 9_975, 10_000) }
        var requested = false
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), secondHistory = true),
            history = { _, frame -> if (frame == Timeframe.ofSeconds(1)) seconds else emptyList() },
            watch = { _, frame -> if (frame == Timeframe.ofSeconds(1)) requested = true }) {} } }
        awaitReplay()
        compose.onNodeWithTag("replay-period-menu").performClick()
        compose.onNodeWithTag("replay-step-1s").assertIsEnabled().performClick()
        compose.onNodeWithTag("replay-period-menu").assertTextContains("1秒")
        assertTrue(requested)
    }

    @Test fun oneMinuteReplayKeepsGridStillAcrossSmallMovesAndShowsABreakout() =
        assertReplayGridFollowsBreakout(Timeframe.M1)

    @Test fun oneSecondReplayKeepsGridStillAcrossSmallMovesAndShowsABreakout() =
        assertReplayGridFollowsBreakout(Timeframe.ofSeconds(1))

    private fun assertReplayGridFollowsBreakout(frame: Timeframe) {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val closes = listOf(10_000L, 10_025L, 9_975L, 10_050L, 12_000L, 12_025L)
        val bars = closes.mapIndexed { i, price ->
            Candle(1_700_000_040_000L + i * frame.millis, price, price + 25, price - 25, price)
        }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, frame, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), secondHistory = true)) {} } }
        awaitReplay()
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 MES ${frame.label}")
        val chart = compose.onNodeWithTag("trading-chart")
            .assert(hasContentDescription("回放 · MES · ${frame.label}", substring = true))
        val first = chart.chartAxis(1f)
        repeat(3) {
            compose.onNodeWithTag("replay-next").performClick()
            val next = chart.chartAxis(1f)
            assertEquals(first.low, next.low)
            assertEquals(first.high, next.high)
        }
        compose.onNodeWithTag("replay-next").performClick()
        val afterGap = chart.chartAxis(1f)
        assertTrue(afterGap.high > first.high && afterGap.high >= 12_025)
    }

    @Test fun replayIntervalsShareLiveSettingsWithoutRestartingTheSimulation() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        compose.setContent { TradingScreen(runtime) }
        openReplayFromToolbar()
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        awaitReplay()
        compose.onNodeWithTag("replay-next").performClick()
        val replayMenu = hasTestTag("interval-menu") and hasAnyAncestor(hasTestTag("historical-replay"))
        compose.onNode(replayMenu).performClick()
        compose.onNodeWithTag("interval-favorite-240").performScrollTo().performClick()
        compose.waitUntil(5_000) { Timeframe.ofMinutes(240) in runtime.chartPreferences.preferences.value.favorites }
        compose.onNodeWithTag("interval-favorite-240").assertContentDescriptionEquals("取消收藏 4小时")
        compose.onNodeWithTag("interval-favorite-240").performClick()
        compose.waitUntil(5_000) { Timeframe.ofMinutes(240) !in runtime.chartPreferences.preferences.value.favorites }
        compose.onNodeWithTag("interval-favorite-240").assertContentDescriptionEquals("收藏 4小时")
        compose.onNodeWithTag("interval-custom-count").performScrollTo().performTextReplacement("7")
        compose.onNodeWithTag("interval-custom-add").performClick()
        compose.waitUntil(5_000) { Timeframe.ofMinutes(7) in runtime.chartPreferences.preferences.value.custom }
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 ${broker.spec.symbol} 7分钟")
        compose.onNode(replayMenu).performClick()
        compose.onNodeWithTag("interval-option-7").assertExists()
        compose.onNodeWithTag("interval-favorite-7").performScrollTo().performClick()
        compose.waitUntil(5_000) { Timeframe.ofMinutes(7) in runtime.chartPreferences.preferences.value.favorites }
        assertTrue(broker.placed.isEmpty(), "Changing replay intervals must not send an order")
    }

    @Test fun replayOrderUsesAvailableHeightAndKeepsTheActionsOutsideTheScrollableFields() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        val panel = compose.onNodeWithTag("replay-side-panel").fetchSemanticsNode().boundsInRoot
        val ticket = compose.onNodeWithTag("replay-order-ticket").fetchSemanticsNode().boundsInRoot
        val fields = compose.onNodeWithTag("order-fields").fetchSemanticsNode().boundsInRoot
        val actions = compose.onNodeWithTag("review-order").fetchSemanticsNode().boundsInRoot
        assertTrue(ticket.bottom > panel.bottom - 30f, "The ticket should use the available panel height")
        assertTrue(fields.bottom <= actions.top + 1f, "Scrolling fields and the order actions must not overlap")
        compose.onNodeWithTag("order-kind-LIMIT").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-tp-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("order-tp").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("review-order").assertIsDisplayed()
        val folder = File(System.getenv("GITHUB_WORKSPACE") ?: ".", "composeApp/build/replay-consistency-ui").also { it.mkdirs() }
        ImageIO.write(compose.onNodeWithTag("replay-side-panel").captureToImage().toAwtImage(), "png", File(folder, "replay-order.png"))
    }

    @Test fun replayShowsTheFirstBarOnlyAfterSteppingWhenThereIsNoWarmup() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bar = Candle(1_700_000_040_000L, 10_000, 10_025, 9_975, 10_000)
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, listOf(bar), emptyList(), startTimeMs = bar.timeMs)) {} } }
        awaitReplay()
        val start = com.unitrading.chart.crosshairTimeLabel(bar.timeMs, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
        compose.onNodeWithTag("replay-clock").assertTextEquals(start)
        compose.onNodeWithText("点击播放或前进一步显示首根 K 线").assertExists()
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-clock").assertTextEquals(start)
        compose.onNodeWithText("点击播放或前进一步显示首根 K 线").assertDoesNotExist()
        compose.onNodeWithTag("replay-next").assertIsNotEnabled()
    }

    @Test fun spaceAdvancesOnlyTheFocusedReplayAndNeverWhileEditing() {
        val market = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        val start = requireNotNull(com.unitrading.chart.parseChartTime("2026-07-06 14:30", "UTC"))
        val bars = List(4) { Candle(start + it * Timeframe.M1.millis, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme {
            HistoricalReplayDialog(ReplayInput(market, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList())) {}
        } }
        awaitReplay()
        fun space() = compose.onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.Spacebar) }
        fun check(minute: Int) = compose.onNodeWithTag("replay-clock").assertTextEquals("2026-07-06 周一 22:$minute")
        check(30)
        space()
        check(31)
        compose.onNodeWithTag("order-quantity").performScrollTo().requestFocus()
        space()
        check(31)
        val chart = compose.onNodeWithTag("trading-chart")
        chart.requestFocus()
        chart.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Spacebar) } }
        check(31)
        space()
        check(32)
        compose.onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        space()
        compose.onNodeWithTag("replay-fullscreen").performScrollTo().performClick()
        check(33)
        space()
        check(33)
        compose.onNodeWithTag("replay-next").assertIsNotEnabled()
        compose.onNodeWithTag("replay-confirm-order").assertDoesNotExist()
    }

    @Test fun changingTheReplayClockZoneKeepsTheCurrentBarAndNextStep() {
        val market = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        val start = requireNotNull(com.unitrading.chart.parseChartTime("2026-07-06 14:30", "UTC"))
        val bars = List(2) { Candle(start + it * Timeframe.M1.millis, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme {
            HistoricalReplayDialog(ReplayInput(market, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                bars, emptyList(), startTimeMs = start)) {}
        } }
        awaitReplay()
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-07-06 周一 22:30")
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-clock-zone").performClick()
        compose.onNodeWithTag("replay-timezone-CHICAGO").performScrollTo().performClick()
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-07-06 周一 09:30")
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-07-06 周一 09:31")
    }

    @Test fun replayClockFollowsLanguageAndZoneAcrossLocalMidnight() {
        val market = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        val start = requireNotNull(com.unitrading.chart.parseChartTime("2026-12-16 16:19", "UTC"))
        val bars = List(2) { Candle(start + it * Timeframe.M1.millis, 10_000, 10_025, 9_975, 10_000) }
        val input = ReplayInput(market, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList(), startTimeMs = start)
        var language by mutableStateOf(UiLanguage.CHINESE)
        compose.setContent {
            CompositionLocalProvider(LocalLanguage provides language) {
                TradingTheme { HistoricalReplayDialog(input) {} }
            }
        }
        awaitReplay()
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-12-17 周四 00:19")
        compose.runOnIdle { language = UiLanguage.ENGLISH }
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-12-17 Thu 00:19")
        compose.onNodeWithTag("replay-clock-zone").performClick()
        compose.onNodeWithTag("replay-timezone-CHICAGO").performScrollTo().performClick()
        compose.onNodeWithTag("replay-clock").assertTextEquals("2026-12-16 Wed 10:19")
    }

    @Test fun continuousHistoryNoticeIsHiddenButErrorsRemainVisible() {
        assertEquals(null, visibleReplayHistoryError("@MCL：券商连续历史的拼接或复权规则未确认"))
        assertEquals("读取历史失败", visibleReplayHistoryError("@MCL：券商连续历史的拼接或复权规则未确认；读取历史失败"))
        assertEquals("读取历史失败", visibleReplayHistoryError("读取历史失败"))
    }

    @Test fun replayRestartConfirmsAndSavesSettledPositionsAtTheSameStart() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..5).map { i -> Candle(replayOrderStartMs + i * 60_000L, 10_000 + i * 25L,
            10_025 + i * 25L, 9_975 + i * 25L, 10_000 + i * 25L) }
        val records = com.unitrading.app.ReplayRecords(MemorySnapshotStore())
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), startTimeMs = bars[1].timeMs), records = records) {} } }
        awaitReplay()
        val start = com.unitrading.chart.crosshairTimeLabel(bars[1].timeMs, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
        compose.onNodeWithTag("replay-clock").assertTextEquals(start)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-reset").performClick()
        compose.onNodeWithText("重新开始回放？").assertExists()
        compose.onNodeWithTag("replay-confirm-reset").performClick()
        compose.onNodeWithText("是否保存本次回放？").assertExists()
        compose.onNodeWithTag("replay-restart-save").performClick()
        compose.onNodeWithTag("replay-clock").assertTextEquals(start)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle {
            val saved = records.list().single()
            assertEquals(bars[1].timeMs, saved.startedAtMs)
            assertEquals(bars[2].timeMs, saved.trades.single().closedAtMs)
            assertEquals("重新开始回放平仓", saved.trades.single().reason)
        }
    }

    @Test fun fifteenMinuteUpdatesStillProcessIntermediateStopLoss() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        // Enter at 20:12 UTC. The stop at 20:22 belongs to the next quarter hour.
        val bars = (0..20).map { index -> Candle(replayOrderStartMs + index * Timeframe.M1.millis,
            10_000, 10_025, if (index == 10) 9_900 else 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M15, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), rawFrame = Timeframe.M1)) {} } }
        awaitReplay()
        compose.onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl").performTextClearance()
        compose.onNodeWithTag("order-sl").performTextInput("99.50")
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").performClick()
        compose.onNodeWithTag("replay-period-menu").performClick()
        compose.onNodeWithTag("replay-step-15").performScrollTo().performClick()
        compose.onNodeWithTag("replay-next").performClick()
        fun assertMinute(index: Int) {
            compose.onNodeWithTag("replay-clock").assertTextEquals(
                com.unitrading.chart.crosshairTimeLabel(bars[index].timeMs, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId))
        }
        assertMinute(2) // 20:14 is the last minute of the partial candle.
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 0 笔", substring = true)
        compose.onNodeWithTag("replay-next").performClick()
        assertMinute(17) // 20:29. Process the stop even though the last close has recovered.
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
        compose.onNodeWithTag("replay-realized").assertTextContains("-2.50", substring = true)
    }

    @Test fun replayObjectTreeActuallyHidesShowsAndDeletesIndicators() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, listOf(IndicatorConfig("replay-ma", IndicatorKind.MA)))) {} } }
        awaitReplay()
        compose.onNodeWithTag("order-estimates-toggle").assertDoesNotExist()
        compose.onNodeWithTag("order-estimates").assertDoesNotExist()
        compose.onNodeWithText("按当前报价估算，成交价可能变化。").assertDoesNotExist()
        val chart = compose.onNodeWithTag("trading-chart")
        val chartSize = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(chartSize.width * .7f, chartSize.height * .7f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        compose.onNodeWithTag("object-indicator-visibility-replay-ma").performScrollTo().assertContentDescriptionEquals("隐藏").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("object-indicator-visibility-replay-ma") and hasContentDescription("显示")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("object-indicator-visibility-replay-ma").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("object-indicator-visibility-replay-ma") and hasContentDescription("隐藏")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("object-layer-menu-indicator:replay-ma").performClick()
        compose.onNodeWithTag("object-layer-front-indicator:replay-ma").performClick()
        compose.onNodeWithTag("object-layer-menu-indicator:replay-ma").performClick()
        compose.onNodeWithTag("object-layer-back-indicator:replay-ma").performClick()
        compose.onNodeWithTag("object-indicator-delete-replay-ma").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("object-indicator-replay-ma").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("指标 · 0").assertExists()
    }

    @Test fun replayObjectTreeHidesAndDeletesDrawings() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        compose.onNodeWithTag("drawing-group-TREND").performClick()
        val chart = compose.onNodeWithTag("trading-chart")
        val chartSize = chart.fetchSemanticsNode().size
        chart.performMouseInput { click(Offset(chartSize.width * .3f, chartSize.height * .4f)); click(Offset(chartSize.width * .5f, chartSize.height * .5f)) }
        chart.performMouseInput { moveTo(Offset(chartSize.width * .7f, chartSize.height * .75f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        compose.onNodeWithText("绘图 · 1").assertExists()
        fun item(label: String) = compose.onNode(hasContentDescription(label) and hasAnyAncestor(hasTestTag("chart-object-tree")))
        item("隐藏").performClick()
        item("显示").assertExists().performClick()
        item("删除").performClick()
        compose.onNodeWithText("绘图 · 0").assertExists()
    }

    @Test fun replayObjectTreeUsesParsedPineTitlesForVisibleAndHiddenIndicators() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        val indicators = listOf(
            IndicatorConfig("fvg", IndicatorKind.PINE, pineSource = "indicator(\"FVG\", overlay=true)\nplot(close)"),
            IndicatorConfig("ict", IndicatorKind.PINE, visible = false,
                pineSource = "indicator(shorttitle=\"ICT\", title=\"ICT Structure\", overlay=true)\nplot(close)"),
        )
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, indicators)) {} } }
        awaitReplay()
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .7f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-objects").performScrollTo().performClick()
        val fvg = hasText("FVG") and hasAnyAncestor(hasTestTag("object-indicator-fvg"))
        val ict = hasText("ICT") and hasAnyAncestor(hasTestTag("object-indicator-ict"))
        compose.waitUntil(5_000) { compose.onAllNodes(ict).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(fvg).assertExists()
        compose.onNode(ict).assertExists()
    }

    @Test fun defaultReplayClosesAtTheCutoffAndBlocksNewOrders() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val start = java.time.Instant.parse("2026-01-05T21:57:00Z").toEpochMilli()
        val bars = (0..3).map { Candle(start + it * 60_000, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), skipConfirmation = true)) {} } }
        awaitReplay()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 1 笔", substring = true)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.onNodeWithText("当前处于禁止过夜限制时段").assertExists()
    }

    @Test fun replayTradesOnlyLocallyAndAppliesStopOnNextBar() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0, quantityUnit = "张")
        val bars = listOf(Candle(replayOrderStartMs, 10_000, 10_025, 9_975, 10_000),
            Candle(replayOrderStartMs + 60_000, 10_000, 10_075, 9_925, 10_000),
            Candle(replayOrderStartMs + 120_000, 90_000, 90_025, 89_975, 90_000))
        compose.setContent { TradingTheme { Box(Modifier.fillMaxSize()) { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList())) {} } } }
        awaitReplay()
        val chart = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
        assertTrue(chart.getValue("high").toDouble() < 50_000, "Future bars must not enter the visible chart scale")
        compose.onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl").performTextClearance()
        compose.onNodeWithTag("order-sl").performTextInput("99.50")
        compose.onNodeWithTag("order-tp-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-tp").performTextClearance()
        compose.onNodeWithTag("order-tp").performTextInput("100.50")
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 0 笔", substring = true)
        fun chartHistory() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription].substringAfter(";history:").substringBefore(';')
        assertTrue(chartHistory() == "1")
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
        compose.onNodeWithTag("replay-realized").assertTextContains("-2.50", substring = true)
        compose.onNodeWithTag("replay-daily-pnl").assertTextContains("-2.50", substring = true)
        assertTrue(chartHistory() == "1")
        fun toggleTradeMarks() {
            compose.onNodeWithTag("drawing-hide-menu").performScrollTo().performClick()
            compose.onNodeWithTag("drawing-hide-history").performClick()
        }
        toggleTradeMarks()
        assertTrue(chartHistory() == "0")
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
        toggleTradeMarks()
        assertTrue(chartHistory() == "1")
        compose.onNodeWithTag("replay-history-toggle").performClick()
        assertTrue(chartHistory() == "0")
        compose.onNodeWithTag("replay-history-toggle").performClick()
        assertTrue(chartHistory() == "1")
    }

    @Test fun replayDrawingMenuSharesGlobalDrawingsAndOrdersOnlyInReplay() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        compose.setContent { TradingScreen(runtime) }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-${broker.accounts.first().id}").performClick()
        openReplayFromToolbar()
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().performClick()
        awaitReplay()
        // A single flat replay bar can snap the drawing to the current quote, filling it
        // immediately. Advance into the second 5m bar to place a genuinely resting order.
        repeat(6) { compose.onNodeWithTag("replay-next").performClick() }
        val toolbarMenu = hasTestTag("drawing-group-FORECAST-menu") and hasAnyAncestor(hasTestTag("historical-replay"))
        compose.onNode(toolbarMenu).performScrollTo().performClick()
        compose.onNodeWithTag("drawing-tool-LONG_POSITION").performClick()
        val chart = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("historical-replay")))
        val size = chart.fetchSemanticsNode().size
        val at = Offset(size.width * .58f, size.height * .75f)
        chart.performMouseInput { moveTo(at); click() }
        compose.waitForIdle()
        compose.onNode(hasTestTag("drawing-bar") and hasAnyAncestor(hasTestTag("historical-replay"))).assertExists()
        // Find a solid interior point of the red stop area in the rendered chart. Autoscaling and
        // the side panel can move a newly placed drawing away from its original click position.
        val pixels = chart.captureToImage().toPixelMap()
        fun isStopFill(x: Int, y: Int): Boolean {
            val c = pixels[x, y]
            return c.red > .16f && c.red > c.green * 1.7f && c.red > c.blue * 1.4f && c.green < .2f && c.blue < .2f
        }
        val inside = (pixels.height / 5 until pixels.height * 9 / 10 step 3).asSequence().flatMap { y ->
            (pixels.width / 3 until pixels.width * 4 / 5 step 3).asSequence().map { x -> x to y }
        }.firstOrNull { (x, y) -> isStopFill(x, y) && isStopFill(x + 4, y) && isStopFill(x, y + 4) }
            ?.let { (x, y) -> Offset(x.toFloat(), y.toFloat()) }
            ?: throw AssertionError("No rendered stop area found")
        chart.performMouseInput { moveTo(inside); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.waitForIdle()
        val diagnostic = File("../artifacts/replay-drawing-debug.png").also { it.parentFile.mkdirs() }
        ImageIO.write(compose.onNodeWithTag("historical-replay").captureToImage().toAwtImage(), "png", diagnostic)
        if (compose.onAllNodesWithTag("drawing-menu-create-order").fetchSemanticsNodes().isEmpty()) {
            val roots = compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().size
            throw AssertionError("Drawing menu absent; roots=$roots; " + compose.onAllNodes(isRoot(), useUnmergedTree = true).onLast().printToString())
        }
        compose.onNodeWithTag("drawing-menu-icon-create-order", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("drawing-menu-sync-GLOBAL").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.drawings.drawings.any { it.tool == com.unitrading.chart.drawing.DrawingTool.LONG_POSITION } }
        chart.performMouseInput { moveTo(inside); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.waitForIdle()
        compose.onNodeWithTag("drawing-menu-create-order").performScrollTo().performClick()
        compose.onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        compose.onNodeWithTag("replay-pending-list").assertExists()
        assertTrue(broker.placed.isEmpty(), "A replay drawing must never submit to the broker")
    }

    @Test fun openingReplayFromConnectedWorkspaceNeverSendsBrokerOrders() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = true).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        compose.setContent { TradingScreen(runtime) }
        compose.onNodeWithTag("quick-account-picker").performClick()
        compose.onNodeWithTag("quick-login-${broker.descriptor.id}").performClick()
        compose.onNodeWithTag("quick-account-${broker.accounts.first().id}").performClick()
        openReplayFromToolbar()
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().assertTextContains("开始回放").performClick()
        awaitReplay()
        compose.onNodeWithTag("replay-next").performClick()
        compose.onNodeWithTag("replay-setup").assertDoesNotExist()
        compose.onNodeWithTag("replay-minute-history-${broker.spec.symbol}").assertDoesNotExist()
        compose.onNodeWithTag("replay-header-logo").assertDoesNotExist()
        compose.onNodeWithTag("replay-close").assertContentDescriptionEquals("关闭回放")
        compose.onNodeWithTag("replay-controls").assert(hasAnyDescendant(hasTestTag("replay-play")))
        compose.onNodeWithTag("replay-controls").assert(hasAnyDescendant(hasTestTag("replay-reset")))
        compose.onNodeWithTag("replay-account-strip").assertExists()
        val controlsBottom = compose.onNodeWithTag("replay-controls").fetchSemanticsNode().boundsInRoot.bottom
        val stripTop = compose.onNodeWithTag("replay-account-strip").fetchSemanticsNode().boundsInRoot.top
        assertTrue(stripTop >= controlsBottom, "Account status must be below the replay controls")
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        compose.onNodeWithTag("replay-next").performClick()
        assertTrue(broker.placed.isEmpty(), "Replay must never use the connected broker account")
    }

    @Test fun setupRestrictsReplaySymbolsAndUsesTheRequestedDates() {
        val broker = OfflineOrderBroker(replaySymbols = true)
        val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false).apply { paused.value = true; replayHistoryArchive = broker.replayArchive }
        compose.setContent { TradingScreen(runtime) }
        openReplayFromToolbar()
        compose.onNodeWithTag("replay-range-start").performScrollTo().performClick()
        compose.onNodeWithTag("replay-calendar-next-month").performClick()
        compose.onNodeWithTag("replay-calendar-next-year").assertIsNotEnabled()
        compose.onNodeWithTag("replay-calendar-2026-12-04").assertIsNotEnabled()
        compose.onNodeWithTag("replay-calendar-2026-12-02").performClick()
        compose.onNodeWithTag("replay-range-end").performScrollTo().performClick()
        compose.onNodeWithTag("replay-calendar-2026-12-03").assertIsEnabled().performClick()
        compose.onNode(hasTestTag("interval-menu") and hasAnyAncestor(hasTestTag("replay-setup"))).assertDoesNotExist()
        compose.onNodeWithTag("replay-rule-row").performScrollTo().assertExists()
        val ruleY = listOf("replay-daily-soft", "replay-daily-hard", "replay-drawdown-STATIC", "replay-drawdown-EOD", "replay-drawdown-TDD")
            .map { compose.onNodeWithTag(it).fetchSemanticsNode().positionInRoot.y }
        assertTrue(ruleY.max() - ruleY.min() < 2f, "Daily loss and drawdown choices should share one row")
        compose.onNodeWithTag("replay-overnight-allow").performScrollTo().assertIsOff()
        compose.onNodeWithTag("replay-overnight-cutoff").assertExists()
        compose.onNodeWithTag("replay-overnight-allow").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("replay-overnight-cutoff").assertDoesNotExist()
        compose.onNodeWithTag("replay-use-cache").performScrollTo().assertIsOn().performClick().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("replay-risk-row").performScrollTo().assertExists()
        val y = listOf("replay-target-amount", "replay-daily-loss", "replay-total-loss", "replay-consistency").map { compose.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot.top }
        assertTrue(y.max() - y.min() < 2f, "Risk fields should appear in one row on desktop")
        compose.onNodeWithTag("replay-assets").performScrollTo().performClick()
        compose.onNodeWithTag("replay-assets-panel").assertExists()
        compose.onNodeWithTag("replay-select-OTHRZ6").assertDoesNotExist()
        compose.onNodeWithTag("replay-select-@TEST").assertDoesNotExist()
        compose.onNodeWithTag("replay-select-${broker.other.symbol}").performScrollTo().performClick()
        compose.onNodeWithTag("replay-begin").assertIsDisplayed().assertTextContains("开始回放").performClick()
        awaitReplay()
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 ${broker.spec.symbol} 5分钟")
        compose.onNode(hasTestTag("chart-layers") and hasAnyAncestor(hasTestTag("historical-replay"))).assertDoesNotExist()
        compose.onNodeWithTag("replay-history-toggle").assertExists()
        compose.onNode(hasTestTag("interval-menu") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        compose.onNodeWithTag("interval-option-3").performScrollTo().performClick()
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 ${broker.spec.symbol} 3分钟")
        compose.onNode(hasTestTag("chart-symbol") and hasAnyAncestor(hasTestTag("historical-replay"))).performClick()
        compose.onNodeWithTag("symbol-option-${broker.spec.symbol}").assertExists()
        compose.onNodeWithTag("symbol-option-${broker.other.symbol}").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("replay-chart-main").fetchSemanticsNodes().any {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { value -> value.contains(broker.other.symbol) } == true
        } }
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun replayAxisMenuRetainsSelectionsAndRightClickUsesLocalConfirmation() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0, quantityUnit = "张")
        val bars = (0..30).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M15, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), rawFrame = Timeframe.M1)) {} } }
        awaitReplay()
        compose.onNodeWithTag("replay-period-menu").performClick()
        compose.onNodeWithTag("replay-step-1").assertExists()
        compose.onNodeWithTag("replay-step-5").assertExists()
        compose.onNodeWithTag("replay-step-15").assertIsEnabled()
        compose.onNodeWithTag("replay-step-1").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕", substring = true).performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕").assertIsSelected().performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("自动适应屏幕", substring = true).assertExists()
        compose.onNodeWithText("自动适应屏幕").assertIsNotSelected()
        compose.onNodeWithTag("axis-menu-labels").performScrollTo().performClick()
        compose.onNodeWithTag("axis-menu-colors").performClick()
        compose.onNodeWithTag("axis-color-countdown").assertExists()
        compose.onNodeWithTag("axis-colors-close").performClick()
        compose.onNodeWithTag("price-axis-menu-button").performClick()
        compose.onNodeWithText("反转价格轴", substring = true).performClick()
        compose.onNodeWithText("反转价格轴", substring = true).assertIsSelected()
        compose.onNodeWithText("常规", substring = true).performClick()
        val chart = compose.onNodeWithTag("trading-chart")
        val chartSize = chart.fetchSemanticsNode().size
        chart.performMouseInput {
            moveTo(Offset(chartSize.width * .7f, chartSize.height * .65f)); press(MouseButton.Secondary); release(MouseButton.Secondary)
        }
        for ((tag, label) in mapOf("plot-reset" to "重置图表视图", "plot-menu-BUY-MARKET" to "买入市价",
            "plot-remove-indicators" to "个指标", "plot-remove-drawings" to "个绘图")) {
            val row = compose.onNode(hasText(label, substring = true) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
            row.assertMenuFontSize(14.sp)
            row.assertMenuSingleLine()
        }
        compose.onNodeWithTag("plot-stop-limit-unavailable").assertDoesNotExist()
        compose.onNodeWithText("Alt + Shift + S", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("plot-menu-SELL-LIMIT").assertExists()
        compose.onNodeWithTag("plot-settings").assertDoesNotExist()
        compose.onNodeWithTag("plot-menu-BUY-MARKET").performClick()
        compose.onNodeWithTag("replay-confirm-order").assertDoesNotExist()
        compose.onNodeWithTag("order-side-BUY").assertIsSelected()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        assertTrue(hasPosition())
        assertFalse("提交买入订单" in chartButtons(), "Accepted orders must clear the draft")
        compose.onNodeWithText("模拟持仓").assertDoesNotExist()
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithText("回放分析").assertExists()
    }

    @Test fun rightClickCanSubmitDirectlyWhenConfirmationIsSkipped() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..3).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), skipConfirmation = true)) {} } }
        awaitReplay()
        val chart = compose.onNodeWithTag("trading-chart")
        val chartSize = chart.fetchSemanticsNode().size
        chart.performMouseInput {
            moveTo(Offset(chartSize.width * .7f, chartSize.height * .65f)); press(MouseButton.Secondary); release(MouseButton.Secondary)
        }
        compose.onNodeWithTag("plot-menu-SELL-MARKET").performClick()
        compose.onNodeWithTag("replay-confirm-order").assertDoesNotExist()
        compose.onNodeWithText("模拟持仓").assertDoesNotExist()
        compose.onNodeWithTag("order-side-SELL").assertIsSelected()
        clickChartButton("提交卖出订单")
        assertTrue(hasPosition())
        assertFalse("提交卖出订单" in chartButtons(), "Accepted orders must clear the draft")
    }

    @Test fun replayCloseUsesConfirmationAndRecordsTheClosedTrade() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..3).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("replay-confirm-order").performClick()
        closePosition()
        compose.onNodeWithText("确认平仓").assertIsDisplayed()
        compose.onNodeWithTag("replay-confirm-line").performClick()
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 1 笔", substring = true)
        compose.onNodeWithTag("replay-tab-1").performClick()
        compose.onNodeWithTag("replay-current-report").performClick()
        compose.onNodeWithTag("replay-dashboard").performScrollToNode(hasTestTag("replay-report-trade-count"))
        compose.onNodeWithTag("replay-report-trade-count").assertTextContains("1 笔", substring = true)
    }

    @Test fun replaySplitDeletesAnIndicatorOnlyFromTheTargetChart() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, listOf(IndicatorConfig("initial-ma", IndicatorKind.MA)))) {} } }
        awaitReplay()
        fun layout(name: String) {
            compose.onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
            compose.onNodeWithTag("chart-layout-$name").performClick()
        }
        fun row(id: String) = hasTestTag("indicator-row-initial-ma") and hasAnyAncestor(hasTestTag("replay-chart-$id"))
        layout("TWO_COLUMNS")
        for (id in listOf("main", "split1")) {
            if (compose.onAllNodes(row(id)).fetchSemanticsNodes().isEmpty()) {
                compose.onNode(hasTestTag("indicator-list-toggle") and hasAnyAncestor(hasTestTag("replay-chart-$id"))).performClick()
            }
            compose.onNode(row(id)).assertExists()
        }
        compose.onNode(hasTestTag("indicator-row-delete-initial-ma") and hasAnyAncestor(hasTestTag("replay-chart-split1"))).performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(row("split1")).fetchSemanticsNodes().isEmpty() }
        compose.onNode(row("main")).assertExists()
        layout("SINGLE")
        layout("TWO_COLUMNS")
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(2)
        compose.onNode(row("split1")).assertDoesNotExist()
        compose.onNode(row("main")).assertExists()
    }

    @Test fun replayLayoutHasIndependentFramesAndSessionChoice() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..30).map { Candle(1_700_000_000_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        compose.onNodeWithTag("chart-layout-menu").performScrollTo().performClick()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performClick()
        compose.onAllNodesWithTag("trading-chart").assertCountEquals(2)
        compose.onNodeWithTag("replay-chart-split1").performTouchInput { click(center) }
        compose.onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 MES 1分钟")
        compose.onNodeWithTag("replay-chart-split1").assertContentDescriptionEquals("回放 MES 5分钟")
        compose.onNodeWithTag("chart-session-menu").performScrollTo().performClick()
        compose.onNodeWithTag("chart-session-REGULAR").performClick()
        compose.onNodeWithTag("chart-session-menu").assertTextContains("RTH", substring = true)
        compose.onNodeWithTag("replay-chart-main").performTouchInput { click(center) }
        compose.onNodeWithTag("chart-session-menu").assertTextContains("ETH", substring = true)
    }

    @Test fun missingFineHistoryIsRequestedWithoutClearingSimulatedPosition() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val coarse = (0..3).map { Candle(it * 300_000L, 10_000, 10_025, 9_975, 10_000) }
        val fine = (0..20).map { Candle(it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        var available by mutableStateOf(false)
        var revision by mutableLongStateOf(0)
        val requested = mutableListOf<Pair<String, Timeframe>>()
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M5, false,
            ChartTimeZone.SHANGHAI, coarse, emptyList(), skipConfirmation = true), revision,
            history = { _, frame -> if (available && frame == Timeframe.M1) fine else emptyList() },
            watch = { symbol, frame -> requested.add(symbol to frame) }) {} } }
        awaitReplay()
        compose.onNodeWithTag("review-order").performClick()
        assertTrue(hasPosition())
        compose.onNodeWithTag("interval-inline-1").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(("MES" to Timeframe.M1) in requested); available = true; revision++ }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("replay-period-menu") and hasText("1分")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(hasPosition())
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 MES 1分钟")
    }

    @Test fun missingFiveMinuteHistoryCanRebaseAFifteenMinuteReplay() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val coarse = (0..3).map { Candle(it * 900_000L, 10_000, 10_025, 9_975, 10_000) }
        val fine = (0..20).map { Candle(it * 300_000L, 10_000, 10_025, 9_975, 10_000) }
        var available by mutableStateOf(false)
        var revision by mutableLongStateOf(0)
        val requested = mutableListOf<Pair<String, Timeframe>>()
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M15, false,
            ChartTimeZone.SHANGHAI, coarse, emptyList(), skipConfirmation = true), revision,
            history = { _, frame -> if (available && frame == Timeframe.M5) fine else emptyList() },
            watch = { symbol, frame -> requested.add(symbol to frame) }) {} } }
        awaitReplay()
        compose.onNodeWithTag("review-order").performClick()
        compose.onNodeWithTag("interval-inline-5").performScrollTo().performClick()
        compose.runOnIdle { assertTrue(("MES" to Timeframe.M5) in requested); available = true; revision++ }
        compose.waitUntil(5_000) { compose.onAllNodes(hasTestTag("replay-period-menu") and hasText("5分")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(hasPosition())
        compose.onNodeWithTag("replay-chart-main").assertContentDescriptionEquals("回放 MES 5分钟")
    }

    @Test fun replayCountdownUsesTheEndOfTheCompletedSourceBar() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val start = java.time.Instant.parse("2026-11-24T00:00:00Z").toEpochMilli()
        val bars = (0..6).map { Candle(start + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M5, false,
            ChartTimeZone.SHANGHAI, bars, emptyList(), rawFrame = Timeframe.M1)) {} } }
        awaitReplay()
        fun countdown() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').first { it.startsWith("countdown:") }.substringAfter(':')
        assertEquals("04:00", countdown())
        repeat(4) { compose.onNodeWithTag("replay-next").performClick() }
        assertEquals("00:00", countdown())
        compose.onNodeWithTag("replay-next").performClick()
        assertEquals("04:00", countdown())
    }

    @Test fun replaySidebarTogglesAndChartDraftQuantityCanBeEditedAndSubmitted() {
        val instrument = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
            minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
        val bars = (0..3).map { Candle(replayOrderStartMs + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        compose.setContent { TradingTheme { HistoricalReplayDialog(ReplayInput(instrument, Timeframe.M1, false,
            ChartTimeZone.SHANGHAI, bars, emptyList())) {} } }
        awaitReplay()
        compose.onNodeWithTag("replay-tab-0").performClick()
        compose.onNodeWithTag("replay-side-panel").assertDoesNotExist()
        compose.onNodeWithTag("replay-tab-0").performClick()
        compose.onNodeWithTag("replay-side-panel").assertExists()
        compose.onNodeWithTag("replay-order-collapse").performClick()
        compose.onNodeWithTag("replay-side-panel").assertDoesNotExist()
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .7f, size.height * .65f)); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        compose.onNodeWithTag("plot-menu-BUY-MARKET").performClick()
        compose.onNodeWithTag("replay-side-panel").assertExists()
        clickChartButton("编辑下单数量")
        compose.onNodeWithTag("chart-draft-quantity").performTextReplacement("2")
        compose.onNodeWithContentDescription("关闭数量编辑").performClick()
        compose.onNodeWithTag("order-quantity").assertTextContains("2", substring = true)
        clickChartButton("提交买入订单")
        compose.onNodeWithTag("replay-confirm-order").assertIsDisplayed().performClick()
        assertTrue(chartButtons().keys.any { it.startsWith("平仓 买入 2 ") })
        assertFalse("提交买入订单" in chartButtons())
        assertFalse("编辑下单数量" in chartButtons())
        compose.onNodeWithText("模拟持仓").assertDoesNotExist()
        closePosition()
        compose.onNodeWithTag("replay-confirm-line").performClick()
        compose.onNodeWithTag("replay-trade-count").assertTextContains("成交 1 笔", substring = true)
    }
}
