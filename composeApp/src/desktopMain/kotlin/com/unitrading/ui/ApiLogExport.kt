package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.UiLanguage
import com.unitrading.tradovate.ApiLogRow
import com.unitrading.tradovate.ApiLogSnapshot
import com.unitrading.tradovate.ApiRequestLog
import kotlinx.coroutines.*
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Composable
internal fun DesktopApiExportRow(choose: ((String) -> File?)? = null) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val title = if (english) "Export Tradovate API log" else "导出 Tradovate API 日志"
    val hint = if (english) "All logins since launch · Last 20,000 requests · Redacted ZIP"
        else "本次启动以来所有登录 · 最近 20,000 条请求 · 脱敏 ZIP"
    var busy by remember { mutableStateOf(false) }
    var status by remember(english) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    SettingsRow(title, status ?: hint, AppIcons.Download, "settings-export-api-log", {
        if (busy) return@SettingsRow
        busy = true
        scope.launch {
            try {
                val file = if (choose == null) withContext(Dispatchers.IO) { apiLogDestination() }
                    else awaitLogDestination(title, choose) ?: return@launch
                status = if (english) "Exporting…" else "正在导出…"
                val n = withContext(Dispatchers.IO) { exportApiLog(file, ApiRequestLog.snapshot()) }
                status = (if (english) "Exported $n requests" else "已导出 $n 条请求") + "\n" + file.absolutePath
            } catch (e: CancellationException) {
                throw e
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                status = if (english) "File exists. Choose a new name." else "文件已存在，请换一个文件名"
            } catch (_: Exception) {
                status = if (english) "Export failed. Check the folder and disk space." else "导出失败，请检查目录权限和磁盘空间"
            } finally { busy = false }
        }
    }, enabled = !busy)
}

// Only for callers supplying a custom destination. The production path never enters a nested AWT loop.
internal suspend fun awaitLogDestination(title: String, choose: (String) -> File?): File? =
    suspendCancellableCoroutine { result ->
        java.awt.EventQueue.invokeLater {
            if (result.isActive) result.resumeWith(runCatching { choose(title) })
        }
    }

internal fun apiLogDestination(home: String = System.getProperty("user.home")): File {
    require(home.isNotBlank() && File(home).isAbsolute)
    val dir = File(home).resolve("UniTrading").resolve("Logs")
    Files.createDirectories(dir.toPath())
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
    return dir.resolve("UniTrading-API-$stamp-${java.util.UUID.randomUUID().toString().take(8)}.zip")
}

internal fun exportApiLog(file: File, snapshot: ApiLogSnapshot): Int {
    val target = file.toPath().toAbsolutePath()
    val temp = Files.createTempFile(target.parent, ".ut-api-", ".tmp")
    try {
        Files.newOutputStream(temp).buffered().use { writeApiArchive(it, snapshot) }
        Files.move(temp, target)
        return snapshot.requests.size
    } finally { Files.deleteIfExists(temp) }
}

internal fun writeApiArchive(stream: OutputStream, snapshot: ApiLogSnapshot) {
    val rows = snapshot.requests
    ZipOutputStream(stream).use { zip ->
        fun csv(name: String, header: String, write: ((String) -> Unit) -> Unit) {
            zip.putNextEntry(ZipEntry(name))
            val out = zip.bufferedWriter(Charsets.UTF_8)
            out.write("\uFEFF$header\r\n")
            write { out.write(it); out.write("\r\n") }
            out.flush()
            zip.closeEntry()
        }
        csv("requests.csv", "sequence,sent_utc,group,transport,endpoint,source,chart,retry,status,response,elapsed_ms") { line ->
            for (r in rows) line(listOf(r.number, Instant.ofEpochMilli(r.epochMs), r.group ?: "", r.transport, r.route,
                r.source, r.chart, if (r.retry) 1 else 0, r.status ?: "", r.result, r.elapsedMs ?: "").joinToString(","))
        }
        fun stats(items: List<ApiLogRow>): String {
            val ms = items.mapNotNull { it.elapsedMs }.sorted()
            val p95 = if (ms.isEmpty()) "" else ms[(ms.size * 95 - 1) / 100].toString()
            return listOf(items.size, items.count { it.retry }, items.count { it.status == 429 },
                items.count { "PENALTY" in it.result }, items.count { it.result == "TIMEOUT" },
                items.count { it.result == "CANCELLED" }, items.count { it.result == "PENDING" }, p95).joinToString(",")
        }
        val columns = "requests,retries,status_429,penalties,timeouts,cancelled,pending,p95_ms"
        csv("endpoints.csv", "transport,endpoint,source,$columns") { line ->
            rows.groupBy { "${it.transport},${it.route},${it.source}" }.entries.sortedByDescending { it.value.size }
                .forEach { (key, items) -> line("$key,${stats(items)}") }
        }
        csv("minutes.csv", "minute_utc,rest,ws,dryrun,$columns") { line ->
            rows.groupBy { it.epochMs / 60000 }.toSortedMap().forEach { (minute, items) ->
                val rest = items.count { it.transport == "REST" }
                val dry = items.count { it.route == "order/dryrun" }
                line("${Instant.ofEpochSecond(minute * 60)},$rest,${items.size - rest},$dry,${stats(items)}")
            }
        }
        zip.putNextEntry(ZipEntry("README.txt"))
        zip.write("""UniTrading · Tradovate API
本进程累计请求 / Since launch: ${snapshot.total}
本次导出 / Included: ${rows.size}
未包含（容量或并发快照边界）/ Not included: ${snapshot.total - rows.size}
requests.csv 是明细。endpoints.csv 按接口和来源降序统计。minutes.csv 使用 UTC 自然分钟。
按 REST / WS 主动发送尝试计数。重试与 dryrun 已包含在总数内，不重复相加。排队取消、缓存命中、心跳和推送不计入。
group 是进程内的匿名预算组。空白表示未绑定预算。含所有登录，不含上次运行保存的预算，不能直接等同底栏单登录滚动小时。
RESPONSE 仅指收到响应，不能作为订单成功或成交证明。PENDING 表示采样时未取得结果。
elapsed_ms 为传输层响应耗时，不含排队及图表后续数据。p95_ms 不含未完成请求。未识别接口归为 other。
Times are UTC. Retries and dry runs are subsets. Transport responses do not confirm order execution.
""".toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
