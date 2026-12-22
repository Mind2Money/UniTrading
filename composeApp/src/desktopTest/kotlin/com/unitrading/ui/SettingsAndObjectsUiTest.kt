package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.unitrading.app.*
import com.unitrading.broker.Instrument
import com.unitrading.chart.*
import com.unitrading.chart.drawing.ChartDrawings
import com.unitrading.chart.drawing.DrawingPoint
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SettingsAndObjectsUiTest {
    private fun DesktopComposeUiTest.openSettings(): TradingRuntime {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        runtime.paused.value = true
        runBlocking { InterfaceGuide.entries.forEach { runtime.tradingPreferences.finishGuide(it) } }
        setContent { TradingScreen(runtime) }
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").performClick()
        return runtime
    }

    @Test fun colorsUseOneSettingsWindowAndOnlyCommitOnSave() = runDesktopComposeUiTest(width = 1200, height = 790) {
        val runtime = openSettings()
        val original = runtime.theme.settings.value
        onNodeWithTag("settings-candle-colors").performScrollTo().performClick()
        onNodeWithTag("theme-settings").assert(hasAnyAncestor(hasTestTag("settings-window")))
        onNodeWithTag("theme-color-UP-pick").performScrollTo().performClick()
        onNodeWithTag("theme-swatch-089981").assert(hasAnyAncestor(hasTestTag("theme-settings"))).performClick()
        onNodeWithTag("theme-color-UP").assertTextContains("#089981")
        assertEquals(original, runtime.theme.settings.value)
        onNodeWithTag("theme-cancel").performClick()
        onNodeWithTag("settings-nav-SETTINGS_APPEARANCE").assertIsSelected()
        onNodeWithTag("settings-candle-colors").performScrollTo().performClick()
        onNodeWithTag("theme-color-UP").assertTextContains(colorHex(themePalette(original).UpBody))
        onNodeWithTag("theme-color-UP").performTextReplacement("#008877")
        onNodeWithTag("theme-color-DOWN-pick").performScrollTo().performClick()
        onNodeWithTag("theme-swatch-089981").performClick()
        onNodeWithTag("theme-reset-one").performClick()
        onNodeWithTag("theme-save").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.candleColors["UP"] == "#008877" }
        assertEquals(original, runtime.theme.settings.value)
        assertEquals(6, runtime.chartPreferences.preferences.value.candleColors.size)
        onNodeWithTag("open-theme").performScrollTo().performClick()
        onNodeWithTag("theme-color-UP").assertDoesNotExist()
        onNodeWithTag("theme-color-GRID").performTextReplacement("#12")
        onNodeWithTag("theme-save").assertIsNotEnabled()
        onNodeWithTag("theme-color-GRID").performTextReplacement("bada55")
        onNodeWithTag("theme-save").assertIsEnabled()
        onNodeWithTag("theme-save").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.theme.settings.value.colors["GRID"] == "#BADA55" }
        assertEquals(setOf("GRID"), runtime.theme.settings.value.colors.keys)
        assertEquals("#008877",runtime.chartPreferences.preferences.value.candleColors["UP"])
        onNodeWithTag("open-theme").assertIsDisplayed()
    }

    @Test fun phoneReturnsToTheSameRowAndSearchesTimeZones() = runDesktopComposeUiTest(width = 360, height = 680) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true)
        runtime.paused.value = true
        setContent { CompositionLocalProvider(LocalChartPlatform provides ChartPlatform.ANDROID) { TradingScreen(runtime) } }
        onNodeWithTag("nav-3").performClick()
        onNodeWithTag("settings-candle-colors").performScrollTo().performClick()
        onNodeWithTag("theme-color-DOWN_WICK-pick").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("theme-swatch-F23645").assertIsDisplayed().performClick()
        onNodeWithTag("theme-save").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.candleColors["DOWN_WICK"] == "#F23645" }
        onNodeWithTag("settings-candle-colors").assertIsDisplayed()
        onNodeWithTag("settings-chart-timezone").performScrollTo().performClick()
        onNodeWithTag("settings-timezone-search").performTextInput("芝加哥")
        onNodeWithTag("settings-timezone-TOKYO").assertDoesNotExist()
        onNodeWithTag("settings-timezone-CHICAGO").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.chartPreferences.preferences.value.chartTimeZone == ChartTimeZone.CHICAGO }
        onNodeWithTag("settings-chart-timezone").assertIsDisplayed()
    }

    @Test fun filteredTreePreservesLayerOrderAndEditsOnlyTheMatchingObject() = runDesktopComposeUiTest(width = 360, height = 690) {
        val store = MemorySnapshotStore()
        val instrument = Instrument("MNQ", "MNQ", "Futures", 2, 25, 500000)
        val drawings = ChartDrawings(store).apply {
            bind(instrument.symbol)
            addHorizontalLine(DrawingPoint(1700000000000, 2660000.0))
            addHorizontalLine(DrawingPoint(1700000000000, 2670000.0))
        }
        val layers = ChartObjectLayers(store)
        val first = drawings.drawings.first().id
        val last = drawings.drawings.last().id
        var indicators by mutableStateOf(listOf(IndicatorConfig("a", IndicatorKind.MACD), IndicatorConfig("b", IndicatorKind.MA)))
        setContent {
            CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH, LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingTheme { ChartObjectsDialog(instrument, drawings, indicators, layers, { indicators = it }, {}, phone = true) }
            }
        }
        onNodeWithTag("object-tree-search").performTextInput("26600")
        onNodeWithTag("object-drawing-$last").assertDoesNotExist()
        onNodeWithTag("object-drawing-visibility-$first").assertIsDisplayed().performClick()
        assertTrue(drawings.drawings.first().hidden)
        assertFalse(drawings.drawings.last().hidden)
        onNodeWithTag("object-layer-menu-drawing:$first").performClick()
        onNodeWithTag("object-layer-forward-drawing:$first").performClick()
        waitUntil(timeoutMillis = 5_000) { layers.forSymbol("MNQ").containsKey("drawing:$last") }
        val ranks = layers.forSymbol("MNQ")
        assertTrue(ranks.getValue("drawing:$first") > ranks.getValue("drawing:$last"))
        onNodeWithTag("object-tree-search-clear").performClick()
        onNodeWithTag("object-group-drawings").performClick()
        onNodeWithTag("object-drawing-$first").assertDoesNotExist()
        onNodeWithTag("object-tree-search").performTextInput("26700")
        onNodeWithTag("object-drawing-$last").assertIsDisplayed()
        onNodeWithTag("object-tree-search").performTextReplacement("macd")
        onNodeWithTag("object-indicator-visibility-a").assertContentDescriptionEquals("Hide").performClick()
        assertFalse(indicators.first().visible)
        assertTrue(indicators.last().visible)
        onNodeWithTag("object-tree-search").performTextReplacement("no such title")
        onNodeWithText("No matching objects").assertIsDisplayed()
        onNodeWithTag("object-tree-search-clear").performClick()
        onNodeWithTag("object-indicator-visibility-a").assertContentDescriptionEquals("Show")
    }
}
