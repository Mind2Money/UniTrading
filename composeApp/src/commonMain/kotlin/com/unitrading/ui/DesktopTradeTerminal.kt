package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.FloatingUnit
import com.unitrading.broker.*
import com.unitrading.demo.DemoBroker

internal class TerminalControls(
    val setOpen: (Boolean) -> Unit, val tag: String, val maximized: Boolean, val open: Boolean,
    val maximize: (() -> Unit)? = null, val reset: (() -> Unit)? = null,
) {
    fun reveal() { if (!open) setOpen(true) }
}
internal val LocalTerminalControls = compositionLocalOf<TerminalControls?> { null }
internal val LocalTabletTerminal = staticCompositionLocalOf { false }

internal class TerminalActions(
    val select: (Position) -> Unit,
    val locate: (ClosedTrade) -> Unit,
    val navigate: (String, Execution?) -> Unit,
    val close: (Position) -> Unit,
    val protect: (Position) -> Unit,
    val cancel: (PendingOrder) -> Unit,
    val edit: (PendingOrder) -> Unit,
    val bracket: (PendingOrder) -> Unit,
    val details: (() -> Unit)? = null,
    val chooseDemoSize: ((Position) -> Unit)? = null,
    val review: ((ClosedTrade, Instrument) -> Unit)? = null,
)

// Never hide the contract, side, position size, P&L, protection warning or action buttons.
internal enum class PositionDetail(val cn: String, val en: String) {
    ORIGIN("来源", "Source"),
    PRICES("均价与最新价", "Entry and last"),
    EXITS("止损与止盈", "Stop and target"),
    TREND("盈亏走势", "P&L trend"),
}

internal class TerminalView {
    var section by mutableStateOf(TerminalSection.POSITIONS)
    var filter by mutableStateOf(TerminalFilter.ALL)
    var search by mutableStateOf("")
    var compact by mutableStateOf(false)
    var hidden by mutableStateOf(emptySet<PositionDetail>())
    fun shows(column: PositionDetail) = column !in hidden
    fun toggleColumn(column: PositionDetail) {
        hidden = if (shows(column)) hidden + column else hidden - column
        if (column == PositionDetail.PRICES && !shows(column) && (sort == PositionSort.ENTRY || sort == PositionSort.LAST))
            sort = null
    }
    var sort by mutableStateOf<PositionSort?>(null)
    var ascending by mutableStateOf(true)
    var expanded by mutableStateOf<String?>(null)
    var searchVisible by mutableStateOf(false)
    fun clear() { filter = TerminalFilter.ALL; search = "" }
    fun change(next: TerminalSection) {
        if (section == next) return
        section = next
        expanded = null
        clear()
    }
    fun order(column: PositionSort) {
        ascending = if (sort == column) !ascending else column == PositionSort.CONTRACT
        sort = column
    }
    fun toggle(id: String) { expanded = if (expanded == id) null else id }
}

@Composable
internal fun DesktopTradeTerminal(
    plugin: BrokerPlugin, account: AccountSnapshot, market: MarketSnapshot, history: List<ClosedTrade>,
    current: String?, selected: String?, busy: Boolean, actions: TerminalActions, modifier: Modifier,
    tablet: Boolean = false,
    notice: @Composable () -> Unit = {},
) {
    // Match the workspace, watchlist and funds strip, including custom surface and text colours.
    key(plugin, account.accountId) {
        val view = remember(tablet) { TerminalView().apply { compact = tablet } }
        val groups = remember(account.positions, account.orders) { terminalOrders(account) }
        val counts = listOf(account.positions.size, groups.rows.size, account.executions.size, history.size)
        val open = LocalTerminalControls.current?.open != false
        val ticks = LocalFloatingUnit.current == FloatingUnit.TICKS
        BoxWithConstraints(modifier.background(TradingColors.Surface)) {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val width = maxWidth.value / scale
            val height = maxHeight.value / scale
            val noticeHeight = maxHeight * .28f
            CompositionLocalProvider(LocalTabletTerminal provides tablet) {
                Column(if (open) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) {
                    TerminalToolbar(view, width, counts, ticks, actions.details)
                    if (open) TerminalList(plugin, account, market, history, current, selected, busy, actions, notice,
                        view, groups, ticks, width, height, noticeHeight)
                }
            }
        }
    }
}

/** Leave quote processing, row sorting and the list out of the composition while folded. */
@Composable
private fun ColumnScope.TerminalList(
    plugin: BrokerPlugin, account: AccountSnapshot, market: MarketSnapshot, history: List<ClosedTrade>,
    current: String?, selected: String?, busy: Boolean, actions: TerminalActions, notice: @Composable () -> Unit,
    view: TerminalView, groups: TerminalOrders, ticks: Boolean, viewportWidth: Float, height: Float, noticeHeight: Dp,
) {
    val catalog = plugin.instruments
    val specs = remember(catalog) { catalog.associateBy { it.symbol } }
    val all = remember(account.positions, account.holdingsComplete, groups, specs, market) {
        terminalRows(account, groups, specs, market, plugin is DemoBroker)
    }
    val series = remember { TerminalSeries() }
    var curves by remember { mutableStateOf(emptyMap<String, List<Long>>()) }
    LaunchedEffect(all) { curves = series.record(all) }
    val query = TerminalQuery(view.search, view.filter, current)
    val tab = view.section
    val rows = if (tab == TerminalSection.POSITIONS) all.forDisplay(query, view.sort, view.ascending, ticks) else emptyList()
    val orders = if (tab == TerminalSection.ORDERS) groups.rows.filter {
        query.accepts(it.request.symbol, specs[it.request.symbol], it.request.side)
    } else emptyList()
    val fills = remember(tab, query, account.executions, specs) {
        if (tab == TerminalSection.EXECUTIONS) account.executions.filter {
            query.accepts(it.symbol, specs[it.symbol], it.side)
        }.sortedWith(compareByDescending<Execution> { it.timeMs }.thenBy { it.id }) else emptyList()
    }
    val trades = remember(tab, query, history, specs) {
        if (tab == TerminalSection.CLOSED_TRADES) history.asReversed().filter { trade ->
            query.accepts(trade.symbol, specs[trade.symbol], trade.side.takeIf { trade.directionKnown })
        } else emptyList()
    }
    val totals = remember(rows, orders, fills, trades, tab, specs) {
        terminalSummary(rows, orders, fills, trades, tab, specs)
    }
    val list = rememberLazyListState()
    LaunchedEffect(tab, query.search, query.filter, view.sort, view.ascending) {
        if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) list.scrollToItem(0)
    }
    val small = height < 188f
    val compact = view.compact || small
    val tablet = LocalTabletTerminal.current
    val footer = height >= if (tablet) 204f else 150f
    // Keep the desktop table on tablets even when a panel or large type narrows the chart.
    // The header and rows scroll together. The tabs, risk notice and totals stay in view.
    val width = if (tablet) viewportWidth.coerceAtLeast(680f) else viewportWidth
    val table = if (width > viewportWidth) {
        val scroll = key(tab) { rememberScrollState() }
        Modifier.horizontalScroll(scroll).width(width.dp * LocalDensity.current.fontScale.coerceAtLeast(1f))
    } else Modifier
    val sectionTag = when (tab) {
        TerminalSection.POSITIONS -> "positions"
        TerminalSection.ORDERS -> "orders"
        TerminalSection.EXECUTIONS -> "executions"
        TerminalSection.CLOSED_TRADES -> "history"
    }
    DividerLine()
    Box(Modifier.fillMaxWidth().heightIn(max = noticeHeight).verticalScroll(rememberScrollState())) { notice() }
    Column(Modifier.weight(1f).fillMaxWidth().testTag("terminal-section-$sectionTag").then(table)) {
        if (width >= 680f && height >= 129f) {
            if (tab == TerminalSection.POSITIONS) PositionHead(view, width, ticks)
            else RecordHead(tab, width)
        }
        LazyColumn(Modifier.fillMaxSize().testTag("trade-terminal"), state = list) {
            item(key = "section-$sectionTag") {
                if (!market.connected || !account.holdingsComplete || account.accountId.isBlank())
                    TerminalNote(reviewText("连接或账户数据不完整，请先核对账户。", "Connection or account data incomplete. Verify the account."))
            }
            if (totals.count == 0) item(key = "empty-$sectionTag") {
                TerminalEmpty(view, query.active, account.holdingsComplete && account.accountId.isNotBlank() && market.connected)
            }
            items(rows, key = { "position-${it.position.id}" }, contentType = { "position" }) { row ->
                val p = row.position
                TerminalPosition(row, selected == p.id || selected == null && p.symbol == current,
                    view, width, compact, ticks, curves[p.id].orEmpty(), plugin.capabilities, busy, actions)
            }
            items(orders, key = { "order-${it.id}" }, contentType = { "order" }) { order ->
                TerminalOrder(order, specs[order.request.symbol], groups.onEntry[order.id].orEmpty(),
                    market.quotes[order.request.symbol]?.takeIf { market.connected }, plugin.capabilities,
                    current == order.request.symbol, width, compact, busy, actions)
            }
            items(fills, key = { "execution-${it.id}" }, contentType = { "fill" }) { fill ->
                TerminalExecution(fill, specs[fill.symbol], current == fill.symbol, width, compact, actions)
            }
            items(trades, key = { "trade-${it.id}" }, contentType = { "trade" }) { trade ->
                TerminalClosed(trade, specs[trade.symbol], current == trade.symbol, view, width, compact, actions)
            }
        }
    }
    if (footer) TerminalFooter(view, totals, query.active, viewportWidth, compact,
        account.holdingsComplete && account.accountId.isNotBlank() && market.connected)
}

@Composable
private fun tabLabel(tab: TerminalSection) = when (tab) {
    TerminalSection.POSITIONS -> reviewText("持仓", "Positions")
    TerminalSection.ORDERS -> reviewText("挂单", "Orders")
    TerminalSection.EXECUTIONS -> reviewText("成交", "Fills")
    TerminalSection.CLOSED_TRADES -> reviewText("平仓记录", "Closed")
}

@Composable
private fun filterLabel(value: TerminalFilter, side: Boolean) = when (value) {
    TerminalFilter.ALL -> reviewText("全部", "All")
    TerminalFilter.LONG -> if (side) reviewText("买入", "Buy") else reviewText("多头", "Long")
    TerminalFilter.SHORT -> if (side) reviewText("卖出", "Sell") else reviewText("空头", "Short")
    TerminalFilter.CURRENT -> reviewText("当前合约", "Current")
    TerminalFilter.ATTENTION -> reviewText("需关注", "Review")
}

@Composable
private fun TerminalToolbar(view: TerminalView, width: Float, counts: List<Int>, ticks: Boolean,
    details: (() -> Unit)?) {
    val colors = TradingColors
    val controls = LocalTerminalControls.current
    val focus = LocalFocusManager.current
    val status = LocalFlowFooter.current
    val foldedFlow = status != null
    val toolbarHeight = if (foldedFlow) 34.dp else 48.dp
    val tablet = LocalTabletTerminal.current
    val touchSize = if (tablet) 40.dp else 30.dp
    val regular = width >= 860f
    val showSearch = !regular && view.searchVisible && controls?.open != false
    fun selectTab(tab: TerminalSection) {
        view.searchVisible = false
        view.change(tab)
        controls?.reveal()
    }
    Row(Modifier.fillMaxWidth().heightIn(min = toolbarHeight).testTag("desktop-terminal-bar")
        .padding(start = if (regular) 14.dp else 6.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showSearch) {
            TerminalSearch(view, Modifier.weight(1f))
            ActionIcon(AppIcons.Close, reviewText("结束搜索", "End search"), modifier = Modifier.size(touchSize), iconSize = 17.dp) {
                view.search = ""; view.searchVisible = false
            }
        } else {
            if (!tablet && width < 500f) {
                var showTabs by remember { mutableStateOf(false) }
                Box(Modifier.weight(1f).testTag("desktop-trade-actions")) {
                    Row(Modifier.testTag("desktop-trade-tab-${view.section.name}").clickable { showTabs = true }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TerminalValue(tabLabel(view.section) + "  " + counts[view.section.ordinal], Modifier.weight(1f, fill = false),
                            colors.Accent, bold = true)
                        Icon(AppIcons.ExpandMore, reviewText("切换列表", "Select list"), Modifier.size(16.dp), tint = colors.Accent)
                    }
                    ChartToolMenu(showTabs, { showTabs = false }, reviewText("切换列表", "Select list"), null,
                        Modifier.widthIn(min = 196.dp).testTag("terminal-tabs-menu")) {
                        TerminalSection.entries.forEachIndexed { index, section ->
                            TerminalOption(tabLabel(section) + "  " + counts[index], "terminal-list-${section.name}",
                                view.section == section) { showTabs = false; selectTab(section) }
                        }
                        details?.let { show ->
                            ChartToolDivider()
                            TerminalOption(reviewText("TL 账户与订单", "TL account"), "hyperprop-open-account-details") {
                                showTabs = false
                                show()
                            }
                        }
                    }
                }
            } else Row((if (foldedFlow) Modifier.widthIn(max = (width * .48f).dp) else Modifier.weight(1f))
                .horizontalScroll(rememberScrollState()).testTag("desktop-trade-actions"),
                horizontalArrangement = Arrangement.spacedBy(if (regular) 21.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                TerminalSection.entries.forEachIndexed { index, tab ->
                    val active = tab == view.section
                    val tone = if (active) colors.Accent else colors.Muted
                    val label = tabLabel(tab)
                    Box(Modifier.heightIn(min = toolbarHeight).testTag("desktop-trade-tab-${tab.name}")
                        .drawBehind {
                            if (active) {
                                val y = size.height - 1.dp.toPx()
                                drawLine(colors.Brand, Offset(0f, y), Offset(size.width, y), 2.dp.toPx())
                            }
                        }.menuFeedback(enabled = !active).selectable(active, role = Role.Tab, onClick = { selectTab(tab) }), contentAlignment = Alignment.Center) {
                        Row(Modifier.padding(vertical = if (foldedFlow) 4.dp else 11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, color = tone, fontSize = 13.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
                            if (tablet || width >= 520f || active) {
                                Spacer(Modifier.width(5.dp))
                                Text(counts[index].toString(), Modifier.background(tone.copy(alpha = .12f), RoundedCornerShape(5.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp), color = tone, fontSize = 11.sp, lineHeight = 15.sp)
                            }
                        }
                    }
                }
                details?.let {
                    TerminalButton(reviewText("TL 账户与订单", "TL account"), "hyperprop-open-account-details", true, onClick = it)
                }
            }
            if (status != null) {
                Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(16.dp).background(colors.Border))
                Box(Modifier.weight(1f)) {
                    status.value?.let { FlowStatusBar(it, Modifier.fillMaxWidth(), width < 1100f) }
                }
            } else if (regular) TerminalSearch(view, Modifier.width(if (width >= 1000f) 152.dp else 120.dp))
            else ActionIcon(AppIcons.Search, reviewText("搜索合约", "Search contracts"), "terminal-show-search",
                Modifier.size(touchSize), iconSize = 17.dp, tint = colors.Muted) {
                view.searchVisible = true
                controls?.reveal()
            }
        }
        if (!showSearch && !foldedFlow) {
            Spacer(Modifier.width(5.dp))
            TerminalFilterPicker(view, width)
        }
        if (!foldedFlow && !showSearch && width >= 640f) HelpShortcut(when (view.section) {
            TerminalSection.POSITIONS -> "09-07"
            TerminalSection.ORDERS -> "08-06"
            TerminalSection.EXECUTIONS -> "10-09"
            TerminalSection.CLOSED_TRADES -> "10-08"
        }, "help-terminal", touchSize, reviewText("交易记录与持仓帮助", "Trading panel help"))
        if (!foldedFlow) TerminalSettings(view, ticks, controls)
        if (!foldedFlow) controls?.maximize?.let { toggle ->
            ActionIcon(if (controls.maximized) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                if (controls.maximized) reviewText("恢复图表", "Restore chart") else reviewText("放大交易面板", "Maximize panel"),
                "terminal-maximize", Modifier.size(touchSize), tint = colors.Muted, iconSize = 20.dp) {
                focus.clearFocus(force = true)
                toggle()
            }
        }
        if (!foldedFlow && controls?.maximize != null) Box(Modifier.padding(horizontal = 5.dp).width(1.dp).height(18.dp)
            .background(colors.Border))
        if (controls != null) ActionIcon(if (controls.open) AppIcons.ExpandMore else AppIcons.ExpandLess,
            if (controls.open) reviewText("收起交易面板", "Collapse panel") else reviewText("展开交易面板", "Expand panel"),
            controls.tag, Modifier.size(touchSize), tint = colors.Muted, iconSize = 20.dp) {
            focus.clearFocus(force = true)
            controls.setOpen(!controls.open)
        }
    }
}

@Composable
private fun TerminalSearch(view: TerminalView, modifier: Modifier) {
    val colors = TradingColors
    val hint = reviewText("搜索合约", "Search contracts")
    val controls = LocalTerminalControls.current
    var focus by remember { mutableStateOf(false) }
    Row(modifier.heightIn(min = 30.dp).clip(RoundedCornerShape(6.dp)).background(colors.Shell)
        .border(1.dp, if (focus) colors.Accent else colors.Border, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(AppIcons.Search, null, Modifier.size(15.dp), tint = colors.Muted)
        Spacer(Modifier.width(5.dp))
        BasicTextField(view.search, { view.search = it.take(96); controls?.reveal() }, Modifier.weight(1f).testTag("terminal-search")
            .semantics { contentDescription = hint }.onFocusChanged { focus = it.isFocused },
            singleLine = true, cursorBrush = SolidColor(colors.Accent),
            textStyle = TextStyle(color = colors.Ink, fontSize = 12.sp),
            decorationBox = { inner -> Box(contentAlignment = Alignment.CenterStart) {
                if (view.search.isEmpty()) Text(hint, fontSize = 12.sp, color = colors.Muted, maxLines = 1)
                inner()
            } })
        if (view.search.isNotEmpty()) Icon(AppIcons.Close, reviewText("清空搜索", "Clear search"),
            Modifier.size(17.dp).clickable { view.search = "" }, tint = colors.Muted)
    }
}

@Composable
private fun TerminalFilterPicker(view: TerminalView, width: Float) {
    var open by remember { mutableStateOf(false) }
    val colors = TradingColors
    val active = view.filter != TerminalFilter.ALL
    val controls = LocalTerminalControls.current
    val tradeSide = view.section == TerminalSection.ORDERS || view.section == TerminalSection.EXECUTIONS
    val label = filterLabel(view.filter, tradeSide)
    Box {
        val touchSize = if (LocalTabletTerminal.current) 40.dp else 30.dp
        Row(Modifier.sizeIn(minHeight = touchSize, minWidth = if (LocalTabletTerminal.current) touchSize else 0.dp)
            .clip(RoundedCornerShape(6.dp))
            .border(1.dp, if (active || open) colors.Accent else colors.Border, RoundedCornerShape(6.dp))
            .testTag("terminal-filter").clickable { open = true }.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (width >= 520f || active) Text(label, fontSize = 12.sp, color = if (active || open) colors.Accent else colors.Ink)
            Icon(if (open) AppIcons.ExpandLess else AppIcons.ExpandMore, reviewText("筛选", "Filter"), Modifier.size(16.dp),
                tint = if (active || open) colors.Accent else colors.Muted)
        }
        val title = tabLabel(view.section) + reviewText("筛选", " filter")
        ChartToolMenu(open, { open = false }, title, null, Modifier.widthIn(min = 196.dp).testTag("terminal-filter-menu")) {
            TerminalFilter.entries.forEach { value ->
                if (value != TerminalFilter.ATTENTION || view.section == TerminalSection.POSITIONS) {
                    TerminalOption(filterLabel(value, tradeSide), "terminal-filter-${value.name}", view.filter == value) {
                        view.filter = value
                        open = false
                        controls?.reveal()
                    }
                }
            }
        }
    }
}

@Composable
private fun TerminalOption(label: String, tag: String, checked: Boolean? = null, enabled: Boolean = true, click: () -> Unit) {
    val colors = TradingColors
    ChartToolItem(
        text = { Text(label, color = when {
            !enabled -> colors.Muted.copy(alpha = .55f)
            checked == false -> colors.Muted
            checked == true -> colors.Accent
            else -> colors.Ink
        }) },
        modifier = Modifier.testTag(tag), checked = checked,
        trailingIcon = if (checked == true) ({
            Icon(AppIcons.Check, reviewText("已选中", "Selected"), Modifier.size(22.dp),
                tint = if (enabled) colors.Accent else colors.Muted.copy(alpha = .55f))
        }) else null,
        enabled = enabled, onClick = click,
    )
}

@Composable
private fun TerminalSettings(view: TerminalView, ticks: Boolean, controls: TerminalControls?) {
    var open by remember { mutableStateOf(false) }
    val toggle = LocalToggleFloatingUnit.current
    val label = reviewText("显示设置", "Display settings")
    Box {
        ActionIcon(AppIcons.Tune, label, "terminal-settings", Modifier.size(if (LocalTabletTerminal.current) 40.dp else 32.dp),
            iconSize = 18.dp, tint = if (open) TradingColors.Accent else TradingColors.Muted) { open = true }
        ChartToolMenu(open, { open = false }, label, AppIcons.Tune,
            Modifier.widthIn(min = 218.dp).testTag("terminal-settings-menu")) {
            listOf(false, true).forEach { dense ->
                TerminalOption(if (dense) reviewText("紧凑", "Compact") else reviewText("标准", "Standard"),
                    "terminal-density-$dense", view.compact == dense) {
                    open = false
                    view.compact = dense
                }
            }
            if (view.section == TerminalSection.POSITIONS) {
                ChartToolDivider()
                listOf(false, true).forEach { unit ->
                    TerminalOption(if (unit) reviewText("每手跳数 · Ticks", "Ticks per lot") else reviewText("金额 · USD", "Amount · USD"),
                        "terminal-unit-$unit", ticks == unit, enabled = toggle != null) {
                        open = false
                        if (ticks != unit) toggle?.invoke()
                    }
                }
            }
            if (!LocalTabletTerminal.current && view.section == TerminalSection.POSITIONS) {
                ChartToolDivider()
                for (column in PositionDetail.entries) {
                    TerminalOption(reviewText(column.cn, column.en), "terminal-column-${column.name}", view.shows(column)) {
                        view.toggleColumn(column)
                    }
                }
                TerminalOption(reviewText("恢复默认列", "Reset columns"), "terminal-columns-reset", enabled = view.hidden.isNotEmpty()) {
                    view.hidden = emptySet()
                    open = false
                }
            }
            controls?.reset?.let { reset ->
                ChartToolDivider()
                TerminalOption(reviewText("恢复默认高度", "Reset height"), "terminal-reset-height") {
                    open = false
                    reset()
                }
            }
        }
    }
}

@Composable
private fun TerminalEmpty(view: TerminalView, filtered: Boolean, ready: Boolean) {
    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(AppIcons.Inbox, null, Modifier.size(21.dp), tint = TradingColors.Muted)
        Text(when {
            filtered -> reviewText("没有匹配的记录", "No matches")
            !ready -> reviewText("等待账户同步", "Waiting for account sync")
            view.section == TerminalSection.CLOSED_TRADES -> reviewText("暂无已配对交易", "No paired trades")
            else -> reviewText("暂无", "No ") + tabLabel(view.section)
        }, color = TradingColors.Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
        if (filtered) TerminalButton(reviewText("清除筛选", "Clear filters"), "terminal-clear", true, onClick = { view.clear() })
    }
}

@Composable
private fun TerminalFooter(view: TerminalView, data: TerminalSummary, filtered: Boolean, width: Float,
    compact: Boolean, complete: Boolean) {
    val colors = TradingColors
    val positions = view.section == TerminalSection.POSITIONS
    fun size(n: Long) = formatFixed(n, 2).trimEnd('0').trimEnd('.')
    DividerLine()
    Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 31.dp else 39.dp)
        .testTag("terminal-summary").padding(horizontal = if (width > 600) 14.dp else 6.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val text = when {
                !complete -> reviewText("数据不完整", "Incomplete")
                filtered -> reviewText("筛选小计", "Subtotal")
                else -> reviewText("合计", "Total")
            }
            TerminalValue("$text  ${data.count}" + reviewText(" 笔", " rows"), color = colors.Muted, size = 12)
            if (data.quantity != null && data.unit != null) {
                TerminalValue("${size(data.quantity)} ${LocalLanguage.current.render(data.unit)}", size = 13, bold = true)
                if (positions && data.buys != null && width >= 730f) {
                    TerminalValue(reviewText("多 ", "Long ") + size(data.buys), color = colors.UpText, size = 12)
                    TerminalValue(reviewText("空 ", "Short ") + size(data.quantity - data.buys), color = colors.DownText, size = 12)
                }
            }
            if (positions && data.attention > 0) {
                Row(Modifier.testTag("terminal-attention").clickable {
                    view.filter = if (view.filter == TerminalFilter.ATTENTION) TerminalFilter.ALL else TerminalFilter.ATTENTION
                }, verticalAlignment = Alignment.CenterVertically) {
                    Icon(AppIcons.ErrorOutline, null, Modifier.size(15.dp), tint = colors.Caution)
                    TerminalValue(" ${data.attention}" + reviewText(" 笔需关注", " to review"), color = colors.Caution, size = 12)
                }
            }
        }
        if (positions || (view.section == TerminalSection.ORDERS && width > 685f) || view.section == TerminalSection.CLOSED_TRADES) {
            Box(Modifier.padding(horizontal = if (width > 600f) 16.dp else 6.dp).width(1.dp).height(16.dp).background(colors.Border))
        }
        if (positions || view.section == TerminalSection.CLOSED_TRADES) {
            val label = if (positions) reviewText("浮动盈亏", "Open P&L") else reviewText("已实现净盈亏", "Realized net")
            val pnl = data.amount.takeIf { complete || !positions }
            if (width > 475f) TerminalValue("$label  USD   ", color = colors.Muted, size = 12)
            TerminalValue(pnl?.let { money(it, true) } ?: "—", Modifier.testTag("terminal-total"),
                colors.pnl(pnl), if (compact) 14 else 16, bold = true)
        } else if (view.section == TerminalSection.ORDERS && width > 685f) {
            TerminalValue(reviewText("已关联的保护单随持仓或挂单显示", "Linked exits appear with their position or entry"), color = colors.Muted, size = 12)
        }
    }
}

@Composable
internal fun TerminalButton(label: String, tag: String, enabled: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    val colors = TradingColors
    val shape = RoundedCornerShape(5.dp)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val ink = when { !enabled -> colors.Muted.copy(alpha = .52f); danger -> colors.Loss; hovered -> colors.Accent; else -> colors.Ink }
    Box(Modifier.testTag(tag).clip(shape).background(ink.copy(alpha = if (hovered) .14f else if (danger) .08f else .03f))
        .border(1.dp, if (danger || hovered) ink.copy(alpha = .34f) else colors.Border, shape)
        .hoverable(hover, enabled).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = if (LocalTabletTerminal.current) 36.dp else 27.dp).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 12.sp, lineHeight = 16.sp, color = ink, maxLines = 1)
    }
}

@Composable
internal fun TerminalValue(text: String, modifier: Modifier = Modifier, color: Color = TradingColors.Ink,
    size: Int = 13, bold: Boolean = false) =
    TerminalCell(text, modifier, color, size, bold, TextAlign.Center)

@Composable
internal fun TerminalCell(text: String, modifier: Modifier, color: Color, size: Int, bold: Boolean, align: TextAlign) {
    Text(text, modifier, color = color, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        style = TextStyle(fontFeatureSettings = "tnum", lineHeight = (size + 4).sp),
        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = size.sp),
        textAlign = align, softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun TerminalNote(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
        color = TradingColors.Caution, fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center)
}
