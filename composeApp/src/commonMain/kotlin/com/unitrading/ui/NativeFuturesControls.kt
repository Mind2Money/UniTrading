package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.unitrading.broker.*
import com.unitrading.chart.dateTime

internal fun NativeFuturesMode.label() = when (this) {
    NativeFuturesMode.DISABLED -> "关闭"
    NativeFuturesMode.UNADJUSTED -> "自建连续原价"
    NativeFuturesMode.BACK_ADJUSTED -> "自建连续 B-ADJ"
}

@Composable
internal fun NativeFuturesControls(instrument: Instrument, market: NativeContinuousMarket?, change: (NativeFuturesMode) -> Unit) {
    val status = instrument.nativeContinuous ?: return
    if (market == null) return
    FilterChip(selected = status.backAdjusted, onClick = {
        change(if (status.backAdjusted) NativeFuturesMode.UNADJUSTED else NativeFuturesMode.BACK_ADJUSTED)
    }, label = { Text("B-ADJ") }, modifier = Modifier.testTag("native-back-adjustment"))
    var opened by remember(instrument.symbol) { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { opened = true }, label = { Text(status.active?.symbol ?: "月份待确认") },
            modifier = Modifier.testTag("native-contract-status"))
        if (opened) {
            DropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
                val history = market.nativeDisplayedHistory(instrument.symbol)
                val label = when {
                    history?.cached == true -> "本地连续缓存"
                    history?.officialSymbol != null && status.backAdjusted -> "官方连续参考历史 · 混合 B-ADJ"
                    history?.officialSymbol != null -> "官方连续参考历史 · 券商返回价"
                    else -> "已核实实际月份"
                }
                DropdownMenuItem(text = { Text(label) }, enabled = false, onClick = {})
                history?.let { DropdownMenuItem(text = { Text("最早已加载 · ${dateTime(it.earliest)} UTC ${it.officialSymbol.orEmpty()}".trim()) },
                    enabled = false, onClick = {}) }
                DropdownMenuItem(text = { Text(if (status.phase == NativeRollPhase.ACTIVE && status.active != null)
                    "当前主力已核实" else "当前主力待核实") }, enabled = false, onClick = {})
                if (status.nextRollAt == null) status.next?.let { next ->
                    DropdownMenuItem(text = { Text("下一候选月份 · ${next.symbol}") }, enabled = false, onClick = {})
                }
                DropdownMenuItem(text = { Text(status.detail ?: if (status.demoOrders) "日成交量换月 · Demo 已启用" else "日成交量换月 · 行情分析") },
                    enabled = false, onClick = {})
                status.nextRollAt?.let { next ->
                    DropdownMenuItem(text = { Text("${status.next?.symbol ?: "下一月份待核实"} · ${dateTime(next)} UTC") },
                        enabled = false, onClick = {})
                }
            }
        }
    }
}
