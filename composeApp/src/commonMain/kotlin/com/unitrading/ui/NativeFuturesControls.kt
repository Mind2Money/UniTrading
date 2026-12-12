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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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
    var checking by remember(market, instrument.symbol) { mutableStateOf<Long?>(null) }
    var checkResult by remember(market, instrument.symbol) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Box {
        AssistChip(onClick = { opened = true }, label = { Text(status.active?.symbol ?: "月份待确认") },
            modifier = Modifier.testTag("native-contract-status"))
        if (opened) {
            val records by produceState(emptyList<FuturesRollRecord>(), market, instrument.symbol, status.historyRevision, status.generation) {
                value = try { market.nativeRollRecords(instrument.symbol) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { emptyList() }
            }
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
                checkResult?.let { message -> DropdownMenuItem(text = { Text(message) }, enabled = false, onClick = {}) }
                records.groupBy { it.evidence.id }.values.mapNotNull { it.maxByOrNull(FuturesRollRecord::generation) }
                    .sortedByDescending { it.evidence.boundary.effectiveAt }.take(12).forEach { record ->
                        val event = record.evidence
                        val digits = event.boundary.old.priceDecimals
                        val at = event.boundary.effectiveAt
                        DropdownMenuItem(text = {
                            Text("${event.boundary.tradingDate} ${event.old.contract.symbol} → ${event.next.contract.symbol} Δ ${formatFixed(event.difference, digits)}\n" +
                                "${event.old.tradingDate} ${formatFixed(event.old.price, digits)} → ${formatFixed(event.next.price, digits)} · " +
                                if (checking == at) "正在核验" else "重新核验参考价")
                        }, enabled = checking == null, onClick = {
                            checking = at
                            checkResult = null
                            scope.launch {
                                try {
                                    val checked = market.nativeRevalidateRoll(instrument.symbol, at)
                                    checkResult = if (checked == null) "换月参考价暂不可用" else
                                        "${event.boundary.tradingDate} 已核验 · Δ ${formatFixed(checked.evidence.difference, digits)}"
                                } catch (cancel: CancellationException) { throw cancel }
                                catch (_: Exception) { checkResult = "无法核实该换月的两条参考价，请检查历史行情权限" }
                                finally { checking = null }
                            }
                        })
                    }
            }
        }
    }
}
