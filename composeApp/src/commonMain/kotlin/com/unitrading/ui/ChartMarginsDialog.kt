package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.chart.ChartMargins
import kotlinx.coroutines.launch

@Composable
internal fun marginSummary(value: ChartMargins?): String = if (value == null)
    reviewText("上下百分比与右侧 K 线数", "Vertical margins and right bar spacing")
else reviewText("顶部 ${value.topPercent}%  ·  底部 ${value.bottomPercent}%  ·  右侧 ${value.rightBars} 根",
    "Top ${value.topPercent}%  ·  Bottom ${value.bottomPercent}%  ·  Right ${value.rightBars} bars")

@Composable
internal fun ChartMarginsDialog(
    current: ChartMargins?, dismiss: () -> Unit, save: suspend (ChartMargins, Boolean) -> Boolean,
) {
    val initial = current ?: ChartMargins()
    var top by rememberSaveable { mutableStateOf(initial.topPercent.toString()) }
    var bottom by rememberSaveable { mutableStateOf(initial.bottomPercent.toString()) }
    var right by rememberSaveable { mutableStateOf(initial.rightBars.toString()) }
    val above = top.toIntOrNull()
    val below = bottom.toIntOrNull()
    val bars = right.toIntOrNull()
    val validHeight = above != null && below != null && above + below <= 80
    val validWidth = bars != null && bars in 0..500
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val enabled = !saving && validHeight && validWidth
    fun submit(all: Boolean) {
        if (!enabled || saving) return
        val value = ChartMargins(top.toInt(), bottom.toInt(), right.toInt())
        saving = true
        scope.launch {
            try {
                failed = !save(value, all)
                if (!failed) dismiss()
            } finally { saving = false }
        }
    }

    ActionDialog(reviewText("图表留白", "Chart margins"), AppIcons.Tune, "", dismiss, {}, busy = saving,
        width = 428.dp, modifier = Modifier.testTag("chart-margins-dialog")) {
        @Composable fun field(label: String, unit: String, value: String, key: String, valid: Boolean, change: (String) -> Unit) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(label, Modifier.weight(1f))
                IndicatorValueField(value, { if (it.length <= 3 && it.all { c -> c in '0'..'9' }) change(it) }, label,
                    Modifier.widthIn(max = 124.dp).weight(1f).testTag("margin-$key"), enabled = !saving,
                    invalid = !valid, keyboardType = KeyboardType.Number)
                Text(unit, Modifier.width(66.dp), color = TradingColors.Muted)
            }
        }
        field(reviewText("顶部", "Top"), "%", top, "top", validHeight) { top = it }
        field(reviewText("底部", "Bottom"), "%", bottom, "bottom", validHeight) { bottom = it }
        field(reviewText("右侧", "Right"), reviewText("根 K 线", "bars"), right, "right", validWidth) { right = it }
        val error = when {
            failed -> reviewText("保存失败，请重试。", "Could not save. Try again.")
            !validHeight -> reviewText("顶部和底部请输入整数，合计不超过 80%。", "Enter whole percentages totaling at most 80%.")
            !validWidth -> reviewText("右侧可预留 0 到 500 根 K 线。", "Enter a whole number from 0 to 500.")
            else -> null
        }
        Text(error ?: reviewText("上下留白按主图高度计算，自动缩放时生效。重置图表视图后，最新 K 线右侧留出指定根数。", "Top and bottom are shares of the main pane height during auto scale. Reset the chart for the right margin."),
            style = MaterialTheme.typography.bodySmall, color = if (error != null) TradingColors.Loss else TradingColors.Muted)
        DividerLine()
        if (workspaceDialogs) DialogActions {
            DialogCancelButton({ submit(true) }, Modifier.testTag("margin-all"), enabled = enabled) {
                Text(reviewText("应用到全部", "Apply to all"))
            }
            DialogCancelButton(dismiss, enabled = !saving) { Text(reviewText("取消", "Cancel")) }
            DialogActionButton({ submit(false) }, Modifier.testTag("margin-confirm"), enabled = enabled) {
                Text(reviewText("确认", "Save"))
            }
        } else FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val shape = RoundedCornerShape(9.dp)
            OutlinedButton({ submit(true) }, Modifier.testTag("margin-all"), enabled = enabled,
                shape = shape, border = BorderStroke(1.dp, TradingColors.Border)) {
                Text(reviewText("应用到全部", "Apply to all"), color = if (enabled) TradingColors.Ink else TradingColors.Muted)
            }
            TextButton(dismiss, enabled = !saving) { Text(reviewText("取消", "Cancel"), color = TradingColors.Muted) }
            Button({ submit(false) }, Modifier.testTag("margin-confirm"), enabled = enabled, shape = shape,
                colors = ButtonDefaults.buttonColors(containerColor = TradingColors.Brand, contentColor = TradingColors.OnBrand)) {
                Text(reviewText("确认", "Save"))
            }
        }
    }
}
