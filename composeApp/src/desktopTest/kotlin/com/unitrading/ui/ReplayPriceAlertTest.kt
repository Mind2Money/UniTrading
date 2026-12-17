package com.unitrading.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.MAX_ALERT_RULES
import com.unitrading.app.UiLanguage
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ReplayPriceAlertTest {
    private val mes = Instrument("MES", "MES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1_250_000,
        minLotsHundredths = 100, lotStepHundredths = 100, quantityDecimals = 0)
    private val mnq = mes.copy(symbol = "MNQ")
    private fun ReplayPriceAlerts.add(spec: Instrument, price: Long, start: Long = 100L) {
        open(spec, price)
        save(requireNotNull(editor), price, start)
    }

    @Test fun pricesFollowSourceTimeAcrossPanesWithoutBackfillOrDuplicates() {
        val book = ReplayPriceAlerts()
        book.add(mes, 10_000)
        book.add(mnq, 10_000)
        book.add(mes, 10_025)
        book.add(mes, 10_025)
        assertEquals(3, book.levels.size)
        val bar = Candle(100, 10_050, 10_075, 10_050, 10_050)
        book.advance("MES", 9_975, bar.copy(timeMs = 99))
        assertTrue(book.triggered.isEmpty())
        book.advance("MES", 9_975, bar)
        book.advance("MES", 9_975, bar)
        assertEquals(2, book.triggered.size)
        assertTrue(book.chartLevels("MES").isEmpty())
        assertEquals(10_000L, book.chartLevels("MNQ").single().price)
        book.advance("MNQ", 10_025, bar.copy(low = 10_000))
        assertEquals(3, book.triggered.size)
        assertTrue(book.levels.isEmpty())
        book.add(mes, 10_100)
        book.advance("MES", 10_125, bar)
        assertEquals(4, book.triggered.size)
    }

    @Test fun tickValidationCountLimitAndEditsApplyToTheSession() {
        val book = ReplayPriceAlerts()
        book.add(mes, 10_001)
        assertTrue(book.levels.isEmpty())
        for (i in 1..MAX_ALERT_RULES) book.add(mes, i * 25L)
        book.add(mnq, 25)
        assertEquals(MAX_ALERT_RULES, book.levels.size)
        assertTrue(book.chartLevels("MNQ").isEmpty())
        book.open(mes, 25, edit = true)
        book.save(requireNotNull(book.editor), 10_000, 100)
        assertTrue(book.levels.any { it.price == 10_000L })
        assertEquals(MAX_ALERT_RULES, book.levels.size)
        book.remove(book.levels.last())
        assertEquals(MAX_ALERT_RULES - 1, book.levels.size)
    }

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

    @Test fun desktopMenuCreatesAPriceOnlyMarkAndPausesOnce() = runDesktopComposeUiTest(width = 1520, height = 930) {
        replay()
        onNodeWithTag("plot-menu-alert").performClick()
        onNodeWithTag("replay-alert-editor").assertExists()
        onNodeWithText("Replay price alerts").assertIsDisplayed()
        onNodeWithTag("alert-condition").assertDoesNotExist()
        onNodeWithTag("alert-price").assertDoesNotExist()
        onNodeWithTag("replay-alert-price").performTextReplacement("100.01")
        onNodeWithTag("replay-alert-save").assertIsNotEnabled()
        onNodeWithTag("replay-alert-price").performTextReplacement("100.25")
        onNodeWithTag("replay-alert-save").performClick()
        onNodeWithTag("chart-alert-10025").assertExists()
        onNodeWithTag("replay-alert-fired").assertDoesNotExist()
        onNodeWithTag("replay-play").performClick()
        mainClock.advanceTimeBy(1350)
        onNodeWithTag("replay-alert-fired").assertExists()
        onNodeWithTag("replay-alert-ok").performClick()
        onNodeWithTag("chart-alert-10025").assertDoesNotExist()
        onNodeWithTag("replay-next").performClick()
        onNodeWithTag("replay-alert-fired").assertDoesNotExist()
    }

    @Test fun tabletMenuIsUnchangedAndToolbarCanManageLevels() = runDesktopComposeUiTest(width = 1120, height = 810) {
        replay(tablet = true)
        onNodeWithTag("compact-plot-menu").assertExists()
        onNodeWithTag("plot-menu-alert").assertDoesNotExist()
        onNodeWithTag("plot-reset").performClick()
        onNodeWithTag("open-alerts").performClick()
        onNodeWithTag("replay-alert-price").performTextReplacement("100.50")
        onNodeWithTag("replay-alert-save").performClick()
        onNodeWithTag("open-alerts").performClick()
        onNodeWithTag("replay-alert-remove-MES-10050").performClick()
        onNodeWithTag("replay-alert-remove-MES-10050").assertDoesNotExist()
    }
}
