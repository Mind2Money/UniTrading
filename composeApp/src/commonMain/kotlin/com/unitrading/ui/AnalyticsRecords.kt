package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.tradeStatistics
import com.unitrading.broker.*
import kotlinx.datetime.*
import kotlin.time.Instant

@Composable
internal fun AnalysisHint(text: String) {
    AnalysisLabel(text, Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp))
}

@Composable
internal fun AnalysisEmpty() {
    val c = TradingColors
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp).testTag("analytics-empty"),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(AppIcons.ReceiptLong, null, Modifier.size(23.dp), tint = c.Muted)
        AnalysisLabel(reviewText("暂无已加载平仓记录", "No closed trades loaded"))
    }
}

@Composable
internal fun AnalysisSectionTitle(label: String, count: Int, data: AnalysisSnapshot) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AnalysisTitle("$label · $count", Modifier.weight(1f))
        AnalysisLabel("${data.zone.id} · ${data.currency}")
    }
}

@Composable
private fun PreviewHeader(title: String, count: Int, action: String, click: () -> Unit) {
    val c = TradingColors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AnalysisTitle(title)
        AnalysisLabel("  $count", Modifier.weight(1f))
        Row(Modifier.clip(RoundedCornerShape(5.dp)).clickable(role = Role.Button, onClick = click)
            .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            AnalysisLabel(action, color = c.Accent)
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.Accent)
        }
    }
}

@Composable
internal fun AnalysisPreview(data: AnalysisSnapshot, rows: List<ClosedTrade>, all: () -> Unit, modifier: Modifier) {
    AnalysisPanel(modifier.testTag("analytics-recent")) {
        PreviewHeader(reviewText("近期平仓", "Recent closes"), rows.size, reviewText("全部明细", "All trades"), all)
        if (rows.isEmpty()) AnalysisEmpty()
        else rows.take(5).forEach { row ->
            HorizontalDivider(color = TradingColors.Border.copy(alpha = .65f))
            TradeLine(row, data)
        }
    }
}

@Composable
internal fun AnalysisReview(data: AnalysisSnapshot, pending: List<ClosedTrade>, full: () -> Unit, modifier: Modifier) {
    AnalysisPanel(modifier.testTag("analytics-pending")) {
        PreviewHeader(reviewText("数据核对", "Data review"), pending.size, reviewText("查看详情", "Details"), full)
        val known = data.stats.known
        if (data.ledger.issues.isNotEmpty()) AnalysisLabel(reviewText("另有 ${data.ledger.issues.size} 笔成交待核对",
            "${data.ledger.issues.size} executions to check"), Modifier.padding(top = 5.dp), TradingColors.Caution)
        val message = if (pending.isEmpty())
            reviewText("已加载记录中没有待确认净额。", "No pending net results in loaded records.")
        else reviewText("${pending.size} 笔净盈亏待确认，未计入统计。", "${pending.size} pending results excluded from statistics.")
        AnalysisLabel(message, Modifier.padding(vertical = 6.dp), if (pending.isEmpty()) TradingColors.Muted else TradingColors.Caution)
        pending.take(3).forEach { row ->
            HorizontalDivider(color = TradingColors.Border.copy(alpha = .65f))
            TradeLine(row, data)
        }
        AnalysisLabel(reviewText("已知净额 $known 笔 · 可在数据核对中补查历史。",
            "$known known results · Check history on the Review tab."), Modifier.padding(top = 8.dp))
    }
}

@Composable
internal fun DaySummary(day: LocalDate, rows: List<ClosedTrade>, data: AnalysisSnapshot) {
    val currency = data.currency
    val stats = remember(rows) { tradeStatistics(rows) }
    AnalysisPanel(Modifier.testTag("analytics-day-detail")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AnalysisTitle(day.toString(), Modifier.weight(1f))
            AnalysisNumber((stats.netMicros?.let { money(it, true) } ?: "—") + " $currency",
                Modifier.horizontalScroll(rememberScrollState()), TradingColors.pnl(stats.netMicros))
        }
        AnalysisLabel(coverageExplanation(data.coverage[day]), Modifier.padding(top = 5.dp))
        if (rows.isNotEmpty()) {
            val rate = if (stats.unknown > 0) reviewText("待确认", "Pending") else analyticsRatio(stats.winRate, true)
            AnalysisLabel(reviewText("共 ${stats.total} 笔 · 已知 ${stats.known} 笔 · 胜率 $rate",
                "${stats.total} closes · ${stats.known} known · Win rate $rate"), Modifier.padding(top = 5.dp))
        }
    }
}

@Composable
internal fun AnalysisTrade(row: ClosedTrade, data: AnalysisSnapshot, review: Boolean = false) {
    AnalysisPanel {
        TradeLine(row, data, review)
    }
}

@Composable
private fun TradeLine(row: ClosedTrade, data: AnalysisSnapshot, review: Boolean = false) {
    val zone = data.zone
    val c = TradingColors
    var detail by remember(row.id) { mutableStateOf(false) }
    val side = when {
        !row.directionKnown -> "—"
        row.side == Side.BUY -> reviewText("多", "Long")
        else -> reviewText("空", "Short")
    }
    val tint = when {
        !row.directionKnown -> c.Muted
        row.side == Side.BUY -> c.UpText
        else -> c.DownText
    }
    val at = remember(row.closedAtMs, zone) { timestamp(row.closedAtMs, zone) }
    val lots = formatFixed(row.lotsHundredths, 2).trimEnd('0').trimEnd('.')
    val net = row.netPnlMicros
    Row(Modifier.fillMaxWidth().testTag("analytics-trade-${row.id}").clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button,
        onClickLabel = reviewText("平仓明细", "Closing details")) { detail = !detail }
        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1.45f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(row.symbol, Modifier.weight(1f, fill = false), color = c.Ink, fontSize = 13.sp, lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("$side · $lots", Modifier.background(tint.copy(alpha = .1f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp), color = tint, fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1)
            }
            Text(at, fontSize = 11.sp, lineHeight = 16.sp, color = c.Muted)
        }
        AnalysisNumber(net?.let { money(it, true) } ?: reviewText("净盈亏 —", "Net P&L —"),
            Modifier.weight(1f), if (net == null) c.Caution else c.pnl(net), 15, align = androidx.compose.ui.text.style.TextAlign.End)
        Icon(if (detail) AppIcons.ExpandLess else AppIcons.ChevronRight, null, Modifier.size(17.dp), tint = c.Muted)
    }
    if (detail || review) TradeWarning(row)
    if (!detail) {
        AnalysisLabel(reviewText("平仓记录号  ", "Close ID  ") + row.id, color = c.Muted)
    } else {
        SelectionContainer {
            Column(Modifier.fillMaxWidth().background(c.Shell, RoundedCornerShape(6.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                AnalysisLabel(reviewText("平仓记录号", "Close ID") + "  " + row.id, color = c.Ink)
                TradeEvidenceDetails(row, data)
                AnalysisLabel(reviewText("毛盈亏", "Gross") + "  " + (row.grossPnlMicros?.let { money(it, true) } ?: "—") +
                    reviewText("     手续费", "     Fees") + "  " + (row.feesMicros?.let { money(it) } ?: "—"))
                AnalysisLabel(reviewText("净盈亏", "Net P&L") + "  " + (net?.let { money(it, true) } ?: "—"),
                    Modifier.horizontalScroll(rememberScrollState()), if (net == null) c.Caution else c.pnl(net))
            }
        }
    }
}

internal fun timestamp(value: Long, zone: TimeZone): String {
    val t = Instant.fromEpochMilliseconds(value).toLocalDateTime(zone)
    return "${t.date} " + listOf(t.hour, t.minute, t.second).joinToString(":") { it.toString().padStart(2, '0') }
}

@Composable
internal fun AnalysisRules(data: AnalysisSnapshot, status: String) {
    val c = TradingColors
    val s = data.stats
    AnalysisPanel {
        AnalysisTitle(reviewText("数据范围", "Data coverage"))
        AnalysisLabel(status, Modifier.padding(vertical = 6.dp), c.Ink)
        AnalysisLabel(if (data.dates.trading) reviewText("按平仓交易日归类。优先采用券商日期，再查交易所时段。无法归属时保留芝加哥自然日，并在明细中标注。",
            "Use broker trading dates, then exchange sessions. Unresolved dates use the Chicago calendar and are marked in details.")
            else reviewText("按 ${data.zone.id} 的平仓自然日归类。", "Calendar day of the close in ${data.zone.id}."))
        AnalysisLabel(reviewText("交易所日历只能说明交易时段。仅在整段成交历史已核实且没有成交时显示无交易。",
            "Market hours do not prove account activity. No trades requires complete coverage and zero fills."))
        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = c.Border)
        AnalysisTitle(reviewText("统计口径", "What is counted"))
        AnalysisLabel(reviewText("平仓 ${s.total} 笔 · 已知净额 ${s.known} 笔 · 待确认 ${s.unknown} 笔",
            "${s.total} closes · ${s.known} known · ${s.unknown} pending"), Modifier.padding(vertical = 6.dp), c.Ink)
        AnalysisLabel(reviewText("分批平仓按券商返回的平仓记录计数。净额未知的记录不计入盈亏、胜率和曲线。胜率按已知记录计算，包含持平。",
            "Partial closes count separately. P&L, win rate and the plot use known results only. Flat trades count toward the win-rate denominator."))
        AnalysisLabel(reviewText("盈利因子为总盈利与总亏损绝对值之比。最大回撤仅按已实现净盈亏计算，不含浮动盈亏。",
            "Profit factor is total wins divided by absolute losses. Drawdown only uses realized net P&L, excluding open positions."),
            Modifier.padding(top = 5.dp))
    }
}
