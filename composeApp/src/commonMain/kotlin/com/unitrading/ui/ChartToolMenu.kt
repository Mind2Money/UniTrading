package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.unitrading.chart.ChartOrderMenu
import com.unitrading.chart.OrderAction

@Composable
internal fun ChartPanelIcon(icon: ImageVector, tint: androidx.compose.ui.graphics.Color = TradingColors.Accent) {
    Box(Modifier.size(28.dp).background(tint.copy(alpha = .11f), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center) {
        LocalizedIcon(icon, null, Modifier.size(17.dp), tint = tint)
    }
}

/** Share the chart context menu surface, focus handling and hover styling. */
@Composable
internal fun ChartToolMenu(open: Boolean, dismiss: () -> Unit, title: String, icon: ImageVector?,
    modifier: Modifier, offset: DpOffset = DpOffset(0.dp, 0.dp), content: @Composable ColumnScope.() -> Unit) {
    if (!open) return
    val bounded = if (LocalTabletWorkspace.current) Modifier.heightIn(max = tabletMenuHeight()).then(modifier) else modifier
    ChartOrderMenu(dismiss, bounded, false, offset = offset) {
        Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(horizontal = if (icon == null) 16.dp else 12.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) ChartPanelIcon(icon)
            LocalizedText(title, style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink)
        }
        ChartToolDivider()
        content()
    }
}

@Composable
internal fun ChartToolDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 10.dp, vertical = 5.dp), color = TradingColors.Border)
}

@Composable
internal fun ChartToolItem(text: @Composable () -> Unit, onClick: () -> Unit, modifier: Modifier,
    leadingIcon: (@Composable () -> Unit)? = null, trailingIcon: (@Composable () -> Unit)? = null,
    enabled: Boolean = true, checked: Boolean? = null) {
    val row = modifier.heightIn(
        min = if (desktopReview) LocalDesktopUi.current.rowDp.dp else if (LocalTabletWorkspace.current) 48.dp else 38.dp,
        max = if (desktopReview) LocalDesktopUi.current.rowDp.dp else 48.dp)
    if (workspaceMenus) WorkspaceMenuItem(text, onClick, row, leadingIcon, trailingIcon, enabled, checked)
    else OrderAction(false, text, onClick, row, leadingIcon, trailingIcon, enabled = enabled)
}

@Composable
internal fun DesktopContextScale(content: @Composable () -> Unit) {
    if (LocalChartPlatform.current != ChartPlatform.DESKTOP) return content()
    val base = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(base.density * .9f, base.fontScale),
        content = content
    )
}
