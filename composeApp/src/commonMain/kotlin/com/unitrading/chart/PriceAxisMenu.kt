package com.unitrading.chart

import androidx.compose.ui.graphics.Color

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import com.unitrading.ui.LocalPhonePanel
import com.unitrading.ui.LocalTabletWorkspace
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import com.unitrading.app.AxisColors
import com.unitrading.ui.AxisColorEditor
import com.unitrading.ui.DesktopContextScale
import com.unitrading.ui.LocalAxisPreferences
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.ui.AppIcons
import com.unitrading.ui.LocalizedIcon
import com.unitrading.ui.TradingColors

@Stable
internal class AxisPopupState {
    var expanded by mutableStateOf(false)
    var page by mutableIntStateOf(0)
    var price by mutableStateOf<Long?>(null)
    var editingColors by mutableStateOf(false)
    var colors by mutableStateOf(AxisColors())

    fun open(at: Long? = null) {
        price = at
        page = 0
        expanded = true
    }
}

internal val LocalAxisWorkspace = androidx.compose.runtime.staticCompositionLocalOf { "main" }

@Composable
internal fun rememberAxisPopup(): AxisPopupState {
    val workspace = LocalAxisWorkspace.current
    val controller = LocalAxisPreferences.current
    val popup = remember(controller, workspace) { AxisPopupState() }
    if (controller != null) {
        val saved by controller.preferences.collectAsState()
        SideEffect { popup.colors = saved.displayFor(workspace).axisColors }
    }
    if (popup.editingColors) DesktopContextScale { AxisColorEditor(popup.colors, null, save = { next ->
        if (controller != null) controller.updateDisplay(workspace) { it.copy(axisColors = next) }
        else { popup.colors = next; true }
    }, close = { popup.editingColors = false }) }
    return popup
}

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
        contentAlignment = if (mobile) Alignment.Center else Alignment.BottomCenter) {
        Box(Modifier.size(if (mobile) 32.dp else 26.dp)
            .background(if (mobile || hovered || active) fill else Color.Transparent, shape)
            .border(1.dp, if (mobile || active || hovered) outline else Color.Transparent, shape),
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
    onColors: () -> Unit,
    onAlert: (() -> Unit)? = null,
    onMargins: (() -> Unit)? = null,
) {
    DesktopContextScale { ChartPopup(expanded, "price-axis-menu", page, onDismiss) {
        if (page == 0) {
            ChartPopupHeader("价格轴设置", AppIcons.Tune)
            if (onAlert != null) ChartPopupItem("创建价格警报", "axis-menu-alert", AppIcons.Notifications) { onDismiss(); onAlert() }
            ChartPopupItem("自动适应屏幕", "axis-menu-fit", AppIcons.Fullscreen, automatic, onClick = onAuto)
            if (onMargins != null) ChartPopupItem(com.unitrading.ui.reviewText("图表留白", "Chart margins"), "axis-menu-margins", AppIcons.Tune) {
                onDismiss()
                onMargins()
            }
            ChartPopupItem("锁定价格与 K 线比例", "axis-menu-ratio", AppIcons.Lock, settings.lockRatio) {
                onChange(settings.copy(lockRatio = !settings.lockRatio))
            }
            ChartPopupItem("仅缩放价格图表", "axis-menu-chart", AppIcons.ZoomIn, settings.chartOnly) {
                onChange(settings.copy(chartOnly = !settings.chartOnly))
            }
            ChartPopupItem("反转价格轴", "axis-menu-invert", AppIcons.Sync, settings.inverted) {
                onChange(settings.copy(inverted = !settings.inverted))
            }
            ChartPopupDivider()
            val modes = listOf(PriceScaleMode.REGULAR to "常规", PriceScaleMode.PERCENT to "百分比",
                PriceScaleMode.INDEXED to "指数化为 100", PriceScaleMode.LOGARITHMIC to "对数")
            fun available(mode: PriceScaleMode) = mode != PriceScaleMode.LOGARITHMIC || logarithmAvailable
            fun select(mode: PriceScaleMode) {
                onChange(settings.copy(mode = mode))
                onDismiss()
            }
            if (LocalPhonePanel.current) {
                Column(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 6.dp, vertical = 2.dp)) {
                    for (pair in modes.chunked(2)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for ((mode, label) in pair) {
                                val active = mode == settings.mode
                                val enabled = available(mode)
                                Row(Modifier.weight(1f).heightIn(min = if (LocalTabletWorkspace.current) 36.dp else 40.dp).clip(MaterialTheme.shapes.small)
                                    .testTag("axis-menu-" + mode.name)
                                    .selectable(active, enabled, Role.RadioButton) { select(mode) }
                                    .padding(horizontal = 4.dp, vertical = if (LocalTabletWorkspace.current) 3.dp else 6.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    val ink = if (enabled) TradingColors.Ink else TradingColors.Muted.copy(alpha = .55f)
                                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = ink)
                                    if (active) androidx.compose.material3.Icon(AppIcons.Check, null,
                                        Modifier.size(15.dp).testTag("axis-menu-check-" + mode.name), tint = ink)
                                }
                            }
                        }
                    }
                }
            } else {
                modes.forEach { (mode, label) ->
                    ChartPopupItem(label, "axis-menu-" + mode.name, checked = settings.mode == mode,
                        enabled = available(mode)) { select(mode) }
                }
            }
            ChartPopupDivider()
            ChartPopupItem(if (settings.left) "价格轴移到右侧" else "价格轴移到左侧", "axis-menu-side",
                if (settings.left) AppIcons.ChevronRight else AppIcons.ChevronLeft) {
                onChange(settings.copy(left = !settings.left))
                onDismiss()
            }
            ChartPopupItem("标签与线条", "axis-menu-labels", AppIcons.Visibility, submenu = true) { onPage(1) }
        } else {
            ChartPopupHeader("标签与线条", AppIcons.Visibility) { onPage(0) }
            ChartPopupItem("最新价格标签", "axis-menu-latest", checked = settings.showLastPrice) {
                onChange(settings.copy(showLastPrice = !settings.showLastPrice))
            }
            ChartPopupItem("K 线倒计时", "axis-menu-countdown", checked = settings.showCountdown) {
                onChange(settings.copy(showCountdown = !settings.showCountdown))
            }
            ChartPopupDivider()
            ChartPopupItem("最新价格线", "axis-menu-line", checked = settings.showPriceLine) {
                onChange(settings.copy(showPriceLine = !settings.showPriceLine))
            }
            ChartPopupItem("卖价线", "axis-menu-ask", checked = settings.showBidAsk) {
                onChange(settings.copy(showBidAsk = !settings.showBidAsk))
            }
            ChartPopupDivider()
            ChartPopupItem("标签与线条样式", "axis-menu-colors", AppIcons.Palette, submenu = true) {
                onDismiss()
                onColors()
            }
        }
    } }
}
