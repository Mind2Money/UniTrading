package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.chart.ChartViewMemory
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.test.*

/** A chart opens a series as it was left: after a change of symbol, interval or page, and after a restart. */
@OptIn(ExperimentalTestApi::class)
class ChartViewMemoryUiTest {
    @get:Rule val compose = createComposeRule()
    private val store = MemorySnapshotStore()
    private val broker = OfflineOrderBroker()
    private var runtime by mutableStateOf(newRuntime())

    private fun newRuntime() = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
    private fun render(width: Dp = 1400.dp, height: Dp = 900.dp, platform: ChartPlatform = ChartPlatform.DESKTOP) {
        compose.setContent { CompositionLocalProvider(LocalChartPlatform provides platform, LocalDensity provides Density(.6f)) {
            Box(Modifier.requiredSize(width, height)) { key(runtime) { TradingScreen(runtime) } }
        } }
        compose.waitForIdle()
    }
    private fun restart() {
        compose.runOnIdle { runtime = newRuntime() }
        compose.waitForIdle()
    }
    private fun state(): Map<String, String> = compose.onNodeWithTag("trading-chart").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        .split(';').associate { it.substringBefore(':') to it.substringAfter(':') }
    private fun view() = state().let { Triple(it.getValue("bars").toDouble(), it.getValue("offset").toDouble(), it.getValue("auto").toBoolean()) }
    private fun assertRestored(expected: Triple<Double, Double, Boolean>) {
        val actual = view()
        assertEquals(expected.first, actual.first)
        // Drag offsets round-trip through a fractional start index.
        assertEquals(expected.second, actual.second, 1e-9)
        assertEquals(expected.third, actual.third)
    }
    private fun tap(tag: String) { compose.onNodeWithTag(tag).performClick(); compose.waitForIdle() }
    private fun symbol(value: String) { tap("chart-symbol"); tap("symbol-option-$value") }
    /** Waits until the store holds the view of [key] as the chart shows it now. */
    private fun awaitSaved(key: String) {
        val (bars, _, _) = view()
        compose.waitUntil(5_000) { ChartViewMemory(store).view(key)?.count == bars }
    }

    @Test fun aSeriesOpensAsItWasLeftAndAnUnseenOneKeepsTheBarCount() {
        render()
        assertEquals(Triple(80.0, 0.0, true), view(), "nothing saved: the default view")
        // Use the desktop workspace’s wheel and drag gestures.
        val plot = compose.onNodeWithTag("trading-chart")
        val size = plot.fetchSemanticsNode().size
        val center = Offset(size.width * .65f, size.height * .5f)
        plot.performMouseInput { moveTo(center); scroll(-5f) }
        compose.waitForIdle()
        plot.performMouseInput {
            moveTo(center); press(); moveBy(Offset(size.width * .2f, 0f)); release()
        }
        compose.waitForIdle()
        val five = view()
        assertTrue(five.first < 80.0 && five.second > 0.0, "$five")
        // The price axis set by hand comes back with a view of the past.
        plot.performMouseInput { moveTo(Offset(size.width - 20f, size.height * .4f)); scroll(2f) }
        compose.waitForIdle()
        val axis = state().let { it.getValue("low") to it.getValue("high") }
        assertEquals(false, view().third)

        tap("interval-inline-15")
        assertEquals(Triple(five.first, 0.0, true), view(), "a series not seen yet: the same bar count, on the newest bar, the axis fitted")
        plot.performMouseInput { moveTo(center); scroll(2.5f) }
        compose.waitForIdle()
        val fifteen = view()
        tap("interval-inline-5")
        assertRestored(Triple(five.first, five.second, false))
        assertEquals(axis, state().let { it.getValue("low") to it.getValue("high") })
        symbol("OTHRZ6")
        assertEquals(Triple(five.first, 0.0, true), view())
        awaitSaved("OTHRZ6|5")

        // After a restart each series opens as it was left, the chart on the symbol and interval it showed last.
        restart()
        assertEquals(Triple(five.first, 0.0, true), view())
        symbol("TESTZ6")
        assertRestored(Triple(five.first, five.second, false))
        tap("interval-inline-15")
        assertRestored(fifteen)
        // Desktop reset from the context menu uses a 120-bar window, including after reopening the series.
        plot.performMouseInput { moveTo(center); press(MouseButton.Secondary); release(MouseButton.Secondary) }
        tap("plot-reset")
        assertEquals(Triple(120.0, 0.0, true), view())
        tap("interval-inline-5"); tap("interval-inline-15")
        assertEquals(Triple(120.0, 0.0, true), view())
    }

    @Test fun aViewOnTheNewestBarOpensCentredOnThePriceEvenAfterAHandSetAxis() {
        render()
        val plot = compose.onNodeWithTag("trading-chart")
        fun middle() = state().let { (it.getValue("low").toDouble() + it.getValue("high").toDouble()) / 2 }
        val price = broker.market.value.quotes.getValue("TESTZ6").bid.toDouble()
        val span = state().let { it.getValue("high").toDouble() - it.getValue("low").toDouble() }
        assertEquals(price, middle(), span * .26, "the automatic axis keeps the price near the middle")
        // An axis dragged away by hand is kept while the series is shown, and dropped when it opens again on the newest bar.
        val size = plot.fetchSemanticsNode().size
        plot.performMouseInput { moveTo(Offset(size.width * .5f, size.height * .4f)); press(); moveBy(Offset(0f, size.height * .3f)); release() }
        compose.waitForIdle()
        assertEquals(false, view().third)
        tap("interval-inline-15"); tap("interval-inline-5")
        assertEquals(true, view().third)
        assertEquals(price, middle(), span * .26)
    }

    @Test fun aLockedChartScrollsThroughTimeWithTheWheel() {
        render()
        val plot = compose.onNodeWithTag("trading-chart")
        val size = plot.fetchSemanticsNode().size
        fun wheel(ticks: Float, x: Float = size.width * .5f) { plot.performMouseInput { moveTo(Offset(x, size.height * .4f)); scroll(ticks) }; compose.waitForIdle() }
        wheel(-2f)
        assertTrue(view().first < 80.0, "unlocked, the wheel zooms")
        val zoomed = view()
        // Load the lock from the persisted preferences used by the desktop chart.
        runBlocking { assertTrue(runtime.chartPreferences.setChartLocked(true)) }
        assertEquals("true", state()["locked"])
        wheel(-3f)
        assertEquals(zoomed.first, view().first, "locked, the wheel does not zoom")
        assertTrue(view().second > zoomed.second, "rolling away from the user goes back in time")
        val back = view()
        wheel(1f)
        assertTrue(view().second < back.second, "rolling towards the user comes forward")
        val axis = state().let { it.getValue("low") to it.getValue("high") }
        wheel(2f, size.width - 20f)
        assertEquals(axis, state().let { it.getValue("low") to it.getValue("high") }, "the price axis does not zoom either")
        // The lock is kept after a restart.
        compose.waitUntil(5_000) { com.unitrading.app.ChartPreferencesController(store).preferences.value.chartLocked }
        restart()
        assertEquals("true", state()["locked"])
        runBlocking { assertTrue(runtime.chartPreferences.setChartLocked(false)) }
        assertEquals("false", state()["locked"])
    }

    @Test fun aPhoneKeepsTheViewWhileAnotherPageIsShown() {
        render(400.dp, 800.dp, ChartPlatform.ANDROID)
        tap("chart-zoom-in"); tap("chart-zoom-in")
        val zoomed = view()
        assertTrue(zoomed.first < 80.0)
        tap("nav-0")
        compose.onNodeWithTag("trading-chart").assertDoesNotExist()
        tap("nav-1")
        assertEquals(zoomed, view())
    }
}
