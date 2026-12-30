package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class OrderFlowPineDetachedWorkspaceUiTest {
    @Test fun detachingAndDockingPreservesFlowSymbolAndFootprintView() =
        runDesktopComposeUiTest(width = 1600, height = 1000) {
            val demo = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).registry.plugins.first()
            val broker = object : BrokerPlugin by demo {
                override val marketData = object : MarketDataSource {
                    override val provider = MarketProvider.RITHMIC
                    override fun trades(symbol: String) = flow {
                        val spec = demo.instruments.first { it.symbol == symbol }
                        val bid = demo.market.value.quotes.getValue(symbol).bid
                        val at = 1_798_589_000_000L
                        val contract = TradeContract(MarketSession(provider), spec, CmeElectronicSession(at - 1000, at + 4_000_000))
                        val prints = List(150) { i ->
                            TapePrint(i + 1L, MarketTrade(at + i * 6000L, bid + (i % 5) * spec.tickSize,
                                40L, if (i % 2 == 0) Side.BUY else Side.SELL))
                        }
                        emit(TradeBatch(contract, TapeStatus.LIVE, added = prints))
                        awaitCancellation()
                    }
                }
            }
            val runtime = TradingRuntime(MemorySnapshotStore(), listOf(broker), includeDemoBrokers = false)
                .apply { paused.value = true }
            val windows = FakePanelWindows(strip = 760.dp)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP,
                    LocalPanelWindowHost provides windows) {
                    Box(Modifier.requiredSize(1600.dp, 1000.dp)) { TradingScreen(runtime) }
                }
            }
            fun loaded(tag: String) {
                waitUntil(timeoutMillis = 15_000L) {
                    onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
            }
            val mainSymbol = demo.instruments.first().symbol
            val flowSymbol = demo.instruments[1].symbol
            onNodeWithTag("chart-new-workspace").performClick()
            onNodeWithTag("workspace-order-flow").performScrollTo().performClick()
            loaded("flow-bubble-plot")
            onNodeWithTag("workspace-flow-c1", true).assertTextEquals("订单流")
            onNodeWithTag("workspace-price-c1", true).assertDoesNotExist()
            onNodeWithTag("pane-order-flow-c1").assertIsDisplayed()
            onNodeWithTag("flow-toolbar").assertDoesNotExist()
            onNodeWithTag("chart-toolbar", true).assertIsDisplayed()
            onNodeWithTag("chart-symbol").performClick()
            onNodeWithTag("symbol-option-$flowSymbol").performClick()
            onNodeWithTag("workspace-symbol-c1", true).assertTextEquals(flowSymbol)
            onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
            loaded("orderflow-footprint-bars")

            onNodeWithTag("detach-workspace-c1").performClick()
            loaded("detached-workspace-c1")
            onNodeWithTag("workspace-tab-c1").assertDoesNotExist()
            onNodeWithTag("workspace-symbol-main", true).assertTextEquals(mainSymbol)
            onNodeWithTag("detached-rail-order-c1").assertExists()
            val childPlot = hasTestTag("orderflow-footprint-bars") and hasAnyAncestor(hasTestTag("detached-workspace-c1"))
            waitUntil(timeoutMillis = 15_000L) {
                onAllNodes(childPlot, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }

            onNodeWithTag("dock-workspace-c1").performClick()
            loaded("workspace-tab-c1")
            onNodeWithTag("detached-workspace-c1").assertDoesNotExist()
            onNodeWithTag("workspace-symbol-main", true).assertTextEquals(mainSymbol)
            onNodeWithTag("workspace-symbol-c1", true).assertTextEquals(flowSymbol)
            onNodeWithTag("flow-tab-FOOTPRINT").assertIsSelected()
            loaded("orderflow-footprint-bars")
        }
}
