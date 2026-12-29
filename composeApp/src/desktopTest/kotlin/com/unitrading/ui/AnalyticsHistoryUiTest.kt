package com.unitrading.ui

import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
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
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.test.*
import kotlin.time.Clock

@OptIn(ExperimentalTestApi::class)
class AnalyticsHistoryUiTest {
    private val scope = LedgerAccount(BrokerDescriptor("tradovate-demo-42", "TDV Demo", "",
        environment = BrokerEnvironment.REMOTE_DEMO), "Demo", "SIM-A")
    private val account = AccountInfo("SIM-A", "SIM-A")
    private val store = AnalyticsHistoryStore(MemorySnapshotStore())
    private val spec = Instrument("MNQH7", "MNQ", "Futures", 2, 25, 500_000, lotStepHundredths = 100)
    private val live = AccountSnapshot(account.id, 0, 0)
    private fun ComposeUiTest.capture(tag: String, name: String) {
        val out = File("../artifacts/analytics-p34/$name.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onNodeWithTag(tag).captureToImage().toAwtImage(), "png", out)
    }

    @Test fun desktopMonthAndAdjacentDaysHaveIndependentChecks() = checkOverlappingWindows(tablet = false)

    @Test fun tabletMonthAndAdjacentDaysHaveIndependentChecks() = checkOverlappingWindows(tablet = true)

    private fun checkOverlappingWindows(tablet: Boolean) =
        runDesktopComposeUiTest(width = 1080, height = 960) {
            val historical = scope.copy(broker = scope.broker.copy(environment = BrokerEnvironment.RITHMIC_PAPER))
            val requests = CopyOnWriteArrayList<HistoryRange>()
            val source = object : AnalyticsHistoryProvider {
                override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch {
                    assertEquals(scope.accountId, accountId)
                    assertNull(symbol)
                    requests.add(HistoryRange(fromMs, untilMs))
                    return HistoryBatch(fromMs, untilMs, pages = 1, gap = HistoryGap.UNKNOWN_COVERAGE)
                }
            }
            val dates = AnalysisDates(true, chicagoZone, CmeTradingCalendars.snapshots.value)
            val today = dates.assign("ES", Clock.System.now().toEpochMilliseconds()).date
            // Two months back is inside retention, fully elapsed even at a trading-month boundary.
            val month = LocalDate(today.year, today.month, 1).minus(2, DateTimeUnit.MONTH)
            val (earlier, later) = (1..26).map { LocalDate(month.year, month.month, it) }
                .zipWithNext().first { (one, two) -> dates.window(one, null) != null && dates.window(two, null) != null }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides tablet,
                    LocalChartPlatform provides if (tablet) ChartPlatform.ANDROID else ChartPlatform.DESKTOP) {
                    TradingTheme {
                        AccountAnalyticsPage(account, emptyList(), Modifier.requiredSize(if (tablet) 360.dp else 1000.dp, 900.dp),
                            showHeading = false, ledgerAccount = historical, snapshot = live, instruments = listOf(spec),
                            historyStore = store, historyProvider = source)
                    }
                }
            }
            onNodeWithTag("analytics-tab-calendar").performClick()
            onNodeWithTag("analytics-cme", useUnmergedTree = true).assertTextContains("CME 交易日", substring = true)
            onNodeWithTag("analytics-filter-zone").assertDoesNotExist()
            repeat(2) { onNodeWithTag("calendar-previous").performClick() }
            val list = onNodeWithTag("account-analytics")
            val expected = mutableListOf<HistoryRange>()
            for (day in listOf(null, later, earlier)) {
                if (day != null) {
                    list.performScrollToIndex(0)
                    onNodeWithTag("calendar-day-$day").performScrollTo().performClick()
                }
                list.performScrollToNode(hasTestTag("history-check"))
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag("history-check") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                // Month and adjacent CME sessions have independent results and cooldowns.
                onNodeWithTag("history-gap").assertDoesNotExist()
                onNodeWithTag("history-cooldown").assertDoesNotExist()
                assertEquals(expected.toList(), requests.toList())
                expected.add(checkNotNull(dates.range(month, day, null)))
                onNodeWithTag("history-check").performScrollTo().performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("history-cooldown").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("history-gap").assertExists()
                onNodeWithTag("history-check").performScrollTo().assertIsNotEnabled().performTouchInput { click() }
                waitForIdle()
                assertEquals(expected.toList(), requests.toList())
            }
        }

    @Test fun desktopArchivedTdvSelectionOffersImportWithoutARequest() = checkArchivedTdv(false)

    @Test fun tabletArchivedTdvSelectionOffersImportWithoutARequest() = checkArchivedTdv(true)

    private fun checkArchivedTdv(tablet: Boolean) = runDesktopComposeUiTest(width = 1080, height = 960) {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val source = object : AnalyticsHistoryProvider {
            override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch {
                calls.incrementAndGet()
                return HistoryBatch(fromMs, untilMs, pages = 1)
            }
        }
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides tablet,
                LocalChartPlatform provides if (tablet) ChartPlatform.ANDROID else ChartPlatform.DESKTOP) {
                TradingTheme {
                    AccountAnalyticsPage(account, emptyList(), Modifier.requiredSize(if (tablet) 360.dp else 1000.dp, 900.dp),
                        showHeading = false, ledgerAccount = scope, snapshot = live, instruments = listOf(spec),
                        historyStore = store, historyProvider = source)
                }
            }
        }
        onNodeWithTag("analytics-tab-calendar").performClick()
        repeat(2) { onNodeWithTag("calendar-previous").performClick() }
        onNodeWithTag("account-analytics").performScrollToNode(hasTestTag("history-check"))
        onNodeWithTag("history-archived").assertExists()
        onNodeWithTag("history-check").performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        onNodeWithTag("statement-open").performScrollTo().assertIsEnabled().performClick()
        onNodeWithTag("statement-dialog").assertExists()
        assertEquals(0, calls.get())
    }

    @Test fun onDemandHistoryOnlyRefreshesAnalyticsAndUsesCmeDates() =
        runDesktopComposeUiTest(width = 1060, height = 960) {
            val now = Clock.System.now().toEpochMilliseconds()
            val filledAt = now - 600000
            val exitDate = kotlin.time.Instant.fromEpochMilliseconds(filledAt).toLocalDateTime(chicagoZone).date
            val first = Execution("IN", spec.symbol, Side.BUY, 100, 2000000, filledAt - 300000, "B")
            val last = Execution("OUT", spec.symbol, Side.SELL, 100, 2000100, filledAt, "S", tradingDay = exitDate.toString())
            val row = ClosedTrade("close", "position", spec.symbol, Side.BUY, 100, first.price, last.price,
                first.timeMs, last.timeMs, 1550000, "test", 2000000, 450000, true, TradeEvidence(first, last, TradeMatch.TDV_PAIR))
            val requests = java.util.concurrent.atomic.AtomicInteger()
            val source = object : AnalyticsHistoryProvider {
                override suspend fun analyticsHistory(accountId: String, symbol: String?, fromMs: Long, untilMs: Long): HistoryBatch {
                    assertEquals(scope.accountId, accountId)
                    requests.incrementAndGet()
                    return HistoryBatch(fromMs, untilMs, listOf(row), listOf(first, last), pages = 1)
                }
            }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
                    TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                        AccountAnalyticsPage(account, emptyList(), Modifier.requiredSize(1000.dp, 930.dp), showHeading = false,
                            ledgerAccount = scope, snapshot = live, instruments = listOf(spec), historyStore = store, historyProvider = source)
                    }
                }
            }
            onNodeWithTag("analytics-cme", useUnmergedTree = true).assertTextEquals("CME 交易日")
            onNodeWithTag("analytics-filter-zone").assertDoesNotExist()
            onNodeWithTag("date-utc").assertDoesNotExist()
            onNodeWithTag("date-chicago").assertDoesNotExist()
            onNodeWithTag("analytics-tab-review").performClick()
            waitUntil(timeoutMillis = 10000) { onAllNodes(hasTestTag("history-check") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, requests.get())
            onNodeWithTag("history-check").performClick()
            waitUntil(timeoutMillis = 15000) { onAllNodesWithTag("history-gap").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("history-gap").assertTextContains("保留缺口", substring = true)
            capture("analytics-dashboard", "review")
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-filter-range").performClick()
            onNodeWithTag("analytics-range-all").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals(money(1550000, true))
            assertEquals(1, requests.get())
            assertTrue(live.orders.isEmpty() && live.trades.isEmpty() && live.executions.isEmpty())
        }

    @Test fun tabletPreviewIsReadOnlyUntilConfirmedAndRepeatedRowsStayExcluded() =
        runDesktopComposeUiTest(width = 780, height = 960) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides true,
                    LocalChartPlatform provides ChartPlatform.ANDROID) {
                    TradingTheme {
                        AccountAnalyticsPage(account, emptyList(), Modifier.requiredSize(360.dp, 900.dp), showHeading = false,
                            ledgerAccount = scope, snapshot = live, instruments = listOf(spec), historyStore = store)
                    }
                }
            }
            onNodeWithTag("analytics-tab-review").performClick()
            waitUntil(timeoutMillis = 10000) { onAllNodes(hasTestTag("statement-open") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            capture("analytics-dashboard", "narrow")
            onNodeWithTag("statement-open").performClick()
            val yesterday = Clock.System.now().toLocalDateTime(TimeZone.UTC).date.minus(1, DateTimeUnit.DAY)
            val sample = STATEMENT_SAMPLE.replace("2026-12-15", yesterday.toString())
            val line = sample.substringAfter('\n')
            val text = sample + "\n" + line + "\n" + line.replace("SIM-A", "SIM-OTHER")
            onNodeWithTag("statement-input").performTextReplacement(text)
            onNodeWithTag("statement-preview").performClick()
            waitUntil(timeoutMillis = 15000) { onAllNodesWithTag("statement-counts").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("statement-counts").assertTextContains("新增 1", substring = true)
            onNodeWithTag("statement-counts").assertTextContains("重复 1", substring = true)
            onNodeWithTag("statement-counts").assertTextContains("冲突 1", substring = true)
            capture("statement-dialog", "preview")
            assertTrue(store.books.value.isEmpty())
            onNodeWithTag("statement-confirm").performClick()
            waitUntil(timeoutMillis = 15000) { onAllNodesWithTag("statement-feedback").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, store.books.value.getValue(scope.broker.id).getValue(scope.accountId).trades.size)
            onNodeWithTag("statement-input").performTextReplacement(sample)
            onNodeWithTag("statement-preview").performClick()
            waitUntil(timeoutMillis = 15000) { onAllNodesWithTag("statement-counts").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithTag("statement-counts").assertTextContains("新增 0", substring = true)
            onNodeWithTag("statement-confirm").assertIsNotEnabled()
        }
}
