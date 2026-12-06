package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.ChartChrome
import com.unitrading.chart.ChartIndicatorControls
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import androidx.compose.ui.unit.dp
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class TouchIndicatorActionsTest {
    @Test fun phoneRevealsOneRowOnTap() = verify(ChartPlatform.ANDROID, 400)
    @Test fun tabletRevealsOneRowOnTap() = verify(ChartPlatform.IOS, 840)

    private fun verify(platform: ChartPlatform, width: Int) = runDesktopComposeUiTest(width = width, height = 640) {
        val configs = listOf(IndicatorConfig("ma", IndicatorKind.MA), IndicatorConfig("rsi", IndicatorKind.RSI))
        setContent {
            CompositionLocalProvider(LocalChartPlatform provides platform) {
                TradingTheme {
                    ChartIndicatorControls(configs, emptyList(), 0, Instrument("MES", "MES", "期货", 2, tickValueMicrosPerLot = 1),
                        ChartChrome(onIndicatorVisibility = {}, onEditIndicator = { _, _ -> }, onDeleteIndicator = {}),
                        touch = true, Timeframe.M1, collapsed = false, maxHeight = 220.dp, onToggle = {})
                }
            }
        }
        onNodeWithTag("indicator-row-settings-ma").assertDoesNotExist()
        onNodeWithTag("indicator-row-ma").performTouchInput { click(center) }
        onNodeWithTag("indicator-row-settings-ma").assertIsDisplayed()
        onNodeWithTag("indicator-row-visibility-ma").assertIsDisplayed()
        onNodeWithTag("indicator-row-delete-ma").assertIsDisplayed()
        onNodeWithTag("indicator-row-rsi").performTouchInput { click(center) }
        onNodeWithTag("indicator-row-settings-ma").assertDoesNotExist()
        onNodeWithTag("indicator-row-settings-rsi").assertIsDisplayed()
        onNodeWithTag("indicator-row-rsi").performTouchInput { click(center) }
        onNodeWithTag("indicator-row-settings-rsi").assertDoesNotExist()
    }
}
