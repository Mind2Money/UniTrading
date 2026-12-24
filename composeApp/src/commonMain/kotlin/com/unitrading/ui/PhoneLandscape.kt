package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

internal data class LandscapePlot(val interactive: Boolean, val toggleFocus: (() -> Unit)?, val pickEntry: Boolean = false)
internal val LocalLandscapePlot = compositionLocalOf<LandscapePlot?> { null }
internal val LocalLandscapeTicket = staticCompositionLocalOf { false }

/** Keep chart tools within thumb reach. Both the rail and ticket follow the chosen edge. */
@Composable
internal fun LandscapeChartRail(
    layout: @Composable () -> Unit, onBack: () -> Unit, onIndicators: () -> Unit,
    drawing: Boolean, onDraw: () -> Unit, onAlerts: () -> Unit, onPositions: () -> Unit,
    onOrder: () -> Unit, onSettings: () -> Unit, onAccount: () -> Unit,
    left: Boolean, onHand: () -> Unit, onClean: () -> Unit,
    accounts: @Composable () -> Unit, tools: @Composable RowScope.() -> Unit,
    onReturn: () -> Unit = onBack,
) {
    val scheme = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    if (!left) VerticalDivider(color = TradingColors.Border)
    BoxWithConstraints(Modifier.width(56.dp).fillMaxHeight().background(TradingColors.Surface)
        .testTag("phone-landscape-rail")) {
        val short = maxHeight < 268.dp
        Column(Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween) {
            @Composable fun item(label: String, tag: String, icon: ImageVector, accent: Boolean = false,
                selected: Boolean = false, click: () -> Unit) {
                val fg = when { accent -> scheme.onPrimary; selected -> scheme.primary; else -> scheme.onSurfaceVariant }
                val shape = RoundedCornerShape(12.dp)
                Column(Modifier.weight(1f).fillMaxWidth().heightIn(max = 60.dp).clip(shape)
                    .background(when { accent -> scheme.primary; selected -> scheme.primary.copy(alpha = .12f); else -> TradingColors.Surface })
                    .testTag(tag).clickable(role = Role.Button, onClick = click),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(icon, if (short) label else null, Modifier.size(21.dp), tint = fg)
                    if (!short) Text(label, color = fg, fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1)
                }
            }
            item("返回", "wide-return", AppIcons.ArrowBack, click = onReturn)
            item("净屏", "landscape-clean", AppIcons.VisibilityOff, click = onClean)
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { layout() }
            item("工具", "expand-chart-accounts", AppIcons.Tune, selected = drawing) { expanded = true }
            if (!short) Spacer(Modifier.height((this@BoxWithConstraints.maxHeight * .10f).coerceAtMost(44.dp)))
            item("持仓", "open-positions", AppIcons.ReceiptLong, click = onPositions)
            item("下单", "open-order", AppIcons.OrderEntry, accent = true, click = onOrder)
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.width(316.dp).testTag("landscape-more"),
            shape = RoundedCornerShape(16.dp), containerColor = TradingColors.Surface) {
            @Composable fun RowScope.option(label: String, tag: String, icon: ImageVector?, action: () -> Unit) {
                Column(Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).testTag(tag)
                    .clickable(role = Role.Button) { expanded = false; action() }.padding(vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (icon != null) Icon(icon, null, Modifier.size(21.dp), tint = scheme.primary)
                    else Text("ƒx", fontStyle = FontStyle.Italic, color = scheme.primary, lineHeight = 21.sp)
                    Text(label, fontSize = 12.sp, maxLines = 1)
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                option(if (left) "右手模式" else "左手模式", "landscape-hand", AppIcons.Sync, onHand)
                option("指标", "open-indicators", null, onIndicators)
                option("绘图", "toggle-chart-drawings", AppIcons.Edit, onDraw)
                option("警报", "open-alerts", AppIcons.Notifications, onAlerts)
            }
            DividerLine()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly, content = tools)
            DividerLine()
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) { accounts() }
            DividerLine()
            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                option("行情", "nav-0", AppIcons.TrendingUp, onBack)
                option("账户", "nav-4", AppIcons.AccountCircle, onAccount)
                option("设置", "nav-3", AppIcons.Settings, onSettings)
            }
        }
    }
    if (left) VerticalDivider(color = TradingColors.Border)
}

@Composable
internal fun BoxScope.LandscapeRestore(left: Boolean, onRestore: () -> Unit) {
    Surface(Modifier.align(if (left) Alignment.BottomStart else Alignment.BottomEnd)
        .padding(horizontal = 14.dp, vertical = 24.dp).testTag("landscape-restore")
        .clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onRestore),
        shape = RoundedCornerShape(14.dp), shadowElevation = 2.dp, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.height(40.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(AppIcons.ViewQuilt, null, Modifier.size(18.dp))
            Text("菜单", style = MaterialTheme.typography.labelMedium)
        }
    }
}
