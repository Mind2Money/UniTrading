package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.broker.*
import com.unitrading.rithmic.RithmicApiUsage
import com.unitrading.tradovate.ApiUsage
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.flow.StateFlow

private enum class FundsIcon { WALLET, RISK, USAGE }

@Composable
private fun FundsGlyph(icon: FundsIcon, ink: Color) {
    Canvas(Modifier.size(17.dp)) {
        scale(size.minDimension / 20f, pivot = Offset.Zero) {
            val pen = Stroke(1.45f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (icon) {
                FundsIcon.WALLET -> {
                    drawRoundRect(ink, Offset(2f, 3f), Size(15f, 14f), CornerRadius(2f), pen)
                    drawLine(ink, Offset(2f, 6f), Offset(17f, 6f), 1.45f)
                    drawRoundRect(ink, Offset(11f, 9f), Size(7f, 4.5f), CornerRadius(1.4f), pen)
                }
                FundsIcon.RISK -> {
                    drawPath(Path().apply {
                        moveTo(10f, 1f); lineTo(17f, 4f); lineTo(17f, 10f)
                        quadraticTo(17f, 15f, 10f, 19f); quadraticTo(3f, 15f, 3f, 10f)
                        lineTo(3f, 4f); close()
                        moveTo(7f, 10f); lineTo(9f, 12f); lineTo(13f, 8f)
                    }, ink, style = pen)
                }
                FundsIcon.USAGE -> drawPath(Path().apply {
                    moveTo(1f, 10f); lineTo(5f, 10f); lineTo(8f, 3f); lineTo(12f, 17f)
                    lineTo(15f, 10f); lineTo(19f, 10f)
                }, ink, style = pen)
            }
        }
    }
}

private fun String.groupedAmount() = when {
    endsWith('%') -> this
    startsWith('+') -> "+" + groupPriceDigits(drop(1))
    else -> groupPriceDigits(this)
}

@Composable
private fun FundsNumber(value: String, tone: Color, tag: String? = null, large: Boolean = true) {
    val ui = LocalDesktopUi.current
    Text(value, if (tag == null) Modifier else Modifier.testTag(tag), maxLines = 1,
        color = if (tone == Color.Unspecified) TradingColors.Ink else tone,
        fontWeight = if (large) FontWeight.SemiBold else FontWeight.Medium,
        fontSize = (if (large) ui.numberSp - 1 else ui.bodySp).sp, style = TextStyle(fontFeatureSettings = "tnum"))
}

@Composable
private fun FundsMetric(label: String, value: String, color: Color, tag: String, small: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(label, color = TradingColors.Muted, fontSize = LocalDesktopUi.current.bodySp.sp, maxLines = 1)
        FundsNumber(value, color, tag, !small)
    }
}

@Composable
private fun CurrencyLabel(currency: String) {
    Text(currency, Modifier.background(TradingColors.Raised, RoundedCornerShape(4.dp)).padding(5.dp, 2.dp),
        fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, color = TradingColors.Muted, maxLines = 1)
}

@Composable
private fun FundsMeter(fraction: Double?, tone: Color, width: Dp) {
    if (fraction == null) return
    Box(Modifier.size(width, 5.dp).clip(RoundedCornerShape(50)).background(TradingColors.Raised)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0.0, 1.0).toFloat())
            .background(tone, RoundedCornerShape(50)))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopFundsStrip(account: AccountSnapshot, figures: AccountFigures, modifier: Modifier,
    note: String?, connected: Boolean, realizedOnly: Boolean, apiUsage: StateFlow<ApiUsage>?,
    environment: BrokerEnvironment?, currency: String, rithmicUsage: StateFlow<RithmicApiUsage>?) {
    val c = TradingColors
    val ui = LocalDesktopUi.current
    val drawdown = account.drawdown
    val danger = drawdown?.danger
    val tone = if (danger == null) c.Muted else dangerColor(danger)
    val usage = apiUsage?.let { key(it) { it.collectAsState().value } }
    val rithmic = rithmicUsage?.let { key(it) { it.collectAsState().value } }
    val totalInk = if (usage != null) apiTone(usage) else c.Muted
    val dryInk = when {
        usage == null -> c.Muted
        usage.dryPercent >= 100 -> c.Loss
        usage.dryPercent >= 80 -> c.Caution
        else -> c.Ink
    }
    val channel = when (environment) {
        BrokerEnvironment.LIVE, BrokerEnvironment.REMOTE_DEMO -> "TDV"
        BrokerEnvironment.RITHMIC_LIVE, BrokerEnvironment.RITHMIC_TEST, BrokerEnvironment.RITHMIC_PAPER -> "Rithmic"
        BrokerEnvironment.HYPERPROP -> "Hyperprop"
        BrokerEnvironment.LOCAL_DEMO -> reviewText("本地模拟", "Demo")
        null -> when {
            usage != null -> "TDV"
            rithmic != null -> "Rithmic"
            else -> reviewText("账户", "Account")
        }
    }
    val showUsage = usage != null || rithmic != null || (environment != null && environment.remote && environment != BrokerEnvironment.HYPERPROP)
    val dayTitle = if (realizedOnly) reviewText("今日已实现盈亏", "Realized today") else reviewText("今日盈亏", "Day P&L")
    val floating = figures.others.first()
    val equity = if (account.equityEstimated) reviewText("净值（估算）", "Est. equity") else reviewText("净值", "Equity")
    var details by remember(account.accountId, environment, apiUsage, rithmicUsage) { mutableStateOf(false) }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val room = maxWidth
        val gap = when {
            room >= 1360.dp -> 24.dp
            room >= 1040.dp -> 16.dp
            else -> 10.dp
        }
        val pin = showUsage && room >= 910.dp
        val slim = room < 740.dp
        @Composable fun rule() = VerticalDivider(Modifier.height(17.dp), color = c.Border.copy(alpha = .65f))
        @Composable fun quotas() {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FundsGlyph(FundsIcon.USAGE, totalInk)
                if (rithmic != null) {
                    FundsMetric("API", "${rithmic.total}/h", c.Ink, "api-hourly", small = true)
                } else {
                    FundsMetric("API", usage?.let { "${it.totalPercent}%" } ?: "—", totalInk, "api-percent", small = true)
                    rule()
                    FundsMetric(reviewText("试算", "Dry run"), usage?.let { "${it.dryPercent}%" } ?: "—", dryInk,
                        "api-dryrun-percent", small = true)
                }
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = (ui.fieldDp + 18).dp).testTag("desktop-funds-row")
            .padding(start = if (slim) 8.dp else 18.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).pointerInput(Unit) {
                detectTapGestures { details = true }
            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(gap)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!slim) FundsGlyph(FundsIcon.WALLET, c.Accent)
                    Text(channel, Modifier.testTag("funds-channel"), color = c.Ink, fontSize = ui.bodySp.sp, fontWeight = FontWeight.Bold)
                    if (!slim) CurrencyLabel(currency)
                    if (!connected) Text(reviewText("未连接", "Offline"), color = c.Loss, fontSize = ui.bodySp.sp)
                }
                rule()
                FundsMetric(dayTitle, figures.daily.groupedAmount(), figures.dailyColor, "daily-pnl-value")
                if (room >= 860.dp) FundsMetric(floating.first, floating.second.groupedAmount(), floating.third, "funds-floating-pnl")
                rule()
                TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), { PlainTooltip { Text(drawdownDetail(drawdown)) } },
                    rememberTooltipState(), focusable = false) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(gap)) {
                        FundsMetric(reviewText("可回撤额度", "Drawdown room"), drawdownRoom(drawdown).groupedAmount(),
                            c.pnl(drawdown?.roomMicros), "drawdown-room-value")
                        Row(Modifier.dangerSemantics(drawdown, connected), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(reviewText("危险度", "Risk"), color = c.Muted, fontSize = ui.bodySp.sp)
                            if (!slim) FundsMeter(danger, tone, if (room > 1100.dp) 64.dp else 36.dp)
                            FundsNumber(danger?.let(::dangerPercent) ?: "—", tone)
                        }
                    }
                }
                if (room >= 1140.dp) {
                    rule()
                    FundsMetric(equity, figures.funds[1].second.groupedAmount(), c.Ink, "funds-equity")
                }
                if (showUsage && !pin) quotas()
            }
            if (pin) Box(Modifier.pointerInput(Unit) { detectTapGestures { details = true } }) { quotas() }
            val shape = RoundedCornerShape(7.dp)
            Row(Modifier.clip(shape).background(if (details) c.Selection else c.Surface).border(1.dp,
                if (details) c.Accent.copy(alpha = .4f) else c.Border.copy(alpha = .7f), shape)
                .testTag("funds-details-toggle").clickable(role = Role.Button) { details = !details }
                .padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(reviewText("详情", "Details"), color = if (details) c.Accent else c.Muted, fontSize = ui.bodySp.sp)
                Icon(if (details) AppIcons.ExpandMore else AppIcons.ExpandLess, null, Modifier.size(16.dp), tint = c.Muted)
            }
        }
        if (details) {
            val width = (room - 24.dp).coerceIn(220.dp, 1230.dp)
            DropdownMenu(true, { details = false }, modifier = Modifier.width(width).testTag("funds-detail-popup"),
                offset = DpOffset((room - width) / 2, 8.dp), shape = RoundedCornerShape(12.dp), containerColor = c.Surface,
                tonalElevation = 0.dp, shadowElevation = 9.dp, border = BorderStroke(1.dp, c.Border)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = if (slim) 12.dp else 20.dp, vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text(reviewText("资金详情", "Account details"), color = c.Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        CurrencyLabel(currency)
                        if (room >= 570.dp) {
                            StatusDot(if (connected) c.Profit else c.Loss, size = 6.dp)
                            Text(environment?.label ?: channel, color = c.Muted, fontSize = 12.sp, maxLines = 1)
                        }
                        Spacer(Modifier.weight(1f))
                        if (room >= 870.dp) Text(figures.dailySource, Modifier.testTag("daily-pnl-source"), color = c.Muted, fontSize = 12.sp)
                        ActionIcon(AppIcons.Close, reviewText("关闭详情", "Close details"), "funds-close", Modifier.size(28.dp),
                            tint = c.Muted, iconSize = 16.dp) { details = false }
                    }
                    if (room < 870.dp) Text(figures.dailySource, Modifier.testTag("daily-pnl-source").padding(top = 4.dp),
                        color = c.Muted, fontSize = 12.sp)
                    HorizontalDivider(Modifier.padding(vertical = 12.dp), color = c.Border.copy(alpha = .55f))
                    val sections: @Composable RowScope.(Boolean) -> Unit = { wide ->
                        val slot = if (wide) Modifier.weight(1f) else Modifier.fillMaxWidth()
                        @Composable fun splitter() {
                            if (wide) VerticalDivider(Modifier.padding(horizontal = 20.dp), color = c.Border.copy(alpha = .6f))
                            else HorizontalDivider(Modifier.padding(vertical = 12.dp), color = c.Border.copy(alpha = .6f))
                        }
                        @Composable fun body() {
                            DetailSection(slot, FundsIcon.WALLET, reviewText("账户资金", "Funds")) {
                                DetailValue("余额", figures.funds[0].second.groupedAmount())
                                DetailValue(equity, figures.funds[1].second.groupedAmount())
                                figures.others.drop(1).forEach { (name, value) -> DetailValue(name, value.groupedAmount()) }
                            }
                            splitter()
                            DetailSection(slot, FundsIcon.RISK, reviewText("盈亏与回撤", "P&L and drawdown")) {
                                DetailValue(dayTitle + reviewText("（券商）", " (broker)"), figures.daily.groupedAmount(), figures.dailyColor)
                                DetailValue(floating.first, floating.second.groupedAmount(), floating.third)
                                DetailValue("可回撤额度", drawdownRoom(drawdown).groupedAmount(), c.pnl(drawdown?.roomMicros),
                                    drawdown = drawdown)
                                val ruleText = drawdown?.rule?.let(::drawdownKind).orEmpty()
                                DetailValue(reviewText("回撤线 ", "Drawdown line ") + ruleText,
                                    drawdown?.rule?.levelMicros?.let { money(it).groupedAmount() } ?: "—")
                                DetailValue(reviewText("危险度 ", "Risk ") + drawdownSource(drawdown, connected),
                                    danger?.let(::dangerPercent) ?: "—", tone)
                                if (drawdown?.rule?.levelMicros == null) drawdownRuleText(drawdown)?.let {
                                    Text(it, color = c.Muted, fontSize = 12.sp)
                                }
                            }
                            splitter()
                            DetailSection(slot, FundsIcon.USAGE, reviewText("通道用量", "Usage")) {
                                if (rithmic != null) {
                                    DetailValue(reviewText("API 总请求", "API requests"), "${rithmic.total}/h")
                                } else {
                                    DetailValue(reviewText("API 总请求", "API requests"), usage?.let { "${it.totalPercent}%" } ?: "—",
                                        totalInk, usage?.fraction)
                                    DetailValue(reviewText("下单试算", "Dry runs"), usage?.let { "${it.dryPercent}%" } ?: "—",
                                        dryInk, usage?.dryPercent?.div(100.0))
                                }
                                DetailValue(reviewText("通道", "Connection"), environment?.label ?: channel)
                                DetailValue(reviewText("交易日", "Trading day"), account.dailyPnl?.tradingDay ?: "—")
                                DetailValue(reviewText("账户快照", "Snapshot"), account.dailyPnl?.let { clockLabel(it.updatedAtMs, true) + " UTC" } ?: "—")
                                Text(when {
                                    !connected -> reviewText("通道未连接，数据可能已过期。", "Disconnected. Values may be stale.")
                                    usage != null || rithmic != null -> reviewText("用量按最近一小时统计，账户数据以券商回报为准。", "Last hour of usage. Account values come from the broker.")
                                    else -> reviewText("未提供的统计显示为「—」。", "A dash indicates unavailable data.")
                                }, color = c.Muted, fontSize = 12.sp)
                            }
                        }
                        if (wide) body() else Column(Modifier.fillMaxWidth()) { body() }
                    }
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) { sections(width >= 895.dp) }
                    if (note != null && (environment == BrokerEnvironment.LOCAL_DEMO || realizedOnly || environment == null))
                        Text(note, Modifier.padding(top = 6.dp), color = c.Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun DetailSection(modifier: Modifier, icon: FundsIcon, title: String, content: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.padding(bottom = 3.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            FundsGlyph(icon, TradingColors.Accent)
            Text(title, color = TradingColors.Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        content()
    }
}

@Composable
private fun DetailValue(label: String, value: String, tone: Color = Color.Unspecified, fraction: Double? = null,
    drawdown: AccountDrawdown? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label.trim(), Modifier.weight(1f), color = TradingColors.Muted, fontSize = 13.sp, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
        if (drawdown != null) DrawdownRoomMeter(drawdown, 54.dp)
        else FundsMeter(fraction, TradingColors.Accent, 72.dp)
        FundsNumber(value, tone, large = false)
    }
}
