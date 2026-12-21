package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Surface
import com.unitrading.ui.*
import com.unitrading.ui.LocalizedText as Text

@Composable
internal fun ChartPopup(expanded: Boolean, tag: String, page: Int, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!expanded) return
    val scroll = rememberScrollState()
    LaunchedEffect(page) { scroll.scrollTo(0) }
    val bounds = if (LocalPhonePanel.current) {
        val window = LocalWindowInfo.current.containerSize
        val maxHeight = with(LocalDensity.current) {
            window.height.toDp() * if (window.width > window.height) .78f else .60f
        }
        Modifier.width(232.dp).heightIn(max = if (maxHeight > 0.dp) minOf(maxHeight, 424.dp) else 424.dp)
    } else Modifier.width(280.dp)
    DropdownMenu(true, dismiss, bounds.testTag(tag), scrollState = scroll, shape = RoundedCornerShape(12.dp),
        containerColor = TradingColors.Surface, border = BorderStroke(1.dp, TradingColors.Border), tonalElevation = 0.dp, shadowElevation = 8.dp,
        content = content)
}

@Composable
internal fun ChartPopupHeader(label: String, icon: ImageVector, tint: Color = TradingColors.Ink, back: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = if (LocalPhonePanel.current) 13.dp else 16.dp).heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (back != null) ActionIcon(AppIcons.ArrowBack, "返回", "chart-menu-back", Modifier.size(34.dp), iconSize = 18.dp, onClick = back)
        else Icon(icon, null, Modifier.size(18.dp), tint = tint)
        Text(label, style = if (LocalPhonePanel.current) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium, color = TradingColors.Ink)
    }
    ChartPopupDivider()
}

@Composable
internal fun ChartPopupDivider() = DividerLine(Modifier.padding(horizontal = 14.dp,
    vertical = if (LocalPhonePanel.current) 2.dp else 3.dp))

@Composable
internal fun ChartPopupItem(
    label: String, tag: String, icon: ImageVector? = null, checked: Boolean? = null, submenu: Boolean = false,
    enabled: Boolean = true, destructive: Boolean = false, shortcuts: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val phone = LocalPhonePanel.current
    val desktop = LocalChartPlatform.current == ChartPlatform.DESKTOP
    val colors = TradingColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val active = checked == true
    val ink = when {
        !enabled -> colors.Muted.copy(alpha = .55f)
        destructive -> colors.Loss
        else -> colors.Ink
    }
    val background = when {
        hovered && enabled -> if (destructive) colors.Loss.copy(alpha = .08f) else colors.Selection
        else -> Color.Transparent
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(RoundedCornerShape(7.dp))
        .background(background).testTag(tag).semantics { if (checked != null) selected = checked }
        .clickable(source, null, enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = if (phone) 40.dp else if (desktop) 42.dp else 46.dp)
        .padding(horizontal = if (phone) 7.dp else 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(if (phone) 7.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp).testTag(tag.replace("menu-", "menu-icon-")), tint = ink)
        else if (!phone) Spacer(Modifier.width(18.dp))
        Text(label, Modifier.weight(1f), style = if (phone) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
            color = ink)
        if (shortcuts != null) {
            Box(Modifier.height(18.dp).width(1.dp).background(colors.Border))
            ActionIcon(AppIcons.ChevronRight, "快速选择时间周期", tag + "-presets",
                Modifier.size(if (desktop) 30.dp else 40.dp), iconSize = 17.dp, tint = colors.Muted, onClick = shortcuts)
        } else if (submenu) Icon(AppIcons.ChevronRight, null, Modifier.size(17.dp), tint = colors.Muted)
        if (active) Icon(AppIcons.Check, null, Modifier.size(18.dp).testTag(tag.substringBeforeLast("-") + "-check-" + tag.substringAfterLast("-")), tint = ink)
    }
}

/** Chart tools share the plot menu palette. Only the content scrolls, keeping the close action reachable. */
@Composable
internal fun ChartListPanel(
    title: String, icon: ImageVector, tag: String, closeTag: String, onClose: () -> Unit,
    phone: Boolean, width: Dp, height: Dp? = null, symbol: String = "", enabled: Boolean = true,
    content: @Composable ColumnScope.(Dp) -> Unit,
) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    BoxWithConstraints(Modifier.fillMaxSize().imePadding().padding(8.dp), contentAlignment = Alignment.Center) {
        val side = if (phone || maxWidth < 400.dp) 12.dp else 16.dp
        val maxPanelHeight = if (phone) minOf(598.dp, maxHeight) else minOf(820.dp, maxHeight)
        val bounds = Modifier.widthIn(max = width).fillMaxWidth()
            .then(if (height == null) Modifier.heightIn(max = maxPanelHeight) else Modifier.height(minOf(height, maxPanelHeight)))
        Surface(bounds.testTag(tag), shape = RoundedCornerShape(12.dp), color = colors.Surface,
            border = BorderStroke(1.dp, colors.Border), tonalElevation = 0.dp, shadowElevation = 8.dp) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = side, end = 4.dp).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(icon, null, Modifier.size(18.dp), tint = colors.Ink)
                    Text(title, Modifier.semantics { heading() }, style = type.titleMedium, color = colors.Ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    androidx.compose.material3.Text(symbol, Modifier.weight(1f), style = type.bodyMedium,
                        color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ActionIcon(AppIcons.Close, "关闭", closeTag, enabled = enabled,
                        tint = colors.Muted, iconSize = 18.dp, onClick = onClose)
                }
                DividerLine(Modifier.padding(horizontal = side))
                content(side)
            }
        }
    }
}
