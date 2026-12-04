package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartOrderActions
import com.unitrading.chart.TradingChart
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ReplayViewportUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrument = Instrument("TEST", "测试", "期货", priceDecimals = 2, tickValueMicrosPerLot = 500_000)
    private val actions = ChartOrderActions({ error("unused") }, {}, { _, _ -> }, false, { _, _ -> error("unused") }, { _, _ -> },
        false, { _, _, _ -> error("unused") }, { _, _, _ -> }, { _, _, _ -> })
    private fun state(): Map<String, String> = compose.onNodeWithTag("trading-chart").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].split(';').associate { it.substringBefore(':') to it.substringAfter(':') }

    private fun resetMobileReplay(platform: ChartPlatform) {
        val bars = (0..200).map { Candle(it * 60_000L, 10_000, 10_050, 9_950, 10_010) }
        compose.setContent { CompositionLocalProvider(LocalChartPlatform provides platform) {
            Box(Modifier.requiredSize(1000.dp, 600.dp)) {
                TradingChart("replay", instrument, null, bars, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                    null, null, emptyList(), actions, Modifier.fillMaxSize(),
                    chrome = ChartChrome(desktopAxisStyle = true, phoneContextMenu = true, replayAxisSession = "session"))
            }
        } }
        compose.onNodeWithTag("chart-reset").performClick()
        assertEquals("80.0", state()["bars"])
    }
    @Test fun androidPhoneReplayKeepsItsExistingResetCount() = resetMobileReplay(ChartPlatform.ANDROID)
    @Test fun iphoneReplayKeepsItsExistingResetCount() = resetMobileReplay(ChartPlatform.IOS)

    @Test fun aRestartRestoresTheInitialZoomAndPosition() {
        val bars = (0..200).map { Candle(it * 60_000L, 10_000, 10_050, 9_950, 10_010) }
        val run = mutableStateOf("first")
        compose.setContent { Box(Modifier.requiredSize(1000.dp, 600.dp)) {
            TradingChart("replay-${run.value}", instrument, null, bars, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                null, null, emptyList(), actions, Modifier.fillMaxSize(), chrome = ChartChrome(replayAxisSession = run.value))
        } }
        compose.waitForIdle()
        val initial = state()
        compose.onNodeWithTag("trading-chart").performMouseInput {
            moveTo(androidx.compose.ui.geometry.Offset(width * .4f, height * .5f))
            scroll(-3f)
        }
        assertTrue(state().getValue("bars").toDouble() < initial.getValue("bars").toDouble())
        compose.runOnIdle { run.value = "restart" }
        compose.waitForIdle()
        assertEquals(initial.getValue("bars"), state().getValue("bars"))
        assertEquals(initial.getValue("offset"), state().getValue("offset"))
    }

    @Test fun newMinuteBarMovesTheViewGraduallyAndIntrabarUpdatesDoNotMoveIt() {
        val bars = (0..200).map { Candle(it * 60_000L, 10_000, 10_050, 9_950, 10_010) }
        val series = mutableStateOf(bars.take(160))
        compose.setContent { Box(Modifier.requiredSize(1000.dp, 600.dp)) {
            TradingChart("replay", instrument, null, series.value, Timeframe.M1, {}, emptyList(), emptyList(), null, null,
                null, null, emptyList(), actions, Modifier.fillMaxSize(), chrome = ChartChrome(replayAxisSession = "session"))
        } }
        compose.waitForIdle()
        val before = state().getValue("windowStart").toDouble()
        val low = state().getValue("low")
        val high = state().getValue("high")
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { series.value = bars.take(161) }
        compose.mainClock.advanceTimeBy(32)
        val early = state().getValue("windowStart").toDouble()
        compose.mainClock.advanceTimeBy(48)
        val middle = state().getValue("windowStart").toDouble()
        compose.mainClock.advanceTimeBy(200)
        val after = state().getValue("windowStart").toDouble()
        assertTrue(early < before + .8, "the first frame must not jump a whole candle: $before -> $early")
        assertTrue(middle > early && middle < before + 1.0, "the view should move over several frames: $early -> $middle")
        assertEquals(before + 1.0, after, .001)
        assertEquals(low, state().getValue("low"))
        assertEquals(high, state().getValue("high"))
        compose.runOnIdle { series.value = series.value.dropLast(1) + bars[160].copy(close = 10_020) }
        compose.mainClock.advanceTimeBy(200)
        assertEquals(after, state().getValue("windowStart").toDouble(), .001)
    }
}
