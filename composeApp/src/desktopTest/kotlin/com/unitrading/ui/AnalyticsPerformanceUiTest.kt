package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.test.Test
import kotlin.time.Clock

@OptIn(ExperimentalTestApi::class)
class AnalyticsPerformanceUiTest {
    private val account = AccountInfo("SIM", "TDV Demo")
    private val date = Clock.System.now().toLocalDateTime(chicagoZone).date.minus(3, DateTimeUnit.DAY)
    private val close = LocalDateTime(date, LocalTime(11, 0)).toInstant(chicagoZone).toEpochMilliseconds()
    private val plus = ClosedTrade("1", "a", "MNQH7", Side.BUY, 100, 100, 102,
        close - 300_000, close, 2_500_000, "test", 3_000_000, 500_000)
    private val pending = plus.copy(id = "2", symbol = "MESH7", side = Side.SELL, grossPnlMicros = -1_000_000,
        netPnlMicros = null, feesMicros = null)

    @Test fun confirmedFeesRefreshGroupsAndDayOpensMatchingDetails() = runDesktopComposeUiTest(width = 1160, height = 1100) {
        var second by mutableStateOf(pending)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                TradingTheme {
                    AccountAnalyticsPage(account, listOf(plus, second), Modifier.requiredSize(1100.dp, 1060.dp), showHeading = false)
                }
            }
        }
        onNodeWithTag("analytics-cme", useUnmergedTree = true).assertTextEquals("CME 交易日")
        onNodeWithTag("analytics-filter-zone").assertDoesNotExist()
        onNodeWithTag("analytics-filter-range").performClick()
        onNodeWithTag("analytics-range-all").performClick()
        onNodeWithTag("analytics-tab-performance").performClick()
        onNodeWithTag("performance-symbols-MNQH7-net").assertTextEquals("+2.50")
        onNodeWithTag("performance-symbols-MESH7-net").assertDoesNotExist()
        onNodeWithTag("performance-fees").assertTextEquals("0.50")
        runOnIdle { second = pending.copy(netPnlMicros = -1_500_000, feesMicros = 500_000) }
        onNodeWithTag("performance-symbols-MESH7-net").assertTextEquals("-1.50")
        onNodeWithTag("performance-fees").assertTextEquals("1.00")
        onNodeWithTag("performance-gross").assertTextEquals("+2.00")
        onNodeWithTag("analytics-value-net").assertTextEquals("+1.00")
        onNodeWithTag("performance-period-month").performClick()
        onNodeWithTag("performance-month-${LocalDate(date.year, date.month, 1)}-net").assertTextEquals("+1.00")
        onNodeWithTag("performance-period-day").performClick()
        onNodeWithTag("performance-day-$date-net", useUnmergedTree = true).assertTextEquals("+1.00")
        onNodeWithText(date.toString()).performClick()
        onNodeWithTag("analytics-tab-calendar").assertIsSelected()
        onNodeWithTag("analytics-day-detail").assertIsDisplayed()
    }

    @Test fun tabletKeepsContractFilterAndShowsNoInventedTotalsForPendingOnly() =
        runDesktopComposeUiTest(width = 760, height = 1000) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides true,
                    LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingTheme {
                        AccountAnalyticsPage(account, listOf(plus, pending), Modifier.requiredSize(360.dp, 940.dp), showHeading = false)
                    }
                }
            }
            onNodeWithTag("analytics-filter-range").performClick()
            onNodeWithTag("analytics-range-all").performClick()
            onNodeWithTag("analytics-tab-performance").assertIsDisplayed().performClick()
            onNodeWithTag("performance-symbols-MNQH7-net").assertIsDisplayed()
            onNodeWithTag("performance-period-day").performScrollTo().performClick().assertIsSelected()
            onNodeWithTag("analytics-filter-symbol").performClick()
            onNodeWithTag("analytics-symbol-MESH7").performClick()
            onNodeWithTag("performance-dashboard").assertDoesNotExist()
            onNodeWithTag("analytics-value-net").assertTextEquals("—")
            onNodeWithTag("analytics-tab-trades").performClick()
            onNodeWithTag("analytics-filter-symbol").assertTextContains("MESH7")
        }
}
