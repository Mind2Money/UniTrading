package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

/** The desktop workspace owns this policy. Standalone charts, replay and touch layouts keep their own controls. */
internal enum class DesktopChartBar { CHART, ORDER_FLOW }
internal val LocalDesktopChartBar = compositionLocalOf<DesktopChartBar?> { null }
internal val LocalChartIcons = compositionLocalOf { false }
internal val LocalChartDividers = compositionLocalOf { true }
internal val LocalCloseChartTools = compositionLocalOf<(() -> Unit)?> { null }

/** Measure account actions once, before assigning the remaining space to this window's chart.
 * If even the symbol, active interval and More cannot fit, give the actions their own line. */
@Composable
internal fun DesktopChartHeader(
    flow: Boolean,
    chart: @Composable (Modifier) -> Unit,
    accounts: @Composable () -> Unit,
) {
    Layout(modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 4.dp), content = {
        Box {
            CompositionLocalProvider(LocalDesktopChartBar provides
                if (flow) DesktopChartBar.ORDER_FLOW else DesktopChartBar.CHART) {
                chart(Modifier.fillMaxWidth())
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) { accounts() }
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val right = children[1].measure(loose)
        val left = constraints.maxWidth - right.width
        val stacked = left < 262.dp.roundToPx() && right.width > 0
        val tools = children[0].measure(loose.copy(maxWidth = if (stacked) constraints.maxWidth else left))
        val row = maxOf(tools.height, (if (flow) 48.dp else 56.dp).roundToPx(), if (stacked) 0 else right.height)
        layout(constraints.maxWidth, row + if (stacked) right.height + 4.dp.roundToPx() else 0) {
            tools.placeRelative(0, (row - tools.height) / 2)
            right.placeRelative(left, if (stacked) row else (row - right.height) / 2)
        }
    }
}

/** The popup reuses the same actions as the toolbar, including their original submenus. */
@Composable
internal fun MoreChartTools(content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val title = reviewText("更多图表工具", "More chart tools")
    val close = { open = false }
    Box {
        DesktopHint(title) {
            Surface(onClick = { open = true }, modifier = Modifier.size(chartToolHeight()).testTag("chart-tools-more")
                .semantics { text = AnnotatedString(title) },
                shape = MaterialTheme.shapes.small, color = if (open) TradingColors.Selection else TradingColors.Surface,
                border = BorderStroke(1.dp, TradingColors.Border)) {
                Box(contentAlignment = Alignment.Center) {
                    Text("•••", color = if (open) TradingColors.Accent else TradingColors.Ink)
                }
            }
        }
        WorkspaceDropdown(open, close, Modifier.width(224.dp).testTag("chart-tools-popup")) {
            CompositionLocalProvider(LocalCloseChartTools provides close, LocalChartIcons provides false) { content() }
        }
    }
}

/** Upper bounds for buttons with text. Icon buttons and menu items keep the current density's height. */
@Composable
internal fun chartCaptionLimit() = 122.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)

@Composable
internal fun AdaptiveChartChip(
    iconLabel: String,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier,
    colors: ChipColors,
    border: BorderStroke?,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    direct: Boolean = false,
) {
    val close = LocalCloseChartTools.current
    val click = if (direct && close != null) ({ close(); onClick() }) else onClick
    if (!LocalChartIcons.current || leadingIcon == null) {
        ChartToolbarChip(click, label, modifier, colors, border, leadingIcon, trailingIcon)
        return
    }
    // Keep the original tag, accessible name, state tint and hit target without reserving label padding.
    val name = LocalLanguage.current.render(iconLabel)
    Surface(onClick = click, modifier = modifier.size(chartToolHeight()).semantics { text = AnnotatedString(name) },
        shape = MaterialTheme.shapes.small, color = colors.containerColor, contentColor = colors.leadingIconContentColor,
        border = border) {
        Box(contentAlignment = Alignment.Center) { leadingIcon() }
    }
}

/** Keep both confirmations and the account picker reachable in a very narrow detached window. */
@Composable
internal fun DesktopAccountPair(flatten: @Composable () -> Unit, picker: @Composable () -> Unit) {
    Layout(content = {
        Box { flatten() }
        Box { picker() }
        VerticalDivider(Modifier.height(22.dp), color = TradingColors.Border)
    }) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val actions = children[0].measure(loose)
        val account = children[1].measure(loose)
        val line = children[2].measure(loose)
        val gap = 16.dp.roundToPx()
        val width = actions.width + gap * 2 + line.width + account.width
        if (width <= constraints.maxWidth) {
            val height = maxOf(actions.height, account.height)
            layout(width, height) {
                actions.placeRelative(0, (height - actions.height) / 2)
                line.placeRelative(actions.width + gap, (height - line.height) / 2)
                account.placeRelative(width - account.width, (height - account.height) / 2)
            }
        } else {
            val row = actions.height + 4.dp.roundToPx()
            layout(maxOf(actions.width, account.width), row + account.height) {
                actions.placeRelative(0, 0)
                account.placeRelative(0, row)
            }
        }
    }
}
