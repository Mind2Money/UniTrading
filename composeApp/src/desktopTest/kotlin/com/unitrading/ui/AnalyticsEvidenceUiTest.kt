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

@OptIn(ExperimentalTestApi::class)
class AnalyticsEvidenceUiTest {
    private val account = AccountInfo("A1", "SIM-A")
    private val descriptor = BrokerDescriptor("tradovate-demo-1", "TDV Demo", "", environment = BrokerEnvironment.REMOTE_DEMO)
    private val login = LedgerAccount(descriptor, "Demo", account.id)
    private val instrument = Instrument("MNQH7", "MNQ", "Futures", 2, tickValueMicrosPerLot = 500000)
    private val zone = TimeZone.of("America/Chicago")
    private val now = Clock.System.now().toLocalDateTime(zone).date
    private val time = LocalDateTime(now.year, now.month, 12, 8, 0).toInstant(zone).toEpochMilliseconds()
    private val a = Execution("F-OPEN", "MNQH7", Side.BUY, 200, 2174225, time, "ORD-1")
    private val b = Execution("F-CLOSE", "MNQH7", Side.SELL, 100, 2175750, time + 60000, "ORD-7")
    private val c = b.copy(id = "F-EXTRA", timeMs = time + 90000)
    private val d = b.copy(id = "F-ISOLATED", timeMs = time + 120000, orderId = "ORD-70")
    private val first = ClosedTrade("pair-A", "P1", a.symbol, a.side, 100, a.price, b.price, a.timeMs, b.timeMs,
        29000000, "test", 30500000, 1500000, evidence = TradeEvidence(a, b, TradeMatch.TDV_PAIR))
    private val second = first.copy(id = "pair-B", closedAtMs = c.timeMs, feesMicros = null, netPnlMicros = null,
        evidence = TradeEvidence(a, c, TradeMatch.TDV_PAIR))
    private val snapshot = AccountSnapshot(account.id, 0, 0, trades = listOf(first, second), executions = listOf(a,b,c,d))

    private fun ComposeUiTest.capture(name: String) {
        val path = File("../artifacts/analytics-p2/$name.png").also { it.parentFile.mkdirs() }
        ImageIO.write(onNodeWithTag("analytics-dashboard").captureToImage().toAwtImage(), "png", path)
    }

    @Test fun traceBothLegsOnTabletAndDesktopWithoutInflatingStatistics() =
        runDesktopComposeUiTest(width = 1160, height = 1024) {
            var tablet by mutableStateOf(true)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalTabletWorkspace provides tablet,
                    LocalChartPlatform provides if (tablet) ChartPlatform.ANDROID else ChartPlatform.DESKTOP) {
                    TradingTheme(ThemeSettings(if (tablet) ThemePreset.DARK else ThemePreset.LIGHT)) {
                        AccountAnalyticsPage(account, snapshot.trades, Modifier.requiredSize(if (tablet) 360.dp else 940.dp, 990.dp),
                            showHeading = false, ledgerAccount = login, snapshot = snapshot, instruments = listOf(instrument))
                    }
                }
            }
            onNodeWithTag("analytics-value-net").assertTextEquals(money(29000000, true))
            onNodeWithTag("analytics-tab-trades").performClick()
            for (q in listOf("ORD-1", "f-open", "ORD-7", "F-CLOSE")) {
                onNodeWithTag("ledger-search").performTextReplacement(q)
                onNodeWithTag("analytics-trade-pair-A").assertExists()
            }
            onNodeWithTag("analytics-trade-pair-B").assertDoesNotExist()
            onNodeWithTag("analytics-trade-pair-A").performClick()
            onNodeWithText("订单号  ORD-1").assertExists()
            onNodeWithText("成交号  F-CLOSE").assertExists()
            onNodeWithText("本次配对  1 手").assertExists()
            capture("narrow")
            onNodeWithTag("ledger-search").performTextReplacement("F-ISOLATED")
            onNodeWithTag("analytics-trade-pair-A").assertDoesNotExist()
            onNodeWithText("查看相关成交 1 笔").performClick()
            onNodeWithTag("ledger-fill-F-ISOLATED").assertExists()
            onNodeWithText("未找到完整开平关联", substring = true).assertExists()
            runOnIdle { tablet = false }
            onNodeWithTag("ledger-orders").performClick()
            onNodeWithTag("ledger-search").performTextReplacement("ORD-7")
            onNodeWithTag("ledger-order-ORD-7").assertExists()
            onNodeWithText("已加载成交 2 笔 · 2 手").assertExists()
            capture("orders")
            onNode(hasText("查看关联成交") and hasAnyAncestor(hasTestTag("ledger-order-ORD-7"))).performClick()
            onNodeWithTag("ledger-fill-F-ISOLATED").assertDoesNotExist()
            onNodeWithTag("ledger-fill-F-CLOSE").assertExists()
            onNodeWithTag("ledger-fill-F-EXTRA").assertExists()
            capture("fills")
            onNodeWithTag("analytics-tab-review").performClick()
            onNodeWithText("手续费缺失", substring = true).assertExists()
            onNodeWithTag("ledger-fill-F-ISOLATED").assertExists()
            capture("review")
            onNodeWithTag("analytics-tab-overview").performClick()
            onNodeWithTag("analytics-value-net").assertTextEquals(money(29000000, true))
        }
}
