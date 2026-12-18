package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.UiLanguage
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ReplayPriceAlertTest {
    private val mes = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private fun DesktopComposeUiTest.replay(tablet: Boolean = false) {
        val bars = (0..115).map { Candle(1_700_000_040_000L + it * 60_000L, 10_000, 10_025, 9_975, 10_000) }
        setContent { CompositionLocalProvider(LocalLanguage provides UiLanguage.ENGLISH) {
            TradingTheme { HistoricalReplayDialog(ReplayInput(mes, Timeframe.M1, false, ChartTimeZone.SHANGHAI,
                bars, emptyList()), tablet = tablet) {} }
        } }
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag("trading-chart").fetchSemanticsNodes().isNotEmpty() }
        val chart = onNodeWithTag("trading-chart")
        val size = chart.fetchSemanticsNode().size
        chart.performMouseInput {
            moveTo(Offset(size.width * .68f, size.height * .6f))
            press(MouseButton.Secondary)
            release(MouseButton.Secondary)
        }
    }

    @Test fun desktopReplayHasNoAlertActions() = runDesktopComposeUiTest(width = 1520, height = 930) {
        replay()
        verifyNoAlerts()
    }

    @Test fun tabletReplayHasNoAlertActions() = runDesktopComposeUiTest(width = 1120, height = 810) {
        replay(tablet = true)
        onNodeWithTag("compact-plot-menu").assertExists()
        verifyNoAlerts()
    }

    private fun DesktopComposeUiTest.verifyNoAlerts() {
        onNodeWithTag("plot-reset").assertExists()
        onNodeWithTag("plot-menu-alert").assertDoesNotExist()
        onNodeWithTag("plot-reset").performClick()
        onNodeWithTag("open-alerts").assertDoesNotExist()
        onNodeWithTag("replay-alert-editor").assertDoesNotExist()
        onNodeWithTag("replay-play").assertExists()
    }
}
