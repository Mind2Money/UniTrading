package com.unitrading.chart

import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.TradingFormDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.unitrading.broker.BrokerEnvironment
import com.unitrading.broker.RangeChartFeed
import com.unitrading.broker.RangeChartSnapshot
import com.unitrading.broker.RangeSeries
import com.unitrading.broker.formatFixed

data class RangeIntervalOptions(
    val ticks: Int?,
    val onSelect: (Int) -> Unit,
    val onDiagnostics: () -> Unit,
    val custom: List<Int> = emptyList(),
    val onRemove: (Int) -> Unit = {},
)

/** The provider clock is displayed verbatim to the available precision, in the chart's time zone. */
internal fun rangeDateTime(timeMs: Long, zoneId: String): String {
    val local = chartDateTime(timeMs, seconds = true, zoneId = zoneId)
    val millis = timeMs % 1_000
    return if (millis == 0L) local else local + "." + millis.toString().padStart(3, '0')
}

internal data class RangeDiagnosticTarget(
    val symbol: String,
    val series: RangeSeries?,
    val ticks: Int,
    val decimals: Int,
)

/** Share only selected market fields. Account state, credentials and raw broker messages are never inputs. */
internal fun rangeDiagnosticText(
    environment: BrokerEnvironment,
    targets: List<RangeDiagnosticTarget>,
    streams: Map<RangeSeries, RangeChartSnapshot>,
): String = buildString {
    appendLine("UniTrading Range K · ${environment.label}")
    if (targets.isEmpty()) appendLine("请先在图表周期菜单选择一个 Range 参数。")
    for ((target, count) in targets.groupingBy { it }.eachCount()) {
        val series = target.series
        appendLine()
        appendLine("${target.symbol} → ${series?.symbol ?: "待匹配"} · ${target.ticks}r · 标签数 $count")
        val snapshot = series?.let(streams::get)
        if (snapshot == null) {
            appendLine("等待订阅")
            continue
        }
        appendLine("订阅 ${if (snapshot.subscribed) "已确认" else "未确认"} · 历史 ${snapshot.historyBars ?: "读取中"} · 实时更新 ${snapshot.liveUpdates} · 未识别包 ${snapshot.rejectedPackets}")
        appendLine("请求 UTC ${snapshot.requestedAtMs?.let { rangeDateTime(it, "UTC") } ?: "—"}")
        appendLine("最近更新 UTC ${snapshot.lastLiveAtMs?.let { rangeDateTime(it, "UTC") } ?: "—"}")
        snapshot.issue?.let { appendLine(it.label + (snapshot.serverCode?.let { code -> " ($code)" } ?: "")) }
        for (bar in snapshot.candles.takeLast(3)) {
            val prices = listOf(bar.open, bar.high, bar.low, bar.close).joinToString("/") { formatFixed(it, target.decimals) }
            appendLine("${rangeDateTime(bar.timeMs, "UTC")}  OHLC $prices  V ${bar.volume ?: "—"}")
        }
    }
}.trim()

@Composable
internal fun RangeDiagnosticDialog(
    feed: RangeChartFeed,
    environment: BrokerEnvironment,
    targets: List<RangeDiagnosticTarget>,
    onClose: () -> Unit,
) {
    val streams by feed.rangeCharts.collectAsState()
    val report = remember(environment, targets, streams) { rangeDiagnosticText(environment, targets, streams) }
    val clipboard = LocalClipboardManager.current
    val retry = targets.mapNotNull { it.series }.toSet().filter { streams[it]?.issue != null }
    TradingFormDialog(
        onDismissRequest = onClose,
        title = { Text("Range 行情诊断") },
        text = {
            SelectionContainer(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(report, Modifier.testTag("range-diagnostic-report"), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { DialogActionButton({ clipboard.setText(AnnotatedString(report)) }) { Text("复制结果") } },
        dismissButton = {
            Row {
                if (retry.isNotEmpty()) TextButton({ retry.forEach(feed::retryRangeChart) }) { Text("重试") }
                DialogCancelButton(onClose) { Text("关闭") }
            }
        },
    )
}
