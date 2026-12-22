package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.chart.PriceAxisSettings
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class PhoneChartPanelsTest {
    @Test fun phoneDefaultsAndUserOptOutSurviveRestart() = runTest {
        val store = MemorySnapshotStore().apply { write("chart-v1", """{"favoriteMinutes":[5,15]}""") }
        val prefs = ChartPreferencesController(store)
        val original = prefs.preferences.value
        assertEquals(PriceAxisSettings(), original.axisForScreen(false))
        val phone = original.axisForScreen(true)
        assertTrue(phone.fitAllBars && phone.chartOnly)
        prefs.selectPriceAxis(phone.copy(chartOnly = false))
        assertTrue(prefs.savePriceAxis())
        val restored = ChartPreferencesController(store)
        assertEquals(phone.copy(chartOnly = false), restored.preferences.value.axisForScreen(true))
        restored.selectPriceAxis(PriceAxisSettings())
        assertTrue(restored.savePriceAxis())
        assertEquals(PriceAxisSettings(), ChartPreferencesController(store).preferences.value.axisForScreen(true))
        val custom = PriceAxisSettings(inverted = true, lockRatio = true)
        assertEquals(custom, original.copy(priceAxis = custom).axisForScreen(true))
    }

    @Test fun priceMenuUsesTwoColumnsAndKeepsSettingsAccessible() = runDesktopComposeUiTest(width = 390, height = 740) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        setContent { CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
            Box(Modifier.requiredSize(390.dp, 740.dp)) { TradingScreen(runtime) }
        } }
        onNodeWithTag("price-axis-menu-button").performClick()
        val menu = onNodeWithTag("price-axis-menu").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(menu.width < 220f && menu.height <= 445f, menu.toString())
        onNodeWithTag("axis-menu-fit").assertIsSelected()
        onNodeWithTag("axis-menu-chart").assertIsSelected()
        val first = onNodeWithTag("axis-menu-REGULAR").assertIsSelected().fetchSemanticsNode().boundsInRoot
        val second = onNodeWithTag("axis-menu-PERCENT").fetchSemanticsNode().boundsInRoot
        assertTrue(second.top == first.top && first.right <= second.left)
        onNodeWithTag("axis-menu-check-REGULAR", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("axis-menu-check-PERCENT", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("axis-menu-chart").performClick().assertIsNotSelected()
        onNodeWithTag("axis-menu-labels").performScrollTo().performClick()
        onNodeWithTag("axis-menu-colors").performScrollTo().assertIsDisplayed()
        onNodeWithTag("chart-menu-back").performClick()
        onNodeWithTag("axis-menu-fit").assertIsSelected().performClick()
        onNodeWithTag("price-axis-menu-button").performClick()
        onNodeWithTag("axis-menu-fit").assertIsNotSelected()
        onNodeWithTag("axis-menu-chart").assertIsNotSelected()
    }

    private fun indicators(width: Int, height: Int) = runDesktopComposeUiTest(width = width, height = height) {
        val store = MemorySnapshotStore()
        val controller = IndicatorController(store)
        val library = IndicatorLibrary(store)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                TradingTheme { PhonePanelScale(true, .86f) { IndicatorPickerDialog(controller, library) {} } }
            }
        }
        fun bounds(tag: String) = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val empty = bounds("indicator-picker")
        assertTrue(empty.width < width * .96f && empty.height <= 225f, empty.toString())
        assertTrue(bounds("indicator-section-favorites").top == bounds("indicator-section-pine-library").top)
        onNodeWithTag("indicator-section-pine").performClick().assertIsSelected()
        val pine = bounds("indicator-picker")
        assertTrue(pine.height <= maxOf(325f, height * .68f), pine.toString())
        onNodeWithTag("indicator-search").performTextInput("Supertrend")
        onNodeWithTag("indicator-search-clear").performClick()
        onNodeWithTag("indicator-pine-add-source").performScrollTo().performTextInput("plot(close)")
        onNodeWithTag("indicator-pine-import").performScrollTo().assertIsDisplayed()
        onNodeWithTag("indicator-pine-add").assertIsEnabled().performScrollTo().assertIsDisplayed()
        onNodeWithTag("indicator-section-pine-library").performClick().assertIsSelected()
        onNodeWithTag("pine-library-source").performScrollTo().assertIsDisplayed()
        onNodeWithTag("install-pine-library").performScrollTo().assertIsDisplayed()
        onNodeWithTag("indicator-section-pine").performClick()
        onNodeWithTag("indicator-pine-add-source").assertTextContains("plot(close)")
        onNodeWithTag("close-indicator-picker").assertIsDisplayed()
    }

    @Test fun compactPortrait() = indicators(370, 625)
    @Test fun narrowPhone() = indicators(320, 568)
    @Test fun compactLandscape() = indicators(740, 340)
}
