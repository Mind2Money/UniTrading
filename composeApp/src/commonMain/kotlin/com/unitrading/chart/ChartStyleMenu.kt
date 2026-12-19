package com.unitrading.chart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.BorderStroke
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons

@Composable
internal fun ChartStyleMenu(style: ChartStyle, framed: Boolean, onStyle: (ChartStyle) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        val scheme = MaterialTheme.colorScheme
        Surface(
            shape = MaterialTheme.shapes.small,
            color = if (framed) scheme.surfaceContainerHigh.copy(alpha = .94f) else Color.Transparent,
            border = if (framed) BorderStroke(1.dp, scheme.outlineVariant) else null,
        ) {
            ActionIcon(ChartStyleIcons[style], "图表类型：${style.label}", "chart-style-menu", Modifier.size(32.dp),
                tint = scheme.onSurfaceVariant, iconSize = 20.dp) { open = true }
        }
        if (!framed && open) {
            PhoneChartWheel(style, ChartStyle.entries, "phone-style-wheel", { it.label },
                dismiss = { open = false }, icon = { ChartStyleIcons[it] }) {
                open = false
                onStyle(it)
            }
        } else if (framed) DropdownMenu(open, { open = false }, Modifier.widthIn(min = 170.dp)) {
            ChartStyle.entries.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    leadingIcon = { Icon(ChartStyleIcons[choice], null, Modifier.size(18.dp)) },
                    trailingIcon = { if (choice == style) Icon(AppIcons.Check, "已选择", Modifier.size(18.dp)) },
                    onClick = { open = false; onStyle(choice) },
                    modifier = Modifier.testTag("chart-style-${choice.name}"),
                )
            }
        }
    }
}
