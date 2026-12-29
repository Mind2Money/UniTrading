package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

private enum class DetachedSidePanel { MARKET, ORDER }

/** A compact copy of the desktop workspace, with an independent rail for each detached window. */
@Composable
internal fun DetachedWorkspace(
    id: String,
    chart: @Composable (Modifier) -> Unit,
    market: @Composable (Modifier, close: () -> Unit) -> Unit,
    order: @Composable (Modifier, close: () -> Unit) -> Unit,
    terminal: @Composable (Modifier) -> Unit,
    restoreFunds: (() -> Unit)?,
    orderRequest: Int,
    onActivate: () -> Unit,
    fullscreen: Boolean = false,
    floatingOrder: Boolean = false,
    toggleFloatingOrder: (() -> Unit)? = null,
    onTicketOpened: () -> Unit = {},
    flow: OrderFlowWorkspace? = null,
) {
    // A flow tab keeps its own panels when moving between the title strip and a window.
    var side by remember(id, flow) { mutableStateOf(when {
        flow == null -> DetachedSidePanel.MARKET
        flow.orderOpen -> DetachedSidePanel.ORDER
        flow.marketOpen -> DetachedSidePanel.MARKET
        else -> null
    }) }
    var tradeOpen by remember(id, flow) { mutableStateOf(flow?.terminalOpen == true) }
    if (flow != null) SideEffect {
        if (flow.detached) {
            flow.orderOpen = side == DetachedSidePanel.ORDER
            flow.marketOpen = side == DetachedSidePanel.MARKET
            flow.terminalOpen = tradeOpen
        }
    }
    var enlarged by remember(id, fullscreen) { mutableStateOf(false) }
    fun setTerminalOpen(open: Boolean) {
        onActivate()
        enlarged = false
        tradeOpen = open
    }
    var terminalHeight by remember(id) { mutableFloatStateOf(240f) }
    LaunchedEffect(toggleFloatingOrder != null) {
        if (toggleFloatingOrder != null && side == DetachedSidePanel.ORDER) side = null
    }
    LaunchedEffect(orderRequest) { if (orderRequest > 0 && toggleFloatingOrder == null) side = DetachedSidePanel.ORDER }
    fun toggle(panel: DetachedSidePanel) {
        onActivate()
        side = if (side == panel) null else panel
    }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("detached-workspace-$id")) {
        val sideWidth = minOf(320.dp, maxWidth * .42f)
        val maximum = maxOf(100f, maxHeight.value - 218f)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                chart((if (enlarged) Modifier.hiddenForTerminal() else Modifier.weight(1f)).fillMaxWidth())
                if (!fullscreen) {
                    val minimum = minOf(160f, maximum)
                    val height = terminalHeight.coerceIn(minimum, maximum)
                    if (!tradeOpen) DividerLine()
                    else if (!enlarged) PanelResizeHandle("交易区高度", "detached-resize-terminal-$id", horizontal = false,
                        dimension = PanelDimension(height, minimum, maximum), direction = -1f,
                        onChange = { terminalHeight = it }, onFinish = {}, onReset = { terminalHeight = 240f })
                    val terminalSize = when {
                        !tradeOpen -> Modifier
                        enlarged -> Modifier.weight(1f)
                        else -> Modifier.height(height.dp)
                    }
                    val tag = if (tradeOpen) "detached-terminal-close-$id" else "detached-terminal-open-$id"
                    val controls = TerminalControls(::setTerminalOpen, tag, enlarged, tradeOpen,
                        maximize = { onActivate(); tradeOpen = true; enlarged = !enlarged },
                        reset = { enlarged = false; terminalHeight = 240f })
                    CompositionLocalProvider(LocalTerminalControls provides controls) {
                        terminal(terminalSize.fillMaxWidth().testTag("detached-terminal-$id"))
                    }
                }
            }
            if (!fullscreen && side != null) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.width(sideWidth).fillMaxHeight().testTag("detached-side-panel-$id")) {
                    when (side) {
                        DetachedSidePanel.MARKET -> market(Modifier.fillMaxSize()) { side = null }
                        DetachedSidePanel.ORDER -> order(Modifier.fillMaxSize()) { side = null }
                        null -> Unit
                    }
                }
            }
            if (!fullscreen) {
                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                NavigationRail(Modifier.width((PANEL_RAIL - 1f).dp).fillMaxHeight().testTag("detached-rail-$id"),
                    windowInsets = WindowInsets(0, 0, 0, 0), header = { Spacer(Modifier.height(8.dp)) }) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        RailToggle(AppIcons.TrendingUp, "行情", "detached-rail-market-$id", side == DetachedSidePanel.MARKET) { toggle(DetachedSidePanel.MARKET) }
                        RailToggle(AppIcons.OrderEntry, "下单", "detached-rail-order-$id", if (toggleFloatingOrder != null) floatingOrder else side == DetachedSidePanel.ORDER) {
                            val opening = if (toggleFloatingOrder != null) !floatingOrder else side != DetachedSidePanel.ORDER
                            if (opening) onTicketOpened()
                            if (toggleFloatingOrder != null) { onActivate(); toggleFloatingOrder() } else toggle(DetachedSidePanel.ORDER)
                        }
                        RailToggle(if (tradeOpen) AppIcons.ReceiptLongFilled else AppIcons.ReceiptLong, "持仓", "detached-rail-terminal-$id", tradeOpen,
                            onToggle = { setTerminalOpen(!tradeOpen) })
                    }
                    if (restoreFunds != null) RestoreFundsButton("detached-rail-funds-$id", restoreFunds)
                }
            }
        }
    }
}
