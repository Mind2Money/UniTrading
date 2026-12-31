package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import java.io.File
import java.nio.file.FileAlreadyExistsException
import kotlinx.coroutines.*

/** Export exactly the filtered snapshot at click time, including expanded and collapsed child orders. */
internal fun exportHistory(file: File, tab: Int, rows: HistoryRows) {
    if (tab == 3) return exportCopyEvents(file, rows.events)
    writeCopyCsv(file) { out ->
        out.write("\uFEFF")
        fun line(vararg values: Any?) {
            out.write(values.joinToString(",") {
                when (it) {
                    is Number -> it.toString()
                    null -> ""
                    else -> "\"" + csvMessage(it.toString()) + "\""
                }
            } + "\r\n")
        }
        when (tab) {
            0 -> {
                line("local_time", "leader_broker", "leader_account", "leader_order_id", "leader_fill_ids", "contract",
                    "side", "action", "leader_lots", "leader_price", "follower_broker", "follower_account", "child_order_id",
                    "filled_lots", "requested_lots", "average_price", "last_drift_ticks", "latency_ms", "result", "message")
                for (o in rows.orders) for (leg in o.legs) {
                    val r = leg.receipt
                    line(o.time.localCopyTime(), o.key.leader?.broker, o.key.leader?.account, o.id, o.key.fills.joinToString(" "),
                        o.symbol, o.side, o.operation, o.source?.lotsHundredths?.contracts(), o.price, leg.account?.broker,
                        leg.account?.account, leg.order, r?.cumulative?.contracts(), r?.requested?.contracts(), leg.price,
                        leg.drift, r?.latencyMs, when { leg.filled -> "FILLED"; r == null -> "SKIP"; else -> "PARTIAL" },
                        leg.events.first().message)
                }
            }
            1 -> {
                line("broker", "account", "contract", "net_lots", "target_lots", "entry", "last", "stop", "target",
                    "floating_usd", "needs_review")
                for (p in rows.positions) {
                    val prices = p.pos.prices
                    line(p.key.broker, p.key.account, p.symbol, p.pos.net.toBigDecimal().movePointLeft(2),
                        p.target?.toBigDecimal()?.movePointLeft(2), prices?.entry, prices?.last, prices?.stop, prices?.target,
                        prices?.floating?.toBigDecimal()?.movePointLeft(6), p.issue)
                }
            }
            2 -> {
                line("order_id", "broker", "account", "contract", "type", "side", "remaining_lots", "price", "local_time")
                for ((key, order) in rows.pending) line(order.id, key.broker, key.account, order.symbol, order.role,
                    order.side, order.remaining.contracts(), order.price, order.at.takeIf { it > 0L }?.localCopyTime())
            }
        }
    }
}

@Composable
internal fun HistoryExport(tab: Int, rows: HistoryRows, loading: Boolean) {
    val c = LocalWorkbenchPalette.current
    val t = copyWords()
    val title = t("导出筛选结果 CSV", "Export filtered CSV")
    val hint = if (loading) t("历史日志加载中", "Loading history") else title
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    DesktopHint(hint) {
        Box(Modifier.size(25.dp, 30.dp).testTag("copy-group-export").clickable(role = Role.Button,
            enabled = !busy && !loading, onClickLabel = hint) {
            if (rows.count == 0) status = t("没有可导出的记录", "No records to export")
            else {
                busy = true
                scope.launch {
                    try {
                        val file = awaitLogDestination(title, ::chooseCopyLog) ?: return@launch
                        withContext(Dispatchers.IO) { exportHistory(file, tab, rows) }
                        status = t("已导出", "Exported") + "\n" + file.absolutePath
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: FileAlreadyExistsException) {
                        status = t("文件已存在，请换一个文件名", "File exists. Choose a new name.")
                    } catch (_: Exception) {
                        status = t("导出失败，请检查目录权限和磁盘空间", "Export failed. Check the folder and disk space.")
                    } finally { busy = false }
                }
            }
        }, contentAlignment = Alignment.Center) {
            WorkbenchIcon("download", if (loading || busy) c.dim else c.sub, 18.dp)
        }
    }
    status?.let { result ->
        TradingFormDialog(onDismissRequest = { status = null }, title = { Text(title) },
            text = { Text(result) }, confirmButton = {
                DialogActionButton({ status = null }) { Text(t("关闭", "Close")) }
            })
    }
}
