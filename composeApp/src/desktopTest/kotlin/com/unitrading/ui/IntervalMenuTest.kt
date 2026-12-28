package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.unitrading.app.tdv
import com.unitrading.broker.Timeframe
import com.unitrading.chart.IntervalControl
import com.unitrading.chart.IntervalOptions
import com.unitrading.chart.RangeIntervalOptions
import com.unitrading.chart.rangeDistance
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class IntervalMenuTest {
    @Test fun rangePreviewUsesTheExactTickSizeAndNeverRoundsSmallStepsToZero() {
        val quarter = tdv.copy(displayPriceDecimals = 2)
        assertEquals("25.00", rangeDistance(quarter, 100))
        assertEquals("4.25", rangeDistance(quarter, 17))
        assertEquals("0.000125", rangeDistance(quarter.copy(tickSize = 125), 1))
        assertNull(rangeDistance(null, 8))
        assertNull(rangeDistance(quarter.copy(tickSize = Long.MAX_VALUE), 3))
        assertNull(rangeDistance(quarter, 0))
    }

    @Test fun filterAndLiveConversionDoNotChangeTheChartUntilApplied() = runDesktopComposeUiTest(width = 780, height = 700) {
        var applied: Int? = null
        val selected = mutableStateListOf(Timeframe.M1)
        setContent {
            TradingTheme {
                IntervalControl(Timeframe.M1, { error("Unexpected time selection") },
                    IntervalOptions(favorites = selected, onToggleFavorite = { if (!selected.remove(it)) selected.add(it) },
                        range = RangeIntervalOptions(null, { applied = it }, {})), instrument = tdv.copy(displayPriceDecimals = 2))
            }
        }
        onNodeWithTag("interval-menu").performClick()
        onNodeWithTag("interval-favorite-5").performClick()
        onNodeWithTag("interval-filter").performClick()
        onNodeWithTag("interval-option-5").assertExists()
        onNodeWithTag("interval-option-15").assertDoesNotExist()
        onNodeWithTag("interval-group-range").performClick()
        onNodeWithTag("range-focus-custom").performClick()
        onNodeWithTag("range-custom-ticks").assertIsFocused().performTextReplacement("10001")
        onNodeWithTag("range-apply-custom").assertIsNotEnabled()
        onNodeWithTag("range-custom-ticks").performTextReplacement("17")
        onNodeWithText("4.25 点", substring = true).assertExists()
        assertNull(applied)
        onNodeWithTag("range-apply-custom").performClick()
        onNodeWithTag("interval-picker").assertDoesNotExist()
        assertEquals(17, applied)
    }
}
