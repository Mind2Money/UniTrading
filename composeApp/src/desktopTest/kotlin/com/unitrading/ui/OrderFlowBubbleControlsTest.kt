package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OrderFlowBubbleControlsTest {
    private val minute = 60_000L

    @Test fun summaryMakesRoomForOrdersWithoutTrackingEveryTick() {
        fun tag(y: Float) = androidx.compose.ui.geometry.Rect(20f, y, 280f, y + 20f)
        fun inset(vararg tops: Float) = bubbleStatsInset(tops.map { tag(it) }, 430f, 48f, 3f)
        assertEquals(0f, inset())
        assertEquals(0f, inset(101f, 210f))
        assertEquals(48f, inset(18f))
        assertEquals(48f, inset(22f))
        assertEquals(96f, inset(21f, 44f, 201f))
        assertEquals(144f, inset(20f, 58f, 93f))
    }

    @Test fun presetsUseElapsedTimeAtTheLastCandleAcrossGapsAndIntervals() {
        val nav = FlowTime()
        val times = (0L..359L).map { it * minute }
        nav.show(FlowPreset.HOUR)
        assertEquals(300, nav.window(times, 35).start)
        assertEquals(12, nav.window(times.filterIndexed { i, _ -> i % 5 == 0 }, 35).count)
        assertEquals(1, nav.window(times.filterIndexed { i, _ -> i % 60 == 0 }, 35, minimum = 10).count)
        val sparse = times.take(300) + times.takeLast(4)
        assertEquals(4, nav.window(sparse, 35, minimum = 10).count)
        nav.show(FlowPreset.FOUR_HOURS)
        assertEquals(240, nav.window(times, 35).count)
        assertEquals(184, nav.window(sparse, 35).count)
        nav.show(FlowPreset.SESSION)
        assertEquals(1, nav.window(times.takeLast(1), 35).count)
        assertEquals(times.size, nav.window(times, 35).count)
        assertEquals(0, nav.window(times + 360 * minute, 35).start)
    }

    @Test fun browsingFreezesTheWidthAndLatestResumesTheSelectedDuration() {
        val nav = FlowTime()
        val times = (100L..299L).map { it * minute }
        nav.show(FlowPreset.HOUR)
        nav.window(times, 35).pan(1f)
        val backfill = (1L..299L).map { it * minute } + 400 * minute
        val history = nav.window(backfill, 35)
        assertFalse(history.following)
        assertEquals(180 * minute, backfill[history.start])
        assertEquals(60, history.count)
        nav.latest()
        assertEquals(1, nav.window(backfill, 35).count)
        val filled = (1L..400L).map { it * minute }
        assertEquals(60, nav.window(filled, 35).count)
        nav.window(filled, 35).zoom(2f, .5f)
        assertEquals(null, nav.preset)
        assertEquals(30, nav.window(filled, 35).count)
        nav.reset()
        assertEquals(35, nav.window(filled, 35).count)
    }

    @Test fun disablingAutoLocksPricesAcrossPagesAndReenablingFitsTheVisiblePage() {
        val scale = FlowScale()
        scale.toggleAuto(scale.range(110.0, 220.0))
        assertFalse(scale.auto)
        val locked = scale.range(500.0, 510.0)
        assertEquals(110.0, locked.low)
        assertEquals(220.0, locked.high)
        locked.zoom(2f, .5f)
        val adjusted = scale.range(500.0, 510.0)
        assertEquals(55.0, adjusted.span)
        scale.toggleAuto(adjusted)
        assertTrue(scale.auto)
        assertEquals(500.0, scale.range(500.0, 510.0).low)
    }

    @Test fun toolbarRemainsAbsentAndDetailsSurviveAResizeToTabletSplitWidth() =
        runDesktopComposeUiTest(width = 1000, height = 500) {
            val data = FlowView(FlowQuery(Timeframe.M1), candles = List(360) {
                Candle(it * minute, 550_000, 550_050, 549_950, 550_025)
            })
            val spec = Instrument("MESZ6", "Micro E-mini S&P 500", "期货", 2, 25, 1_250_000)
            var width by mutableStateOf(1000.dp)
            var height by mutableStateOf(500.dp)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        Box(Modifier.requiredSize(width, height)) {
                            BubbleChart(data, spec, BubbleStyle(), details = true, bySize = false, sort = {}, closeList = {})
                        }
                    }
                }
            }
            fun control(name: String) = onNodeWithTag("flow-bubble-$name")
            fun checkClean() {
                for (name in listOf("ranges", "range-toggle", "range-1h", "range-4h", "range-all", "auto", "latest", "zoom-in", "zoom-out", "reset"))
                    control(name).assertDoesNotExist()
            }
            checkClean()
            assertTrue(bubbleFlag(FlowAutoScale))
            assertTrue(bubbleFlag(FlowSessionRange))
            control("plot").performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(this.width - 18f, center.y)); scroll(-4f); exit() }
            assertFalse(bubbleFlag(FlowAutoScale))
            bubbleAction("显示最近一小时")
            assertTrue(bubbleFlag(FlowAutoScale))
            control("prev").performClick()
            assertFalse(bubbleFlag(FlowFollowing))
            checkClean()
            bubbleAction("返回最新成交")
            assertTrue(bubbleFlag(FlowFollowing))
            control("plot").performMouseInput { moveTo(center); scroll(-2f); scroll(1f); exit() }
            runOnIdle { width = 360.dp }
            checkClean()
            control("stats-toggle").performClick()
            control("summary").assertIsDisplayed()
            onNodeWithTag("flow-detail-sheet").performClick()
            control("details").assertIsDisplayed()
            onNodeWithTag("flow-detail-sheet").performClick()
            bubbleAction("恢复全时段")
            assertTrue(bubbleFlag(FlowSessionRange))
            runOnIdle { height = 210.dp }
            checkClean()
            control("plot").assertIsDisplayed()
        }
}
