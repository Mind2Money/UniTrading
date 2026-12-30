package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.AnalyticsLedger
import com.unitrading.app.AnalysisDates
import com.unitrading.app.DateCoverage
import com.unitrading.app.TradeStatistics
import com.unitrading.broker.Instrument
import com.unitrading.broker.ClosedTrade
import kotlinx.datetime.*

/** View-only data. The account page owns all filters and the existing statistics pipeline. */
internal class AnalysisSnapshot(
    val name: String, val currency: String, val since: LocalDate?,
    val symbols: List<String>, val symbol: String?, val zone: TimeZone, val month: LocalDate,
    val monthOnly: Boolean, val today: LocalDate, val cumulative: Boolean, val day: LocalDate?,
    val stats: TradeStatistics, val rows: List<ClosedTrade>, val pending: List<ClosedTrade>,
    val daily: Map<LocalDate, List<ClosedTrade>>, val nets: List<Pair<LocalDate, Long?>>,
    val ledger: AnalyticsLedger, val prices: Map<String, Instrument>,
    val dates: AnalysisDates, val coverage: Map<LocalDate, DateCoverage>,
    val history: AnalysisHistory?, val conflicts: Int,
)

private enum class AnalysisTab(val id: String, val cn: String, val en: String) {
    OVERVIEW("overview", "分析总览", "Overview"),
    CALENDAR("calendar", "交易日历", "Calendar"),
    TRADES("trades", "交易明细", "Trades"),
    PERFORMANCE("performance", "绩效分布", "Performance"),
    REVIEW("review", "数据核对", "Review"),
}

@Composable
internal fun AnalysisWorkspace(
    data: AnalysisSnapshot, modifier: Modifier,
    chooseSymbol: (String?) -> Unit,
    chooseMonth: (LocalDate) -> Unit, chooseRange: (Boolean) -> Unit,
    chooseDay: (LocalDate?) -> Unit, choosePlot: (Boolean) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(AnalysisTab.OVERVIEW) }
    val filters = remember { LedgerFilters() }
    val colors = TradingColors
    val controls = AnalysisControls(filters, chooseSymbol, chooseMonth, chooseRange, chooseDay,
        choosePlot, { tab = it }, { expanded = !expanded })
    Box(modifier.background(colors.Shell).testTag("analytics-dashboard")) {
        if (expanded) {
            Dialog(onDismissRequest = { expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Surface(Modifier.safeDrawingPadding().padding(if (LocalTabletWorkspace.current) 6.dp else 14.dp)
                    .widthIn(max = 1520.dp).heightIn(max = 1080.dp).fillMaxSize().testTag("analytics-expanded"),
                    color = colors.Shell, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, colors.Border)) {
                    AnalysisBody(data, tab, controls, true)
                }
            }
        } else AnalysisBody(data, tab, controls, false)
    }
}

private class AnalysisControls(
    val filters: LedgerFilters,
    val symbol: (String?) -> Unit, val month: (LocalDate) -> Unit,
    val range: (Boolean) -> Unit, val day: (LocalDate?) -> Unit, val plot: (Boolean) -> Unit,
    val tab: (AnalysisTab) -> Unit, val toggle: () -> Unit,
)

@Composable
private fun AnalysisBody(data: AnalysisSnapshot, tab: AnalysisTab, controls: AnalysisControls, expanded: Boolean) {
    val c = TradingColors
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val rows = remember(data.rows) { data.rows.sortedByDescending { it.closedAtMs } }
    val pending = remember(data.pending) { data.pending.sortedByDescending { it.closedAtMs } }
    val uncertain = remember(rows) { rows.filter { !it.directionKnown && it.netPnlMicros != null } }
    val reviewCount = pending.size + uncertain.size + data.ledger.issues.size
    val coverage = if (data.monthOnly) analysisCoverageCaption(data)
        else reviewText("已载入 ${rows.size} 笔平仓", "${rows.size} closed trades loaded")
    val status = "${data.name} · $coverage · ${data.currency}"
    val openCalendar: (LocalDate) -> Unit = { controls.day(it); controls.tab(AnalysisTab.CALENDAR) }
    val seeTrades: () -> Unit = { controls.filters.clear(); controls.tab(AnalysisTab.TRADES) }
    val seeReview: () -> Unit = { controls.tab(AnalysisTab.REVIEW) }
    BoxWithConstraints(Modifier.fillMaxSize().background(c.Shell)) {
        val sideBySide = maxWidth >= 850.dp * scale
        val margin = if (sideBySide) 16.dp else 10.dp
        val gap = if (sideBySide) 14.dp else 10.dp
        val contentWidth = maxWidth - margin * 2
        Column(Modifier.fillMaxSize().padding(horizontal = margin)) {
            if (expanded) {
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(AppIcons.Analytics, null, tint = c.Accent, modifier = Modifier.size(21.dp))
                    Text(reviewText("交易分析", "Trade analytics"), fontSize = 18.sp, color = c.Ink, fontWeight = FontWeight.Bold)
                    Text(data.name, Modifier.weight(1f), fontSize = 13.sp, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    AnalysisIcon(true, controls.toggle)
                }
            }
            val compactTabs = contentWidth < 402.dp * scale
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val tabs: @Composable () -> Unit = {
                    AnalysisTabs(tab, controls.tab, reviewCount, sideBySide, compactTabs)
                }
                if (sideBySide) {
                    tabs()
                    Spacer(Modifier.weight(1f))
                    AnalysisFilters(data, controls)
                } else {
                    Box(Modifier.weight(1f)) { tabs() }
                }
                if (!expanded) AnalysisIcon(false, controls.toggle)
            }
            if (!sideBySide) AnalysisFilters(data, controls)
            AnalysisScope(data, status, reviewCount, compactTabs, seeReview)
            key(tab) {
                val list = rememberLazyListState()
                if (tab == AnalysisTab.CALENDAR) {
                    LaunchedEffect(data.day, data.month) {
                        list.scrollToItem(if (data.day == null) 0 else 1)
                    }
                }
                val filters = controls.filters
                val matches = if (tab == AnalysisTab.TRADES) {
                    LedgerTools(filters)
                    LaunchedEffect(filters.page, filters.query, filters.status, filters.side, data.month, data.symbol, data.monthOnly) {
                        list.scrollToItem(0)
                    }
                    remember(rows, data.ledger, filters.query, filters.status, filters.side, filters.exactFill, filters.exactOrder) {
                        filters.results(rows, data.ledger)
                    }
                } else null
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("account-analytics"), state = list,
                    verticalArrangement = Arrangement.spacedBy(gap), contentPadding = PaddingValues(bottom = 16.dp)) {
                    when (tab) {
                        AnalysisTab.OVERVIEW -> {
                            item { AnalysisMetrics(data, sideBySide, seeReview) }
                            if (sideBySide) {
                                item {
                                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                                        AnalyticsTrend(data.nets, data.cumulative, controls.plot, data.currency,
                                            Modifier.weight(1.25f).fillMaxHeight())
                                        AnalysisCalendar(data, controls.month, openCalendar, false, Modifier.weight(1f))
                                    }
                                }
                                item {
                                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                                        AnalysisPreview(data, rows, seeTrades, Modifier.weight(1.25f))
                                        AnalysisReview(data, pending, seeReview, Modifier.weight(1f))
                                    }
                                }
                            } else {
                                item { AnalyticsTrend(data.nets, data.cumulative, controls.plot, data.currency, Modifier.height(235.dp * scale)) }
                                item { AnalysisCalendar(data, controls.month, openCalendar, false, Modifier.fillMaxWidth()) }
                                item { AnalysisPreview(data, rows, seeTrades, Modifier.fillMaxWidth()) }
                                item { AnalysisReview(data, pending, seeReview, Modifier.fillMaxWidth()) }
                            }
                        }
                        AnalysisTab.CALENDAR -> {
                            item { AnalysisCalendar(data, controls.month, controls.day, true, Modifier.fillMaxWidth()) }
                            val day = data.day
                            if (day != null) {
                                val selected = data.daily[day].orEmpty()
                                item { DaySummary(day, selected, data) }
                                items(selected.sortedByDescending { it.closedAtMs }) { AnalysisTrade(it, data) }
                            } else item { AnalysisHint(reviewText("选择日期查看当日平仓明细。", "Select a day for closing details.")) }
                            if (data.history != null) item { HistoryActions(data, controls.day) }
                        }
                        AnalysisTab.TRADES -> if (matches != null) ledgerRows(matches, data, filters)
                        AnalysisTab.PERFORMANCE -> {
                            item { AnalysisMetrics(data, sideBySide, seeReview) }
                            item {
                                PerformanceDashboard(data, sideBySide, contentWidth, seeReview) { day ->
                                    controls.month(LocalDate(day.year, day.month, 1))
                                    openCalendar(day)
                                }
                            }
                        }
                        AnalysisTab.REVIEW -> {
                            if (data.history != null) item { HistoryActions(data, controls.day) }
                            item { AnalysisSectionTitle(reviewText("净盈亏待确认", "Net P&L pending"), pending.size, data) }
                            if (pending.isEmpty()) item { AnalysisHint(reviewText("已加载记录中没有待确认净额。", "No pending net results in loaded records.")) }
                            items(pending) { AnalysisTrade(it, data, review = true) }
                            if (uncertain.isNotEmpty()) {
                                item { AnalysisSectionTitle(reviewText("方向待核对", "Direction unclear"), uncertain.size, data) }
                                items(uncertain) { AnalysisTrade(it, data, review = true) }
                            }
                            if (data.ledger.issues.isNotEmpty()) {
                                item { AnalysisSectionTitle(reviewText("成交待核对", "Executions to review"), data.ledger.issues.size, data) }
                                items(data.ledger.issues) { LedgerFillCard(it, data, controls.filters) { controls.tab(AnalysisTab.TRADES) } }
                            }
                            item { AnalysisRules(data, status) }
                        }
                    }
                }
            }
        }
    }
}

/** For an all-loaded filter the bounds come from the filtered trading dates,
 * not the month currently shown on the calendar. Missing days are never counted as verified. */
internal fun analysisPeriod(month: LocalDate, monthOnly: Boolean, days: List<Pair<LocalDate, Long?>>): String? {
    val first = if (monthOnly) month else days.firstOrNull()?.first ?: return null
    val last = if (monthOnly) month.plus(1, DateTimeUnit.MONTH).minus(1, DateTimeUnit.DAY) else days.last().first
    return if (first == last) first.toString() else "$first – $last"
}

@Composable
private fun AnalysisScope(data: AnalysisSnapshot, status: String, reviewCount: Int, compact: Boolean, review: () -> Unit) {
    val c = TradingColors
    val period = analysisPeriod(data.month, data.monthOnly, data.nets)
        ?: reviewText("暂无平仓记录", "No closed trades")
    Text(status, Modifier.fillMaxWidth().testTag("analytics-coverage").clickable(onClick = review)
        .padding(vertical = 3.dp), color = c.Muted, fontSize = 12.sp, lineHeight = 16.sp,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
    @Composable fun dates() {
        Text(period, Modifier.testTag("analytics-dates"), color = c.Ink, fontSize = 13.sp,
            lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    }
    if (compact) dates()
    Row(Modifier.fillMaxWidth().padding(bottom = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (!compact) dates()
        Text(reviewText("CME 交易日", "CME trade date"), Modifier.weight(1f).testTag("analytics-cme"),
            color = c.Muted, fontSize = 12.sp, lineHeight = 16.sp)
        val tint = if (reviewCount > 0) c.Caution else c.Muted
        Row(Modifier.clip(RoundedCornerShape(6.dp)).background(tint.copy(alpha = .09f))
            .testTag("analytics-review-entry").clickable(role = Role.Button, onClick = review)
            .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(reviewText("$reviewCount 项待核对", "$reviewCount to review"), color = tint,
                fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
            Icon(AppIcons.ChevronRight, null, Modifier.size(15.dp), tint = tint)
        }
    }
}

@Composable
private fun AnalysisIcon(expanded: Boolean, onClick: () -> Unit) {
    val title = if (expanded) reviewText("返回侧栏", "Back to sidebar") else reviewText("展开分析", "Expand analytics")
    Row(Modifier.clip(RoundedCornerShape(6.dp)).testTag(if (expanded) "analytics-collapse" else "analytics-expand")
        .clickable(onClickLabel = title, role = Role.Button, onClick = onClick)
        .defaultMinSize(minWidth = 36.dp, minHeight = if (LocalTabletWorkspace.current) 42.dp else 36.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(if (expanded) AppIcons.FullscreenExit else AppIcons.Fullscreen, title, Modifier.size(21.dp), tint = TradingColors.Accent)
        if (expanded) Text(title, fontSize = 12.sp, color = TradingColors.Accent)
    }
}

@Composable
private fun AnalysisTabs(selected: AnalysisTab, select: (AnalysisTab) -> Unit, count: Int, wide: Boolean, compact: Boolean) {
    val c = TradingColors
    Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(if (wide) 22.dp else 12.dp)) {
        AnalysisTab.entries.forEach { tab ->
            val active = selected == tab
            Box(Modifier.testTag("analytics-tab-${tab.id}").menuFeedback(enabled = !active).selectable(active, role = Role.Tab) { select(tab) }
                .heightIn(min = 44.dp), contentAlignment = Alignment.Center) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val short = if (tab == AnalysisTab.PERFORMANCE) "绩效" else tab.cn.takeLast(2)
                    Text(reviewText(if (compact) short else tab.cn, tab.en), color = if (active) c.Accent else c.Muted,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        fontSize = if (wide) 14.sp else 13.sp, maxLines = 1)
                    if (tab == AnalysisTab.REVIEW && count > 0) {
                        Text(count.toString(), Modifier.background(c.Caution.copy(alpha = .14f), RoundedCornerShape(5.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp), fontSize = 11.sp, lineHeight = 15.sp, color = c.Caution)
                    }
                }
                if (active) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                    .width(30.dp).height(2.dp).background(c.Accent, RoundedCornerShape(2.dp)))
            }
        }
    }
}

@Composable
private fun AnalysisFilters(data: AnalysisSnapshot, change: AnalysisControls) {
    val all = reviewText("全部合约", "All symbols")
    val month = data.month.toString().take(7)
    val allDates = reviewText("全部已加载", "All loaded")
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        AnalysisPicker(data.symbol ?: all, "symbol") { dismiss ->
            WorkspaceMenuItem(checked = data.symbol == null, text = { Text(all) }, onClick = { change.symbol(null); dismiss() }, modifier = Modifier.testTag("analytics-all-symbols"))
            data.symbols.forEach { symbol ->
                WorkspaceMenuItem(checked = symbol == data.symbol, text = { Text(symbol) }, onClick = { change.symbol(symbol); dismiss() },
                    modifier = Modifier.testTag("analytics-symbol-$symbol"))
            }
        }
        AnalysisPicker(if (data.monthOnly) month else allDates, "range") { dismiss ->
            WorkspaceMenuItem(text = { Text(reviewText("日历月份", "Shown month") + " · $month") }, checked = data.monthOnly, modifier = Modifier.testTag("analytics-range-month"),
                onClick = { change.range(true); dismiss() })
            WorkspaceMenuItem(text = { Text(allDates) }, checked = !data.monthOnly, modifier = Modifier.testTag("analytics-range-all"),
                onClick = { change.range(false); dismiss() })
            WorkspaceMenuItem(text = { Text(reviewText("本月", "This month")) }, onClick = {
                change.month(LocalDate(data.today.year, data.today.month, 1)); change.range(true); dismiss()
            })
        }
    }
}

@Composable
internal fun AnalysisPicker(label: String, id: String, menu: @Composable (() -> Unit) -> Unit) {
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(7.dp)
    Box {
        Row(Modifier.clip(shape).background(c.Surface).border(1.dp, c.Border, shape).testTag("analytics-filter-$id")
            .clickable(role = Role.Button) { open = true }.heightIn(min = if (LocalTabletWorkspace.current) 38.dp else 32.dp)
            .padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, color = c.Ink, fontSize = 12.sp, maxLines = 1)
            Icon(AppIcons.ExpandMore, null, Modifier.size(15.dp), tint = c.Muted)
        }
        WorkspaceDropdown(open, { open = false }, containerColor = c.Surface) { menu { open = false } }
    }
}
