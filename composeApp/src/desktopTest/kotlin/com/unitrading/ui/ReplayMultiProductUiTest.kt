package com.unitrading.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.REPLAY_MINUTE_BATCH
import com.unitrading.app.ReplayHistoryPage
import com.unitrading.app.ReplayRecords
import com.unitrading.broker.Candle
import com.unitrading.broker.CandleHistorySpan
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.OrderTagButtons
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class ReplayMultiProductUiTest {
    @get:Rule val compose = createComposeRule()
    private val start = replayOrderStartMs + 2 * Timeframe.M1.millis
    private val minute = Timeframe.M1.millis
    private val mes = Instrument("@MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private val mcl = mes.copy(symbol = "@MCL", name = "MCL", tickSize = 1, tickValueMicrosPerLot = 1_000_000)
    private val records = ReplayRecords(MemorySnapshotStore())

    private fun series(price: Long, last: Int) = (-100..last).map { i ->
        Candle(start + i * minute, price, price + 25, if (price == 10_000L && i == 1) 9_925 else price - 25, price)
    }

    private fun openReplay(
        instruments: List<Instrument> = listOf(mes, mcl),
        earliest: Long? = null,
        last: Int = 12,
        replayStart: Long = start,
        moreUntil: Long? = null,
        barsFor: ((Instrument) -> List<Candle>)? = null,
        minutePage: ReplayMinuteLoader? = null,
    ) {
        val windows = instruments.associate { instrument ->
            val bars = barsFor?.invoke(instrument) ?: series(if (instrument == mes) 10_000 else 7_500, last)
            instrument.symbol to ReplayMinuteWindow(
                CandleHistorySpan(earliest ?: bars.first().timeMs, moreUntil ?: (bars.last().timeMs + minute)),
                ReplayHistoryPage(bars.takeWhile { it.timeMs < replayStart }),
                ReplayHistoryPage(bars.dropWhile { it.timeMs < replayStart }, hasMore = moreUntil != null),
            )
        }
        compose.setContent { TradingTheme {
            HistoricalReplayDialog(ReplayInput(mes, Timeframe.M5, false, ChartTimeZone.SHANGHAI,
                windows.getValue(mes.symbol).candles, emptyList(), rawFrame = Timeframe.M1, instruments = instruments,
                skipConfirmation = true, minuteReplay = true, startTimeMs = replayStart, minuteWindows = windows),
                records = records, minutePage = minutePage) {}
        } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("replay-next").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(tag: String) = compose.onNodeWithTag(tag).performClick()
    private fun pane(id: String) = compose.onNodeWithTag("replay-chart-$id")
    private fun chart(id: String) = compose.onNode(hasTestTag("trading-chart") and hasAnyAncestor(hasTestTag("replay-chart-$id")))
    private fun activate(id: String) {
        chart(id).performMouseInput { moveTo(Offset(width * .5f, height * .55f)); press(); release() }
    }
    private fun changePeriod(frame: Timeframe) {
        tap("interval-menu")
        compose.onNodeWithTag("interval-option-${frame.id}").performScrollTo().performClick()
    }
    private fun changeSymbol(spec: Instrument) {
        tap("chart-symbol")
        tap("symbol-option-${spec.symbol}")
    }
    private fun hasPosition(id: String) = chart(id).fetchSemanticsNode().config[OrderTagButtons].keys.any { it.startsWith("平仓 ") }

    @Test fun layoutLinksSymbolAndIntervalFromTheSelectedReplayPaneAndCanUnlinkThem() {
        openReplay()
        tap("chart-layout-menu")
        tap("chart-layout-TWO_COLUMNS")
        activate("split1")
        changePeriod(Timeframe.M1)
        pane("main").assertContentDescriptionEquals("回放 @MES 5分钟")
        tap("chart-layout-menu")
        compose.onNodeWithTag("chart-sync-interval").performScrollTo().assertIsOff().performClick().assertIsOn()
        pane("main").assertContentDescriptionEquals("回放 @MES 1分钟")
        compose.onNodeWithTag("chart-sync-symbol").performScrollTo().assertIsOff().performClick().assertIsOn()
        pane("main").assertContentDescriptionEquals("回放 @MCL 1分钟")
        compose.onNodeWithTag("chart-layout-THREE_TOP").performScrollTo().performClick()
        pane("split2").assertContentDescriptionEquals("回放 @MCL 1分钟")
        changeSymbol(mes)
        changePeriod(Timeframe.M15)
        for (id in listOf("main", "split1", "split2")) pane(id).assertContentDescriptionEquals("回放 @MES 15分钟")
        tap("chart-layout-menu")
        compose.onNodeWithTag("chart-sync-symbol").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("chart-sync-interval").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("chart-layout-TWO_COLUMNS").performScrollTo().performClick()
        activate("main")
        changeSymbol(mcl)
        changePeriod(Timeframe.M1)
        pane("main").assertContentDescriptionEquals("回放 @MCL 1分钟")
        pane("split1").assertContentDescriptionEquals("回放 @MES 15分钟")
    }

    @Test fun replayCrosshairTimeAndDateRangeCanBeLinkedWithoutSeekingTheClock() {
        openReplay()
        tap("chart-layout-menu")
        compose.onNodeWithTag("chart-sync-crosshair").performScrollTo().assertIsOn()
        compose.onNodeWithTag("chart-sync-time").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("chart-sync-date-range").performScrollTo().assertIsOff()
        compose.onNodeWithTag("chart-layout-TWO_ROWS").performScrollTo().performClick()
        changePeriod(Timeframe.M1)
        fun state(id: String, key: String) = chart(id).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            .split(';').single { it.startsWith("$key:") }.substringAfter(':')
        fun bars(id: String) = state(id, "bars").toDouble()
        fun pan() = chart("main").performTouchInput {
            down(center)
            repeat(4) { moveBy(Offset(width / 16f, 0f)) }
            up()
        }
        val before = bars("split1")
        chart("main").performMouseInput { moveTo(center) }
        assertNotEquals("none", state("split1", "cross"))
        pan()
        assertEquals(before, bars("split1"))
        assertTrue(state("split1", "offset").toDouble() > 0.0)
        tap("chart-layout-menu")
        compose.onNodeWithTag("chart-sync-crosshair").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("chart-sync-time").performScrollTo().performClick().assertIsOff()
        compose.onNodeWithTag("chart-layout-TWO_ROWS").performScrollTo().performClick()
        val offset = state("split1", "offset")
        pan()
        assertEquals(offset, state("split1", "offset"))
        chart("main").performMouseInput { moveTo(center + Offset(10f, 0f)) }
        assertEquals("none", state("split1", "cross"))
        tap("chart-layout-menu")
        compose.onNodeWithTag("chart-sync-date-range").performScrollTo().performClick().assertIsOn()
        compose.onNodeWithTag("chart-layout-TWO_ROWS").performScrollTo().performClick()
        chart("main").performMouseInput { moveTo(center); scroll(-2f) }
        assertEquals(bars("main"), bars("split1") * 5, .001)
        val clock = com.unitrading.chart.crosshairTimeLabel(start, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
        compose.onNodeWithTag("replay-clock").assertTextEquals(clock)
    }

    @Test fun panesCanSwitchProductsWithTwoPositionsAndMatchEachProductsOwnBar() {
        openReplay()
        tap("chart-layout-menu")
        tap("chart-layout-TWO_COLUMNS")
        pane("main").assertContentDescriptionEquals("回放 @MES 5分钟")
        pane("split1").assertContentDescriptionEquals("回放 @MCL 5分钟")
        tap("replay-next")
        compose.onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl").performTextClearance()
        compose.onNodeWithTag("order-sl").performTextInput("99.50")
        tap("review-order")
        assertTrue(hasPosition("main"))
        activate("split1")
        compose.onNodeWithTag("order-side-SELL").performScrollTo().performClick()
        tap("review-order")
        assertTrue(hasPosition("main"))
        assertTrue(hasPosition("split1"))
        changeSymbol(mes)
        pane("main").assertContentDescriptionEquals("回放 @MES 5分钟")
        pane("split1").assertContentDescriptionEquals("回放 @MES 5分钟")
        changeSymbol(mcl)
        assertTrue(hasPosition("split1"))
        tap("replay-next")
        compose.onNodeWithTag("replay-trade-count").performScrollTo().assertTextContains("成交 1 笔", substring = true)
        assertTrue(!hasPosition("main"))
        assertTrue(hasPosition("split1"))
        tap("replay-reset")
        tap("replay-confirm-reset")
        tap("replay-restart-save")
        compose.runOnIdle {
            val saved = records.list().single()
            assertEquals(listOf(mes.symbol, mcl.symbol), saved.trades.map { it.symbol })
            assertEquals(listOf(9_950L, 7_500L), saved.trades.map { it.exitPrice })
        }
    }

    private fun selectRegular() {
        compose.onNodeWithTag("chart-session-menu").performScrollTo().performClick()
        tap("chart-session-REGULAR")
        compose.onNodeWithTag("chart-session-menu").assertTextContains("RTH", substring = true)
    }

    private fun assertClock(time: Long) {
        val clock = com.unitrading.chart.crosshairTimeLabel(time, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
        compose.onNodeWithTag("replay-clock").assertTextEquals(clock)
    }

    @Test fun multiProductRthClockSkipsOvernightAndReachesTheNextTradingDay() {
        val last = Instant.parse("2026-11-23T21:14:00Z").toEpochMilliseconds()
        val open = Instant.parse("2026-11-24T14:30:00Z").toEpochMilliseconds()
        openReplay(replayStart = last, barsFor = { instrument ->
            val price = if (instrument == mes) 10_000L else 7_500L
            val first = if (instrument == mes) open + minute else open
            listOf(last - 4 * minute, last, last + minute, open - minute, first)
                .map { Candle(it, price, price + 25, price - 25, price) }
        })
        tap("chart-layout-menu")
        tap("chart-layout-TWO_COLUMNS")
        tap("replay-next")
        assertClock(last)
        selectRegular()
        tap("replay-next")
        assertClock(open)
        // Only the other product has the opening minute. Do not trade the active one's old mark.
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        tap("replay-next")
        assertClock(open + minute)
        compose.onNodeWithTag("review-order").assertIsEnabled()
    }

    @Test fun closedProductCannotFillAStopWhileAnotherProductStillTrades() {
        val close = Instant.parse("2026-11-27T18:15:00Z").toEpochMilliseconds()
        openReplay(replayStart = close - minute, barsFor = { instrument ->
            val price = if (instrument == mes) 10_000L else 7_500L
            listOf(-5, -1, 0, 1).map { offset ->
                val low = if (instrument == mes && offset >= 0) 9_900L else price - 25
                Candle(close + offset * minute, price, price + 25, low, price)
            }
        })
        tap("chart-layout-menu")
        tap("chart-layout-TWO_COLUMNS")
        selectRegular()
        tap("replay-next")
        assertClock(close - minute)
        compose.onNodeWithTag("order-sl-enabled").performScrollTo().performClick()
        compose.onNodeWithTag("order-sl").performTextClearance()
        compose.onNodeWithTag("order-sl").performTextInput("99.50")
        tap("review-order")
        assertTrue(hasPosition("main"))
        repeat(2) { tap("replay-next") }
        assertClock(close + minute)
        assertTrue(hasPosition("main"))
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.onNodeWithTag("replay-next").assertIsNotEnabled()
    }

    @Test fun pendingRthStepCanReadPastAFullPageOfClosedMinutes() {
        val holiday = Instant.parse("2026-11-26T14:30:00Z").toEpochMilliseconds()
        val open = Instant.parse("2026-11-27T14:30:00Z").toEpochMilliseconds()
        val last = Instant.parse("2026-11-27T18:14:00Z").toEpochMilliseconds()
        fun bar(time: Long) = Candle(time, 10_000, 10_025, 9_975, 10_000)
        // Sparse history with only overnight prints on the preceding days, then a skipped date.
        val closed = (5 downTo 1).flatMap { days ->
            val end = holiday - (days - 1) * Timeframe.D1.millis
            (1_000 downTo 1).map { bar(end - it * minute) }
        }
        assertEquals(REPLAY_MINUTE_BATCH, closed.size)
        openReplay(listOf(mes), replayStart = closed.first().timeMs, moreUntil = last + minute,
            barsFor = { closed }) { _, from, _, backward, _ ->
            assertTrue(!backward)
            if (from == holiday) ReplayHistoryPage(listOf(bar(holiday)), hasMore = true)
            else ReplayHistoryPage(listOf(bar(open), bar(last), bar(last + minute)))
        }
        selectRegular()
        tap("replay-next")
        compose.waitUntil(10_000) {
            val label = com.unitrading.chart.crosshairTimeLabel(open, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
            compose.onAllNodes(hasTestTag("replay-clock") and hasText(label)).fetchSemanticsNodes().isNotEmpty()
        }
        tap("replay-next")
        assertClock(last)
        compose.onNodeWithTag("replay-next").assertIsNotEnabled()
    }

    @Test fun largerStepCompletesTheRevealedCandleBeforeMovingOn() {
        openReplay(listOf(mes), last = 160)
        changePeriod(Timeframe.M1)
        repeat(2) { tap("replay-next") }
        assertClock(start + minute)
        var revealed = start + minute
        for (interval in listOf(Timeframe.M5, Timeframe.H1)) {
            changePeriod(interval)
            tap("replay-period-menu")
            tap("replay-step-${interval.seconds / 60}")
            repeat(2) {
                val next = revealed + minute
                revealed = next - next.mod(interval.millis) + interval.millis - minute
                tap("replay-next")
                assertClock(revealed)
            }
        }
    }

    @Test fun stepOptionsFollowTheShortestVisiblePane() {
        openReplay()
        tap("chart-layout-menu")
        tap("chart-layout-THREE_TOP")
        activate("split1")
        changePeriod(Timeframe.M15)
        activate("split2")
        changePeriod(Timeframe.H1)
        tap("replay-period-menu")
        compose.onNodeWithTag("replay-step-1").assertIsEnabled()
        compose.onNodeWithTag("replay-step-15").assertDoesNotExist()
        tap("replay-step-5")
        activate("split1")
        changePeriod(Timeframe.M1)
        tap("replay-period-menu")
        compose.onNodeWithTag("replay-step-1").assertIsEnabled()
        compose.onNodeWithTag("replay-step-5").assertDoesNotExist()
    }

    @Test fun draggingLeftPagesBeyondThreeMonthsAndKeepsTheSelectedStart() {
        val earliest = start - 360L * Timeframe.D1.millis
        val calls = mutableListOf<Pair<Long, Long>>()
        openReplay(listOf(mes), earliest) { symbol, from, until, backward, _ ->
            assertEquals(mes.symbol, symbol)
            assertTrue(backward)
            calls.add(from to until)
            ReplayHistoryPage(listOf(Candle(earliest, 10_000, 10_025, 9_975, 10_000)))
        }
        val clock = com.unitrading.chart.crosshairTimeLabel(start, Timeframe.M1, ChartTimeZone.SHANGHAI.zoneId)
        val chart = chart("main")
        chart.performMouseInput { moveTo(Offset(width * .25f, height * .5f)); press(); moveBy(Offset(width * .6f, 0f)); release() }
        compose.waitUntil(5_000) { calls.isNotEmpty() }
        compose.onNodeWithTag("replay-clock").assertTextEquals(clock)
        compose.onNodeWithTag("review-order").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(earliest to (start - 100 * minute)), calls) }
        tap("replay-next")
        repeat(4) {
            chart.performMouseInput { moveTo(Offset(width * .25f, height * .5f)); press(); moveBy(Offset(width * .6f, 0f)); release() }
        }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1, calls.size, "Stepping must not discard the older page and fetch it again") }
    }
}
