package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Keep menu anchors, framed controls and action chips on the same baseline. */
@Composable
internal fun chartToolHeight(): Dp = when {
    LocalTabletWorkspace.current -> 40.dp
    desktopReview -> LocalDesktopUi.current.fieldDp.dp
    else -> 32.dp
}

@Composable
internal fun ChartToolbarChip(
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier,
    colors: ChipColors,
    border: BorderStroke?,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
) {
    if (LocalCloseChartTools.current != null) {
        WorkspaceMenuItem(label, onClick, modifier, leadingIcon, trailingIcon, enabled)
        return
    }
    val framed = desktopReview || LocalTabletWorkspace.current
    val bounded = if (LocalDesktopChartBar.current != null) modifier.widthIn(max = chartCaptionLimit()) else modifier
    AssistChip(
        onClick = onClick, label = label, enabled = enabled,
        modifier = if (framed) bounded.height(chartToolHeight()) else bounded,
        shape = if (framed) MaterialTheme.shapes.small else AssistChipDefaults.shape,
        colors = colors, border = border, leadingIcon = leadingIcon, trailingIcon = trailingIcon,
    )
}

/** Never focus a hint over a trading control. Keyboard focus stays with the field or chart. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopHint(label: String, content: @Composable () -> Unit) {
    if (!desktopReview) return content()
    TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(),
        { PlainTooltip { LocalizedText(label) } }, rememberTooltipState(), focusable = false, content = content)
}

@Composable
internal fun DesktopToolDivider() {
    if (LocalCloseChartTools.current != null) ChartToolDivider()
    else if (desktopReview && LocalChartDividers.current) VerticalDivider(Modifier.padding(horizontal = 2.dp).height(20.dp), color = TradingColors.Border)
}

@Composable
internal fun toolbarSurface(fallback: Color) = if (desktopReview) TradingColors.Surface else fallback
