package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.unitrading.broker.*
import com.unitrading.chart.dateTime
import kotlinx.coroutines.CancellationException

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
            val records by produceState(emptyList<FuturesRollRecord>(), market, instrument.symbol, status.historyRevision) {
                value = try { market.nativeRollRecords(instrument.symbol) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { emptyList() }
            }
            DropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
                DropdownMenuItem(text = { Text(status.detail ?: if (status.demoOrders) "CME 惯例换月 · Demo 已启用" else "CME 惯例换月 · 行情分析") },
                    enabled = false, onClick = {})
                status.nextRollAt?.let { next ->
                    DropdownMenuItem(text = { Text("${status.next?.symbol ?: "下一月份待核实"} · ${dateTime(next)} UTC") },
                        enabled = false, onClick = {})
                }
                records.groupBy { it.evidence.id }.values.mapNotNull { it.maxByOrNull(FuturesRollRecord::generation) }
                    .sortedByDescending { it.evidence.boundary.effectiveAt }.take(12).forEach { record ->
                        val event = record.evidence
                        val digits = event.boundary.old.priceDecimals
                        DropdownMenuItem(text = {
                            Text("${event.boundary.tradingDate} ${event.old.contract.symbol} → ${event.next.contract.symbol} Δ ${formatFixed(event.difference, digits)}\n" +
                                "${event.old.tradingDate} ${formatFixed(event.old.price, digits)} → ${formatFixed(event.next.price, digits)} · ${event.old.sourceRevision}")
                        }, enabled = false, onClick = {})
                    }
            }
        }
    }
}
