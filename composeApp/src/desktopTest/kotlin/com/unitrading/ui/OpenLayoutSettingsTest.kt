package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.chart.*
import java.io.File
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class OpenLayoutSettingsTest {
    @Test fun aFailedWriteDoesNotPartiallyUpdateOpenTabs() = runBlocking {
        val store = MemorySnapshotStore()
        var writes = 0
        val prefs = ChartPreferencesController(object : SnapshotStore by store {
            override fun write(key: String, value: String) {
                writes++
                if (writes == 1) error("Test write failure")
                store.write(key, value)
            }
        })
        val tabs = setOf("main", "c1", "c2")
        suspend fun hide() = prefs.updateDisplays(tabs) { it.copy(showChartWatermark = false) }
        assertFalse(hide())
        assertTrue(tabs.all { prefs.preferences.value.displayFor(it).showChartWatermark })
        assertNull(store.read("chart-v1"))
        assertTrue(hide())
        val saved = ChartPreferencesController(store).preferences.value
        assertTrue(tabs.none { saved.displayFor(it).showChartWatermark })
        assertEquals(2, writes)
    }

    @Test fun phoneCanSyncOnlySessionsAndCancelAnUnsavedColor() =
        runDesktopComposeUiTest(width = 390, height = 810) {
            val broker = OfflineOrderBroker()
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker)).apply { paused.value = true }
            val prefs = runtime.chartPreferences
            runBlocking {
                assertTrue(prefs.apply(ChartPreferences(workspaceLayouts = mapOf("main" to "TWO_COLUMNS"),
                    workspaceCells = listOf(SavedChart("split1", emptyMap(), 60)),
                    chartSessions = mapOf("main" to ChartSession.REGULAR))))
            }
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.ANDROID) { TradingScreen(runtime) }
            }
            onNodeWithTag("nav-3").performClick()
            onNodeWithTag("settings-session-all").performScrollTo().performClick()
            waitUntil(timeoutMillis = 5000) { prefs.preferences.value.sessionForChart("split1") == ChartSession.REGULAR }
            assertEquals(ChartSession.ELECTRONIC, prefs.preferences.value.sessionForChart("split2"))
            onNodeWithTag("settings-candle-colors").performScrollTo().performClick()
            onNodeWithTag("theme-color-UP").performTextReplacement("#1423EE")
            onNodeWithTag("settings-editor-apply-all").assertIsDisplayed()
            onNodeWithTag("theme-save").assertIsDisplayed()
            onNodeWithTag("theme-cancel").assertIsDisplayed().performClick()
            assertTrue(prefs.preferences.value.candleColors.isEmpty())
            assertTrue(broker.placed.isEmpty())
        }

    @Test fun highLowMarkersCopyOnceThenPersistForEachCell() = runBlocking {
        val store = MemorySnapshotStore()
        val prefs = ChartPreferencesController(store)
        assertTrue(prefs.setVisibleExtremes(setOf("main"), true))
        assertFalse(prefs.preferences.value.axisForLayout("split1").showExtremes)
        assertTrue(prefs.copyCellDisplay("main", listOf("split1")))
        assertTrue(prefs.preferences.value.axisForLayout("split1").showExtremes)
        assertTrue(prefs.setVisibleExtremes(setOf("split1"), false))
        val restored = ChartPreferencesController(store).preferences.value
        assertTrue(restored.axisForLayout("main").showExtremes)
        assertFalse(restored.axisForLayout("split1").showExtremes)
        assertTrue(prefs.setVisibleExtremes(setOf("main", "split1"), false))
        assertFalse(ChartPreferencesController(store).preferences.value.axisForLayout("main").showExtremes)
    }

    @Test fun updateOnlyOnePropertyAndPreserveClosedLayoutsAndLegacyCells() = runBlocking {
        val store = MemorySnapshotStore()
        val controller = ChartPreferencesController(store)
        val old = ChartMargins(8, 9, 4)
        val updated = ChartMargins(5, 6, 14)
        val hidden = LayoutDisplay(chartTimeZone = ChartTimeZone.TOKYO, showChartWatermark = false)
        val initial = ChartPreferences(
            extraCharts = listOf("c1", "c2", "c3").map { SavedChart(it, emptyMap(), 60) },
            workspaceDisplays = mapOf("c1" to LayoutDisplay(axisColors = AxisColors(label = "#343434")), "c2" to hidden),
            chartRangeTicks = mapOf("c1s1" to 10), chartSessions = mapOf("c1" to ChartSession.REGULAR),
            chartMargins = mapOf("split2" to null, "c2" to ChartMargins()), defaultMargins = old)
        assertTrue(controller.apply(initial))
        val open = setOf("main", "c1")
        val cells = setOf("main", "split1", "c1", "c1s1")
        assertTrue(controller.updateDisplays(open) { it.copy(chartTimeZone = ChartTimeZone.CHICAGO) })
        assertTrue(controller.setChartMargins(cells, updated))
        assertTrue(controller.copyChartSession("c1", cells, true))
        val after = ChartPreferencesController(store).preferences.value
        for (id in open) assertEquals(initial.displayFor(id).copy(chartTimeZone = ChartTimeZone.CHICAGO), after.displayFor(id))
        for (id in listOf("c2", "c3")) assertEquals(initial.displayFor(id), after.displayFor(id))
        for (id in cells) assertEquals(updated, after.marginsFor(id))
        assertEquals(old, after.marginsFor("c4"))
        assertNull(after.marginsFor("split2"))
        assertEquals(ChartMargins(), after.marginsFor("c2"))
        assertEquals(ChartSession.REGULAR, after.sessionForChart("split1"))
        assertEquals(ChartSession.ELECTRONIC, after.sessionForChart("c1s1"))
        assertEquals(ChartSession.ELECTRONIC, after.sessionForChart("c2"))
        assertEquals(initial.chartRangeTicks, after.chartRangeTicks)
    }

    @Test fun applyFromSecondTabKeepsOtherOptionsLocalAndIncludesDetachedAndSplitCharts() =
        runDesktopComposeUiTest(width = 1580, height = 960) {
            val broker = OfflineOrderBroker()
            val store = MemorySnapshotStore()
            val runtime = TradingRuntime(store, listOf(broker)).apply { paused.value = true }
            val prefs = runtime.chartPreferences
            val windows = FakePanelWindows()
            runBlocking {
                InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) }
                prefs.setAxisColors(AxisColors(label = "#1488FF"))
                prefs.setChartMargins(setOf("split2"), ChartMargins(9, 2, 8))
                runtime.theme.apply(ThemeSettings(ThemePreset.LIGHT))
            }
            setContent {
                CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.DESKTOP, LocalPanelWindowHost provides windows) {
                    TradingScreen(runtime)
                }
            }
            fun click(tag: String) {
                val node = onNodeWithTag(tag)
                if (!node.isDisplayed()) node.performScrollTo()
                node.performClick()
            }
            fun saved(condition: (ChartPreferences) -> Boolean) = waitUntil(timeoutMillis = 8000) { condition(prefs.preferences.value) }
            fun capture(tag: String, name: String) {
                System.getenv("UT_UPDATE_PREVIEW")?.let {
                    ImageIO.write(onNodeWithTag(tag).captureToImage().toAwtImage(), "png", File(it, "$name.png"))
                }
            }
            click("chart-layout-menu")
            click("chart-layout-TWO_COLUMNS")
            click("chart-new-workspace")
            waitUntil(timeoutMillis = 8000) { runtime.desktopLayoutTarget?.invoke() == "c1" }
            click("detach-workspace-c1")
            waitUntil(timeoutMillis = 8000) { "chart-c1" in windows.open }
            click("chart-new-workspace")
            waitUntil(timeoutMillis = 8000) { runtime.desktopLayoutTarget?.invoke() == "c2" }
            // The fake detached window overlays the lower half of the main test surface.
            onNode(hasTestTag("open-settings") and !hasAnyAncestor(hasTestTag("fake-window-chart-c1")))
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            click("settings-nav-SETTINGS_APPEARANCE")
            onNodeWithText("全局设置").assertExists()
            onNodeWithText("按布局设置").assertExists()
            onNodeWithTag("settings-chart-history").assert(hasAnyAncestor(hasTestTag("settings-appearance-section")))
            onNodeWithTag("settings-chart-watermark").assert(hasAnyAncestor(hasTestTag("settings-chart-section")))
            onNodeWithTag("settings-bid-ask").assert(hasAnyAncestor(hasTestTag("settings-chart-section"))).assertIsOff()
            click("settings-bid-ask")
            saved { it.axisForLayout("c2").bidAskLines }
            assertFalse(prefs.preferences.value.axisForLayout("main").bidAskLines)
            assertFalse(prefs.preferences.value.axisForLayout("c1").bidAskLines)
            click("settings-bid-ask-all")
            val openAxes = setOf("main", "c1", "c2")
            saved { p -> openAxes.all { p.axisForLayout(it).bidAskLines } }
            onNodeWithTag("settings-bid-ask").assertIsOn()
            assertTrue(prefs.priceAxis.value.bidAskLines)
            // Changing the source tab later does not keep the other layouts linked.
            click("settings-bid-ask")
            saved { !it.axisForLayout("c2").bidAskLines }
            assertTrue(prefs.preferences.value.axisForLayout("main").bidAskLines)
            assertTrue(prefs.preferences.value.axisForLayout("c1").bidAskLines)
            click("settings-bid-ask")
            saved { it.axisForLayout("c2").bidAskLines }
            val previousSampling = desktopSampling
            try {
                runOnIdle { desktopSampling = ChartSamplingSettings(store) { com.unitrading.DesktopChartSampler(it) } }
                onNodeWithTag("settings-chart-sampling-NATIVE").assert(hasAnyAncestor(hasTestTag("settings-appearance-section")))
                capture("settings-window", "layout-settings")
            } finally {
                runOnIdle { desktopSampling = previousSampling }
            }
            val search = onNodeWithTag("settings-search")
            search.performTextReplacement("高低点标记")
            onNodeWithTag("settings-bid-ask").assertDoesNotExist()
            onNodeWithTag("settings-extremes").assertIsOff()
            click("settings-extremes")
            saved { it.axisForLayout("c2").showExtremes }
            assertFalse(prefs.preferences.value.axisForLayout("main").showExtremes)
            click("settings-extremes-all")
            saved { p -> openAxes.all { p.axisForLayout(it).showExtremes } }
            click("settings-extremes")
            saved { !it.axisForLayout("c2").showExtremes }
            assertTrue(prefs.preferences.value.axisForLayout("main").showExtremes)
            assertTrue(openAxes.all { prefs.preferences.value.axisForLayout(it).bidAskLines })
            search.performTextReplacement("应用到全部")
            onNodeWithTag("settings-chart-watermark").assertExists()
            onNodeWithTag("open-theme").assertDoesNotExist()
            search.performTextClearance()
            click("settings-nav-SETTINGS_APPEARANCE")
            click("open-theme")
            onNodeWithTag("settings-editor-apply-all").assertDoesNotExist()
            click("theme-cancel")
            click("settings-chart-watermark")
            saved { !it.displayFor("c2").showChartWatermark }
            assertTrue(prefs.preferences.value.displayFor("main").showChartWatermark)
            click("settings-candle-colors")
            onNodeWithTag("theme-color-UP").performTextReplacement("#2165C5")
            capture("theme-settings", "layout-candles")
            click("settings-editor-apply-all")
            val ids = setOf("main", "c1", "c2")
            saved { p -> ids.all { p.displayFor(it).candleColors["UP"] == "#2165C5" } }
            assertTrue(prefs.preferences.value.displayFor("main").showChartWatermark)
            assertEquals("#1488FF", prefs.preferences.value.axisColors.label)
            click("settings-watermark-all")
            saved { p -> ids.none { p.displayFor(it).showChartWatermark } }
            click("settings-axis-colors")
            click("axis-colors-reset")
            click("settings-editor-apply-all")
            saved { p -> ids.all { p.displayFor(it).axisColors == AxisColors() } }
            click("settings-trading-day-divider")
            click("trading-day-divider-visible")
            click("settings-editor-apply-all")
            saved { p -> ids.all { p.displayFor(it).tradingDayDivider.visible } }
            click("settings-chart-timezone")
            onNodeWithTag("settings-timezone-search").performTextReplacement("芝加哥")
            click("settings-timezone-CHICAGO")
            saved { it.displayFor("c2").chartTimeZone == ChartTimeZone.CHICAGO }
            assertEquals(ChartTimeZone.SHANGHAI, prefs.preferences.value.chartTimeZone)
            click("settings-timezone-all")
            saved { p -> ids.all { p.displayFor(it).chartTimeZone == ChartTimeZone.CHICAGO } }
            click("settings-chart-margins")
            onNodeWithTag("margin-right").performTextReplacement("27")
            click("margin-all")
            saved { p -> (ids + "split1").all { p.marginsFor(it)?.rightBars == 27 } }
            val after = ChartPreferencesController(store).preferences.value
            assertEquals(8, after.marginsFor("split2")?.rightBars)
            assertNull(after.defaultMargins)
            assertFalse(after.showHistory)
            assertTrue(after.tradingDayDivider.visible)
            assertEquals("#2165C5", after.candleColors["UP"])
            click("close-settings")
            click("chart-new-workspace")
            waitUntil(timeoutMillis = 8000) { runtime.desktopLayoutTarget?.invoke() == "c3" }
            val fresh = prefs.preferences.value
            assertFalse(fresh.axisForLayout("c3").bidAskLines)
            assertTrue(fresh.axisForLayout("c2").bidAskLines)
            assertTrue(fresh.displayFor("c3").showChartWatermark)
            assertEquals(ChartTimeZone.SHANGHAI, fresh.displayFor("c3").chartTimeZone)
            assertNull(fresh.marginsFor("c3"))
            assertTrue(broker.placed.isEmpty())
        }
}
