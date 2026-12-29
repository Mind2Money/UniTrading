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
            onNodeWithTag("chart-symbol").performClick()
            onNodeWithTag("symbol-option-$flowSymbol").performClick()
            onNodeWithTag("workspace-symbol-$FLOW_TAB", true).assertTextEquals(flowSymbol)
            onNodeWithTag("flow-tab-FOOTPRINT").performScrollTo().performClick()
            loaded("orderflow-footprint-bars")

            onNodeWithTag("detach-workspace-$FLOW_TAB").performClick()
            loaded("detached-workspace-$FLOW_TAB")
            onNodeWithTag("workspace-tab-$FLOW_TAB").assertDoesNotExist()
            onNodeWithTag("workspace-symbol-main", true).assertTextEquals(mainSymbol)
            onNodeWithTag("detached-rail-order-$FLOW_TAB").assertExists()
            val childPlot = hasTestTag("orderflow-footprint-bars") and hasAnyAncestor(hasTestTag("detached-workspace-$FLOW_TAB"))
            waitUntil(timeoutMillis = 15_000L) {
                onAllNodes(childPlot, useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }

            onNodeWithTag("dock-workspace-$FLOW_TAB").performClick()
            loaded("workspace-tab-$FLOW_TAB")
            onNodeWithTag("detached-workspace-$FLOW_TAB").assertDoesNotExist()
            onNodeWithTag("workspace-symbol-main", true).assertTextEquals(mainSymbol)
            onNodeWithTag("workspace-symbol-$FLOW_TAB", true).assertTextEquals(flowSymbol)
            onNodeWithTag("flow-tab-FOOTPRINT").assertIsSelected()
            loaded("orderflow-footprint-bars")
        }
}
