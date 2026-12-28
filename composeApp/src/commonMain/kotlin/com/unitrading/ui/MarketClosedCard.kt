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

internal fun marketCloseCountdown(remainingMs: Long?, english: Boolean): String {
    if (remainingMs == null || remainingMs <= 0) return if (english) "Closing time unconfirmed." else "本段收盘时间待确认。"
    val total = remainingMs / 60_000L
    if (total == 0L) return if (english) "It will close in less than a minute." else "它将在1分钟内关闭。"
    val hours = total / 60
    val minutes = total % 60
    val duration = listOfNotNull(
        if (hours == 0L) null else if (english) "${hours}h" else "${hours}小时",
        if (minutes == 0L) null else if (english) "${minutes}m" else "${minutes}分钟",
    ).joinToString(if (english) " " else "和")
    return if (english) "It will close in $duration." else "它将会在${duration}后关闭。"
}

@Composable
internal fun MarketStatusCard(state: MarketSessionState, reopening: MarketReopening?, closing: MarketClosing?,
    now: Long, english: Boolean, eastern: Boolean, details: Boolean, toggle: () -> Unit) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    fun t(zh: String, en: String) = if (english) en else zh
    val open = state == MarketSessionState.OPEN
    val closed = state == MarketSessionState.CLOSED
    val tone = if (open) colors.Profit else if (closed) colors.Ink else colors.Muted
    val title = when (state) {
        MarketSessionState.OPEN -> t("开市", "Market open")
        MarketSessionState.CLOSED -> t("休市", "Market closed")
        MarketSessionState.DELAYED -> t("行情延迟", "Delayed quotes")
        MarketSessionState.DISCONNECTED -> t("未连接", "Disconnected")
        MarketSessionState.WAITING -> t("等待行情", "Waiting for quotes")
    }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 22.dp, top = 10.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.padding(top = 2.dp)) {
            if (closed) ClosedMarketIcon(20.dp) else Canvas(Modifier.size(20.dp)) {
                drawCircle(tone.copy(alpha = .12f))
                drawCircle(tone, radius = size.minDimension * .21f)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = tone, style = type.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            if (closed) {
                Text(marketClosedMessage(reopening?.openMs?.minus(now), english), Modifier.testTag("market-closed-countdown"),
                    color = colors.Ink, style = type.bodyMedium)
            } else {
                val (info, next) = when (state) {
                    MarketSessionState.OPEN -> t("一切良好 — 市场开启。", "The market is open.") to
                        marketCloseCountdown(closing?.closeMs?.minus(now), english)
                    MarketSessionState.DISCONNECTED -> t("行情通道尚未连接。", "The market feed is offline.") to
                        t("连接恢复后再确认市场状态。", "Check market status after reconnecting.")
                    else -> t("最新报价尚未更新。", "No recent quote available.") to
                        t("请核对行情连接和最近报价。", "Check the feed and the last quote.")
                }
                Text(info, color = colors.Ink, style = type.bodyMedium)
                Text(next, Modifier.padding(top = 3.dp).testTag(if (open) "market-open-countdown" else "market-feed-help"),
                    color = colors.Ink, style = type.bodyLarge, fontWeight = FontWeight.SemiBold)
            }
            val day = closing?.day ?: reopening?.day
            if (day != null) {
                Spacer(Modifier.height(14.dp))
                ReopeningTimeline(day, english)
            }
            val caption = if (english) "Calendar details" else "交易日历详情"
            Row(Modifier.fillMaxWidth().padding(top = 3.dp).clip(RoundedCornerShape(6.dp)).testTag("market-calendar-details")
                .clickable(onClickLabel = caption, onClick = toggle).padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                val city = if (eastern) t("纽约", "New York") else t("芝加哥", "Chicago")
                val zone = t("交易所时区：", "Exchange time zone: ") + city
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
                    drawLine(colors.Surface, Offset(x, 0f), Offset(x, size.height), strokeWidth = 4.dp.toPx())
                    drawLine(colors.Ink, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                }
            }
            // Keep the time label inside the bar at either end of the day.
            Layout(content = {
                Text(time, color = colors.Muted, style = type)
            }, modifier = Modifier.fillMaxWidth()) { labels, constraints ->
                val next = labels.single().measure(constraints.copy(minWidth = 0))
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else next.width
                val x = (width * day.openPosition - next.width / 2f).roundToInt().coerceIn(0, width - next.width)
                layout(width, next.height) {
                    next.place(x, 0)
                }
            }
        }
    }
}
