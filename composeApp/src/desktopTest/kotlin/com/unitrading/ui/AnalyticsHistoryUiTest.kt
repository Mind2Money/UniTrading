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

    @Test fun onDemandHistoryOnlyRefreshesAnalyticsAndKeepsNaturalDateToggle() =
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
            onNodeWithTag("analytics-filter-zone").assertTextContains("交易日")
            onNodeWithTag("analytics-filter-zone").performClick()
            onNodeWithTag("date-utc").performClick()
            onNodeWithTag("analytics-filter-zone").assertTextContains("UTC")
            onNodeWithTag("analytics-filter-zone").performClick()
            onNodeWithTag("date-trading").performClick()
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
