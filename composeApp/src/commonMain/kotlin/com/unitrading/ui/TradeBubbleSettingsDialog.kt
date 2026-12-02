package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.app.BubbleThresholds
import com.unitrading.app.TradeBubbleSettings
import kotlin.math.roundToInt

@Composable
internal fun TradeBubbleSettingsDialog(
    current: TradeBubbleSettings, product: String, close: () -> Unit, save: (TradeBubbleSettings) -> Unit,
) {
    var draft by remember(current, product) { mutableStateOf(current) }
    val limits = current.limits(product)
    var regular by remember(current, product) { mutableStateOf(limits.regular.toString()) }
    var extended by remember(current, product) { mutableStateOf(limits.extended.toString()) }
    val r = regular.toIntOrNull()
    val e = extended.toIntOrNull()
    AlertDialog(onDismissRequest = close, title = { Text("订单流泡泡") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BubbleSwitch("在当前合约的日内 K 线上显示", draft.enabled) { draft = draft.copy(enabled = it) }
            BubbleSwitch("自动过滤", draft.automatic) { draft = draft.copy(automatic = it) }
            if (draft.automatic) {
                Text("自动过滤强度  ${draft.strength}")
                Slider(draft.strength.toFloat(), { draft = draft.copy(strength = it.roundToInt()) }, valueRange = 1f..100f)
            }
            Text("$product · 纽约 09:30–16:00")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(regular, { regular = it }, Modifier.weight(1f), label = { Text("美盘（手）") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(extended, { extended = it }, Modifier.weight(1f), label = { Text("其他时段（手）") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            BubbleSwitch("圆内显示手数", draft.showSize) { draft = draft.copy(showSize = it) }
            Text("圆形透明度  ${draft.transparency}%")
            Slider(draft.transparency.toFloat(), { draft = draft.copy(transparency = it.roundToInt()) }, valueRange = 0f..100f)
            Text("从开启订阅起采集。自动模式按同一时段最近 500 个事件计算分位数，满 50 个样本后生效，至少 2 手。此前使用上方手数。", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton(enabled = r != null && r > 0 && e != null && e > 0, onClick = {
            if (r != null && e != null) save(draft.copy(thresholds = draft.thresholds + (product to BubbleThresholds(r, e))))
        }) { Text("应用") }
    }, dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
private fun BubbleSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, change)
    }
}
