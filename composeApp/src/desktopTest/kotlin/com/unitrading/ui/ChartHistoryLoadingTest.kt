package com.unitrading.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.broker.HistoricalRangeResult
import com.unitrading.chart.ChartViewMemory
import com.unitrading.chart.ChartViewport
import com.unitrading.chart.SavedChartView
import com.unitrading.chart.chartViewKey
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.TradingChart
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

/** History pages land left of the view in batches, newest day first; `offset` counts bars from the newest one. */
class ChartHistoryLoadingTest {
    @get:Rule val compose = createComposeRule()
    private val hour = 3_600_000L
    private val instrument = Instrument("@MNQ", "微型纳指", "指数", priceDecimals = 2, tickValueMicrosPerLot = 500_000)
    private val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
        false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
    private var candles by mutableStateOf(emptyList<Candle>())

    private fun bars(range: IntRange) = range.map { Candle(it * hour, 10_000L + it, 10_010L + it, 9_990L + it, 10_005L + it) }
    private fun render(first: List<Candle>, autoFit: Boolean = false, onEarlier: ((Long) -> Unit)? = null) {
        candles = first
        compose.setContent {
            TradingChart("account", instrument, null, candles, Timeframe.H1, {}, emptyList(), emptyList(), null, null, null, null,
                emptyList(), actions, Modifier.fillMaxSize(), chrome = ChartChrome(priceAxis = PriceAxisSettings(fitAllBars = autoFit), onNeedEarlierHistory = onEarlier))
        }
        compose.waitForIdle()
    }
    private fun state() = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
    private fun offset() = state().getValue("offset").toDouble()
    private fun moveChart() {
        compose.onNodeWithTag("trading-chart").performTouchInput { swipe(Offset(width * .3f, height * .5f), Offset(width * .4f, height * .5f)) }
        compose.waitForIdle()
    }
    private fun loadOlderPages(pages: Int, assertion: () -> Unit) {
        var oldest = candles.first().timeMs / hour
        repeat(pages) {
            oldest -= 6
            candles = bars(oldest.toInt() until oldest.toInt() + 6) + candles
            compose.waitForIdle()
            assertion()
        }
    }

    @Test fun requestingEarlierHistoryRequiresPanningNearTheLeftEdge() {
        val requests = mutableListOf<Long>()
        val bars = bars(2_000..2_129)
        render(bars, onEarlier = { requests.add(it) })
        assertTrue(requests.isEmpty())
        repeat(30) { moveChart() }
        assertTrue(requests.isNotEmpty())
        assertEquals(bars.first().timeMs, requests.last())
    }

    @Test fun olderPagesLeaveTheNewestBarsOnScreen() {
        render(bars(2_000..2_129))
        loadOlderPages(20) { assertEquals(0.0, offset()) }
    }

    @Test fun olderPagesLeaveAMovedChartOnItsBars() {
        render(bars(2_000..2_129))
        moveChart()
        val moved = offset()
        assertNotEquals(0.0, moved)
        loadOlderPages(20) { assertEquals(moved, offset()) }
    }

    @Test fun newBarsStillLeaveAMovedChartOnItsBars() {
        render(bars(2_000..2_129))
        moveChart()
        val moved = offset()
        candles = candles + bars(2_130..2_132)
        compose.waitForIdle()
        assertEquals(moved + 3, offset())
    }

    @Test fun autoFitFollowsVisibleBarsAfterFingerAndMousePan() {
        render(bars(2_000..2_129), autoFit = true)
        val chart = compose.onNodeWithTag("trading-chart")
        val before = state()
        chart.performTouchInput { swipe(Offset(width * .3f, height * .45f), Offset(width * .55f, height * .53f)) }
        compose.waitForIdle()
        val afterTouch = state()
        assertEquals("true", afterTouch["auto"])
        assertTrue(offset() > 0.0, "the finger moved the chart through time")
        assertTrue(afterTouch.getValue("low").toDouble() < before.getValue("low").toDouble(), "axis refits older, lower bars")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .35f, size.height * .45f)); press(); moveBy(Offset(size.width * .1f, size.height * .04f)); release() }
        compose.waitForIdle()
        val afterMouse = state()
        assertEquals("true", afterMouse["auto"])
        assertTrue(afterMouse.getValue("offset").toDouble() > afterTouch.getValue("offset").toDouble())
        assertTrue(afterMouse.getValue("low").toDouble() < afterTouch.getValue("low").toDouble())
    }

    @Test fun twoFingerZoomStaysAutomaticAndManualAxisStillWorks() {
        render(bars(2_000..2_129), autoFit = true)
        val chart = compose.onNodeWithTag("trading-chart")
        val before = state()
        chart.performTouchInput {
            down(0, Offset(width * .32f, height * .40f)); down(1, Offset(width * .58f, height * .60f))
            repeat(10) { i ->
                updatePointerTo(0, Offset(width * (.32f - .012f * (i + 1)), height * (.40f - .008f * (i + 1))))
                updatePointerTo(1, Offset(width * (.58f + .012f * (i + 1)), height * (.60f + .008f * (i + 1))))
                move()
            }
            up(0); up(1)
        }
        compose.waitForIdle()
        val zoomed = state()
        assertEquals("true", zoomed["auto"])
        assertTrue(zoomed.getValue("bars").toDouble() < before.getValue("bars").toDouble())
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width - 10f, size.height * .45f)); scroll(2f) }
        compose.waitForIdle()
        assertEquals("false", state()["auto"], "manual price-axis scaling exits auto")
        val manual = state()
        chart.performTouchInput { swipe(Offset(width * .3f, height * .45f), Offset(width * .5f, height * .52f)) }
        compose.waitForIdle()
        assertEquals("false", state()["auto"])
        assertNotEquals(manual.getValue("low"), state().getValue("low"), "manual price axis can still be panned vertically")
    }

    @Test fun zoomWidensCandlesAndKeepsAGapBetweenThem() {
        render(bars(2_000..2_129), autoFit = true)
        fun measurements() = state().let { it.getValue("barStep").toFloat() to it.getValue("barBody").toFloat() }
        val initial = measurements()
        repeat(7) { compose.onNodeWithTag("chart-zoom-in").performClick() }
        compose.waitForIdle()
        val zoomed = measurements()
        assertTrue(zoomed.first > initial.first)
        assertTrue(zoomed.second > initial.second, "the bodies, not only gaps, grow with zoom")
        assertTrue(zoomed.second > 12f, "bodies are no longer capped at 12 pixels")
        assertTrue(zoomed.second < zoomed.first, "neighbouring candles retain a gap")
        val chart = compose.onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput { moveTo(Offset(size.width * .6f, size.height * .45f)); scroll(100f) }
        compose.waitForIdle()
        val out = measurements()
        assertTrue(out.first < zoomed.first)
        assertTrue(out.first >= .499f, "the most zoomed-out view retains a half-pixel slot")
        assertTrue(out.second < out.first, "zooming out cannot make bodies overlap")
        assertTrue(out.first - out.second > 0f, "retain a proportional gap between candle bodies")
        assertEquals("true", state()["auto"])
    }

    @Test fun newDragRetriesEvenAtHardClampAndOneHundredMovesCannotLoop() {
        val initial = bars(10_000..19_999)
        val boundary = initial.first().timeMs
        val memory = ChartViewMemory(MemorySnapshotStore())
        val left = ChartViewport(80.0, initial.size.toDouble()).bounded(initial.size)
        memory.keep(chartViewKey(instrument.symbol, Timeframe.H1), SavedChartView.of(left, initial, null))
        val calls = mutableListOf<Long>()
        val response = kotlinx.coroutines.CompletableDeferred<Unit>()
        lateinit var loader: DesktopOlderHistory
        var refresh by mutableStateOf(0)
        compose.setContent {
            val scope = rememberCoroutineScope()
            loader = remember {
                DesktopOlderHistory(OfflineOrderBroker(), instrument.symbol, Timeframe.H1, false, scope,
                    useCache = false, fetchRange = { _, _, end ->
                        calls += end
                        if (calls.size < 3) error("simulated read failure")
                        response.await()
                        HistoricalRangeResult(bars(9_700..9_999), cacheable = true)
                    }).also { it.retainDisplaced(initial) }
            }
            val request = remember(refresh) { { time: Long -> loader.request(time, automatic = true) } }
            TradingChart("account", instrument, null, loader.displayed(initial), Timeframe.H1, {},
                emptyList(), emptyList(), null, null, null, null, emptyList(), actions, Modifier.fillMaxSize(),
                chrome = ChartChrome(views = memory, onNeedEarlierHistory = request,
                    onEarlierHistoryDrag = loader.dragAction(),
                    historyNotice = loader.notice))
        }
        compose.waitForIdle()
        assertEquals(left.offset, offset(), 0.01)
        assertEquals(listOf(boundary), calls)
        fun pull() {
            compose.onNodeWithTag("trading-chart").performTouchInput {
                down(Offset(width * .2f, height * .45f))
                repeat(100) { moveBy(Offset(width * .006f, 0f)) }
                up()
            }
            compose.waitForIdle()
        }
        pull()
        assertEquals(left.offset, offset(), 0.01)
        assertEquals(listOf(boundary, boundary), calls)
        repeat(3) { compose.runOnIdle { refresh++ }; compose.waitForIdle() }
        assertEquals(2, calls.size)
        assertEquals(boundary, loader.retryBefore)
        pull()
        assertEquals(listOf(boundary, boundary, boundary), calls)
        assertEquals(left.offset, offset(), 0.01)
        assertTrue(loader.older.isEmpty())
        pull() // another gesture during an outstanding read may not issue a duplicate
        assertEquals(listOf(boundary, boundary, boundary), calls)
        compose.runOnIdle { response.complete(Unit) }
        compose.waitForIdle()
        assertEquals(3, calls.size)
        assertNull(loader.notice)
        assertEquals(10_300, loader.displayed(initial).size)
        assertEquals(300.0 + left.start(initial.size), state().getValue("windowStart").toDouble(), 0.01)
    }

    @Test fun weeklyDailyBarsDoNotChainPagesWhenFiveBarsStayInsideTheLeftThreshold() =
        verifySmallWeeklyPages("tradovate-demo")

    @Test fun rithmicDailyDragAndWheelReadOneWeekPerGesture() =
        verifySmallWeeklyPages("rithmic-paper")

    private fun verifySmallWeeklyPages(source: String) {
        val provider = assertNotNull(com.unitrading.app.candleCacheProviderForBroker(source))
        val day = 86_400_000L
        val monday = kotlin.time.Instant.parse("2026-04-06T00:00:00Z").toEpochMilliseconds()
        fun dates(start: Long, count: Int) = List(count) { Candle(start + it * day, 100, 101, 99, 100) }
        val initial = dates(monday, 200)
        val memory = ChartViewMemory(MemorySnapshotStore())
        val left = ChartViewport(80.0, initial.size.toDouble()).bounded(initial.size)
        memory.keep(chartViewKey(instrument.symbol, Timeframe.D1), SavedChartView.of(left, initial, null))
        val reads = mutableListOf<Pair<Long, Long>>()
        lateinit var loader: DesktopOlderHistory
        compose.setContent {
            val scope = rememberCoroutineScope()
            loader = remember {
                DesktopOlderHistory(OfflineOrderBroker(), instrument.symbol, Timeframe.D1, false, scope,
                    useCache = false, weeklyTarget = weeklyHistoryTarget(provider, initial.size), fetchRange = { _, from, end ->
                        reads += from to end
                        HistoricalRangeResult(dates(from, 5), cacheable = true)
                    }).also { it.retainDisplaced(initial); it.alignInitialWeek() }
            }
            val request = remember { { time: Long -> loader.request(time, automatic = true) } }
            TradingChart("account", instrument, null, loader.displayed(initial), Timeframe.D1, {},
                emptyList(), emptyList(), null, null, null, null, emptyList(), actions, Modifier.fillMaxSize(),
                chrome = ChartChrome(views = memory, onNeedEarlierHistory = request,
                    onEarlierHistoryDrag = loader.dragAction(), onEarlierHistoryWheel = loader.wheelAction(),
                    historyNotice = loader.notice))
        }
        compose.waitForIdle()
        assertEquals(listOf((monday - 7 * day) to monday), reads)
        repeat(2) { n ->
            compose.onNodeWithTag("trading-chart").performTouchInput {
                down(Offset(width * .2f, height * .45f))
                repeat(100) { moveBy(Offset(width * .006f, 0f)) }
                up()
            }
            compose.waitForIdle()
            assertEquals(n + 2, reads.size)
            assertEquals(monday - (n + 2) * 7 * day, reads.last().first)
            assertEquals(200 + (n + 2) * 5, loader.displayed(initial).size)
        }
        val chart = compose.onNodeWithTag("trading-chart")
        chart.performMouseInput {
            moveTo(Offset(width * .4f, height * .45f))
            repeat(12) { scroll(-3f, ScrollWheel.Horizontal) }
        }
        compose.waitForIdle()
        assertEquals(4, reads.size)
        assertEquals(monday - 28 * day, reads.last().first)
    }

    @Test fun matchedFxChartUsesSessionCalendarWithLastQuote() {
        val fx = instrument.copy(symbol = "@6A", isContinuous = true, tradeSymbol = "6AH7")
        val now = kotlin.time.Instant.parse("2026-12-20T09:00:00Z").toEpochMilliseconds()
        val cal = com.unitrading.broker.MarketSessionCalendar(true, emptyMap())
        val quote = com.unitrading.broker.Quote(64525, 64535, now - 120_000)
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalChartSessionClock provides { now }) {
                TradingChart("account", fx, quote, bars(1..100), Timeframe.M5, {}, emptyList(), emptyList(),
                    null, null, null, null, emptyList(), actions, Modifier.fillMaxSize(),
                    environment = com.unitrading.broker.BrokerEnvironment.REMOTE_DEMO,
                    chrome = ChartChrome(sessionCalendar = cal, statusQuote = quote))
            }
        }
        compose.onNodeWithTag("chart-market-session", useUnmergedTree = true).assertContentDescriptionEquals("市场状态：已休市")
        compose.onNodeWithText("已休市", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("行情延迟").assertDoesNotExist()
    }
}
