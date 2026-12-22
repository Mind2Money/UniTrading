package com.unitrading.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.input.key.Key
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingPreferencesController
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.broker.*
import com.unitrading.chart.ReplaySession
import com.unitrading.chart.defaultReplayRiskConfig
import kotlinx.datetime.TimeZone
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ReplayJumpUiTest {
    @get:Rule val compose = createComposeRule()
    private val start = java.time.Instant.parse("2023-09-01T00:59:00Z").toEpochMilli()
    private val mes = Instrument("@MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private fun tap(name: String) = compose.onNodeWithTag(name).performClick()
    private fun clock(value: String) {
        compose.waitUntil(30000) {
            compose.onAllNodes(hasTestTag("replay-clock") and hasText(value, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun open(tablet: Boolean, allowOvernight: Boolean = false, useSession: Boolean = true, frame: Timeframe = Timeframe.H1) {
        // Include previous custom sessions so the filtered chart has history to pan.
        val history = if (frame == Timeframe.H1) (-60 * 1440 until 0 step 30) else (-3 * 1440 until 0)
        val warmup = history.count()
        val bars = (history + (0..(31 * 1440 + 30))).map { Candle(start + it * 60000L, 10000, 10025, 9975, 10000) }
        val session = ReplaySession(540, 660, TimeZone.of("Asia/Shanghai"))
        val window = ReplayMinuteWindow(CandleHistorySpan(bars.first().timeMs, bars.last().timeMs + 60000),
            ReplayHistoryPage(bars.take(warmup)), ReplayHistoryPage(bars.drop(warmup).take(5000), true), session = session.takeIf { useSession })
        val input = ReplayInput(mes, frame, false, ChartTimeZone.SHANGHAI, window.candles, emptyList(),
            rawFrame = Timeframe.M1, skipConfirmation = true, riskConfig = defaultReplayRiskConfig().copy(allowOvernight = allowOvernight), minuteReplay = true, startTimeMs = start, minuteWindows = mapOf(mes.symbol to window))
        compose.setContent { TradingTheme {
            HistoricalReplayDialog(input, tablet = tablet, minutePage = { _, from, _, _, limit ->
                val page = bars.dropWhile { it.timeMs < from }.take(limit)
                ReplayHistoryPage(page, page.last() != bars.last())
            }) {}
        } }
        clock(if (useSession) "09:00" else "08:59")
        compose.onNodeWithTag("replay-header").assertDoesNotExist()
    }
    @Test fun holdShortcutCanBeSavedIndependentlyOfTradingKeys() {
        val store = MemorySnapshotStore()
        val prefs = TradingPreferencesController(store)
        val navigation = SettingsNavigation()
        compose.setContent { TradingTheme { ShortcutEditor(prefs, navigation) } }
        compose.onNodeWithTag("shortcut-replay-enable").assertIsOff().performClick()
        compose.onNodeWithTag("shortcut-replay-record").assertTextContains("Space").performClick()
        compose.onAllNodes(isRoot()).onLast().performKeyInput { pressKey(Key.F8) }
        compose.onNodeWithTag("shortcut-replay-record").assertTextContains("F8")
        tap("shortcuts-save")
        compose.waitUntil(5000) { prefs.preferences.value.effectiveShortcuts.replayHoldEnabled }
        val restored = TradingPreferencesController(store).preferences.value
        assertTrue(!restored.keyboardTrading && restored.effectiveShortcuts.replayHoldEnabled)
        assertEquals("F8", restored.effectiveShortcuts.replayHoldKey)
    }

    private fun hold(key: Key, binding: String?, repeats: Boolean, blur: Boolean = false) {
        val bars = List(30) { Candle(start + it * 60000L, 10000, 10025, 9975, 10000) }
        compose.setContent { TradingTheme {
            HistoricalReplayDialog(ReplayInput(mes, Timeframe.M1, false, ChartTimeZone.SHANGHAI, bars, emptyList()),
                replayHoldKey = binding) {}
        } }
        clock("08:59")
        val chart = compose.onNodeWithTag("trading-chart")
        chart.requestFocus()
        val root = compose.onAllNodes(isRoot()).onLast()
        fun time() = compose.onNodeWithTag("replay-clock").fetchSemanticsNode().config[SemanticsProperties.Text].first().text
        compose.mainClock.autoAdvance = false
        try {
            root.performKeyInput { keyDown(key) }
            compose.mainClock.advanceTimeBy(160)
            assertTrue(time().endsWith("09:00"), time())
            compose.mainClock.advanceTimeBy(600)
            val reached = time()
            assertEquals(repeats, !reached.endsWith("09:00"), reached)
            if (blur) compose.onNodeWithTag("order-quantity").requestFocus()
            else root.performKeyInput { keyUp(key) }
            compose.mainClock.advanceTimeBy(550)
            assertEquals(reached, time())
            if (blur) root.performKeyInput { keyUp(key) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
    @Test fun spaceWithFocusedPeriodButtonStepsWithoutOpeningTheMenu() {
        open(false, useSession = false, frame = Timeframe.M1)
        tap("replay-next") // Reveal the first minute at the requested start time.
        val button = compose.onNodeWithTag("replay-period-menu")
        button.performScrollTo().requestFocus()
        button.assertIsFocused().performKeyInput { pressKey(Key.Spacebar) }
        compose.onNodeWithTag("replay-auto-step").assertDoesNotExist()
        clock("09:00")
        button.performClick()
        compose.onNodeWithTag("replay-auto-step").assertExists()
        tap("replay-step-${Timeframe.M1.id}")
        button.requestFocus()
        button.assertIsFocused().performKeyInput { pressKey(Key.Spacebar) }
        compose.onNodeWithTag("replay-auto-step").assertDoesNotExist()
        clock("09:01")
    }

    @Test fun customRthSurvivesElectronicToggleAndCanStepOutsideChicagoHours() {
        open(false, frame = Timeframe.M1)
        val menu = compose.onNodeWithTag("chart-session-menu")
        menu.performScrollTo().assertTextContains("09:00–11:00", substring = true).performClick()
        compose.onNodeWithTag("chart-session-REGULAR").assertTextContains("Asia/Shanghai", substring = true)
        tap("chart-session-ELECTRONIC")
        menu.assertTextContains("ETH").performClick()
        tap("chart-session-REGULAR")
        menu.assertTextContains("09:00–11:00", substring = true)
        tap("replay-next")
        tap("replay-next")
        clock("09:01")
        compose.onNodeWithTag("review-order").assertIsEnabled()
    }

    @Test fun spaceIsSingleStepByDefault() = hold(Key.Spacebar, null, false)
    @Test fun enabledSpaceStopsOnRelease() = hold(Key.Spacebar, "Space", true)
    @Test fun remappedSpaceDoesNotRepeat() = hold(Key.Spacebar, "F8", false)
    @Test fun customHoldStopsWhenEditing() = hold(Key.F8, "F8", true, blur = true)

    private fun offset() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].substringAfter("offset:").substringBefore(';').toDouble()
    private fun chartValue(field: String) = compose.onNodeWithTag("trading-chart").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].substringAfter("$field:").substringBefore(';').toDouble()

    private fun navigateAfterJump() {
        val chart = compose.onNodeWithTag("trading-chart")
        val before = chartValue("bars")
        chart.performMouseInput { moveTo(center); scroll(-3f) }
        assertTrue(chartValue("bars") < before, "Wheel zoom must work after landing")
        val zoom = chartValue("bars")
        chart.performMouseInput {
            moveTo(center); press()
            repeat(5) { moveBy(Offset(width / 20f, 0f)) }
            release()
        }
        assertTrue(offset() > 0.0, "Mouse drag must leave the replay edge")
        val history = chartValue("windowStart")
        tap("replay-next")
        compose.waitForIdle()
        assertEquals(history, chartValue("windowStart"), .01, "A new bar must not pull a panned view forward")
        assertEquals(zoom, chartValue("bars"), .01)
        chart.performMouseInput { moveTo(center); scroll(1f) }
        assertTrue(chartValue("bars") > zoom, "Zoom out must work in history")
        val previous = offset()
        panBack()
        assertTrue(offset() > previous, "Touch drag must still work")
    }

    private fun panBack() {
        compose.onNodeWithTag("trading-chart").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(width / 16f, 0f)) }
            up()
        }
        assertTrue(offset() > 0.0)
    }

    @Test fun dateAndSessionSeekFollowNewestBarAfterPanning() {
        open(false, frame = Timeframe.M1)
        panBack()
        tap("replay-jump-date")
        tap("replay-calendar-2023-09-04")
        clock("2023-09-04")
        clock("09:00")
        assertEquals(0.0, offset())
        navigateAfterJump()
        tap("replay-next")
        clock("09:01")
    }

    @Test fun jumpAcrossPagesAndReset() {
        open(false)
        tap("replay-jump-date")
        tap("replay-calendar-next-month")
        tap("replay-calendar-2023-10-01")
        clock("2023-10-01")
        tap("replay-jump-date")
        compose.onNodeWithTag("replay-calendar-prev-month").assertIsNotEnabled()
        compose.onNodeWithTag("replay-calendar-2023-10-01").assertIsNotEnabled()
        compose.onNodeWithText("取消").performClick()
        tap("replay-reset")
        tap("replay-confirm-reset")
        tap("replay-restart-discard")
        clock("2023-09-01")
    }
    @Test fun dateJumpWithoutSessionStopsAtMidnight() {
        open(false, useSession = false)
        tap("replay-jump-date")
        tap("replay-calendar-2023-09-03")
        clock("2023-09-03")
        clock("00:00")
    }

    @Test fun overnightAllowedKeepsTradeOpenDuringJump() {
        open(false, allowOvernight = true)
        tap("replay-next")
        tap("review-order")
        tap("replay-jump-date")
        tap("replay-calendar-2023-09-03")
        clock("2023-09-03")
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 0 笔", substring = true)
    }

    @Test fun tabletSession() {
        open(true)
        tap("replay-jump-date")
        tap("replay-calendar-2023-09-12")
        clock("2023-09-12")
        tap("replay-period-menu")
        compose.onNodeWithTag("replay-step-${Timeframe.H1.id}").performScrollTo().performClick()
        tap("replay-next")
        clock("09:59")
        panBack()
        tap("review-order")
        tap("replay-next")
        clock("2023-09-13")
        clock("09:00")
        assertEquals(0.0, offset())
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 1 笔", substring = true)
        clock("09:00")
        navigateAfterJump()
    }
}
