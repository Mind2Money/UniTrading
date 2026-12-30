package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopLayoutController
import com.unitrading.app.DesktopLayoutPreferences
import com.unitrading.app.DesktopPanel
import com.unitrading.app.WorkspacePanel
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The chart with the trade list under it, then the order ticket and the market panel, as on TradingView.
 * The Material rail folds the surrounding panels and opens order flow in its own tab.
 *
 * Where the platform has windows, any panel can leave for a window of its own from the rail's window menu; closing that
 * window brings it back. A panel that left takes no room here, and what stays shares the space. [windowOverlay] is drawn
 * over the content of each such window, for the dialogs and notices that belong to the window the user works in, and
 * [windowMenuExtra] adds the caller's own entries to the window menu.
 */
@Composable
internal fun DesktopWorkspace(
    controller: DesktopLayoutController,
    wide: Boolean,
    modifier: Modifier = Modifier,
    market: @Composable (Modifier, minimize: () -> Unit) -> Unit,
    chart: @Composable (Modifier) -> Unit,
    order: @Composable (Modifier, minimize: () -> Unit) -> Unit,
    terminal: @Composable (Modifier) -> Unit,
    terminalSummary: String = "",
    terminalHeader: @Composable RowScope.() -> Unit = {},
    orderFlow: (@Composable (Modifier) -> Unit)? = null,
    orderFlowOpen: Boolean = false,
    flowTab: OrderFlowWorkspace? = null,
    onOrderFlowOpenChange: (Boolean) -> Unit = {},
    windowOverlay: @Composable (window: String) -> Unit = {},
    windowMenuExtra: @Composable (close: () -> Unit) -> Unit = {},
    analytics: (@Composable (Modifier, close: () -> Unit) -> Unit)? = null,
    onNewChartWindow: (() -> Unit)? = null,
    newChartWindowEnabled: Boolean = true,
    onOpenAlerts: (() -> Unit)? = null,
    alertsOpen: Boolean = false,
    alerts: (@Composable (Modifier) -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    onResetLayout: (() -> Unit)? = null,
    contextOrderRequest: Int = 0,
    floatingOrder: Boolean = false,
    toggleFloatingOrder: (() -> Unit)? = null,
    ticketOverlay: @Composable () -> Unit = {},
    onCompactOrderOpen: (() -> Unit)? = null,
    onTicketOpened: () -> Unit = {},
    tablet: Boolean = false,
    tabletSlot: TabletSlot? = null,
    socialVisible: Boolean = false,
    socialView: (@Composable (Modifier) -> Unit)? = null,
    showSocial: (Boolean) -> Unit = {},
    help: WorkspaceHelpState? = null,
    paneFlowOpen: Boolean = false,
    onCopyOpen: (() -> Unit)? = null,
) {
    val flowOpen = orderFlow != null && flowTab != null && orderFlowOpen
    val activeFlow = flowTab.takeIf { flowOpen }
    val focused = activeFlow?.focused == true
    DisposableEffect(help) {
        help?.mounted = true
        onDispose { help?.mounted = false }
    }
    val desktop = desktopReview && !tablet
    val ui = LocalDesktopUi.current
    val railWidth = when { focused -> 0f; desktop -> ui.railDp + 1f; else -> 65f }
    val preferred by controller.preferences.collectAsState()
    val error by controller.error.collectAsState()
    val scope = rememberCoroutineScope()
    fun save() { scope.launch { controller.save() } }

    val defaults = DesktopLayoutPreferences()
    val host = LocalPanelWindowHost.current.takeUnless { tablet }
    // Without windows to move to, a saved detachment is ignored and every panel stays here.
    val detached = if (host == null) emptySet() else preferred.detached
    fun setDetached(panel: WorkspacePanel, value: Boolean) { controller.setDetached(panel, value); save() }
    val chartInline = WorkspacePanel.CHART !in detached
    // Opening an analysis tab must not mutate the saved trading layout or close a detached window.
    val marketOpen = activeFlow?.marketOpen?.takeUnless { WorkspacePanel.MARKET in detached } ?: preferred.marketOpen
    val orderOpen = activeFlow?.orderOpen?.takeUnless { WorkspacePanel.ORDER in detached } ?: preferred.orderOpen
    fun setOpen(panel: DesktopPanel, open: Boolean) {
        when {
            activeFlow != null && panel == DesktopPanel.MARKET && WorkspacePanel.MARKET !in detached -> activeFlow.marketOpen = open
            activeFlow != null && panel == DesktopPanel.ORDER && WorkspacePanel.ORDER !in detached -> activeFlow.orderOpen = open
            activeFlow != null && panel == DesktopPanel.TERMINAL && WorkspacePanel.TERMINAL !in detached -> activeFlow.terminalOpen = open
            else -> { controller.setOpen(panel, open); save() }
        }
    }
    val terminalInline = WorkspacePanel.TERMINAL !in detached
    val integrated = desktop || tablet
    val copyDock = LocalCopyDock.current.takeIf { desktop }
    val showCopy = copyDock?.selected == true
    fun resizeTerminal(height: Float?) {
        val layout = controller.preferences.value
        controller.update(if (tablet) layout.copy(tabletTerminalHeight = height)
            else layout.copy(terminalHeight = height ?: defaults.terminalHeight))
    }
    var enlarged by remember(terminalInline, chartInline) { mutableStateOf(false) }
    val terminalOpen = if (activeFlow != null && terminalInline) activeFlow.terminalOpen else preferred.terminalOpen
    val footer = remember(activeFlow) { mutableStateOf<FlowFooter?>(null) }
        .takeIf { activeFlow != null && integrated && terminalInline && !terminalOpen && !focused }
    fun setTerminalOpen(open: Boolean) {
        enlarged = false
        setOpen(DesktopPanel.TERMINAL, open)
    }
    val maximized = integrated && enlarged && terminalInline && terminalOpen && chartInline && !focused
    val overlay = tabletSlot?.drawer == true
    val showAlerts = alertsOpen && alerts != null && !focused && !showCopy
    val orderSelected = if (tabletSlot != null) !showAlerts && tabletSlot.pane == TabletPane.ORDER else wide && orderOpen
    val orderInline = toggleFloatingOrder == null && orderSelected && !focused && !overlay && WorkspacePanel.ORDER !in detached
    val marketSelected = if (tabletSlot != null) tabletSlot.pane == TabletPane.MARKET else marketOpen
    fun closePanel(panel: DesktopPanel) {
        if (tabletSlot != null) tabletSlot.dismiss() else setOpen(panel, false)
    }
    var analyticsOpen by remember { mutableStateOf(false) }
    LaunchedEffect(contextOrderRequest) { if (contextOrderRequest > 0) analyticsOpen = false }
    var tabletAlertsWidth by remember { mutableFloatStateOf(defaults.alertsWidth) }
    val alertsWidth = if (tablet) tabletAlertsWidth else preferred.alertsWidth
    val showAnalytics = !showAlerts && analytics != null &&
        (if (tabletSlot != null) tabletSlot.pane == TabletPane.ANALYSIS else analyticsOpen)
    val sidebarInline = !focused && !overlay && (showAlerts || showAnalytics || (marketSelected && WorkspacePanel.MARKET !in detached))
    Column(modifier.testTag("desktop-workspace")) {
        error?.let { message ->
            Row(Modifier.fillMaxWidth().background(TradingColors.Raised).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = TradingColors.Loss)
                TextButton({ save() }, Modifier.testTag("retry-layout-save")) { Text("重试保存") }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            fun measurePanels(sidebar: Boolean) = desktopPanelGeometry(maxWidth.value, maxHeight.value, wide || tabletSlot != null,
                preferred.copy(marketOpen = sidebar, orderOpen = orderInline, terminalOpen = terminalOpen,
                    sidebarWidth = if (showAlerts) alertsWidth else preferred.sidebarWidth,
                    tabletSidebarWidth = if (showAlerts) alertsWidth else preferred.tabletSidebarWidth),
                false, showAnalytics, railWidth, tablet, preferChart = desktop && chartInline && ui.preferChart)
            val measured = measurePanels(sidebarInline)
            // Keep the chart usable in a narrow workspace by sliding the dock over it.
            val overlayDock = showAlerts && (overlay || measured.sidebar.value < if (tablet) 320f else 280f)
            val layout = if (overlayDock) measurePanels(false) else measured
            val compactRail = tablet || (desktop && maxHeight < 840.dp)
            val reading = help?.takeIf { it.visible && !socialVisible }
            val placement = reading?.let {
                helpPlacement(maxWidth - railWidth.dp, if (orderInline) (layout.order.value + PANEL_DIVIDER).dp else 0.dp,
                    tablet, overlay, flowOpen, it.expanded)
            }
            val helpDock = placement?.docked == true
            // Let the lower actions scroll in short desktop windows so Settings stays next to Copy.
            val scrollFooter = desktop && maxHeight < 680.dp
            val pinHelp = !scrollFooter && maxHeight >= 530.dp
            @Composable fun resetButton() {
                if (onResetLayout != null)
                    RailToggle(WorkspaceIcons.resetLayout, "重置布局", "reset-desktop-layout", false, onToggle = onResetLayout)
            }
            @Composable fun helpButton() {
                if (help != null) RailToggle(WorkspaceIcons.help, reviewText("帮助", "Help"), "rail-help", reading != null) {
                    showSocial(false)
                    copyDock?.hide()
                    if (reading == null && help.visible) help.home() else help.toggle()
                }
            }
            CompositionLocalProvider(LocalWorkspaceHelp provides help) {
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // Leave the chart and its order draft mounted, but off the hit-test path.
                    WorkspacePage(!showCopy) {
                        Row(Modifier.fillMaxSize()) {
                            Column(Modifier.weight(1f).fillMaxHeight()) {
                                // Leave both pages mounted across tab switches. Only the selected page is measured.
                                val chartArea = chartInline || flowOpen
                                if (chartArea || flowTab != null) Box((if (maximized || !chartArea) Modifier.hiddenForTerminal() else Modifier.weight(1f))
                                    .fillMaxWidth().testTag("desktop-chart-area")) {
                                    if (chartInline) {
                                        val slot = if (flowOpen) Modifier.hiddenForTerminal() else Modifier.fillMaxSize()
                                        chart(slot.testTag("desktop-chart"))
                                    }
                                    if (orderFlow != null && flowTab != null) {
                                        val slot = if (flowOpen) Modifier.fillMaxSize() else Modifier.hiddenForTerminal()
                                        Box(slot.testTag("desktop-order-flow")) {
                                            CompositionLocalProvider(LocalFlowFooter provides footer) {
                                                orderFlow(Modifier.fillMaxSize())
                                            }
                                        }
                                    }
                                }
                                if (!chartInline && !flowOpen) DetachedBar(WorkspacePanel.CHART) { setDetached(WorkspacePanel.CHART, false) }
                                if (terminalInline && !focused) {
                                    val open = terminalOpen
                                    if (!open) DividerLine()
                                    else if (chartArea && !maximized) PanelResizeHandle("交易区高度", "resize-terminal", horizontal = false,
                                        dimension = layout.terminal, direction = -1f,
                                        onChange = { resizeTerminal(it) }, onFinish = ::save,
                                        onReset = { resizeTerminal(null); save() })
                                    // Use a single composition for the toolbar so folding preserves the tab, search and filters.
                                    val terminalSize = when {
                                        !open -> Modifier
                                        chartArea && !maximized -> Modifier.height(layout.terminal.value.dp)
                                        else -> Modifier.weight(1f)
                                    }
                                    Column(terminalSize.fillMaxWidth().testTag("desktop-terminal")) {
                                        if (integrated) {
                                            val controls = TerminalControls(::setTerminalOpen, "desktop-terminal-toggle", maximized, open,
                                                maximize = if (chartInline) ({
                                                    if (!open) setOpen(DesktopPanel.TERMINAL, true)
                                                    enlarged = !maximized
                                                }) else null,
                                                reset = if (chartArea) ({
                                                    enlarged = false
                                                    resizeTerminal(null)
                                                    save()
                                                }) else null)
                                            CompositionLocalProvider(LocalTerminalControls provides controls, LocalFlowFooter provides footer) {
                                                terminal(if (open) Modifier.fillMaxSize() else Modifier.fillMaxWidth())
                                            }
                                        } else {
                                            TerminalBar(terminalSummary, open, terminalHeader) { setTerminalOpen(!open) }
                                            if (open) terminal(Modifier.weight(1f).fillMaxWidth())
                                        }
                                    }
                                }
                                if (!chartArea && !(terminalInline && preferred.terminalOpen)) Spacer(Modifier.weight(1f))
                            }
                            if (orderInline) {
                                PanelResizeHandle("下单栏宽度", "resize-order", horizontal = true, dimension = layout.order, direction = -1f,
                                    onChange = { controller.update(if (tablet) preferred.copy(tabletOrderWidth = it) else preferred.copy(orderWidth = it)) }, onFinish = ::save,
                                    onReset = { controller.update(if (tablet) preferred.copy(tabletOrderWidth = defaults.tabletOrderWidth) else preferred.copy(orderWidth = defaults.orderWidth)); save() })
                                order(Modifier.width(layout.order.value.dp).fillMaxHeight().testTag("desktop-order")) { closePanel(DesktopPanel.ORDER) }
                            }
                            if (placement != null && helpDock) {
                                // Only borrow the sidebar for this composition. Keep the live ticket and its sizing untouched.
                                Spacer(Modifier.width(placement.width).fillMaxHeight())
                            } else if (sidebarInline && !overlayDock) {
                                val resizeLabel = when {
                                    showAlerts -> reviewText("警报栏宽度", "Alerts width")
                                    showAnalytics -> "分析栏宽度"
                                    else -> "行情栏宽度"
                                }
                                val dimension = layout.sidebar
                                fun resizeSidebar(width: Float?) {
                                    if (tablet && showAlerts) {
                                        tabletAlertsWidth = width ?: defaults.alertsWidth
                                        return
                                    }
                                    val layout = controller.preferences.value
                                    controller.update(when {
                                        showAlerts -> layout.copy(alertsWidth = width ?: defaults.alertsWidth)
                                        tablet && showAnalytics -> layout.copy(tabletAnalyticsWidth = width ?: defaults.tabletAnalyticsWidth)
                                        tablet -> layout.copy(tabletSidebarWidth = width ?: defaults.tabletSidebarWidth)
                                        showAnalytics -> layout.copy(analyticsWidth = width ?: defaults.analyticsWidth)
                                        else -> layout.copy(sidebarWidth = width ?: defaults.sidebarWidth)
                                    })
                                }
                                fun persistSidebar() { if (!(tablet && showAlerts)) save() }
                                PanelResizeHandle(resizeLabel, "resize-sidebar", horizontal = true, dimension = dimension, direction = -1f,
                                    onChange = { resizeSidebar(it) }, onFinish = ::persistSidebar,
                                    onReset = { resizeSidebar(null); persistSidebar() })
                                Box(Modifier.width(layout.sidebar.value.dp).fillMaxHeight().background(TradingColors.Surface).testTag("desktop-sidebar")) {
                                    // Keep docks mounted in one place while switching between inline and overlay layouts.
                                    if (showAnalytics) analytics(Modifier.fillMaxSize().testTag("desktop-analytics")) {
                                        if (tabletSlot != null) tabletSlot.dismiss() else analyticsOpen = false
                                    }
                                    else if (!showAlerts) market(Modifier.fillMaxSize().testTag("desktop-market")) { closePanel(DesktopPanel.MARKET) }
                                }
                            }
                        }
                    }
                    if (copyDock?.inTab == true) WorkspacePage(showCopy) {
                        Box(Modifier.fillMaxSize().testTag("desktop-copy")) { copyDock.panel { copyDock.close() } }
                    }
                }
                if (!focused) VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (!focused) NavigationRail(Modifier.width((railWidth - 1f).dp).fillMaxHeight().testTag("desktop-panel-rail"),
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    header = { if (onNewChartWindow == null) Text("面板", Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.labelMedium)
                        else Spacer(Modifier.height(8.dp)) }) {
                    CompositionLocalProvider(LocalRailWidth provides (railWidth - 1f).dp,
                        LocalDesktopRail provides desktop, LocalCompactRail provides compactRail) {
                    @Composable fun windowsButton() {
                        if (host != null && onNewChartWindow == null) WindowMenu(detached, WorkspacePanel.entries.filter {
                            (it != WorkspacePanel.ORDER || toggleFloatingOrder == null) &&
                                it != WorkspacePanel.ORDER_FLOW
                        }, { panel -> setDetached(panel, panel !in detached) }, windowMenuExtra)
                    }
                    @Composable fun fundsButton() {
                        if (integrated && !preferred.fundsOpen) RestoreFundsButton("rail-funds") { setOpen(DesktopPanel.FUNDS, true) }
                    }
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    val navigation = if (desktop) remember(ui.railOrder) { desktopRailOrder(ui.railOrder) } else touchRailOrder
                    for (item in navigation) key(item) {
                        val hidden = desktop && item.optional && item.name in ui.hiddenRail
                        when (item) {
                            RailItem.MARKET -> {
                                RailToggle(AppIcons.TrendingUp, "行情", "rail-market", !showCopy && marketSelected && !showAnalytics && !showAlerts,
                                    modifier = Modifier.guideAnchor(GuideTarget.PANELS)) {
                                    showSocial(false)
                                    if (showAlerts) onOpenAlerts?.invoke()
                                    copyDock?.hide()
                                    if (tabletSlot != null && showAlerts) tabletSlot.pane = TabletPane.MARKET
                                    else if (tabletSlot != null) tabletSlot.toggle(TabletPane.MARKET)
                                    else if (showCopy || showAnalytics || showAlerts) { analyticsOpen = false; setOpen(DesktopPanel.MARKET, true) }
                                    else setOpen(DesktopPanel.MARKET, !marketOpen)
                                }
                            }
                            RailItem.ORDER -> {
                                // Tablets can open the sidebar on demand even when the workspace is narrow.
                                if (tabletSlot != null || toggleFloatingOrder != null || wide || WorkspacePanel.ORDER in detached || onCompactOrderOpen != null)
                                    RailToggle(AppIcons.OrderEntry, "下单", "rail-order", !showCopy &&
                                        (if (toggleFloatingOrder != null) floatingOrder else orderSelected || (WorkspacePanel.ORDER in detached && preferred.orderOpen))) {
                                        copyDock?.hide()
                                        showSocial(false)
                                        if (showAlerts && tabletSlot != null) onOpenAlerts?.invoke()
                                        if (desktop && when {
                                                toggleFloatingOrder != null -> !floatingOrder
                                                onCompactOrderOpen != null && !wide -> true
                                                else -> !orderOpen
                                            }) onTicketOpened()
                                        if (toggleFloatingOrder != null) {
                                            if (overlay) tabletSlot?.dismiss()
                                            if (!showCopy || !floatingOrder) toggleFloatingOrder()
                                        } else if (tabletSlot != null && showAlerts) tabletSlot.pane = TabletPane.ORDER
                                        else if (tabletSlot != null) tabletSlot.toggle(TabletPane.ORDER)
                                        else if (onCompactOrderOpen != null && !wide) onCompactOrderOpen()
                                        else setOpen(DesktopPanel.ORDER, showCopy || !orderOpen)
                                    }
                            }
                            RailItem.POSITIONS -> {
                                RailToggle(if (terminalOpen) AppIcons.ReceiptLongFilled else AppIcons.ReceiptLong, "持仓", "rail-terminal", !showCopy && terminalOpen) {
                                    showSocial(false)
                                    copyDock?.hide()
                                    if (overlay) tabletSlot?.dismiss()
                                    setTerminalOpen(showCopy || !terminalOpen)
                                }
                            }
                            RailItem.ANALYSIS -> {
                                if (analytics != null && (!hidden || showAnalytics)) RailToggle(AppIcons.Analytics, "分析", "rail-analytics", !showCopy && showAnalytics) {
                                    showSocial(false)
                                    if (showAlerts) onOpenAlerts?.invoke()
                                    copyDock?.hide()
                                    if (tabletSlot != null) tabletSlot.toggle(TabletPane.ANALYSIS) else analyticsOpen = showCopy || !showAnalytics
                                }
                            }
                            RailItem.ALERTS -> {
                                if (onOpenAlerts != null)
                                    RailToggle(AppIcons.Notifications, "警报", "open-alerts", alertsOpen,
                                        modifier = Modifier.guideAnchor(GuideTarget.ALERTS, revealInScroll = true), onToggle = { showSocial(false); copyDock?.hide(); onOpenAlerts() })
                            }
                            RailItem.COMMUNITY -> {
                                if (!hidden || socialVisible) LocalCommunity.current?.let { community ->
                                    RailToggle(SettingsGlyph.group, "社区", "open-community", socialVisible) {
                                        copyDock?.hide()
                                        if (socialView == null || community.pine == null) community.account() else showSocial(!socialVisible)
                                    }
                                }
                            }
                            RailItem.COPY -> {
                                copyDock?.rail?.invoke(showCopy || copyDock.detached) {
                                    if (copyDock.detached) {
                                        host?.focusChart(COPY_WINDOW)
                                    } else {
                                        showSocial(false)
                                        if (showAlerts) onOpenAlerts?.invoke()
                                        if (showCopy) copyDock.hide()
                                        else if (onCopyOpen != null) onCopyOpen()
                                        else copyDock.open()
                                    }
                                }
                            }
                            RailItem.SETTINGS -> {
                                if (onOpenSettings != null)
                                    RailToggle(AppIcons.Settings, "设置", "open-settings", false, onToggle = { showSocial(false); onOpenSettings() })
                            }
                            RailItem.FLOW -> {
                                if (orderFlow != null && (!hidden || flowOpen || paneFlowOpen)) RailToggle(
                                    WorkspaceIcons.orderFlow, "订单流", "rail-order-flow", !showCopy && (flowOpen || paneFlowOpen)
                                ) {
                                    copyDock?.hide()
                                    if (socialVisible && !flowOpen) {
                                        tabletSlot?.dismiss()
                                        if (showAlerts) onOpenAlerts?.invoke()
                                    }
                                    onOrderFlowOpenChange(!flowOpen && !paneFlowOpen)
                                }
                            }
                        }
                    }
                    if (scrollFooter) windowsButton()
                    if (!pinHelp) helpButton()
                    if (scrollFooter) { resetButton(); fundsButton() }
                    }
                    if (!scrollFooter) {
                        windowsButton()
                        if (pinHelp) helpButton()
                        resetButton()
                        fundsButton()
                    }
                    }
                }
            }
            if (showAlerts && !helpDock) {
                if (tablet && overlayDock) {
                    Box(Modifier.fillMaxSize().padding(end = railWidth.dp)
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = .18f))
                        .testTag("tablet-alert-scrim").clickable(onClickLabel = reviewText("收起警报", "Close alerts")) {
                            onOpenAlerts?.invoke()
                        })
                }
                val width = when {
                    !overlayDock -> layout.sidebar.value
                    tablet -> minOf(380f, maxWidth.value - railWidth - 48f)
                    else -> alertsWidth.coerceIn(280f, 520f)
                }.coerceIn(0f, (maxWidth.value - railWidth).coerceAtLeast(0f))
                val dockModifier = Modifier.align(Alignment.CenterEnd).padding(end = railWidth.dp)
                    .width(width.dp).fillMaxHeight()
                alerts?.invoke(dockModifier)
            }
            if (tabletSlot != null && overlay && !focused && !showAlerts && !socialVisible && !floatingOrder) {
                TabletDrawer(tabletSlot, railWidth.dp, market, order, analytics)
            }
            if (!showCopy) ticketOverlay()
            if (socialVisible && socialView != null) {
                socialView(Modifier.fillMaxSize().padding(end = railWidth.dp))
            }
            if (reading != null && placement != null) {
                HelpSurface(reading, placement, railWidth, tablet)
            }
            }
        }
        if (host != null) {
            @Composable
            fun window(panel: WorkspacePanel, width: Int, height: Int, content: @Composable () -> Unit) {
                host.Window(panel.name, "UniTrading · ${panel.title}", preferred.windows[panel.name], DpSize(width.dp, height.dp),
                    onBounds = { controller.setWindowBounds(panel.name, it); save() }, onClose = { setDetached(panel, false) }) {
                    WindowSurface(panel.name, windowOverlay, content)
                }
            }
            // A folded panel has no window either: the rail's toggles fold and unfold it wherever it lives.
            if (WorkspacePanel.CHART in detached) window(WorkspacePanel.CHART, 1000, 680) { chart(Modifier.fillMaxSize()) }
            if (WorkspacePanel.MARKET in detached && preferred.marketOpen) window(WorkspacePanel.MARKET, 380, 640) {
                market(Modifier.fillMaxSize()) { setOpen(DesktopPanel.MARKET, false) }
            }
            if (toggleFloatingOrder == null && WorkspacePanel.ORDER in detached && preferred.orderOpen) window(WorkspacePanel.ORDER, 360, 760) { order(Modifier.fillMaxSize()) { setOpen(DesktopPanel.ORDER, false) } }
            if (WorkspacePanel.TERMINAL in detached && preferred.terminalOpen) window(WorkspacePanel.TERMINAL, 960, 360) {
                Column(Modifier.fillMaxSize()) {
                    if (!integrated) PanelHeader("交易", Modifier.background(TradingColors.Surface), terminalSummary.ifBlank { null }) { terminalHeader() }
                    terminal(Modifier.weight(1f).fillMaxWidth())
                }
            }

        }
    }
}

/** What fills a window that holds part of the workspace: the app's background, the content, and the caller's overlay above it. */
@Composable
internal fun WindowSurface(window: String, overlay: @Composable (String) -> Unit, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize().testTag("window-$window"), color = TradingColors.Shell) {
        Box(Modifier.fillMaxSize()) { content(); overlay(window) }
    }
}

/** Stands where a panel was while it is in a window of its own, and brings it back. */
@Composable
private fun DetachedBar(panel: WorkspacePanel, onDock: () -> Unit) {
    PanelHeader(panel.title, Modifier.background(TradingColors.Surface).testTag("detached-${panel.name}"), "在独立窗口中显示") {
        TextButton(onDock, Modifier.testTag("dock-${panel.name}")) { Text("收回") }
    }
}

/** The rail's last entry: which panels are in windows of their own. The menu stays open, so several can be moved in a row. */
@Composable
private fun WindowMenu(detached: Set<WorkspacePanel>, panels: List<WorkspacePanel>, onToggle: (WorkspacePanel) -> Unit, extra: @Composable (close: () -> Unit) -> Unit, label: String = "窗口") {
    val language = LocalLanguage.current
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.width(LocalRailWidth.current).testTag("rail-windows-item"), contentAlignment = Alignment.Center) {
        val button = Modifier.testTag("rail-windows").semantics {
            stateDescription = language.render(if (detached.isEmpty()) "没有独立窗口" else "${detached.size} 个面板在独立窗口中")
        }
        DesktopRailAction(AppIcons.OpenInNew, label, button, detached.isNotEmpty(), true) { expanded = true }
        WorkspaceDropdown(expanded, { expanded = false }, Modifier.widthIn(min = 200.dp)) {
            Text("在独立窗口中显示", Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp), style = MaterialTheme.typography.labelMedium, color = TradingColors.Muted)
            panels.forEach { panel ->
                val out = panel in detached
                WorkspaceMenuItem(text = { Text(panel.title) }, onClick = { onToggle(panel) },
                    checked = out, trailingIcon = { if (out) Icon(AppIcons.Check, contentDescription = "已在独立窗口中", tint = TradingColors.Accent) },
                    modifier = Modifier.testTag("window-menu-${panel.name}").semantics { stateDescription = language.render(if (out) "独立窗口" else "主窗口") })
            }
            extra { expanded = false }
        }
    }
}

/** Fallback toolbar for hosts without an integrated terminal. */
@Composable
private fun TerminalBar(summary: String, open: Boolean, extra: @Composable RowScope.() -> Unit = {}, onToggle: () -> Unit) {
    PanelHeader("交易", Modifier.background(TradingColors.Surface).testTag("desktop-terminal-bar"), summary.ifBlank { null }) {
        extra()
        ActionIcon(if (open) AppIcons.ExpandMore else AppIcons.ExpandLess, if (open) "收起交易面板" else "展开交易面板", "desktop-terminal-toggle", onClick = onToggle)
    }
}

/** Restore the strip from the rail so a collapsed strip uses no chart height. */
@Composable
internal fun RestoreFundsButton(tag: String, onClick: () -> Unit) {
    RailToggle(AppIcons.ExpandLess, reviewText("资金", "Funds"), tag, false, onToggle = onClick)
}

// Only the licensed desktop host provides these slots. Closing the panel leaves the engine running.
internal class CopyDock(
    val rail: @Composable (open: Boolean, toggle: () -> Unit) -> Unit,
    val panel: @Composable (close: () -> Unit) -> Unit,
) {
    private enum class Location { CLOSED, BACKGROUND, SELECTED, WINDOW }
    private var location by mutableStateOf(Location.CLOSED)
    val opened get() = location != Location.CLOSED
    val inTab get() = location == Location.SELECTED || location == Location.BACKGROUND
    val selected get() = location == Location.SELECTED
    val detached get() = location == Location.WINDOW
    var status by mutableIntStateOf(0)
    var navigation = CopyNavigation()
        private set

    fun open() { if (!detached) location = Location.SELECTED }
    fun hide() { if (selected) location = Location.BACKGROUND }
    fun detach() { if (inTab) location = Location.WINDOW }
    fun dock() { if (detached) location = Location.BACKGROUND }
    fun close() {
        if (!inTab) return
        location = Location.CLOSED
        navigation = CopyNavigation()
    }
}
internal val LocalCopyDock = staticCompositionLocalOf<CopyDock?> { null }

/** The main window owns the selected login and subaccount. The Copy panel only requests a change. */
internal data class CopyAccountSelection(
    val brokerId: String, val accountId: String, val enabled: Boolean,
    val select: (brokerId: String, accountId: String) -> Unit,
)
internal val LocalCopyAccountSelection = compositionLocalOf<CopyAccountSelection?> { null }


private val LocalDesktopRail = staticCompositionLocalOf { false }
private val LocalCompactRail = staticCompositionLocalOf { false }

private val LocalRailWidth = staticCompositionLocalOf { (PANEL_RAIL - 1f).dp }

/** The same toggle semantics and target survive hiding the label or changing density. */
@Composable
internal fun RailToggle(icon: ImageVector, name: String, tag: String, open: Boolean, enabled: Boolean = true,
    modifier: Modifier = Modifier, onToggle: () -> Unit) {
    val language = LocalLanguage.current
    val desktop = LocalDesktopRail.current
    val minimum = if (desktop) 48.dp else if (LocalCompactRail.current) 64.dp else 80.dp
    Box(modifier.width(LocalRailWidth.current).heightIn(min = minimum).testTag("$tag-item"), contentAlignment = Alignment.Center) {
        val reader = LocalWorkspaceHelp.current
        val activate = {
            val covered = reader?.visible == true && tag != "rail-help"
            if (covered) reader.close()
            // Tapping the covered sidebar restores that panel rather than closing it as well.
            if (!(covered && open && tag in setOf("rail-market", "rail-analytics", "open-alerts", "rail-copy"))) onToggle()
        }
        val button = Modifier.testTag(tag).semantics {
            toggleableState = if (open) ToggleableState.On else ToggleableState.Off
            stateDescription = language.render(if (open) "已展开" else "已收起")
        }
        if (desktop) DesktopRailAction(icon, name, button, open, enabled, activate)
        else if (LocalTabletWorkspace.current) NavigationRailItem(open, activate, { Icon(icon, contentDescription = null) },
            button, enabled = enabled, label = { Text(name, maxLines = 1) }, alwaysShowLabel = true,
            colors = NavigationRailItemDefaults.colors(selectedIconColor = TradingColors.Accent,
                selectedTextColor = TradingColors.Accent, indicatorColor = TradingColors.Selection,
                unselectedIconColor = TradingColors.Muted, unselectedTextColor = TradingColors.Muted))
        else NavigationRailItem(open, activate, { Icon(icon, contentDescription = null) },
            button, enabled = enabled, label = { Text(name, maxLines = 1) }, alwaysShowLabel = true)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DesktopRailAction(
    icon: ImageVector, label: String, modifier: Modifier, open: Boolean, enabled: Boolean, activate: () -> Unit,
) {
    val ui = LocalDesktopUi.current
    val compact = LocalCompactRail.current
    val iconsOnly = ui.iconsOnly
    val width = LocalRailWidth.current
    val c = TradingColors
    val ink = when {
        !enabled -> c.Muted.copy(alpha = .5f)
        open -> c.Accent
        else -> c.Muted
    }
    val itemHeight = when {
        iconsOnly -> 48
        compact || ui.railDp == 48 -> 56
        ui.railDp == 72 -> 72
        else -> 64
    }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(label) } },
        rememberTooltipState(), focusable = false) {
        Column(modifier.width(width).heightIn(min = itemHeight.dp)
            .hoverable(hover, enabled).clickable(enabled = enabled, role = Role.Button, onClick = activate),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            val pill = Modifier.width(minOf(44.dp, width - 8.dp)).height(if (iconsOnly) 34.dp else 30.dp)
            val shape = RoundedCornerShape(16.dp)
            Box(when {
                open -> pill.background(c.Selection, shape)
                hovered -> pill.background(c.Accent.copy(alpha = .08f), shape)
                else -> pill
            }, contentAlignment = Alignment.Center) {
                Icon(icon, if (iconsOnly) label else null, Modifier.size(21.dp), tint = ink)
                // Never lose a running or fault indicator when labels are hidden.
                if (iconsOnly && (label.endsWith(" !") || " · " in label)) {
                    Box(Modifier.align(Alignment.TopEnd).padding(2.dp).size(7.dp)
                        .background(if (label.endsWith(" !")) c.Loss else c.Accent, shape))
                }
            }
            if (!iconsOnly) Text(label, Modifier.padding(horizontal = 2.dp), color = ink,
                fontSize = if (width < 56.dp) 11.sp else 12.sp, lineHeight = 17.sp,
                fontWeight = if (open) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A visible eight-dp grip; dragging, keyboard arrows and accessibility all adjust the same bounded dimension. */
@Composable
internal fun PanelResizeHandle(
    label: String, tag: String, horizontal: Boolean, dimension: PanelDimension,
    onChange: (Float) -> Unit, onFinish: () -> Unit, onReset: () -> Unit, direction: Float = 1f,
) {
    val language = LocalLanguage.current
    val density = LocalDensity.current.density
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(dimension.value) }
    val focusRequester = remember { FocusRequester() }
    val reset by rememberUpdatedState(onReset)
    val current by rememberUpdatedState(dimension)
    val change by rememberUpdatedState(onChange)
    val enabled = dimension.max > dimension.min
    fun moveTo(value: Float) { onChange(value.coerceIn(dimension.min, dimension.max)) }
    val active = hovered || focused || dragging
    Box(
        (if (horizontal) Modifier.width(PANEL_DIVIDER.dp).fillMaxHeight() else Modifier.height(PANEL_DIVIDER.dp).fillMaxWidth())
            .testTag(tag).background(if (active) TradingColors.Raised else TradingColors.Shell)
            .pointerHoverIcon(panelResizeCursor(horizontal)).hoverable(interaction)
            .focusRequester(focusRequester).onFocusChanged { focused = it.isFocused }
            .onKeyEvent { event ->
                val delta = when (event.key) {
                    Key.DirectionLeft -> if (horizontal) -8f else 0f
                    Key.DirectionRight -> if (horizontal) 8f else 0f
                    Key.DirectionUp -> if (!horizontal) -8f else 0f
                    Key.DirectionDown -> if (!horizontal) 8f else 0f
                    else -> 0f
                }
                if (!enabled || delta == 0f) false else {
                    if (event.type == KeyEventType.KeyDown) moveTo(dimension.value + delta * direction)
                    if (event.type == KeyEventType.KeyUp) onFinish()
                    true
                }
            }.focusable(enabled)
            .draggable(rememberDraggableState { pixels ->
                dragValue = (dragValue + pixels / density * direction).coerceIn(current.min, current.max)
                change(dragValue)
            }, if (horizontal) Orientation.Horizontal else Orientation.Vertical, enabled = enabled,
                onDragStarted = { dragValue = current.value; dragging = true; focusRequester.requestFocus() },
                onDragStopped = { dragging = false; onFinish() })
            .pointerInput(Unit) {
                // Focus on press: waiting for onTap's double-click timeout drops an immediately following arrow key.
                detectTapGestures(onPress = { if (current.max > current.min) focusRequester.requestFocus() }, onDoubleTap = { reset() })
            }
            .semantics {
                contentDescription = language.render("拖动调整$label，双击恢复默认")
                stateDescription = "${dimension.value.roundToInt()} dp"
                progressBarRangeInfo = ProgressBarRangeInfo(dimension.value, dimension.min..dimension.max)
                setProgress { if (enabled && it.isFinite()) { moveTo(it); onFinish(); true } else false }
                customActions = listOf(CustomAccessibilityAction(language.render("恢复默认尺寸")) { onReset(); true })
            }, contentAlignment = Alignment.Center,
    ) {
        Box((if (horizontal) Modifier.width(2.dp).height(32.dp) else Modifier.height(2.dp).width(32.dp))
            .background(if (active) TradingColors.Accent else TradingColors.Border, RoundedCornerShape(1.dp)))
    }
}


// Keep chart state alive while the terminal occupies its space. Do not feed a zero viewport to the chart.
internal fun Modifier.hiddenForTerminal(): Modifier = layout { _, constraints ->
    layout(constraints.maxWidth, 0) {}
}
