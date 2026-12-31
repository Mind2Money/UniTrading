package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.chart.pine.pineSessionFeed
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.TradingColors
import com.unitrading.ui.TradingFormDialog
import com.unitrading.ui.render
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

private fun durationText(ns: Long?): String {
    if (ns == null) return "—"
    val hundredths = (ns / 10_000.0).roundToLong()
    if (hundredths == 0L) return "<0.01 ms"
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')} ms"
}

internal fun ChartPineRun.feedLabels(language: UiLanguage): List<String> = buildList {
    requests.sortedBy { it.seconds }.forEach { add(language.render(it.label)) }
    crossRequests.sortedWith(compareBy({ it.first }, { it.second.seconds })).forEach { (id, frame) ->
        val route = pineSessionFeed(id)
        val session = when (route?.regular) { true -> " RTH"; false -> " ETH"; null -> "" }
        add("${route?.symbol ?: id} ${language.render(frame.label)}$session")
    }
}

@Composable
private fun pineName(config: IndicatorConfig, run: ChartPineRun?): String =
    run?.title?.takeIf { it.isNotBlank() } ?: remember(config.pineSource) { config.indicatorTitle() }

@Composable
internal fun PineChartNotice(configs: List<IndicatorConfig>, active: Set<String>,
    runs: Map<String, ChartPineRun>, onOpen: () -> Unit) {
    val failed = configs.filter { it.id in active && runs[it.id]?.error != null }
    val config = failed.firstOrNull() ?: configs.firstOrNull { it.id in active && runs[it.id]?.result == null } ?: return
    val run = runs[config.id]
    val error = run?.error
    if (error == null) {
        // Avoid flashing a notice when a local script resolves within a few frames.
        var delayed by remember(config.id, config.pineSource) { mutableStateOf(false) }
        LaunchedEffect(config.id, config.pineSource) { delay(300); delayed = true }
        if (!delayed) return
    }
    var dismissed by remember(config.id, config.pineSource, failed.map { it.id to runs[it.id]?.error }) { mutableStateOf(false) }
    if (dismissed) return
    val name = pineName(config, run)
    val ink = if (error == null) TradingColors.Accent else MaterialTheme.colorScheme.error
    val more = if (failed.size > 1) "  +${failed.size - 1}" else ""
    val message = LocalLanguage.current.render(error ?: run?.pending ?: "编译中")
    Surface(Modifier.widthIn(max = 420.dp).fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = TradingColors.Surface, border = BorderStroke(1.dp, ink.copy(alpha = .45f)), shadowElevation = 4.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(onClick = onOpen)
                .testTag(if (error == null) "chart-pine-pending" else "chart-pine-error")
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(start = 12.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Icon(if (error == null) AppIcons.Info else AppIcons.ErrorOutline, null, Modifier.size(16.dp), tint = ink)
                androidx.compose.material3.Text("$name · $message$more", Modifier.weight(1f),
                    color = ink, style = MaterialTheme.typography.labelMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Icon(AppIcons.Analytics, "Pine 性能", Modifier.size(16.dp), tint = ink)
            }
            ActionIcon(AppIcons.Close, "关闭", "chart-pine-dismiss", Modifier.size(40.dp), iconSize = 18.dp,
                tint = TradingColors.Muted) { dismissed = true }
        }
    }
}

@Composable
internal fun PinePerformanceDialog(configs: List<IndicatorConfig>, active: Set<String>, runs: Map<String, ChartPineRun>,
    onEdit: ((String, String) -> Unit)?, onLogs: (() -> Unit)? = null, onDismiss: () -> Unit) {
    val colors = TradingColors
    val type = MaterialTheme.typography
    val language = LocalLanguage.current
    TradingFormDialog(onDismissRequest = onDismiss, modifier = Modifier.testTag("pine-performance-dialog"),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Icon(AppIcons.Analytics, null, Modifier.size(20.dp), tint = colors.Accent)
                Text("Pine 性能")
                Text(configs.size.toString(), style = type.labelLarge, color = colors.Muted)
            }
        }, text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("当前图表的计算耗时，不含行情等待和绘制。", style = type.bodySmall, color = colors.Muted)
                    Text("P95 取最近 64 次计算，主图和请求显示本次执行根数。", style = type.bodySmall, color = colors.Muted)
                }
                items(configs, key = { it.id }) { config ->
                    val run = runs[config.id]
                    val title = pineName(config, run)
                    val hidden = config.id !in active
                    val status = when {
                        run?.error != null -> "运行出错"
                        run == null && hidden -> "未启动"
                        run == null -> "编译中"
                        run.pending != null -> "等待中"
                        hidden -> "后台运行"
                        else -> "运行中"
                    }
                    val tint = when {
                        run?.error != null -> MaterialTheme.colorScheme.error
                        run?.result == null -> colors.Muted
                        hidden -> colors.Accent
                        else -> colors.Profit
                    }
                    Surface(Modifier.fillMaxWidth().testTag("pine-stats-${config.id}"), shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, colors.Border), color = colors.Surface) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                androidx.compose.material3.Text(title, Modifier.weight(1f), color = colors.Ink, style = type.titleSmall,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Box(Modifier.size(6.dp).background(tint, CircleShape))
                                Text(status, style = type.labelMedium, color = tint)
                                if (onEdit != null) ActionIcon(AppIcons.Tune, "指标设置", "pine-stats-edit-${config.id}",
                                    Modifier.size(32.dp), iconSize = 18.dp, tint = colors.Muted) {
                                    onDismiss()
                                    onEdit(config.id, title)
                                }
                            }
                            (run?.error ?: run?.pending)?.let { detail ->
                                Text(detail, Modifier.fillMaxWidth().testTag("pine-stats-detail-${config.id}"),
                                    color = tint, style = type.bodySmall)
                            }
                            Row(Modifier.fillMaxWidth().background(colors.Shell, MaterialTheme.shapes.small)
                                .padding(horizontal = 10.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Metric("首次计算", durationText(run?.firstNanos))
                                Metric("最近计算", durationText(run?.latestNanos))
                                Metric("历史根数", run?.candles?.size?.toString() ?: "—")
                            }
                            run?.statistics?.let { stats ->
                                val attempts = stats.hits + stats.misses
                                val hitRate = if (attempts == 0L) "—" else "${stats.hits * 100 / attempts}%"
                                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                    Metric("计算 P95", durationText(stats.p95Nanos))
                                    Metric("调度与准备", durationText(stats.waitNanos))
                                    Metric("主图 / 请求", "${stats.chartBars} / ${stats.targetBars}")
                                }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                    Metric("目标缓存命中率", hitRate)
                                    Metric("累计淘汰", stats.evictions.toString())
                                    Metric("本次分配", stats.allocatedBytes?.let { "${(it + 512) / 1024} KiB" } ?: "—")
                                }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                    Metric("本次执行", stats.reason)
                                    Metric("请求计算", durationText(stats.targetNanos))
                                    Metric("条目 / 估算占用", "${stats.cacheSize} / ${stats.estimatedBytes / 1024} KiB")
                                }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                    Metric("累计延迟命中 / 续算", "${stats.delayedHits} / ${stats.resumed}")
                                    Metric("本次共享命中", stats.sharedHits.toString())
                                    Metric("最近未命中", stats.cacheMiss.ifEmpty { "—" })
                                }
                            }
                            val labels = remember(run?.requests, run?.crossRequests, language) { run?.feedLabels(language).orEmpty() }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("跨周期请求", color = colors.Muted, style = type.bodySmall)
                                Text(labels.joinToString("  ·  ").ifEmpty { "—" }, Modifier.weight(1f),
                                    color = colors.Ink, style = type.bodySmall)
                            }
                        }
                    }
                }
            }
        }, dismissButton = onLogs?.let { open ->
            { DialogActionButton(open, Modifier.testTag("pine-performance-logs")) { Text("Pine 日志") } }
        }, confirmButton = { DialogActionButton(onDismiss, Modifier.testTag("pine-performance-close")) { Text("关闭") } })
}

@Composable
private fun RowScope.Metric(label: String, value: String) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = TradingColors.Muted, style = MaterialTheme.typography.labelSmall)
        Text(value, color = TradingColors.Ink, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
    }
}
