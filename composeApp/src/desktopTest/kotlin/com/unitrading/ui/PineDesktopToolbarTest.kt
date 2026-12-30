package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class PineDesktopToolbarTest {
    private fun ComposeUiTest.whole(tag: String) {
        val n = onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val rect = n.boundsInRoot
        assertTrue(rect.width >= n.size.width - 1 && rect.height >= n.size.height - 1 && rect.width > 1,
            "$tag clipped to $rect from ${n.size}")
    }

    @Test fun resizingKeepsChartToolsAndTradingActionsSeparate() =
        runDesktopComposeUiTest(width = 2240, height = 900, testTimeout = 2.minutes) {
            val broker = OfflineOrderBroker()
            val feed = object : BrokerPlugin by broker, RangeChartFeed {
                override val rangeCharts = MutableStateFlow(emptyMap<RangeSeries, RangeChartSnapshot>())
                override fun watchRangeCharts(series: Set<RangeSeries>) {}
                override fun retryRangeChart(series: RangeSeries) {}
                override val marketData = object : MarketDataSource {
                    override val provider = MarketProvider.RITHMIC
                    override fun trades(symbol: String) = flow {
                        val at = broker.time
                        val contract = TradeContract(MarketSession(provider), broker.spec,
                            CmeElectronicSession(at - 1000, at + 4_000_000))
                        emit(TradeBatch(contract, TapeStatus.LIVE,
                            added = listOf(TapePrint(1L, MarketTrade(at, 550_000L, 40L, Side.BUY)))))
                        awaitCancellation()
                    }
                }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(feed), includeDemoBrokers = false)
                .apply { paused.value = true }
            val community = CommunityActions({}, {}).apply { localNames = mapOf("main" to "A long layout name for a crowded toolbar") }
            runBlocking {
                runtime.tradingPreferences.finishGuide(InterfaceGuide.WORKSPACE)
                runtime.chartPreferences.toggleFavorite(Timeframe.ofSeconds(14400))
                runtime.chartPreferences.toggleFavorite(Timeframe.D1)
            }
            val saved = runtime.chartPreferences.preferences.value.favorites
            var width by mutableStateOf(2240)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                    LocalCommunity provides community) {
                    Box(Modifier.requiredSize(width.dp, 900.dp)) { TradingScreen(runtime) }
                }
            }
            fun resize(next: Int) {
                runOnIdle { width = next }
                waitForIdle()
                for (tag in listOf("chart-symbol", "interval-frame", "interval-menu", "flatten-selected-account",
                    "flatten-all-accounts", "quick-account-picker")) whole(tag)
                val tools = onNodeWithTag("chart-toolbar", true).fetchSemanticsNode().boundsInRoot
                val orders = onNodeWithTag("desktop-flatten-actions", true).fetchSemanticsNode().boundsInRoot
                assertTrue(tools.right <= orders.left + 1 || tools.bottom <= orders.top + 1)
            }
            onNodeWithTag("interval-inline-15").performClick()
            for (density in DesktopDensity.entries) {
                runBlocking { runtime.tradingPreferences.changeAppearance { it.copy(density = density) } }
                resize(2240)
                whole("range-inline-menu")
                whole("interval-inline-240")
                for (w in listOf(1393, 1366, 1280, 1100, 960)) {
                    resize(w)
                    whole("interval-inline-15")
                    if (onAllNodesWithTag("chart-tools-more").fetchSemanticsNodes().isNotEmpty()) {
                        whole("chart-tools-more")
                    } else {
                        whole("chart-indicators")
                        whole("chart-layout-menu")
                        whole("chart-layout-settings")
                        whole("chart-session-menu")
                        whole("open-historical-replay")
                        whole("chart-fullscreen")
                    }
                }
                onNodeWithTag("chart-tools-more").performClick()
                for (menu in listOf("chart-layout-menu", "chart-layout-settings", "chart-style-menu",
                    "chart-session-menu", "open-historical-replay")) whole(menu)
                onNodeWithTag("chart-fullscreen").performClick()
                onNodeWithTag("chart-tools-popup").assertDoesNotExist()
                resize(2240)
                onNodeWithTag("chart-fullscreen").assertTextContains("退出全屏").performClick()
                resize(1393)
                onNodeWithTag("interval-menu").performClick()
                whole("interval-group-range")
                onNodeWithTag("interval-option-15").performClick()
                assertEquals(saved, runtime.chartPreferences.preferences.value.favorites)
                onNodeWithTag("chart-new-workspace").performClick()
                onNodeWithTag("workspace-order-flow").performScrollTo().performClick()
                waitUntil(timeoutMillis = 15_000) { onAllNodesWithTag("pane-order-flow-c1").fetchSemanticsNodes().isNotEmpty() }
                for (w in listOf(1393, 1280, 1100, 960, 2240)) {
                    resize(w)
                    if (onAllNodesWithTag("chart-tools-more").fetchSemanticsNodes().isNotEmpty()) {
                        whole("chart-tools-more")
                    } else {
                        whole("chart-indicators")
                        whole("chart-fullscreen")
                    }
                }
                onNodeWithTag("close-workspace-c1").performClick()
                whole("interval-inline-240")
            }
            assertTrue(broker.placed.isEmpty())
        }
}
