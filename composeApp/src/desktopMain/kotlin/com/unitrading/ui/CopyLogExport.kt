package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.*
import java.awt.Dialog
import java.awt.FileDialog
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
internal fun DesktopCopyExportRow(snapshot: () -> List<String>, choose: (String) -> File? = ::chooseCopyLog) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val title = if (english) "Export copy trading log" else "导出复制日志"
    val hint = if (english) "CSV · Last 250 local events · Includes account and order IDs"
        else "CSV · 最近 250 条本机记录 · 含账户和订单编号"
    var status by remember(english) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    SettingsRow(title, status ?: hint, AppIcons.Download, COPY_EXPORT_TAG, {
        if (busy) return@SettingsRow
        busy = true
        scope.launch {
            try {
                val events = snapshot()
                if (events.isEmpty()) {
                    status = if (english) "No copy trading activity to export" else "暂无可导出的复制日志"
                    return@launch
                }
                status = null
                val file = awaitLogDestination(title, choose) ?: return@launch
                status = if (english) "Exporting…" else "正在导出…"
                withContext(Dispatchers.IO) { exportCopyLog(file, events) }
                status = (if (english) "Exported ${events.size} events" else "已导出 ${events.size} 条复制记录") +
                    "\n" + file.absolutePath
            } catch (e: CancellationException) {
                throw e
            } catch (_: FileAlreadyExistsException) {
                status = if (english) "File exists. Choose a new name." else "文件已存在，请换一个文件名"
            } catch (_: Exception) {
                status = if (english) "Export failed. Check the folder and disk space." else "导出失败，请检查目录权限和磁盘空间"
            } finally { busy = false }
        }
    }, enabled = !busy)
}

private fun chooseCopyLog(title: String): File? {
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

private fun csvMessage(event: String): String {
    // Keep credentials from broker errors out of the file. Group names are user input.
    if (credential.containsMatchIn(event)) return "[redacted]"
    val line = event.replace('\r', ' ').replace('\n', ' ').replace("\"", "\"\"")
    val first = line.firstOrNull { !it.isWhitespace() && !it.isISOControl() && it != '\uFEFF' }
    return if (first != null && first in "=+-@") "'$line" else line
}

internal fun exportCopyLog(file: File, newestFirst: List<String>) {
    val target = file.toPath().toAbsolutePath()
    val temp = Files.createTempFile(target.parent, ".ut-copy-", ".tmp")
    try {
        Files.newBufferedWriter(temp, Charsets.UTF_8).use { out ->
            out.write("\uFEFFsequence,local_time,event\r\n")
            newestFirst.asReversed().forEachIndexed { index, row ->
                val prefix = timestamp.find(row)
                val time = prefix?.groupValues?.get(1).orEmpty()
                val event = row.drop(prefix?.value?.length ?: 0)
                out.write("${index + 1},\"$time\",\"${csvMessage(event)}\"\r\n")
            }
        }
        Files.move(temp, target)
    } finally { Files.deleteIfExists(temp) }
}
