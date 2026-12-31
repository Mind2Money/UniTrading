package com.unitrading.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import com.unitrading.app.CopyEvent
import com.unitrading.app.UiLanguage
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

@Composable
internal fun DesktopCopyExportRow(snapshot: () -> List<String>, archive: (() -> List<CopyEvent>)? = null,
                                  compact: Boolean = false, loading: Boolean = false,
                                  choose: (String) -> File? = ::chooseCopyLog) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val loadingText = if (english) "Loading history…" else "加载历史日志中…"
    val title = if (english) "Export copy trading log" else "导出复制日志"
    val hint = if (english) "CSV · Retained local events · Includes account and order IDs"
        else "CSV · 本机保留记录 · 含账户和订单编号"
    var status by remember(english) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun export() {
        if (busy || loading) return
        busy = true
        scope.launch {
            try {
                val entries = archive?.invoke().orEmpty()
                val events = if (entries.isEmpty()) snapshot() else emptyList()
                val total = entries.size + events.size
                if (total == 0) {
                    status = if (english) "No copy trading activity to export" else "暂无可导出的复制日志"
                    return@launch
                }
                status = null
                val file = awaitLogDestination(title, choose) ?: return@launch
                status = if (english) "Exporting…" else "正在导出…"
                withContext(Dispatchers.IO) {
                    if (entries.isNotEmpty()) exportCopyEvents(file, entries) else exportCopyLog(file, events)
                }
                status = (if (english) "Exported $total events" else "已导出 $total 条复制记录") +
                    "\n" + file.absolutePath
            } catch (e: CancellationException) {
                throw e
            } catch (_: FileAlreadyExistsException) {
                status = if (english) "File exists. Choose a new name." else "文件已存在，请换一个文件名"
            } catch (_: Exception) {
                status = if (english) "Export failed. Check the folder and disk space." else "导出失败，请检查目录权限和磁盘空间"
            } finally { busy = false }
        }
    }
    if (compact) {
        CopyButton(if (loading) loadingText else if (english) "Export CSV" else "导出 CSV", CopyGlyph.Download, "copy-group-export",
            enabled = !busy && !loading, padding = 5.dp, onClick = ::export)
        status?.let { result ->
            TradingFormDialog(onDismissRequest = { status = null }, title = { Text(title) },
                text = { Text(result) }, confirmButton = {
                    DialogActionButton({ status = null }) { Text(if (english) "Close" else "关闭") }
                })
        }
    } else SettingsRow(title, if (loading) loadingText else status ?: hint, AppIcons.Download,
        COPY_EXPORT_TAG, ::export, enabled = !busy && !loading)
}

internal fun chooseCopyLog(title: String): File? {
    val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
    val dialog = if (owner is Dialog) FileDialog(owner, title, FileDialog.SAVE)
        else FileDialog(owner as? Frame, title, FileDialog.SAVE)
    return try {
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
        dialog.file = "UniTrading-Copy-$stamp.csv"
        dialog.isVisible = true
        dialog.file?.let { File(dialog.directory, if (it.endsWith(".csv", true)) it else "$it.csv") }
    } finally { dialog.dispose() }
}

// Older entries omitted the year. Preserve their local timestamps without guessing a date.
private val timestamp = Regex("""^((?:\d{4}-)?\d{2}-\d{2} \d{2}:\d{2}:\d{2}(?:\.\d+)?)  """)
private val credential = Regex(
    """(?i)bearer\s+|eyJ[\w.-]{12,}|(?:password|passwd|secret|token|authorization|cookie|api[_-]?key|密码|密钥)["'\s]*[:=：]"""
)

internal fun csvMessage(event: String): String {
    // Keep credentials from broker errors out of the file. Group names are user input.
    if (credential.containsMatchIn(event)) return "[redacted]"
    val line = event.replace('\r', ' ').replace('\n', ' ').replace("\"", "\"\"")
    val first = line.firstOrNull { !it.isWhitespace() && !it.isISOControl() && it != '\uFEFF' }
    return if (first != null && first in "=+-@") "'$line" else line
}

internal fun exportCopyEvents(file: File, records: List<CopyEvent>) {
    writeCopyCsv(file) { out ->
        out.write("\uFEFFsequence,local_time,event,kind,group_id,broker,account,contract,master_fill,child_fill,order_id," +
            "filled_lots,requested_lots,latency_ms,quota_ms,queue_ms,ack_ms,fill_ms,adverse_ticks,channel,action,skip_reason,master_fill_ids,fill_quantity,fill_price\r\n")
        records.asReversed().forEachIndexed { index, e ->
            val r = e.receipt
            val prefix = timestamp.find(e.line)
            val text = listOf(prefix?.groupValues?.get(1).orEmpty(), e.line.drop(prefix?.value?.length ?: 0),
                e.kind.name, e.group, e.account?.broker, e.account?.account, e.symbol, e.masterFill, r?.childFill, r?.orderId)
            val numbers = listOf(r?.cumulative?.div(100), r?.requested?.div(100), r?.latencyMs, r?.quotaMs, r?.queueMs,
                r?.ackMs, r?.fillMs, r?.driftTicks)
            out.write((index + 1).toString() + "," + text.joinToString(",") { "\"" + csvMessage(it.orEmpty()) + "\"" } +
                "," + numbers.joinToString(",") { it?.toString().orEmpty() } + "," +
                listOf(e.channel, e.action?.name, e.reason?.name, e.sources.joinToString(" ")).joinToString(",") {
                    "\"" + csvMessage(it.orEmpty()) + "\""
                } + "," + r?.quantity?.div(100)?.toString().orEmpty() +
                ",\"" + csvMessage(r?.fillPrice.orEmpty()) + "\"\r\n")
        }
    }
}

internal fun exportCopyLog(file: File, newestFirst: List<String>) = writeCopyCsv(file) { out ->
    out.write("\uFEFFsequence,local_time,event\r\n")
    newestFirst.asReversed().forEachIndexed { index, row ->
        val prefix = timestamp.find(row)
        val time = prefix?.groupValues?.get(1).orEmpty()
        val event = row.drop(prefix?.value?.length ?: 0)
        out.write("${index + 1},\"$time\",\"${csvMessage(event)}\"\r\n")
    }
}

internal fun writeCopyCsv(file: File, write: (java.io.BufferedWriter) -> Unit) {
    val target = file.toPath().toAbsolutePath()
    val temp = Files.createTempFile(target.parent, ".ut-copy-", ".tmp")
    try {
        Files.newBufferedWriter(temp, Charsets.UTF_8).use(write)
        Files.move(temp, target)
    } finally { Files.deleteIfExists(temp) }
}
