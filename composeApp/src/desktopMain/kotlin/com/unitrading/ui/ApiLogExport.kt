package com.unitrading.ui

import androidx.compose.runtime.*
import com.unitrading.app.UiLanguage
import com.unitrading.broker.diagnostics.ApiBroker
import com.unitrading.broker.diagnostics.ApiLogRow
import com.unitrading.rithmic.RithmicCacheDiagnostics
import com.unitrading.broker.diagnostics.ApiLogSnapshot
import com.unitrading.broker.diagnostics.ApiRequestLog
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
    val title = if (english) "Export API log" else "导出 API 日志"
    val hint = if (english) "Tradovate / Rithmic · Last 20,000 requests since launch · Redacted ZIP"
        else "Tradovate / Rithmic · 本次启动以来最近 20,000 条请求 · 脱敏 ZIP"
    var busy by remember { mutableStateOf(false) }
    var status by remember(english) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    SettingsRow(title, status ?: hint, AppIcons.Download, API_LOG_EXPORT_TAG, {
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
        csv("requests.csv", "sequence,sent_utc,group,transport,endpoint,source,chart,retry,status,response,elapsed_ms,broker,plant,template_id,rp_code") { line ->
            for (r in rows) line(listOf(r.number, Instant.ofEpochMilli(r.epochMs), r.group ?: "", r.transport, r.route,
                r.source, r.chart, if (r.retry) 1 else 0, r.status ?: "", r.result, r.elapsedMs ?: "",
                r.broker, r.plant ?: "", r.templateId ?: "", r.rpCode ?: "").joinToString(","))
        }
        fun stats(items: List<ApiLogRow>): String {
            val ms = items.mapNotNull { it.elapsedMs }.sorted()
            val p95 = if (ms.isEmpty()) "" else ms[(ms.size * 95 - 1) / 100].toString()
            return listOf(items.size, items.count { it.retry }, items.count { it.status == 429 },
                items.count { "PENALTY" in it.result }, items.count { it.result == "TIMEOUT" },
                items.count { it.result == "CANCELLED" }, items.count { it.result == "PENDING" }, p95,
                items.count { it.result == "REMOTE_REJECT" || it.result == "BUSINESS_REJECT" },
                items.count { it.result == "NETWORK" }, items.count { it.result == "NO_DATA" }).joinToString(",")
        }
        val columns = "requests,retries,status_429,penalties,timeouts,cancelled,pending,p95_ms,rejected,network_errors,no_data"
        csv("endpoints.csv", "transport,endpoint,source,$columns,broker,plant,template_id") { line ->
            rows.groupBy { listOf(it.broker, it.plant, it.templateId, it.transport, it.route, it.source) }
                .values.sortedByDescending { it.size }.forEach { items ->
                    val r = items.first()
                    line("${r.transport},${r.route},${r.source},${stats(items)},${r.broker},${r.plant ?: ""},${r.templateId ?: ""}")
                }
        }
        csv("minutes.csv", "minute_utc,rest,ws,dryrun,$columns,broker") { line ->
            rows.groupBy { it.epochMs / 60000 to it.broker }.entries.sortedBy { it.key.first }.forEach { (key, items) ->
                val (minute, broker) = key
                val rest = items.count { it.transport == "REST" }
                val dry = items.count { it.route == "order/dryrun" }
                line("${Instant.ofEpochSecond(minute * 60)},$rest,${items.size - rest},$dry,${stats(items)},$broker")
            }
        }
        if (rows.any { it.broker == ApiBroker.RITHMIC }) {
            val events = RithmicCacheDiagnostics.csvRows()
            if (events.isNotEmpty()) csv("rithmic-candles.csv",
                "observed_ms,series,route,period_seconds,open_ms,event,evidence,changed_fields,count") { line ->
                events.forEach(line)
            }
        }
        val cache = snapshot.rithmicCache
        val hitRate = if (cache.lookups == 0L) "N/A" else "${cache.hits * 100 / cache.lookups}%"
        zip.putNextEntry(ZipEntry("README.txt"))
        zip.write("""UniTrading · Tradovate / Rithmic API
本进程累计请求 / Since launch: ${snapshot.total}
本次导出 / Included: ${rows.size}
未包含（容量或并发快照边界）/ Not included: ${snapshot.total - rows.size}
Rithmic 图表缓存（本进程累计）/ Chart cache since launch
lookups=${cache.lookups} hits=${cache.hits} hit_rate=$hitRate projections=${cache.projections}
history_requests=${cache.historyRequests} gap_requests=${cache.gapRequests}
每次加载主图原生时间序列时，有可用的已确认历史即记一次命中，仍可能补齐缺口。projections 是其中使用基础周期合成的次数。
history_requests 为实际发送的时间线和逐笔回放请求，含 Range。gap_requests 为其中增量接续、修正及当前周期回补请求。
requests.csv 是明细。endpoints.csv 按券商、服务、接口和来源统计。minutes.csv 按券商和 UTC 自然分钟统计。
按 REST / WS 主动发送尝试计数。重试与 dryrun 已包含在总数内。排队取消、缓存命中、合并的等待方、心跳和推送不计入。
broker 区分券商。group 是匿名的 TDV 预算组或 Rithmic 登录实例，独立网关查询可能留空。
导出包含本进程所有登录的最近 20,000 条请求，与底栏当前登录的滚动一小时统计口径不同。
status 仅记录 TDV 传输状态。Rithmic 的 plant、template_id 和 rp_code 分别表示服务、请求模板、协议返回码。
RESPONSE 仅指收到响应，不能作为订单成功或成交证明。PENDING 表示尚无结果，SENT 表示仅发送，NO_DATA 表示无数据。
elapsed_ms 为发送到终态的耗时，不含排队。p95_ms 不含未完成请求。未识别接口归为 other。
Times are UTC. Broker totals are separate. Retries and dry runs are subsets. Responses do not confirm order execution.
Rithmic uses WS. Its rp_code is a protocol code, independent of TDV status. SENT has no correlated response.
""".toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
