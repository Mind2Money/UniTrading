package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.datetime.*

@Composable
internal fun AnalysisPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = TradingColors
    Surface(modifier, shape = RoundedCornerShape(10.dp), color = c.Surface, border = BorderStroke(1.dp, c.Border)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), content = content)
    }
}

@Composable
internal fun AnalysisLabel(text: String, modifier: Modifier = Modifier, color: Color = TradingColors.Muted) {
    Text(text, modifier, fontSize = 12.sp, lineHeight = 17.sp, color = color)
}

@Composable
internal fun AnalysisTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = TradingColors.Ink, fontSize = 14.sp, lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun AnalysisNumber(text: String, modifier: Modifier = Modifier, color: Color = TradingColors.Ink,
    size: Int = 17, align: TextAlign = TextAlign.Start) {
    // Measure the entire number. Truncating the final digits changes the apparent amount.
    Text(text, modifier.layout { measurable, constraints ->
        val label = measurable.measure(Constraints())
        val width = label.width.coerceIn(constraints.minWidth, constraints.maxWidth)
        val scale = minOf(1f, width.toFloat() / label.width.coerceAtLeast(1))
        val height = (label.height * scale).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
        val space = width - (label.width * scale).roundToInt()
        val x = when (align) { TextAlign.Center -> space / 2; TextAlign.End -> space; else -> 0 }
        layout(width, height) {
            label.placeRelativeWithLayer(x, 0) {
                transformOrigin = TransformOrigin(0f, 0f)
                scaleX = scale
                scaleY = scale
            }
        }
    }, color = color, fontSize = size.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        lineHeight = (size + 5).sp, softWrap = false)
}

@Composable
private fun RowScope.Figure(name: String, value: String, tag: String, weight: Float = 1f,
    size: Int = 19, color: Color = TradingColors.Ink, note: String = "") {
    Column(Modifier.weight(weight).padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        AnalysisLabel(name)
        AnalysisNumber(value, Modifier.fillMaxWidth().testTag("analytics-value-$tag"), color, size)
        if (note.isNotBlank()) Text(note, fontSize = 11.sp, lineHeight = 15.sp, color = TradingColors.Muted)
    }
}

@Composable
private fun FigureDivider() {
    Spacer(Modifier.padding(horizontal = 4.dp).width(1.dp).height(36.dp).background(TradingColors.Border))
}

@Composable
internal fun AnalysisMetrics(data: AnalysisSnapshot, wide: Boolean, review: () -> Unit) {
    val s = data.stats
    val c = TradingColors
    val scale = LocalDensity.current.fontScale
    val count = reviewText("已知 ${s.known} 笔", "${s.known} known")
    val pnl = reviewText(if (s.unknown > 0) "已知净盈亏" else "净盈亏", if (s.unknown > 0) "Known net" else "Net P&L")
    val wins = reviewText("盈利 ${s.wins} · 亏损 ${s.losses} · 持平 ${s.breakeven}", "${s.wins} wins · ${s.losses} losses · ${s.breakeven} flat")
    AnalysisPanel(Modifier.fillMaxWidth().testTag("analytics-metrics")) {
        val main: @Composable RowScope.() -> Unit = {
            Figure("$pnl · ${data.currency}", s.netMicros?.let { money(it, true) } ?: "—", "net", 1.55f, 23,
                c.pnl(s.netMicros), if (wide) count else "")
            FigureDivider()
            Figure(reviewText("胜率", "Win rate"), analyticsRatio(s.winRate, true), "win", 1f, 21,
                note = if (wide) reviewText("${s.wins} 盈 · ${s.losses} 亏", "${s.wins} W · ${s.losses} L") else "")
            if (s.known > 0 && scale <= 1.3f) {
                Canvas(Modifier.padding(end = 5.dp).size(if (wide) 35.dp else 30.dp)) {
                    val ring = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Butt)
                    drawCircle(c.Border, style = ring)
                    val won = s.wins * 360f / s.known
                    drawArc(c.Profit, -90f, won, useCenter = false, style = ring)
                    drawArc(c.Loss, -90f + won, s.losses * 360f / s.known, useCenter = false, style = ring)
                }
            }
        }
        val ratios: @Composable RowScope.() -> Unit = {
            Figure(reviewText("盈利因子", "Profit factor"), analyticsRatio(s.profitFactor), "factor",
                size = if (wide) 20 else 16, note = if (wide) reviewText("净盈 / 净亏", "Wins / losses") else "")
            FigureDivider()
            Figure(if (scale > 1.25f && !wide) reviewText("盈亏比", "W/L") else reviewText("平均盈亏比", "Avg win/loss"), analyticsRatio(s.averageWinLoss), "ratio",
                size = if (wide) 20 else 16, note = if (wide) reviewText("按已知记录", "Known only") else "")
            FigureDivider()
            Figure(reviewText("最大回撤", "Max drawdown"), s.drawdownMicros?.let { money(it) } ?: "—",
                "drawdown", 1.24f, if (wide) 20 else 16, if ((s.drawdownMicros ?: 0) > 0) c.Loss else c.Ink,
                if (wide) reviewText("已实现", "Realized") else "")
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            main()
            if (wide) { FigureDivider(); ratios() }
        }
        if (!wide) {
            HorizontalDivider(Modifier.padding(vertical = 9.dp), color = c.Border)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, content = ratios)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(c.Shell)
            .testTag("analytics-pending-count").clickable(role = Role.Button, onClick = review).padding(horizontal = 9.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (wide) reviewText("平仓记录 ${s.total} 笔", "${s.total} closed") + "     " + wins else wins,
                Modifier.weight(1f), color = c.Muted, fontSize = 11.sp, lineHeight = 16.sp)
            val tint = if (s.unknown > 0) c.Caution else c.Muted
            Text(reviewText("${s.unknown} 笔待确认", "${s.unknown} pending"), Modifier,
                color = tint, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = tint)
        }
        if (s.known > 0 && s.netMicros == null)
            AnalysisLabel(reviewText("金额超出计算范围，未显示汇总。", "Total exceeds the supported range."), color = c.Caution)
    }
}

@Composable
private fun CalendarBar(data: AnalysisSnapshot, change: (LocalDate) -> Unit) {
    val c = TradingColors
    val m = data.month
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        AnalysisTitle(reviewText("交易日历", "Calendar"), Modifier.weight(1f))
        val slot = if (LocalTabletWorkspace.current) 38.dp else 32.dp
        IconButton(onClick = { change(m.minus(1, DateTimeUnit.MONTH)) }, modifier = Modifier.size(slot).testTag("calendar-previous")) {
            Icon(AppIcons.ChevronLeft, reviewText("上个月", "Previous month"), tint = c.Muted)
        }
        Text(reviewText("${m.year}年${m.month.number}月", m.toString().take(7)), Modifier.testTag("calendar-month"),
            color = c.Ink, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp)
        IconButton(onClick = { change(m.plus(1, DateTimeUnit.MONTH)) }, modifier = Modifier.size(slot).testTag("calendar-next")) {
            Icon(AppIcons.ChevronRight, reviewText("下个月", "Next month"), tint = c.Muted)
        }
        Text(reviewText("本月", "Now"), Modifier.clip(RoundedCornerShape(5.dp)).testTag("calendar-now")
            .clickable { change(LocalDate(data.today.year, data.today.month, 1)) }.padding(horizontal = 5.dp, vertical = 7.dp),
            color = c.Accent, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

@Composable
internal fun AnalysisCalendar(data: AnalysisSnapshot, change: (LocalDate) -> Unit, choose: (LocalDate) -> Unit,
    detail: Boolean, modifier: Modifier) {
    val c = TradingColors
    val weeks = remember(data.month) { calendarDates(data.month).chunked(7) }
    val perDay = remember(data.daily, weeks) {
        weeks.flatten().associateWith { tradeStatistics(data.daily[it].orEmpty()) }
    }
    val language = LocalLanguage.current
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val cell = (if (detail) 70.dp else 49.dp) * scale
    AnalysisPanel(modifier.testTag("analytics-calendar")) {
        CalendarBar(data, change)
        Row(Modifier.fillMaxWidth().padding(top = 5.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val names = if (language == UiLanguage.ENGLISH) listOf("Su","Mo","Tu","We","Th","Fr","Sa") else listOf("日","一","二","三","四","五","六")
            names.forEach { Text(it, Modifier.weight(1f), textAlign = TextAlign.Center, color = c.Muted, fontSize = 11.sp, lineHeight = 15.sp) }
        }
        for (week in weeks) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (date in week) {
                    val inMonth = date.month == data.month.month
                    val st = perDay.getValue(date)
                    val net = st.netMicros.takeIf { inMonth }
                    val coverage = data.coverage[date]
                    val unknown = inMonth && (st.unknown > 0 || coverage == DateCoverage.PARTIAL || coverage == DateCoverage.FILLS)
                    val tint = c.pnl(net)
                    val selected = date == data.day && inMonth
                    val shape = RoundedCornerShape(6.dp)
                    val desc = when {
                        !inMonth -> date.toString()
                        st.total == 0 -> "$date · " + coverageExplanation(coverage)
                        else -> "$date  " + (net?.let { money(it, true) } ?: "—") +
                            reviewText("，已知 ${st.known} 笔，待确认 ${st.unknown} 笔", ", ${st.known} known, ${st.unknown} pending")
                    }
                    val fill = when {
                        !inMonth -> c.Raised.copy(alpha = .26f)
                        net != null && net != 0L -> tint.copy(alpha = .14f)
                        unknown -> c.Caution.copy(alpha = .12f)
                        else -> c.Raised.copy(alpha = .72f)
                    }
                    Column(Modifier.weight(1f).height(cell).clip(shape).background(fill)
                        .then(if (selected) Modifier.border(1.5.dp, c.Accent, shape) else Modifier)
                        .testTag("calendar-day-$date").semantics { contentDescription = desc }
                        .clickable(enabled = inMonth, role = Role.Button) { choose(date) }
                        .padding(horizontal = 3.dp, vertical = 4.dp), verticalArrangement = Arrangement.SpaceBetween) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(date.day.toString(), Modifier.weight(1f), fontSize = 11.sp, lineHeight = 14.sp,
                                color = if (!inMonth) c.Muted.copy(alpha = .44f) else if (date == data.today) c.Accent else c.Ink)
                            if (unknown) Canvas(Modifier.size(6.dp)) { drawCircle(c.Caution) }
                        }
                        if (inMonth && st.total == 0) {
                            val label = when (coverage) {
                                DateCoverage.EMPTY -> reviewText("无交易", "None")
                                DateCoverage.FILLS -> reviewText("成交", "Fills")
                                DateCoverage.PARTIAL -> reviewText("待核", "Check")
                                DateCoverage.CLOSED -> reviewText("休市", "Closed")
                                DateCoverage.MISSING -> if (detail) reviewText("未查", "Gap") else "·"
                                else -> ""
                            }
                            if (label.isNotEmpty()) AnalysisNumber(label, Modifier.fillMaxWidth(),
                                if (unknown) c.Caution else c.Muted, 10, TextAlign.Center)
                        }
                        if (inMonth && st.total > 0) {
                            val label = net?.let { compactPnl(it).removeSuffix(".00") } ?: "—"
                            AnalysisNumber(label, Modifier.fillMaxWidth(), if (net == null) c.Caution else tint,
                                if (detail) 14 else 12, TextAlign.Center)
                            if (detail) Text(reviewText("${st.total} 笔", "${st.total}"), Modifier.fillMaxWidth(),
                                color = c.Muted, textAlign = TextAlign.Center, fontSize = 10.sp, lineHeight = 13.sp)
                        }
                    }
                }
            }
            if (detail) {
                val total = remember(data.daily, week) {
                    tradeStatistics(week.filter { it.month == data.month.month }.flatMap { data.daily[it].orEmpty() })
                }
                val caption = if (total.unknown > 0 || week.any { data.coverage[it] in listOf(DateCoverage.PARTIAL, DateCoverage.MISSING, DateCoverage.FILLS) }) reviewText("周已知净额", "Known weekly net") else reviewText("周汇总", "Week")
                Text("$caption  ${total.netMicros?.let { money(it, true) } ?: "—"}   ·   " + reviewText("${total.total} 笔", "${total.total} trades"),
                    Modifier.fillMaxWidth().padding(vertical = 4.dp), fontSize = 11.sp, lineHeight = 14.sp,
                    textAlign = TextAlign.End, color = c.pnl(total.netMicros))
            } else Spacer(Modifier.height(4.dp))
        }
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Canvas(Modifier.size(6.dp)) { drawCircle(c.Caution) }
            Text(reviewText("待核对", "Check"), fontSize = 11.sp, lineHeight = 16.sp, color = c.Muted)
            Spacer(Modifier.weight(1f))
            Text(reviewText("· 未查　无交易须完整核实", "· Missing   None = verified"), fontSize = 11.sp, lineHeight = 16.sp, color = c.Muted)
        }
    }
}
