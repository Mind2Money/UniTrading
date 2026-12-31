package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.DesktopPanel
import com.unitrading.app.FloatingUnit
import com.unitrading.app.MemorySnapshotStore
import com.unitrading.app.ThemePreset
import com.unitrading.app.ThemeSettings
import com.unitrading.app.TradingRuntime
import com.unitrading.broker.*
import org.junit.Test
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DesktopTradeTerminalTest {
    private val broker = OfflineOrderBroker()
    private val long = Position("L", broker.spec.symbol, Side.BUY, 300, 549_950, broker.time, marginMicros = 0)
    private val short = long.copy(id = "S", symbol = broker.other.symbol, side = Side.SELL, lotsHundredths = 100)
    private val exit = PendingOrder("sl", OrderRequest(long.symbol, Side.SELL, OrderKind.STOP, 100, 549000), broker.time,
        role = OrderRole.STOP_LOSS, positionId = long.id)
    private val entry = PendingOrder("order", OrderRequest(long.symbol, Side.BUY, OrderKind.LIMIT, 100, 548000), broker.time)
    private val fill = Execution("fill", long.symbol, Side.BUY, 100, 550000, broker.time, "order")
    private val snapshot = AccountSnapshot("100", 0, positions = listOf(long, short), orders = listOf(exit, entry),
        executions = listOf(fill))
    private val calls = mutableListOf<String>()
    private val actions = TerminalActions(
        select = { calls += "select-${it.id}" }, locate = { calls += "locate-${it.id}" },
        navigate = { symbol, execution -> calls += execution?.id ?: symbol },
        close = { calls += "close-${it.id}" }, protect = { calls += "protect-${it.id}" },
        cancel = { calls += "cancel-${it.id}" }, edit = { calls += "edit-${it.id}" },
        bracket = { calls += "bracket-${it.id}" },
    )

    @Composable
    private fun Panels(layout: DesktopLayoutController, settings: ThemeSettings = ThemeSettings()) {
        CompositionLocalProvider(LocalDensity provides Density(1f), LocalChartPlatform provides ChartPlatform.DESKTOP) {
            TradingTheme(settings) {
                Column(Modifier.fillMaxSize()) {
                    DesktopWorkspace(layout, false, Modifier.weight(1f).fillMaxWidth(),
                        market = { m, _ -> Box(m) }, chart = { Box(it) }, order = { m, _ -> Box(m) },
                        terminal = { m -> DesktopTradeTerminal(broker, snapshot, broker.market.value, emptyList(),
                            long.symbol, null, false, actions, m) })
                    MainFundsBar(layout) { AccountStrip(snapshot) }
                }
            }
        }
    }

    @Test fun fundsReleaseTheWholeRowAndTheFoldedTerminalKeepsItsToolbar() =
        runDesktopComposeUiTest(width = 1500, height = 900) {
            val layout = DesktopLayoutController(MemorySnapshotStore())
            setContent { Panels(layout) }
            fun height(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.height
            val chart = height("desktop-chart-area")
            val funds = height("desktop-funds")
            val terminal = height("desktop-terminal")
            onNodeWithTag("desktop-funds-fold").performClick()
            onNodeWithTag("desktop-funds").assertDoesNotExist()
            onNodeWithTag("daily-pnl-value").assertDoesNotExist()
            assertTrue(height("desktop-chart-area") >= chart + funds - 1f)
            assertEquals(terminal, height("desktop-terminal"))
            onNodeWithTag("desktop-terminal-toggle").performClick()
            onNodeWithTag("trade-terminal").assertDoesNotExist()
            onNodeWithTag("terminal-summary").assertDoesNotExist()
            onNodeWithTag("resize-terminal").assertDoesNotExist()
            assertEquals(height("desktop-terminal-bar"), height("desktop-terminal"), 1f)
            for (tab in TerminalSection.entries) onNodeWithTag("desktop-trade-tab-${tab.name}").assertIsDisplayed()
            for (tag in listOf("terminal-search", "terminal-filter", "terminal-settings", "terminal-maximize"))
                onNodeWithTag(tag).assertIsDisplayed()
            onNodeWithTag("terminal-flatten").assertDoesNotExist()
            onNodeWithTag("rail-funds").performClick()
            onNodeWithTag("daily-pnl-value").assertIsDisplayed()
            onNodeWithTag("trade-terminal").assertDoesNotExist()
            onNodeWithTag("desktop-trade-tab-ORDERS").performClick()
            onNodeWithTag("desktop-trade-tab-ORDERS").assertIsSelected()
            onNodeWithTag("pending-order-order").assertIsDisplayed()
            assertEquals(terminal, height("desktop-terminal"))
            assertTrue(calls.isEmpty())
        }

    @Test fun foldedSearchFilterAndMaximizeKeepTheSameAccountAndTab() =
        runDesktopComposeUiTest(width = 1500, height = 900) {
            val layout = DesktopLayoutController(MemorySnapshotStore())
            layout.setOpen(DesktopPanel.TERMINAL, false)
            setContent { Panels(layout) }
            onNodeWithTag("terminal-search").performTextInput("testz6")
            onNodeWithTag("position-L").assertIsDisplayed()
            onNodeWithTag("position-S").assertDoesNotExist()
            onNodeWithTag("desktop-terminal-toggle").performClick()
            onNodeWithTag("terminal-filter").performClick()
            onNodeWithTag("terminal-filter-LONG").performClick()
            onNodeWithTag("position-L").assertIsDisplayed()
            onNodeWithTag("rail-terminal").performClick()
            onNodeWithTag("trade-terminal").assertDoesNotExist()
            onNodeWithTag("terminal-maximize").performClick()
            onNodeWithTag("position-L").assertIsDisplayed()
            onNodeWithTag("terminal-search").assertTextContains("testz6")
            onNodeWithTag("terminal-filter").assertTextContains("多头")
            onNodeWithTag("resize-terminal").assertDoesNotExist()
            onNodeWithTag("terminal-maximize").performClick()
            onNodeWithTag("resize-terminal").assertIsDisplayed()
            onNodeWithTag("desktop-terminal-toggle").performClick()
            onNodeWithTag("desktop-trade-tab-POSITIONS").performClick()
            onNodeWithTag("position-L").assertIsDisplayed()
            assertTrue(calls.isEmpty())
        }

    @Test fun narrowFoldedToolbarOffersAllListsAndLeavesTheFundsArrowReachable() =
        runDesktopComposeUiTest(width = 540, height = 720) {
            val layout = DesktopLayoutController(MemorySnapshotStore())
            layout.setOpen(DesktopPanel.MARKET, false)
            layout.setOpen(DesktopPanel.TERMINAL, false)
            setContent { Panels(layout) }
            onNodeWithTag("desktop-funds-fold").assertIsDisplayed().performClick()
            onNodeWithTag("rail-funds").assertIsDisplayed()
            onNodeWithTag("desktop-trade-tab-POSITIONS").performClick()
            onNodeWithText("挂单  1").performClick()
            onNodeWithTag("pending-order-order").assertIsDisplayed()
            onNodeWithTag("desktop-terminal-toggle").performClick()
            onNodeWithTag("terminal-show-search").performClick()
            onNodeWithTag("terminal-search").performTextInput("TEST")
            onNodeWithTag("pending-order-order").assertIsDisplayed()
            onNodeWithTag("desktop-terminal-toggle").performClick()
            onNodeWithTag("desktop-trade-tab-ORDERS").assertIsDisplayed()
            onNodeWithTag("rail-funds").performClick()
            onNodeWithTag("desktop-funds-fold").assertIsDisplayed()
            assertTrue(calls.isEmpty())
        }

    @Test fun fundsAndBothTerminalStatesTrackTheWorkspaceSurface() =
        runDesktopComposeUiTest(width = 1500, height = 900) {
            val layout = DesktopLayoutController(MemorySnapshotStore())
            val theme = mutableStateOf(ThemeSettings(ThemePreset.LIGHT))
            setContent { Panels(layout, theme.value) }
            fun checkSurface(tag: String, expected: Int) {
                val pixels = onNodeWithTag(tag).captureToImage().toPixelMap()
                // The first few pixels in the left inset are free of text, badges and controls.
                assertEquals(expected, pixels[3, pixels.height / 2].toArgb(), tag)
            }
            for (settings in listOf(ThemeSettings(ThemePreset.LIGHT), ThemeSettings(ThemePreset.DARK),
                ThemeSettings(ThemePreset.LIGHT, mapOf("SURFACE" to "#FFF7EE")))) {
                runOnIdle { theme.value = settings }
                val surface = themePalette(settings).Surface.toArgb()
                checkSurface("desktop-funds", surface)
                checkSurface("desktop-terminal-bar", surface)
                checkSurface("terminal-summary", surface)
                onNodeWithTag("desktop-terminal-toggle").performClick()
                checkSurface("desktop-terminal-bar", surface)
                onNodeWithTag("desktop-terminal-toggle").performClick()
            }
        }

    @Test fun aDetachedWindowHasItsOwnFoldedTabsAndCanRestoreFunds() =
        runDesktopComposeUiTest(width = 1400, height = 780) {
            var restores = 0
            setContent { CompositionLocalProvider(LocalDensity provides Density(1f)) {
                TradingTheme {
                    DetachedWorkspace("child", chart = { Box(it) }, market = { m, _ -> Box(m) },
                        order = { m, _ -> Box(m) },
                        terminal = { m -> DesktopTradeTerminal(broker, snapshot, broker.market.value, emptyList(),
                            long.symbol, null, false, actions, m) },
                        restoreFunds = { restores++ }, orderRequest = 0, onActivate = {})
                }
            } }
            onNodeWithTag("trade-terminal").assertDoesNotExist()
            onNodeWithTag("desktop-trade-tab-EXECUTIONS").performClick()
            onNodeWithTag("terminal-execution-fill").assertIsDisplayed()
            onNodeWithTag("detached-terminal-close-child").performClick()
            onNodeWithTag("trade-terminal").assertDoesNotExist()
            onNodeWithTag("desktop-trade-tab-EXECUTIONS").assertIsSelected()
            onNodeWithTag("detached-rail-funds-child").performClick()
            assertEquals(1, restores)
            assertTrue(calls.isEmpty())
        }

    @Test fun desktopSearchSortDetailsAndUnitUseTheDisplayedAccount() = runDesktopComposeUiTest(width = 1280, height = 520) {
        val unit = mutableStateOf(FloatingUnit.MONEY)
        val snapshotState = mutableStateOf(snapshot)
        val toggle: () -> Unit = { unit.value = if (unit.value == FloatingUnit.MONEY) FloatingUnit.TICKS else FloatingUnit.MONEY }
        setContent {
            CompositionLocalProvider(LocalFloatingUnit provides unit.value, LocalToggleFloatingUnit provides toggle) {
                TradingTheme {
                    DesktopTradeTerminal(broker, snapshotState.value, broker.market.value, emptyList(),
                        long.symbol, null, false, actions, Modifier.fillMaxSize())
                }
            }
        }
        onNodeWithTag("terminal-total").assertTextEquals("+3.75")
        onNodeWithTag("terminal-state-L").assertTextContains("数量不符")
        onNodeWithTag("terminal-sort-QUANTITY").performClick().performClick()
        assertTrue(onNodeWithTag("position-S").fetchSemanticsNode().boundsInRoot.top <
            onNodeWithTag("position-L").fetchSemanticsNode().boundsInRoot.top)
        onNodeWithTag("terminal-search").performTextInput("testz6")
        onNodeWithTag("position-S").assertDoesNotExist()
        onNodeWithTag("terminal-total").assertTextEquals("+7.50")
        onNodeWithTag("terminal-unit").performClick()
        onNodeWithTag("terminal-pnl-L", useUnmergedTree = true).assertTextEquals("+2 ticks")
        onNodeWithTag("terminal-total").assertTextEquals("+7.50")
        onNodeWithTag("terminal-expand-L").performClick()
        onNodeWithTag("terminal-details-L").assertIsDisplayed()
        onNodeWithTag("cancel-order-sl").performClick()
        onNodeWithTag("protect-position-L").performClick()
        assertEquals(listOf("select-L", "cancel-sl", "protect-L"), calls)
        runOnIdle { snapshotState.value = snapshot.copy(accountId = "other") }
        onNodeWithTag("position-S").assertIsDisplayed()
        onNodeWithTag("terminal-details-L").assertDoesNotExist()
        onNodeWithTag("desktop-trade-tab-ORDERS").performClick()
        onNodeWithTag("pending-order-order").assertIsDisplayed()
        onNodeWithTag("pending-order-sl").assertDoesNotExist()
        onNodeWithTag("desktop-trade-tab-EXECUTIONS").performClick()
        onNodeWithTag("terminal-execution-fill").performClick()
        assertEquals("fill", calls.last())
        assertTrue(broker.placed.isEmpty())
    }

    @Test fun compactWidthKeepsControlsVisibleAndDisablesWritesWhenBusy() = runDesktopComposeUiTest(width = 460, height = 370) {
        val busy = mutableStateOf(true)
        setContent { TradingTheme {
            DesktopTradeTerminal(broker, snapshot, broker.market.value, emptyList(),
                short.symbol, null, busy.value, actions, Modifier.fillMaxSize())
        } }
        onNodeWithTag("protect-position-L").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("close-position-L").assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("terminal-show-search").performClick()
        onNodeWithTag("terminal-search").performTextInput("missing")
        onNodeWithTag("terminal-clear").performClick()
        onNodeWithTag("position-L").assertIsDisplayed()
        runOnIdle { busy.value = false }
        onNodeWithTag("close-position-L").performClick()
        assertEquals(listOf("close-L"), calls)
    }

    @Test fun columnsKeepTradingActionsPinnedAndShowOnlyVerifiedCoverage() =
        runDesktopComposeUiTest(width = 1300, height = 640) {
            val target = exit.copy(id = "tp", role = OrderRole.TAKE_PROFIT,
                request = exit.request.copy(kind = OrderKind.LIMIT, entryPrice = 551000, lotsHundredths = 300))
            val stop = exit.copy(request = exit.request.copy(lotsHundredths = 300))
            val data = snapshot.copy(orders = listOf(stop, target))
            setContent { TradingTheme {
                DesktopTradeTerminal(broker, data, broker.market.value, emptyList(), null, null, false, actions, Modifier.fillMaxSize())
            } }
            onNodeWithTag("terminal-origin-L", true).assertTextEquals("待核对")
            val close = onNodeWithTag("close-position-L")
            val before = close.fetchSemanticsNode().boundsInRoot.right
            onNodeWithTag("terminal-settings").performClick()
            onNodeWithTag("terminal-column-PRICES").performClick()
            onNodeWithTag("terminal-entry-L", true).assertDoesNotExist()
            assertEquals(before, close.fetchSemanticsNode().boundsInRoot.right, 1f)
            onNodeWithTag("terminal-columns-reset").performClick()
            onNodeWithTag("terminal-entry-L", true).assertExists()
            onNodeWithTag("terminal-expand-L").performClick()
            onNodeWithTag("terminal-coverage-L").assertTextEquals("已覆盖 3 / 3 张")
            onNodeWithTag("terminal-sl-coverage-L").assertTextEquals("SL 5490.00 × 3 张")
            onNodeWithTag("terminal-tp-coverage-L").assertTextEquals("TP 5510.00 × 3 张")
            assertEquals(listOf("select-L"), calls)
        }

    @Test fun numericCellsAlignWithTheEndOfTheSortableColumn() =
        runDesktopComposeUiTest(width = 1320, height = 540) {
            val width = mutableStateOf(1280)
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    TradingTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopTradeTerminal(broker, snapshot, broker.market.value, emptyList(),
                                long.symbol, null, false, actions, Modifier.width(width.value.dp).fillMaxHeight())
                        }
                    }
                }
            }
            for (w in listOf(1280, 920)) {
                runOnIdle { width.value = w }
                for ((name, label) in listOf("quantity" to "数量", "entry" to "开仓均价", "last" to "最新价")) {
                    val tag = "terminal-sort-${name.uppercase()}"
                    val header = onNodeWithTag(tag).assertTextContains(label)
                    val value = onNodeWithTag("terminal-$name-L", useUnmergedTree = true)
                    val results = mutableListOf<TextLayoutResult>()
                    value.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                    assertEquals(TextAlign.End, results.single().layoutInput.style.textAlign)
                    val x = value.fetchSemanticsNode().boundsInRoot.right
                    assertEquals(x, header.fetchSemanticsNode().boundsInRoot.right, 1f, "$w dp / $name")
                }
                onNodeWithTag("terminal-flatten").assertDoesNotExist()
                onNodeWithTag("close-position-L").assertIsDisplayed()
            }
        }

    @Test fun narrowFilterAndSettingsKeepAllOptionsExceptBatchClose() =
        runDesktopComposeUiTest(width = 720, height = 600) {
            val unit = mutableStateOf(FloatingUnit.MONEY)
            val flip: () -> Unit = { unit.value = FloatingUnit.TICKS }
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f), LocalFloatingUnit provides unit.value,
                    LocalToggleFloatingUnit provides flip) {
                    TradingTheme(ThemeSettings(ThemePreset.LIGHT)) {
                        DesktopTradeTerminal(broker, snapshot, broker.market.value, emptyList(), long.symbol, null,
                            false, actions, Modifier.fillMaxSize())
                    }
                }
            }
            onNodeWithTag("terminal-filter").performClick()
            onNodeWithTag("terminal-filter-menu").assertIsDisplayed()
            for (filter in TerminalFilter.entries) onNodeWithTag("terminal-filter-${filter.name}").assertExists()
            onNodeWithTag("terminal-filter-CURRENT").performClick()
            onNodeWithTag("position-L").assertIsDisplayed()
            onNodeWithTag("position-S").assertDoesNotExist()
            onNodeWithTag("terminal-settings").performClick()
            onNodeWithTag("terminal-settings-menu").assertIsDisplayed()
            onNodeWithTag("terminal-flatten").assertDoesNotExist()
            onNodeWithText("全部平仓", substring = true).assertDoesNotExist()
            onNodeWithTag("terminal-density-true").performClick()
            onNodeWithTag("terminal-settings").performClick()
            onNodeWithTag("terminal-unit-true").performClick()
            onNodeWithTag("terminal-pnl-L", useUnmergedTree = true).assertTextEquals("+2 ticks")
            onNodeWithTag("terminal-total").assertTextEquals("+7.50")
            assertTrue(calls.isEmpty())
        }

    @Test fun terminalOnlyOffersFullCloseAndCancelPreservesHoldings() = runDesktopComposeUiTest(width = 1440, height = 930) {
        val runtime = TradingRuntime(MemorySnapshotStore(), includeDemoBrokers = true).apply { paused.value = true }
        val plugin = runtime.registry.plugins.first()
        val session = plugin.openSession(plugin.accounts.first().id)
        val held = session.state.value.positions.single()
        setContent { TradingScreen(runtime) }
        if (onAllNodesWithText("跳过").fetchSemanticsNodes().isNotEmpty()) onNodeWithText("跳过").performClick()
        onNodeWithTag("terminal-maximize").performClick()
        onNodeWithTag("resize-terminal").assertDoesNotExist()
        onNodeWithTag("terminal-maximize").performClick()
        onNodeWithTag("resize-terminal").assertExists()
        onNodeWithTag("close-position-${held.id}").performClick()
        for (tag in listOf("demo-close-size", "demo-close-half", "demo-close-full", "choose-demo-size-${held.id}"))
            onNodeWithTag(tag).assertDoesNotExist()
        for (label in listOf("按数量平仓", "25%", "50%", "75%")) onNodeWithText(label).assertDoesNotExist()
        onNodeWithTag("confirm-action").assertIsEnabled()
        onNodeWithText("取消").performClick()
        assertEquals(listOf(held), session.state.value.positions)
        onNodeWithTag("terminal-flatten").assertDoesNotExist()
        for (button in listOf("flatten-selected-account", "flatten-all-accounts")) {
            onNode(hasTestTag(button) and hasAnyAncestor(hasTestTag("desktop-flatten-actions")))
                .assertIsDisplayed().performClick()
            onNodeWithTag("flatten-review").assertExists()
            onNodeWithTag("cancel-bulk-flatten").performClick()
            assertEquals(listOf(held), session.state.value.positions)
        }
    }
}
