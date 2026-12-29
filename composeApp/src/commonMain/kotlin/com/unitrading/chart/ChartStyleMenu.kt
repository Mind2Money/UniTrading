package com.unitrading.chart

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.ChartToolMenu
import com.unitrading.ui.LocalCloseChartTools
import com.unitrading.ui.WorkspaceMenuItem
import com.unitrading.ui.ChartToolItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import kotlin.math.roundToInt
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartStyle
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.chartToolHeight

@Composable
internal fun ChartStyleMenu(style: ChartStyle, framed: Boolean, onStyle: (ChartStyle) -> Unit) {
    if (!framed) {
        val options = ChartStyle.entries
        PhoneChartWheel(options, style.ordinal, "phone-style-wheel", { it.label },
            LocalLanguage.current.render("图表类型：${style.label}"),
            Modifier.size(40.dp, 32.dp).clip(MaterialTheme.shapes.small).testTag("chart-style-menu"),
            icon = { ChartStyleIcons[it] }, panel = null, choose = { if (it != style) onStyle(it) }) { cursor ->
            val preview = cursor?.let { options[it.roundToInt().mod(options.size)] } ?: style
            Icon(ChartStyleIcons[preview], null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    var open by remember { mutableStateOf(false) }
    Box {
        val scheme = MaterialTheme.colorScheme
        val size = chartToolHeight()
        val closeTools = LocalCloseChartTools.current
        if (closeTools != null) {
            WorkspaceMenuItem({ Text("图表类型") }, { open = true }, Modifier.testTag("chart-style-menu"),
                leadingIcon = { Icon(ChartStyleIcons[style], null, Modifier.size(18.dp)) },
                trailingIcon = { Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp)) })
        } else ChartControlFrame(Modifier.width(size).testTag("chart-style-frame")) {
            ActionIcon(ChartStyleIcons[style], "图表类型：${style.label}", "chart-style-menu", Modifier.size(size),
                tint = scheme.onSurfaceVariant, iconSize = 18.dp) { open = true }
        }
        ChartToolMenu(open, { open = false }, "图表类型", ChartStyleIcons[style], Modifier.widthIn(min = 206.dp)) {
            ChartStyle.entries.forEach { choice ->
                ChartToolItem(
                    text = { Text(choice.label) }, checked = choice == style,
                    leadingIcon = { Icon(ChartStyleIcons[choice], null, Modifier.size(18.dp)) },
                    trailingIcon = { if (choice == style) Icon(AppIcons.Check, "已选择", Modifier.size(18.dp)) },
                    onClick = { open = false; closeTools?.invoke(); onStyle(choice) },
                    modifier = Modifier.testTag("chart-style-${choice.name}"),
                )
            }
        }
    }
}
