package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.datetime.*
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class AnalysisLayoutTest {
    private val zone = TimeZone.of("America/Chicago")
    private val now = Clock.System.now().toLocalDateTime(zone).date
    private val month = LocalDate(now.year, now.month, 1)
    private val account = AccountInfo("1", "P1 · Demo")
    private fun row(day: Int, amount: Long?, symbol: String, minute: Int): ClosedTrade {
        val end = LocalDateTime(month.year, month.month, day, 10, minute).toInstant(zone).toEpochMilliseconds()
        return ClosedTrade("demo-$day-$minute", "p", symbol, if (day % 3 == 0) Side.SELL else Side.BUY,
            100, 10200, 10210, end - 62000, end, amount?.times(1_000_000), "demo")
    }
    private val series = listOf(280L, -108, 240, 122, -130, 653, 260, -275, 103, 267, -155, 310, -180, 70, 460, 270)
    private val days = (1..26).filter { LocalDate(month.year, month.month, it).dayOfWeek.isoDayNumber < 6 }
    private val rows = series.mapIndexed { i, value -> row(days[i], value, if (i % 2 == 0) "MNQH7" else "MESH7", i) } +
        row(days[7], null, "MNQH7", 30) + row(days[16], null, "MESH7", 49)
    private fun ComposeUiTest.save(tag: String, file: String) {
        val out = File("../artifacts/analytics-p1/$file.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onNodeWithTag(tag).captureToImage().toAwtImage(), "png", out)
    }

    @Test fun periodAndReviewFollowTheActiveSymbol() = runDesktopComposeUiTest(width = 600, height = 820) {
        setContent { TradingTheme {
            AccountAnalyticsPage(account, rows, Modifier.requiredSize(600.dp, 820.dp), showHeading = false)
        } }
        onNodeWithTag("analytics-dates").assertTextContains(month.toString(), substring = true)
        onNodeWithTag("analytics-filter-symbol").performClick()
        onNodeWithTag("analytics-symbol-MNQH7").performClick()
        onNodeWithTag("analytics-review-entry").assertTextContains("1 项待核对").performClick()
        onNodeWithTag("analytics-tab-review").assertIsSelected()
        onNodeWithTag("analytics-filter-range").performClick()
        onNodeWithTag("analytics-range-all").performClick()
        val dates = rows.filter { it.symbol == "MNQH7" }.map { Instant.fromEpochMilliseconds(it.closedAtMs).toLocalDateTime(zone).date }
        onNodeWithTag("analytics-dates").assertTextEquals("${dates.min()} – ${dates.max()}")
        onNodeWithTag("analytics-tab-overview").performClick()
        val top = listOf("net", "win", "ratio", "drawdown").map {
            onNodeWithTag("analytics-value-$it").fetchSemanticsNode().boundsInRoot.top
        }
        assertTrue(top.max() - top.min() < 1.1f)
    }

    @Test fun narrowAndWidePanelsRetainDataAndRespectTheme() = runDesktopComposeUiTest(width = 1440, height = 1024) {
        var width by mutableStateOf(360)
        var theme by mutableStateOf(ThemePreset.DARK)
        var font by mutableStateOf(1f)
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, font), LocalTabletWorkspace provides (width == 360),
                LocalChartPlatform provides if (width == 360) ChartPlatform.ANDROID else ChartPlatform.DESKTOP) {
                TradingTheme(ThemeSettings(theme)) {
                    AccountAnalyticsPage(account, rows, Modifier.requiredSize(width.dp, 992.dp), showHeading = false)
                }
            }
        }
        for (w in listOf(360, 440, 900, 1380)) {
            runOnIdle {
                width = w
                theme = when(w) { 440 -> ThemePreset.TRADINGV; 900 -> ThemePreset.LIGHT; else -> ThemePreset.DARK }
            }
            waitForIdle()
            onNodeWithTag("analytics-value-net").assertTextEquals(money(tradeStatistics(rows).netMicros!!, true))
            onNodeWithTag("analytics-value-win").assertTextEquals("68.75%")
            onNodeWithTag("analytics-pending-count").assertTextContains("2 笔", substring = true)
            onNodeWithTag("analytics-trend").assertIsDisplayed()
            onNodeWithTag("analytics-calendar").assertIsDisplayed()
            save("analytics-dashboard", "summary-$w")
        }
        onNodeWithTag("analytics-daily").performClick().assertIsSelected()
        onNodeWithTag("analytics-filter-symbol").performClick()
        onNodeWithTag("analytics-symbol-MNQH7").performClick()
        val known = tradeStatistics(rows.filter { it.symbol == "MNQH7" })
        onNodeWithTag("analytics-value-net").assertTextEquals(money(known.netMicros!!, true))
        onNodeWithTag("analytics-pending-count").assertTextContains("1 笔", substring = true)
        val date = LocalDate(month.year, month.month, days[7])
        onNodeWithTag("calendar-day-$date").performClick()
        onNodeWithTag("account-analytics").performScrollToNode(hasTestTag("analytics-day-detail"))
        onNodeWithText("净盈亏 —").assertExists()
        onNodeWithTag("analytics-tab-trades").performClick()
        onNodeWithTag("analytics-tab-calendar").performClick()
        onNodeWithTag("account-analytics").performScrollToNode(hasTestTag("analytics-day-detail"))
        onNodeWithText(date.toString()).assertExists()
        onNodeWithTag("analytics-tab-overview").performClick()
        onNodeWithTag("analytics-daily").assertIsSelected()
        onNodeWithTag("analytics-filter-symbol").assertTextContains("MNQH7")
        onNodeWithTag("analytics-expand").performClick()
        onNodeWithTag("analytics-expanded").assertIsDisplayed()
        save("analytics-expanded", "expanded")
        onNodeWithTag("analytics-collapse").performClick()
        onNodeWithTag("analytics-expanded").assertDoesNotExist()
        onNodeWithTag("analytics-value-net").assertTextEquals(money(known.netMicros!!, true))
        runOnIdle { width = 360; font = 1.5f }
        waitForIdle()
        onNodeWithTag("analytics-value-net").assertTextEquals(money(known.netMicros!!, true))
        save("analytics-dashboard", "large-text")
    }

    @Test fun unknownResultsDoNotBecomeZeroAndAllLoadedSurvivesCalendarPaging() =
        runDesktopComposeUiTest(width = 520, height = 980) {
            val only = rows.filter { it.netPnlMicros == null }
            setContent { TradingTheme { AccountAnalyticsPage(account, only, Modifier.requiredSize(520.dp, 980.dp), showHeading = false) } }
            onNodeWithTag("analytics-value-net").assertTextEquals("—")
            onNodeWithTag("analytics-value-win").assertTextEquals("—")
            onNodeWithTag("analytics-filter-range").performClick()
            onNodeWithTag("analytics-range-all").performClick()
            onNodeWithTag("calendar-previous").performClick()
            onNodeWithTag("analytics-filter-range").assertTextContains("全部已加载")
            onNodeWithTag("analytics-pending-count").assertTextContains("2 笔", substring = true)
            onNodeWithTag("analytics-tab-review").performClick()
            onAllNodesWithText("净盈亏 —").assertCountEquals(2)
            save("analytics-dashboard", "review")
        }
}
