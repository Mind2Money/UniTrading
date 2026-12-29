package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*

internal enum class LedgerPage(val key: String, val cn: String, val en: String) {
    CLOSES("closes", "平仓记录", "Closes"), FILLS("fills", "实际成交", "Fills"), ORDERS("orders", "委托订单", "Orders")
}

internal class LedgerFilters {
    var page by mutableStateOf(LedgerPage.CLOSES)
    var query by mutableStateOf("")
        private set
    var exactOrder by mutableStateOf<OrderKey?>(null)
        private set
    var exactFill by mutableStateOf<Execution?>(null)
        private set

    fun search(text: String) {
        query = text
        exactOrder = null
        exactFill = null
    }

    fun showFills(key: OrderKey) {
        clear(LedgerPage.FILLS, key.orderId)
        exactOrder = key
    }

    fun showCloses(fill: Execution) {
        clear(LedgerPage.CLOSES, fill.id)
        exactFill = fill
    }

    var status by mutableStateOf<Boolean?>(null)
    var side by mutableStateOf<Side?>(null)

    fun clear(target: LedgerPage = LedgerPage.CLOSES, text: String = "") {
        page = target
        search(text)
        status = null
        side = null
    }

    fun results(rows: List<ClosedTrade>, ledger: AnalyticsLedger): LedgerResults {
        val needle = query.trim()
        val fill = exactFill
        val order = exactOrder
        return LedgerResults(
            rows.filter { row ->
                val match = if (fill != null) row.evidence?.let { it.first == fill || it.second == fill } == true else row.matches(needle)
                match && (status == null || (row.netPnlMicros != null) == status) &&
                (side == null || row.directionKnown && row.side == side) },
            ledger.fills.filter {
                if (order != null) it.fill.symbol == order.symbol && it.fill.orderId == order.orderId
                else needle.isEmpty() || it.matches(needle)
            },
            ledger.orders.filter { needle.isEmpty() || it.matches(needle) },
        )
    }
}

internal class LedgerResults(val closes: List<ClosedTrade>, val fills: List<LedgerFill>, val orders: List<LedgerOrder>)

@Composable
internal fun LedgerTools(filters: LedgerFilters) {
    val c = TradingColors
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup()
            .background(c.Surface, RoundedCornerShape(8.dp)).padding(3.dp)) {
            for (page in LedgerPage.entries) {
                val selected = filters.page == page
                val shape = RoundedCornerShape(6.dp)
                Text(reviewText(page.cn, page.en), Modifier.testTag("ledger-${page.key}").clip(shape)
                    .background(if (selected) c.Accent.copy(alpha = .14f) else c.Surface)
                    .selectable(selected, role = Role.Tab) { filters.page = page }.padding(horizontal = 14.dp, vertical = 9.dp),
                    color = if (selected) c.Accent else c.Muted, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
            }
        }
        Box(Modifier.background(c.Surface, RoundedCornerShape(8.dp)).padding(2.dp)) {
            PanelSearch(filters.query, reviewText("合约、订单号、成交号或平仓记录号", "Symbol, order, fill or close ID"),
                "ledger-search") { filters.search(it.take(160)) }
        }
        if (filters.page == LedgerPage.CLOSES) {
            val status = mapOf(null to reviewText("全部状态", "All states"), true to reviewText("净额已知", "Net known"),
                false to reviewText("待确认", "Pending"))
            val sides = mapOf(null to reviewText("全部方向", "All sides"), Side.BUY to reviewText("多单", "Long"),
                Side.SELL to reviewText("空单", "Short"))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                AnalysisPicker(status.getValue(filters.status), "status") { done ->
                    status.forEach { (key, value) ->
                        WorkspaceMenuItem(text = { Text(value) }, checked = filters.status == key, onClick = { filters.status = key; done() })
                    }
                }
                AnalysisPicker(sides.getValue(filters.side), "side") { done ->
                    sides.forEach { (key, value) ->
                        WorkspaceMenuItem(text = { Text(value) }, checked = filters.side == key, onClick = { filters.side = key; done() })
                    }
                }
                if (filters.status != null || filters.side != null || filters.query.isNotEmpty()) {
                    LedgerLink(reviewText("清除筛选", "Reset")) { filters.clear() }
                }
            }
        }
    }
}

internal fun LazyListScope.ledgerRows(result: LedgerResults, data: AnalysisSnapshot, filters: LedgerFilters) {
    val page = filters.page
    val count = when (page) {
        LedgerPage.CLOSES -> result.closes.size
        LedgerPage.FILLS -> result.fills.size
        LedgerPage.ORDERS -> result.orders.size
    }
    item {
        Column {
            AnalysisSectionTitle(reviewText(page.cn, page.en), count, data)
            when (page) {
                LedgerPage.CLOSES -> if (filters.query.isNotBlank() && result.closes.isEmpty() && result.fills.isNotEmpty()) {
                    LedgerLink(reviewText("查看相关成交 ${result.fills.size} 笔", "View ${result.fills.size} relevant fills")) {
                        filters.page = LedgerPage.FILLS
                    }
                } else if (filters.query.isNotBlank() && result.closes.isEmpty() && result.orders.isNotEmpty()) {
                    LedgerLink(reviewText("查看相关委托 ${result.orders.size} 笔", "View ${result.orders.size} relevant orders")) {
                        filters.page = LedgerPage.ORDERS
                    }
                }
                LedgerPage.FILLS -> AnalysisHint(reviewText("按成交号查看原始数量，含所选平仓关联的跨月成交。", "Original sizes include prior-month fills linked to selected closes."))
                LedgerPage.ORDERS -> AnalysisHint(reviewText("仅显示已加载的挂单和成交关联委托。已成交量以所列成交为准。",
                    "Loaded working orders and orders referenced by fills. Sizes reflect the fills shown."))
            }
            if (count == 0) AnalysisHint(reviewText("当前范围没有匹配记录。可切换到全部已加载或清除筛选。",
                "No matches in this range. Try all loaded dates or clear the filters."))
        }
    }
    when (page) {
        LedgerPage.CLOSES -> items(result.closes) { AnalysisTrade(it, data) }
        LedgerPage.FILLS -> items(result.fills) { LedgerFillCard(it, data, filters) {} }
        LedgerPage.ORDERS -> items(result.orders) { OrderCard(it, data, filters) }
    }
}

@Composable
private fun LedgerLink(label: String, click: () -> Unit) {
    AnalysisLabel(label, Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClick = click)
        .padding(horizontal = 6.dp, vertical = 9.dp), TradingColors.Accent)
}

private fun units(size: Long): String = formatFixed(size, 2).trimEnd('0').trimEnd('.')

@Composable
private fun SourceLine(data: AnalysisSnapshot) {
    val scope = data.ledger.account ?: return
    AnalysisLabel(reviewText("交易商  ${scope.broker.name}    登录  ${scope.login}",
        "Broker  ${scope.broker.name}    Login  ${scope.login}"))
    AnalysisLabel(reviewText("登录标识  ${scope.broker.id}    子账户  ${data.name} · ${scope.accountId}",
        "Login ID  ${scope.broker.id}    Account  ${data.name} · ${scope.accountId}"))
}

@Composable
private fun ExecutionLine(fill: Execution, data: AnalysisSnapshot, label: String? = null) {
    val c = TradingColors
    val action = when {
        !fill.sideKnown -> reviewText("方向不明", "Unknown side")
        fill.side == Side.BUY -> reviewText("买入", "Buy")
        else -> reviewText("卖出", "Sell")
    }
    val price = data.prices[fill.symbol]?.formatPrice(fill.price) ?: "—"
    val size = units(fill.lotsHundredths)
    Column(Modifier.fillMaxWidth().background(c.Shell, RoundedCornerShape(6.dp)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        AnalysisLabel(listOfNotNull(label, fill.symbol, action, reviewText("成交 $size 手", "Filled $size"), "@ $price").joinToString("  "), color = c.Ink)
        AnalysisLabel(timestamp(fill.timeMs, data.zone) + " · " + data.zone.id)
        AnalysisLabel(reviewText("订单号  ", "Order ID  ") + fill.orderId.ifBlank { "—" }, color = c.Ink)
        AnalysisLabel(reviewText("成交号  ", "Fill ID  ") + fill.id.ifBlank { "—" }, color = c.Ink)
    }
}

@Composable
internal fun TradeWarning(row: ClosedTrade) {
    val c = TradingColors
    if (!row.directionKnown) AnalysisLabel(reviewText("方向待核对 · 无法确定开平先后，保留买卖两侧。",
        "Direction unclear. Entry and exit order is unknown."), color = c.Caution)
    if (row.netPnlMicros == null) {
        val label = if (row.feesMicros == null) reviewText("手续费缺失", "Fees missing") else reviewText("净额缺失", "Net result missing")
        AnalysisLabel(label + reviewText(" · 未计入净盈亏、胜率和回撤。", " · Excluded from net P&L, win rate and drawdown."), color = c.Caution)
    }
}

@Composable
internal fun TradeEvidenceDetails(row: ClosedTrade, data: AnalysisSnapshot) {
    SourceLine(data)
    val pair = row.evidence
    val how = when (pair?.source) {
        TradeMatch.TDV_PAIR -> reviewText("TDV 券商成交配对", "TDV broker fill pair")
        TradeMatch.RITHMIC_BRACKET -> reviewText("Rithmic 保护单关联 · 已核对净持仓", "Rithmic bracket link · Net position checked")
        TradeMatch.RITHMIC_FIFO -> reviewText("Rithmic 重放 · 先进先出，已核对净持仓", "Rithmic replay · FIFO, net position checked")
        TradeMatch.STATEMENT -> reviewText("对账单导入 · 用户提供", "Imported statement · user supplied")
        null -> reviewText("未记录两端编号", "No recorded leg IDs")
    }
    AnalysisLabel(reviewText("配对依据  ", "Evidence  ") + how)
    val assigned = data.dates.close(row)
    AnalysisLabel("${assigned.date}  ·  " + dateBasisName(assigned.basis), color = TradingColors.Accent)
    val allocated = units(row.lotsHundredths)
    AnalysisLabel(reviewText("本次配对  $allocated 手", "Matched size  $allocated"), color = TradingColors.Ink)
    val entry = reviewText("开仓", "Entry")
    val exit = reviewText("平仓", "Exit")
    if (pair != null) {
        ExecutionLine(pair.first, data, entry.takeIf { row.directionKnown })
        ExecutionLine(pair.second, data, exit.takeIf { row.directionKnown })
    } else {
        val spec = data.prices[row.symbol]
        AnalysisLabel(row.symbol + " · " + data.zone.id)
        AnalysisLabel((if (row.directionKnown) entry else reviewText("一侧", "Leg 1")) + "  " +
            timestamp(row.openedAtMs, data.zone) + "  @ " + (spec?.formatPrice(row.entryPrice) ?: "—"))
        AnalysisLabel((if (row.directionKnown) exit else reviewText("另一侧", "Leg 2")) + "  " +
            timestamp(row.closedAtMs, data.zone) + "  @ " + (spec?.formatPrice(row.exitPrice) ?: "—"))
        AnalysisLabel(reviewText("订单号  —    成交号  —", "Order ID  —    Fill ID  —"))
    }
    HorizontalDivider(color = TradingColors.Border)
}

@Composable
internal fun LedgerFillCard(row: LedgerFill, data: AnalysisSnapshot, filters: LedgerFilters, navigate: () -> Unit) {
    val fill = row.fill
    val c = TradingColors
    AnalysisPanel(Modifier.testTag("ledger-fill-${fill.id}")) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                ExecutionLine(fill, data)
                SourceLine(data)
                val linked = row.allocated
                if (linked != null) {
                    val qty = units(linked)
                    val rest = units(fill.lotsHundredths - linked)
                    AnalysisLabel(reviewText("已配对 $qty 手 · 未配对 $rest 手", "Paired $qty · Unpaired $rest"))
                }
                val reason = when (row.issue) {
                    FillIssue.NO_PAIR -> reviewText("未找到完整开平关联。可能尚未平仓或缺少开仓等另一侧成交，未配对数量不计作平仓。",
                        "No complete pair. The position may be open or the other leg missing. Unpaired size is excluded.")
                    FillIssue.NET_MISMATCH -> reviewText("持仓不一致 · 当前重放的净成交量与券商持仓不符，未据此新增平仓。",
                        "Replay net size differs from broker holdings. No new close inferred.")
                    FillIssue.UNKNOWN_SIDE -> reviewText("方向不明 · 券商未标明买卖方向。", "The broker did not identify the side.")
                    FillIssue.INCOMPLETE -> reviewText("持仓资料不完整 · 无法确认剩余数量。", "Incomplete holdings. Remaining size is unverified.")
                    FillIssue.CONFLICT -> reviewText("成交资料冲突 · 无法核实配对量。", "Conflicting fill evidence. Allocation cannot be verified.")
                    null -> null
                }
                if (reason != null) AnalysisLabel(reason, color = c.Caution)
            }
        }
        if (row.closes.isNotEmpty() && row.issue != FillIssue.CONFLICT) {
            LedgerLink(reviewText("查看关联平仓 · ${row.closes.size} 笔", "Linked closes · ${row.closes.size}")) {
                filters.showCloses(fill)
                navigate()
            }
        }
    }
}

@Composable
private fun OrderCard(order: LedgerOrder, data: AnalysisSnapshot, filters: LedgerFilters) {
    val c = TradingColors
    val key = order.key
    val active = order.pending
    val completed = order.fills
    val size = runCatching { completed.fold(0L) { n, r -> checkedAdd(n, r.fill.lotsHundredths) } }.getOrNull()
    AnalysisPanel(Modifier.testTag("ledger-order-${key.orderId}")) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AnalysisLabel(key.symbol + "   " + reviewText("订单号  ", "Order ID  ") + key.orderId, color = c.Ink)
                SourceLine(data)
                if (active != null) {
                    val amount = units(active.request.lotsHundredths)
                    val side = if (active.request.side == Side.BUY) reviewText("买入", "Buy") else reviewText("卖出", "Sell")
                    AnalysisLabel(reviewText("当前挂单 · $side $amount 手", "Working · $side $amount") +
                        "  ·  " + timestamp(active.createdAtMs, data.zone))
                }
                if (completed.isNotEmpty()) {
                    val total = size?.let(::units) ?: "—"
                    AnalysisLabel(reviewText("已加载成交 ${completed.size} 笔 · $total 手", "${completed.size} fills loaded · $total"),
                        color = c.Ink)
                    for (r in completed.take(3)) AnalysisLabel(reviewText("成交号  ", "Fill ID  ") + r.fill.id + "  ·  " + units(r.fill.lotsHundredths))
                }
            }
        }
        if (completed.isNotEmpty()) LedgerLink(reviewText("查看关联成交", "View linked fills")) {
            filters.showFills(key)
        }
    }
}
