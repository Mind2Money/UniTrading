package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun ClosedMarketIcon(diameter: Dp) {
    val colors = TradingColors
    Canvas(Modifier.size(diameter)) {
        val radius = size.minDimension / 2
        drawCircle(colors.Muted.copy(alpha = .14f))
        drawLine(colors.Ink, Offset(radius * .62f, radius), Offset(radius * 1.38f, radius),
            strokeWidth = radius * .38f, cap = StrokeCap.Round)
    }
}

internal fun marketClosedMessage(remainingMs: Long?, english: Boolean) = buildAnnotatedString {
    if (remainingMs == null || remainingMs <= 0) {
        append(if (english) "The market is closed. The next opening time is unconfirmed." else "市场已关闭，下次开盘时间待确认。")
        return@buildAnnotatedString
    }
    val total = remainingMs / 60_000
    val hours = total / 60
    val minutes = total % 60
    // Keep the duration and the reopening phrase together at the standard chart font size.
    withStyle(ParagraphStyle()) { append(if (english) "The market is closed. " else "市场已关闭，") }
    append(if (english) "It will reopen " else "它将在")
    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
        if (total == 0L) {
            append(if (english) "in less than a minute." else "1分钟内重新开放。")
        } else {
            if (english) append("in ")
            if (hours > 0) append(if (english) "${hours}h" else "${hours}小时")
            if (hours > 0 && minutes > 0 && english) append(" ")
            if (minutes > 0) append(if (english) "${minutes}m" else "${minutes}分钟")
            append(if (english) "." else "后重新开放。")
        }
    }
}

@Composable
internal fun MarketClosedCard(reopening: MarketReopening?, now: Long, english: Boolean, details: Boolean, toggle: () -> Unit) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 18.dp, top = 8.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.padding(top = 2.dp)) { ClosedMarketIcon(20.dp) }
        Column(Modifier.weight(1f)) {
            Text(if (english) "Market closed" else "休市", color = colors.Ink, style = type.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(marketClosedMessage(reopening?.openMs?.minus(now), english), Modifier.testTag("market-closed-countdown"),
                color = colors.Ink, style = type.bodyMedium)
            val day = reopening?.day
            if (day != null) {
                Spacer(Modifier.height(14.dp))
                ReopeningTimeline(day, english)
            }
            val caption = if (english) "Calendar details" else "交易日历详情"
            Row(Modifier.fillMaxWidth().padding(top = 3.dp).clip(RoundedCornerShape(6.dp)).testTag("market-calendar-details")
                .clickable(onClickLabel = caption, onClick = toggle).padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                val zone = if (english) "Exchange time zone: Chicago" else "交易所时区：芝加哥"
                Text(if (day == null) caption else "$zone (UTC${day.utcOffsetHours})",
                    modifier = Modifier.weight(1f, fill = false), color = colors.Muted, style = type.labelSmall)
                Icon(if (details) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(16.dp), tint = colors.Muted)
            }
        }
    }
}

@Composable
private fun ReopeningTimeline(day: ReopeningDay, english: Boolean) {
    val colors = TradingColors
    val type = MaterialTheme.typography.labelSmall
    val opening = day.opening
    val weekday = opening.date.dayOfWeek.ordinal
    val name = if (english) listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[weekday] else "周" + "一二三四五六日"[weekday]
    val time = "${opening.hour.toString().padStart(2, '0')}:${opening.minute.toString().padStart(2, '0')}"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(name, color = colors.Ink, style = type, modifier = Modifier.padding(top = 1.dp))
        Column(Modifier.weight(1f)) {
            Canvas(Modifier.fillMaxWidth().height(18.dp).testTag("market-session-track")) {
                val height = 7.dp.toPx()
                val radius = CornerRadius(height / 2)
                val y = center.y - height / 2
                drawRoundRect(colors.Muted.copy(alpha = .15f), Offset(0f, y), Size(size.width, height), radius)
                for (window in day.sessions) {
                    val left = window.start * size.width
                    val width = (window.endInclusive - window.start) * size.width
                    val gap = 3.dp.toPx()
                    drawRect(colors.Surface, Offset(left - gap, y), Size(width + gap * 2, height))
                    drawRoundRect(colors.Profit, Offset(left, y), Size(width, height), radius)
                }
                day.nowPosition?.let { position ->
                    val x = position * size.width
                    drawLine(colors.Ink, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            // Centre the opening label on its tick and omit midnight if the labels would overlap.
            Layout(content = {
                Text("00:00", color = colors.Muted, style = type)
                Text(time, color = colors.Muted, style = type)
            }, modifier = Modifier.fillMaxWidth()) { labels, constraints ->
                val (midnight, next) = labels.map { it.measure(constraints.copy(minWidth = 0)) }
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else midnight.width + next.width
                val x = (width * day.openPosition - next.width / 2f).roundToInt().coerceIn(0, width - next.width)
                layout(width, maxOf(midnight.height, next.height)) {
                    if (x >= midnight.width / 2 + 6.dp.roundToPx()) midnight.place(-midnight.width / 2, 0)
                    next.place(x, 0)
                }
            }
        }
    }
}
