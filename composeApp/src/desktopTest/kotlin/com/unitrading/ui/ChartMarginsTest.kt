package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import com.unitrading.app.*
import com.unitrading.broker.Candle
import com.unitrading.chart.*
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ChartMarginsTest {
    @Test fun priceMarginsAreFractionsOfThePaneEvenOnInvertedAndLogCharts() {
        val bars = listOf(Candle(1000L, 130, 200, 110, 120), Candle(2000L, 120, 130, 100, 125))
        for (log in listOf(false, true)) for (inverted in listOf(false, true)) {
            val scale = PriceScale.fitMargins(bars, ChartMargins(), 20f, 520f, log, inverted)
            assertEquals(70f, scale.y(if (inverted) 100 else 200), .001f)
            assertEquals(480f, scale.y(if (inverted) 200 else 100), .001f)
            assertEquals(130.0, scale.valueAt(scale.y(130)), .001)
        }
        val noGap = PriceScale.fitMargins(bars, ChartMargins(0, 0, 0), 20f, 520f, false, false)
        assertEquals(20f, noGap.y(200))
        assertEquals(520f, noGap.y(100))
        val overlays = PriceScale.fitMargins(bars, ChartMargins(), 20f, 520f, false, false, listOf(80, 230))
        assertEquals(70f, overlays.y(230), .001f)
        assertEquals(480f, overlays.y(80), .001f)
        assertTrue(overlays.y(200) > 70f && overlays.y(100) < 480f)
        val twiceAsTall = PriceScale.fitMargins(bars, ChartMargins(), 0f, 1000f, false, false)
        assertEquals(100f, twiceAsTall.y(200), .001f)
        assertEquals(920f, twiceAsTall.y(100), .001f)
        val flat = PriceScale.fitMargins(listOf(Candle(1000L, 100, 100, 100, 100)), ChartMargins(), 0f, 200f, false, false)
        assertTrue(flat.high > flat.low)
        assertFailsWith<IllegalArgumentException> { ChartMargins(81, 0) }
        assertFailsWith<IllegalArgumentException> { ChartMargins(50, 31) }
        assertFailsWith<IllegalArgumentException> { ChartMargins(rightBars = -1) }
    }

    @Test fun rightGapIsMeasuredInSlotsAndFollowsNewBarsAtTheResetEdge() {
        for (desktop in listOf(true, false)) {
            val legacy = resetChartViewport(desktop, 920f, 800, null)
            assertEquals(0.0, legacy.offset)
            assertEquals(if (desktop) 120.0 else 80.0, legacy.count)
            for (bars in listOf(0, 10, 36, 125, 500)) {
                val margins = ChartMargins(rightBars = bars)
                val view = resetChartViewport(desktop, 920f, 800, margins)
                assertTrue(view.followsMargin(margins))
                assertFalse(view.copy(offset = 1.0).followsMargin(margins))
                assertEquals(799 + bars, view.slots(800).last)
                assertEquals(799, view.range(800).last)
                assertEquals(800 + bars, view.slots(801).last)
                assertEquals(800, view.range(801).last)
            }
            val tiny = resetChartViewport(desktop, 55f, 4, ChartMargins(rightBars = 200))
            assertTrue(tiny.range(4).contains(3))
        }
    }

    @Test fun separateOverridesAndApplyAllPersistAcrossRestarts() = runBlocking {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        val main = ChartMargins(14, 4, 8)
        assertNull(prefs.preferences.value.marginsFor("main"))
        assertTrue(prefs.setChartMargins(setOf("main"), main))
        assertTrue(prefs.setChartMargins(setOf("split1", "split2"), ChartMargins()))
        val restart = ChartPreferencesController(store)
        assertEquals(main, restart.preferences.value.marginsFor("main"))
        assertEquals(ChartMargins(), restart.preferences.value.marginsFor("split1"))
        assertNull(restart.preferences.value.marginsFor("w2"))
        assertTrue(restart.setChartMargins(setOf("main", "split1", "c1", "c1s1"), main))
        val again = ChartPreferencesController(store)
        for (id in listOf("main", "split1", "c1", "c1s1")) assertEquals(main, again.preferences.value.marginsFor(id))
        assertNull(again.preferences.value.marginsFor("w2"))
        assertNull(again.preferences.value.defaultMargins)
        assertEquals(ChartMargins(), again.preferences.value.marginsFor("split2"))
        assertTrue(again.clearChartSessions(setOf("c1", "c1s1")))
        assertNull(ChartPreferencesController(store).preferences.value.marginsFor("c1s1"))
    }

    @Test fun settingsCancelKeepsTheOldValuesAndSaveUpdatesOnlyTheActiveChart() =
        runDesktopComposeUiTest(width = 1200, height = 790) {
            val store = MemorySnapshotStore()
            val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
            runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
            setContent { TradingScreen(runtime) }
            onNodeWithTag("open-settings").performClick()
            onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
            onNodeWithTag("settings-chart-margins").performScrollTo().performClick()
            onNodeWithTag("margin-bottom").performTextReplacement("17")
            onNodeWithText("取消").performClick()
            assertNull(runtime.chartPreferences.preferences.value.marginsFor("main"))
            onNodeWithTag("settings-chart-margins").performScrollTo().performClick()
            onNodeWithTag("margin-bottom").assertTextEquals("8")
            onNodeWithTag("margin-top").performTextReplacement("15")
            onNodeWithTag("margin-confirm").performClick()
            waitUntil(timeoutMillis = 5000) { runtime.chartPreferences.preferences.value.marginsFor("main") != null }
            val saved = ChartPreferencesController(store).preferences.value
            assertEquals(ChartMargins(15, 8, 10), saved.marginsFor("main"))
            assertNull(saved.marginsFor("split1"))
        }

    @Test fun editValidateAndApplyToAll() = runDesktopComposeUiTest(width = 520, height = 550) {
        var result: ChartMargins? = null
        var applied = false
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme(ThemeSettings(preset = ThemePreset.LIGHT)) {
                    ChartMarginsDialog(null, {}) { value, all -> result = value; applied = all; true }
                }
            }
        }
        onNodeWithTag("margin-top").assertTextEquals("10")
        onNodeWithTag("margin-bottom").assertTextEquals("8")
        onNodeWithTag("margin-right").assertTextEquals("10")
        onNodeWithText("恢复自动缩放").assertDoesNotExist()
        onAllNodes(isToggleable()).assertCountEquals(0)
        System.getenv("UT_UPDATE_PREVIEW")?.let { path ->
            ImageIO.write(onNodeWithTag("chart-margins-dialog").captureToImage().toAwtImage(), "png", File(path, "margins.png"))
        }
        onNodeWithTag("margin-top").performTextReplacement("77")
        onNodeWithTag("margin-all").assertIsNotEnabled()
        onNodeWithTag("margin-confirm").assertIsNotEnabled()
        onNodeWithTag("margin-top").performTextReplacement("12")
        onNodeWithTag("margin-right").performTextReplacement("501")
        onNodeWithTag("margin-confirm").assertIsNotEnabled()
        onNodeWithTag("margin-right").performTextReplacement("19")
        assertNull(result)
        onNodeWithTag("margin-all").performClick()
        waitForIdle()
        assertEquals(ChartMargins(12, 8, 19), result)
        assertTrue(applied)
    }
}
