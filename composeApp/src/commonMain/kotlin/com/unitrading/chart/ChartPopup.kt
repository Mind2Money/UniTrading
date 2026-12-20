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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.ui.*
import com.unitrading.ui.LocalizedText as Text

@Composable
internal fun ChartPopup(expanded: Boolean, tag: String, page: Int, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    if (!expanded) return
    DesktopPanelTheme {
        val scroll = rememberScrollState()
        LaunchedEffect(page) { scroll.scrollTo(0) }
        val bounds = if (LocalPhonePanel.current) {
            val window = LocalWindowInfo.current.containerSize
            val maxHeight = with(LocalDensity.current) {
                window.height.toDp() * if (window.width > window.height) .78f else .60f
            }
            Modifier.width(232.dp).heightIn(max = if (maxHeight > 0.dp) minOf(maxHeight, 424.dp) else 424.dp)
        } else Modifier.width(280.dp)
        DropdownMenu(true, dismiss, bounds.testTag(tag), scrollState = scroll, shape = RoundedCornerShape(14.dp),
            containerColor = TradingColors.Surface, border = BorderStroke(1.dp, TradingColors.Border), shadowElevation = 9.dp,
            content = content)
    }
}

@Composable
internal fun ChartPopupHeader(label: String, icon: ImageVector, tint: Color = TradingColors.Accent, back: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (back != null) ActionIcon(AppIcons.ArrowBack, "返回", "chart-menu-back", Modifier.size(34.dp), iconSize = 18.dp, onClick = back)
        else Box(Modifier.size(30.dp).background(tint.copy(alpha = .12f), MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(18.dp), tint = tint)
        }
        Text(label, style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink)
    }
    ChartPopupDivider()
}

@Composable
internal fun ChartPopupDivider() = DividerLine(Modifier.padding(horizontal = 12.dp,
    vertical = if (LocalPhonePanel.current) 2.dp else 5.dp))

@Composable
internal fun ChartPopupItem(
    label: String, tag: String, icon: ImageVector? = null, checked: Boolean? = null, submenu: Boolean = false,
    enabled: Boolean = true, destructive: Boolean = false, shortcuts: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val phone = LocalPhonePanel.current
    val colors = TradingColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val active = checked == true
    val ink = when {
        !enabled -> colors.Muted.copy(alpha = .55f)
        destructive -> colors.Loss
        active -> colors.Accent
        else -> colors.Ink
    }
    val background = when {
        hovered && enabled -> if (destructive) colors.Loss.copy(alpha = .08f) else colors.Selection
        active -> colors.Accent.copy(alpha = .065f)
        else -> Color.Transparent
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp).clip(MaterialTheme.shapes.small)
        .background(background).testTag(tag).semantics { if (checked != null) selected = checked }
        .clickable(source, null, enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = if (phone) 40.dp else if (desktopPanel) 34.dp else 46.dp)
        .padding(horizontal = if (phone) 7.dp else 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(if (phone) 7.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(18.dp).testTag(tag.replace("menu-", "menu-icon-")),
            tint = if (active || destructive || !enabled) ink else colors.Muted)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal, color = ink)
        if (shortcuts != null) {
            Box(Modifier.height(18.dp).width(1.dp).background(colors.Border))
            ActionIcon(AppIcons.ChevronRight, "快速选择时间周期", tag + "-presets",
                Modifier.size(if (desktopPanel) 28.dp else 40.dp), iconSize = 17.dp, tint = colors.Muted, onClick = shortcuts)
        } else if (submenu) Icon(AppIcons.ChevronRight, null, Modifier.size(17.dp), tint = colors.Muted)
        if (active) Icon(AppIcons.Check, null, Modifier.size(18.dp).testTag(tag.substringBeforeLast("-") + "-check-" + tag.substringAfterLast("-")), tint = ink)
    }
}
