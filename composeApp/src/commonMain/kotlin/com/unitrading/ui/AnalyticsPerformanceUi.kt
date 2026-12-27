package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.Side
import com.unitrading.broker.money
import kotlinx.datetime.LocalDate
import kotlin.math.abs

@Composable
internal fun PerformanceDashboard(data: AnalysisSnapshot, wide: Boolean, contentWidth: Dp, review: () -> Unit, openDay: (LocalDate) -> Unit) {
    val index = remember(data.ledger.account, data.dates) { AnalyticsPerformance() }
    val report = remember(index, data.rows) { index.update(data.rows, data.dates) }
    if (report.total.count == 0) {
        AnalysisHint(reviewText("当前范围没有净盈亏已确认的平仓记录。", "No confirmed net results in this range."))
        return
    }
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val panelWidth = ((if (wide) (contentWidth - 14.dp) / 2 else contentWidth) - 24.dp) / scale
    val symbols: @Composable (Modifier) -> Unit = { modifier ->
        Distribution("symbols", reviewText("合约表现", "By contract"), data.currency, panelWidth,
            report.symbols.toList(), modifier)
    }
    val sides: @Composable (Modifier) -> Unit = { modifier ->
        Distribution("sides", reviewText("方向表现", "By side"), data.currency, panelWidth,
            report.sides.map { (side, stats) ->
                when (side) {
                    Side.BUY -> reviewText("多单", "Long")
                    Side.SELL -> reviewText("空单", "Short")
                    null -> reviewText("方向未知", "Unknown")
                } to stats
            }, modifier)
    }
    val holding: @Composable (Modifier) -> Unit = { modifier ->
        Distribution("holding", reviewText("持仓时长", "Holding time"), data.currency, panelWidth,
            report.holding.map { (duration, stats) ->
                when (duration) {
                    HoldingBucket.UP_TO_5 -> reviewText("5 分钟以内", "≤ 5 min")
                    HoldingBucket.UP_TO_10 -> reviewText("5 – 10 分钟", "5 – 10 min")
                    HoldingBucket.UP_TO_15 -> reviewText("10 – 15 分钟", "10 – 15 min")
                    HoldingBucket.OVER_15 -> reviewText("超过 15 分钟", "> 15 min")
                    HoldingBucket.UNKNOWN -> reviewText("时长未知", "Unknown")
                } to stats
            }, modifier)
    }
    val costs: @Composable (Modifier) -> Unit = { modifier ->
        PerformanceCosts(report.total, data.currency, modifier, review)
    }
    Column(Modifier.fillMaxWidth().testTag("performance-dashboard"),
        verticalArrangement = Arrangement.spacedBy(if (wide) 14.dp else 10.dp)) {
        if (wide) {
            PerformancePair(symbols, sides)
            PerformancePair(holding, costs)
        } else {
            symbols(Modifier.fillMaxWidth())
            sides(Modifier.fillMaxWidth())
            holding(Modifier.fillMaxWidth())
            costs(Modifier.fillMaxWidth())
        }
        PerformancePeriods(report, data.currency, wide, (contentWidth - 24.dp) / scale, openDay)
    }
}

@Composable
private fun PerformancePair(first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        first(Modifier.weight(1f).fillMaxHeight())
        second(Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
private fun Distribution(id: String, title: String, currency: String, width: Dp, groups: List<Pair<String, PerformanceStats>>, modifier: Modifier) {
    val c = TradingColors
    val maximum = groups.maxOfOrNull { abs(it.second.netMicros?.toDouble() ?: 0.0) }?.coerceAtLeast(1.0) ?: 1.0
    var all by remember { mutableStateOf(false) }
    AnalysisPanel(modifier.testTag("performance-$id")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnalysisTitle(title, Modifier.weight(1f))
            AnalysisLabel(reviewText("已确认记录", "Confirmed"))
        }
        TableLine(reviewText("分组", "Group"), null, maximum, currency, width)
        for ((name, stats) in if (all) groups else groups.take(5)) {
            TableLine(name, stats, maximum, currency, width, tag = "performance-$id-$name")
        }
        if (groups.size > 5) {
            Text(if (all) reviewText("收起", "Show less") else reviewText("全部 ${groups.size} 个合约", "All ${groups.size} contracts"),
                Modifier.clickable { all = !all }.padding(vertical = 8.dp), color = c.Accent, fontSize = 12.sp)
        }
    }
}

/** Zero is always the midpoint. Negative and positive amounts use the same scale within a panel. */
@Composable
private fun NetBar(net: Long?, maximum: Double, modifier: Modifier) {
    val c = TradingColors
    val tint = c.pnl(net)
    Canvas(modifier.height(18.dp)) {
        val width = 6.dp.toPx()
        val inset = width / 2f
        drawLine(c.Raised, Offset(inset, center.y), Offset(size.width - inset, center.y), width, StrokeCap.Round)
        if (net != null && net != 0L) {
            val end = center.x + (center.x - inset) * (net / maximum).toFloat()
            drawLine(tint, center, Offset(end, center.y), width, StrokeCap.Round)
        }
        drawLine(c.Muted, Offset(center.x, 3.dp.toPx()), Offset(center.x, size.height - 3.dp.toPx()), 1.dp.toPx())
    }
}

@Composable
private fun TableLine(name: String, stats: PerformanceStats?, maximum: Double, currency: String, width: Dp,
    tag: String = "", withFees: Boolean = false, action: (() -> Unit)? = null) {
    val c = TradingColors
    val header = stats == null
    val line = if (action != null) Modifier.clickable(role = Role.Button, onClick = action) else Modifier
    val roomy = width >= 370.dp
    val showBar = width >= 272.dp
    val number = if (roomy) 14 else 13
    val nameWidth = if (withFees) 1.36f else 1.18f
    val barWidth = if (withFees) 2.55f else 1.45f
    Row(Modifier.fillMaxWidth().then(line).heightIn(min = if (header) 34.dp else 40.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(name, Modifier.weight(nameWidth), color = when {
            header -> c.Muted
            action != null -> c.Accent
            else -> c.Ink
        }, fontSize = if (header) 11.sp else 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
        if (showBar) {
            if (stats == null) Text(reviewText("盈亏分布", "Net P&L"), Modifier.weight(barWidth),
                fontSize = 11.sp, color = c.Muted, textAlign = TextAlign.Center)
            else NetBar(stats.netMicros, maximum, Modifier.weight(barWidth))
        }
        if (stats == null) {
            Text(reviewText("净盈亏", "Net") + " · $currency", Modifier.weight(1.23f),
                fontSize = 11.sp, lineHeight = 14.sp, color = c.Muted, textAlign = TextAlign.End)
        } else {
            AnalysisNumber(stats.netMicros?.let { money(it, true) } ?: "—", Modifier.weight(1.23f).testTag("$tag-net"),
                c.pnl(stats.netMicros), number, TextAlign.End)
        }
        if (withFees) {
            if (stats == null) Text(reviewText("已知费用", "Known fees"), Modifier.weight(1f),
                fontSize = 11.sp, color = c.Muted, textAlign = TextAlign.End)
            else AnalysisNumber(stats.feesMicros?.let { money(it) } ?: "—", Modifier.weight(1f), c.Ink, 13, TextAlign.End)
        }
        if (stats == null) {
            Text(reviewText("笔数", "Trades"), Modifier.weight(.56f), fontSize = 11.sp, color = c.Muted, textAlign = TextAlign.End)
            if (roomy || !showBar) Text(reviewText("胜率", "Win %"), Modifier.weight(.83f),
                fontSize = 11.sp, color = c.Muted, textAlign = TextAlign.End)
        } else {
            AnalysisNumber(stats.count.toString(), Modifier.weight(.56f), c.Ink, 13, TextAlign.End)
            if (roomy || !showBar) AnalysisNumber(analyticsRatio(stats.winRate, true), Modifier.weight(.83f), c.Ink, 13, TextAlign.End)
        }
    }
    if (header) HorizontalDivider(color = c.Border)
}

@Composable
private fun PerformanceCosts(stats: PerformanceStats, currency: String, modifier: Modifier, review: () -> Unit) {
    val c = TradingColors
    AnalysisPanel(modifier.testTag("performance-costs")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnalysisTitle(reviewText("收益与费用", "Returns & fees") + " · $currency", Modifier.weight(1f))
            Text(reviewText("数据核对", "Review"), Modifier.clickable(role = Role.Button, onClick = review).padding(3.dp),
                color = c.Accent, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.height(6.dp))
        @Composable fun amount(label: String, value: Long?, tag: String, known: Int = stats.count) {
            Row(Modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
                val note = if (known == stats.count) "" else "  ($known/${stats.count})"
                AnalysisLabel(label + note, Modifier.weight(1.35f))
                AnalysisNumber(value?.let { money(it, tag != "fees") } ?: "—", Modifier.weight(1f).testTag("performance-$tag"),
                    if (tag == "fees") c.Ink else c.pnl(value), 14, TextAlign.End)
            }
        }
        amount(reviewText("已知毛盈亏", "Known gross P&L"), stats.grossMicros, "gross", stats.grossKnown)
        amount(reviewText("已知手续费", "Known fees"), stats.feesMicros, "fees", stats.feesKnown)
        HorizontalDivider(Modifier.padding(vertical = 5.dp), color = c.Border)
        amount(reviewText("平均盈利", "Average win"), stats.positiveMicros?.takeIf { stats.wins > 0 }?.div(stats.wins), "avg-win")
        amount(reviewText("平均亏损", "Average loss"), stats.negativeMicros?.takeIf { stats.losses > 0 }?.div(stats.losses), "avg-loss")
        amount(reviewText("最佳单笔", "Best trade"), stats.bestMicros, "best")
        amount(reviewText("最差单笔", "Worst trade"), stats.worstMicros, "worst")
    }
}

private enum class Period(val id: String, val cn: String, val en: String) {
    DAY("day", "日", "Day"), WEEK("week", "周", "Week"), MONTH("month", "月", "Month"),
}

@Composable
private fun PerformancePeriods(report: PerformanceReport, currency: String, wide: Boolean, width: Dp, openDay: (LocalDate) -> Unit) {
    val c = TradingColors
    var period by remember { mutableStateOf(Period.WEEK) }
    val groups = when (period) {
        Period.DAY -> report.days
        Period.WEEK -> report.weeks
        Period.MONTH -> report.months
    }
    val limit = 6
    var page by remember(period, groups.keys) { mutableIntStateOf(0) }
    val maximum = groups.values.maxOfOrNull { abs(it.netMicros?.toDouble() ?: 0.0) }?.coerceAtLeast(1.0) ?: 1.0
    AnalysisPanel(Modifier.fillMaxWidth().testTag("performance-periods")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AnalysisTitle(reviewText("分期汇总", "Period totals"), Modifier.weight(1f))
            Row(Modifier.clip(RoundedCornerShape(7.dp)).background(c.Shell).padding(3.dp).selectableGroup()) {
                for (option in Period.entries) {
                    val active = period == option
                    Box(Modifier.clip(RoundedCornerShape(5.dp)).background(if (active) c.Surface else c.Shell)
                        .testTag("performance-period-${option.id}").selectable(active, role = Role.Tab) { period = option }
                        .defaultMinSize(minWidth = 45.dp, minHeight = if (LocalTabletWorkspace.current) 38.dp else 30.dp),
                        contentAlignment = Alignment.Center) {
                        Text(reviewText(option.cn, option.en), color = if (active) c.Accent else c.Muted,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        val label = when (period) {
            Period.DAY -> reviewText("日期", "Day")
            Period.WEEK -> reviewText("周起始日", "Week of")
            Period.MONTH -> reviewText("月份", "Month")
        }
        TableLine(label, null, maximum, currency, width, withFees = wide)
        for ((date, stats) in groups.entries.drop(page * limit).take(limit)) {
            TableLine(if (period == Period.MONTH) date.toString().take(7) else date.toString(), stats, maximum,
                currency, width, "performance-${period.id}-$date", wide, if (period == Period.DAY) ({ openDay(date) }) else null)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val caption = when (period) {
                Period.WEEK -> reviewText("与日历一致，每周从周日开始，仅统计筛选范围内的记录。", "Weeks start Sunday. Totals follow the selected range.")
                Period.DAY -> reviewText("点日期查看当天的平仓明细。", "Select a day to see the closes.")
                Period.MONTH -> reviewText("切换至「全部已加载」可跨月对比。", "Choose All loaded to compare months.")
            }
            AnalysisLabel(caption, Modifier.weight(1f).padding(top = 4.dp))
            if (groups.size > limit) {
                val last = (groups.size - 1) / limit
                IconButton({ page-- }, Modifier.testTag("performance-previous"), enabled = page > 0) {
                    Icon(AppIcons.ChevronLeft, reviewText("上一页", "Previous"))
                }
                AnalysisLabel("${page + 1} / ${last + 1}")
                IconButton({ page++ }, Modifier.testTag("performance-next"), enabled = page < last) {
                    Icon(AppIcons.ChevronRight, reviewText("下一页", "Next"))
                }
            }
        }
    }
}
