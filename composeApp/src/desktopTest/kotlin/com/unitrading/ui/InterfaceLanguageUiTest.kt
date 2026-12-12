package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.InterfaceLanguage
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingPreferencesController
import com.unitrading.app.TradingRuntime
import org.junit.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class InterfaceLanguageUiTest {
    @Test fun desktopSettingsSwitchAndChartStylesUpdateInPlace() = runDesktopComposeUiTest(width = 1360, height = 900) {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                Box(Modifier.requiredSize(1360.dp, 900.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("trading-chart").assertExists()
        onNodeWithTag("open-settings").performClick()
        onNodeWithTag("interface-language").performScrollTo().performClick()
        onNodeWithTag("language-en").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.language == InterfaceLanguage.ENGLISH }
        onNodeWithText("Accounts and connections").assertExists()
        onNodeWithTag("close-settings").performClick()
        onNodeWithTag("chart-style-menu").performClick()
        onNodeWithText("Candles").assertExists()
        assertEquals(InterfaceLanguage.ENGLISH, TradingPreferencesController(store).preferences.value.language)
    }

    @Test fun compactAndroidNavigationSwitchesBothWays() = runDesktopComposeUiTest(width = 430, height = 850) {
        val store = MemorySnapshotStore()
        val runtime = TradingRuntime(store, includeDemoBrokers = true).apply { paused.value = true }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.ANDROID) {
                Box(Modifier.requiredSize(430.dp, 850.dp)) { TradingScreen(runtime) }
            }
        }
        onNodeWithTag("nav-3").performClick()
        onNodeWithTag("interface-language").performScrollTo().performClick()
        onNodeWithTag("language-en").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.language == InterfaceLanguage.ENGLISH }
        onNodeWithTag("nav-1").assertTextContains("Chart")
        onNodeWithTag("interface-language").performScrollTo().performClick()
        onNodeWithTag("language-zh-Hans").performClick()
        waitUntil(timeoutMillis = 5_000) { runtime.tradingPreferences.preferences.value.language == InterfaceLanguage.CHINESE }
        onNodeWithTag("nav-1").assertTextContains("图表")
    }
}
