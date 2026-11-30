package com.unitrading.chart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons

private fun styleIcon(choice: ChartStyle): ImageVector = when (choice) {
    ChartStyle.LINE, ChartStyle.MARKED_LINE, ChartStyle.STEP, ChartStyle.AREA,
    ChartStyle.HLC_AREA, ChartStyle.BASELINE -> AppIcons.TrendingUp
    ChartStyle.COLUMNS -> AppIcons.Analytics
    ChartStyle.HOLLOW -> AppIcons.Candlestick
    else -> AppIcons.CandlestickFilled
}

@Composable
internal fun ChartStyleMenu(style: ChartStyle, onStyle: (ChartStyle) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        val scheme = MaterialTheme.colorScheme
        Surface(shape = MaterialTheme.shapes.small, color = scheme.surfaceContainerHigh.copy(alpha = .94f),
            border = BorderStroke(1.dp, scheme.outlineVariant)) {
            ActionIcon(styleIcon(style), "图表类型：${style.label}", "chart-style-menu", Modifier.size(32.dp),
                tint = scheme.onSurfaceVariant, iconSize = 20.dp) { open = true }
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 170.dp)) {
            ChartStyle.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    leadingIcon = { Icon(styleIcon(choice), null, Modifier.size(18.dp)) },
                    trailingIcon = { if (choice == style) Icon(AppIcons.Check, "已选择", Modifier.size(18.dp)) },
                    onClick = { open = false; onStyle(choice) },
                    modifier = Modifier.testTag("chart-style-${choice.name}"),
                )
            }
        }
    }
}
