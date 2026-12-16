package com.unitrading.chart

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LocalizedIcon
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.TradingColors

/** Preserve the axis anchor and the full touch target while keeping the visible control compact. */
@Composable
internal fun PriceAxisSettingsButton(expanded: Boolean, mobile: Boolean, onClick: () -> Unit) {
    val colors = TradingColors
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val active = expanded || pressed || focused
    val shape = RoundedCornerShape(8.dp)
    val fill = when {
        active -> lerp(colors.Chart, colors.Accent, .14f)
        hovered -> lerp(colors.Chart, colors.Accent, .08f)
        else -> lerp(colors.Chart, colors.Muted, .055f)
    }
    val outline = when {
        active -> colors.Accent.copy(alpha = .75f)
        hovered -> colors.Accent.copy(alpha = .4f)
        else -> colors.Muted.copy(alpha = .18f)
    }
    Box(Modifier.size(48.dp).testTag("price-axis-menu-button")
        .clickable(interactionSource = interactions, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(if (mobile) 32.dp else 30.dp).background(fill, shape).border(1.dp, outline, shape),
            contentAlignment = Alignment.Center) {
            LocalizedIcon(AppIcons.Settings, "价格轴设置", Modifier.size(if (mobile) 19.dp else 17.dp),
                tint = if (active || hovered) colors.Accent else colors.Muted)
        }
    }
}

/** The price-axis menu is shared by touch and desktop and never changes broker-side prices. */
@Composable
internal fun PriceAxisMenu(
    expanded: Boolean,
    page: Int,
    settings: PriceAxisSettings,
    automatic: Boolean,
    logarithmAvailable: Boolean,
    onPage: (Int) -> Unit,
    onDismiss: () -> Unit,
    onChange: (PriceAxisSettings) -> Unit,
    onAuto: () -> Unit,
    onAlert: (() -> Unit)? = null,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, shape = RoundedCornerShape(8.dp)) {
        fun mark(selected: Boolean, label: String) = (if (selected) "✓  " else "     ") + label
        if (page == 0) {
            if (onAlert != null) DropdownMenuItem(text = { Text("创建价格警报") }, onClick = { onDismiss(); onAlert() })
            DropdownMenuItem(text = { Text(mark(automatic, "自动适应屏幕")) }, onClick = onAuto)
            DropdownMenuItem(text = { Text(mark(settings.lockRatio, "锁定价格与 K 线比例")) }, onClick = { onChange(settings.copy(lockRatio = !settings.lockRatio)) })
            DropdownMenuItem(text = { Text(mark(settings.chartOnly, "仅缩放价格图表")) }, onClick = { onChange(settings.copy(chartOnly = !settings.chartOnly)) })
            DropdownMenuItem(text = { Text(mark(settings.inverted, "反转价格轴")) }, onClick = { onChange(settings.copy(inverted = !settings.inverted)) })
            HorizontalDivider()
            listOf(PriceScaleMode.REGULAR to "常规", PriceScaleMode.PERCENT to "百分比", PriceScaleMode.INDEXED to "指数化为 100", PriceScaleMode.LOGARITHMIC to "对数").forEach { (mode, label) ->
                DropdownMenuItem(text = { Text(mark(settings.mode == mode, label)) }, enabled = mode != PriceScaleMode.LOGARITHMIC || logarithmAvailable,
                    onClick = { onChange(settings.copy(mode = mode)); onDismiss() })
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(if (settings.left) "价格轴移到右侧" else "价格轴移到左侧") }, onClick = { onChange(settings.copy(left = !settings.left)); onDismiss() })
            DropdownMenuItem(text = { Text("标签与线条  ›") }, onClick = { onPage(1) })
            DropdownMenuItem(text = { Text(mark(settings.showPlus, "+ 价格操作按钮")) }, onClick = { onChange(settings.copy(showPlus = !settings.showPlus)) })
        } else {
            DropdownMenuItem(text = { Text("‹  返回") }, onClick = { onPage(0) })
            DropdownMenuItem(text = { Text(mark(settings.showLastPrice, "最新价格标签")) }, onClick = { onChange(settings.copy(showLastPrice = !settings.showLastPrice)) })
            DropdownMenuItem(text = { Text(mark(settings.showCountdown, "K 线倒计时")) }, onClick = { onChange(settings.copy(showCountdown = !settings.showCountdown)) })
            HorizontalDivider()
            DropdownMenuItem(text = { Text(mark(settings.showPriceLine, "最新价格线")) }, onClick = { onChange(settings.copy(showPriceLine = !settings.showPriceLine)) })
            DropdownMenuItem(text = { Text(mark(settings.showBidAsk, "卖价线")) }, onClick = { onChange(settings.copy(showBidAsk = !settings.showBidAsk)) })
        }
    }
}
