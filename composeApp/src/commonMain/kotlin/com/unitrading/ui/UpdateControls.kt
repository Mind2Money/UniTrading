package com.unitrading.ui

import androidx.compose.foundation.layout.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.BrokerRegistry
import com.unitrading.chart.dateTime
import kotlinx.coroutines.delay

internal val UpdateProgress.isWorking: Boolean
    get() = this is UpdateProgress.Downloading || this is UpdateProgress.Preparing || this is UpdateProgress.Restarting

@Composable
internal fun rememberUpdateBlock(registry: BrokerRegistry): State<UpdateBlock?> =
    produceState(registry.updateBlock(), registry) {
        // Positions span every account of every broker with no single flow to observe.
        while (true) { value = registry.updateBlock(); delay(1_000) }
    }

/** Version, manual update check and, where supported, an explicit update action. */
@Composable
internal fun AppUpdateRows(updates: AppUpdates, registry: BrokerRegistry, busy: Boolean) {
    val check by updates.check.collectAsState()
    val checkedAt by updates.checkedAtMs.collectAsState()
    val progress by updates.progress.collectAsState()
    val block by rememberUpdateBlock(registry)
    val links = LocalUriHandler.current
    val release = (check as? UpdateCheck.Available)?.release
    val available = release?.packageFile
    val working = progress.isWorking
    val restarts = updates.install == UpdateInstall.RESTART
    val manual = updates.install == UpdateInstall.MANUAL
    val canProceed = block == null && !busy

    var requested by remember(updates) { mutableStateOf(false) }
    var prompt by remember(updates) { mutableStateOf<AppRelease?>(null) }
    LaunchedEffect(check, requested) {
        if (requested && check != UpdateCheck.Checking && check != UpdateCheck.Idle) {
            requested = false
            prompt = release
        }
    }
    prompt?.let { UpdateDialog(it, updates, registry, busy) { prompt = null } }
    SettingsRow("检查更新", "当前版本 ${updates.currentVersion} · ${checkText(check, manual)}", AppIcons.Sync, "update-check", { updates.checkNow(); requested = true },
        enabled = check != UpdateCheck.Checking && !working)
    checkedAt?.takeIf { check != UpdateCheck.Checking }?.let { UpdateNote("检查时间 ${dateTime(it)} UTC", "update-checked-at", TradingColors.Muted) }
    if (restarts && (available != null || working || progress is UpdateProgress.Ready)) {
        UpdateNote(reviewText("回放数据 · 待检查", "Replay data · Not verified"), "update-replay-status", TradingColors.Muted)
        if (progress is UpdateProgress.Ready) ReviewNote(reviewText(
            "校验完成。请先保存布局并核对交易连接，稍后也可在这里重启。",
            "Verified. Save layouts and check trading connections. You can restart here later."), TradingColors.Accent)
    }
    when (val current = progress) {
        is UpdateProgress.Downloading -> UpdateWorkRow("${transferTitle(current)} ${current.version}", if (current.mode == TransferMode.CHECKING_FILES) null else "${megabytes(current.received)} / ${megabytes(current.total)}" +
            if (restarts && current.total > 0) "  ·  ${(100.0 * current.received / current.total + .5).toInt().coerceIn(0, if (current.received < current.total) 99 else 100)}%" else "",
            if (current.mode == TransferMode.CHECKING_FILES) null else current.received.toFloat() / current.total.coerceAtLeast(1L), updates::cancel)
        is UpdateProgress.Preparing -> UpdateWorkRow("正在校验 ${current.version}", null, null, null)
        is UpdateProgress.Restarting -> UpdateWorkRow("正在重启并更新到 ${current.version}", null, null, null)
        is UpdateProgress.Ready -> SettingsRow(if (restarts) "重启并更新到 ${current.version}" else "安装 ${current.version}",
            if (current.incrementalBytes != null) reviewText("已校验 · 增量下载 ${megabytes(current.incrementalBytes)}", "Verified · Downloaded ${megabytes(current.incrementalBytes)}")
            else if (restarts) "已下载并校验" else "已下载并校验，点击打开系统安装界面", AppIcons.Download, "update-finish", updates::finish, enabled = canProceed)
        else -> available?.let { file ->
            SettingsRow(if (restarts && progress is UpdateProgress.Failed) reviewText("重新下载 ${file.version}", "Retry download ${file.version}") else "更新到 ${file.version}",
                if (file.index != null) reviewText("优先增量更新 · 完整包 ${megabytes(file.bytes)}", "Incremental preferred · Full package ${megabytes(file.bytes)}")
                else "下载 ${megabytes(file.bytes)}，校验后${if (restarts) reviewText("等待确认重启", "confirm before restarting") else "由系统安装"}", AppIcons.Download,
                "update-install", { updates.start(file) }, enabled = canProceed)
        }
    }
    val waiting = progress is UpdateProgress.Ready || (available != null && !working)
    val note = when {
        waiting -> block?.let(::blockText)
        release != null && manual -> "这种运行方式不能在应用内更新，请到发布页下载新版本。"
        release != null && available == null -> "这个版本没有可核实的安装包，请到发布页手动下载。"
        else -> null
    }
    note?.let { UpdateNote(it, "update-blocked", TradingColors.Muted) }
    when (val current = progress) {
        is UpdateProgress.Failed -> UpdateNote("更新到 ${current.version} 未完成：${failureText(current.code)}", "update-failure", TradingColors.Loss)
        is UpdateProgress.Installed -> UpdateNote("已更新到 ${current.version}。", "update-installed", TradingColors.Muted)
        else -> {}
    }
    release?.let {
        SettingsRow(if (available == null) "前往下载 ${it.version}" else "发布页", "查看 ${it.version} 更新说明或手动下载", AppIcons.OpenInNew, "update-release-page", { runCatching { links.openUri(it.pageUrl) } })
    }
    SettingsRow("更新日志", "在 GitHub 查看各版本的更新内容", WorkspaceIcons.changelog, "update-changelog", { runCatching { links.openUri(ReleasePages) } })
    UpdateNote("自动检查只读取 GitHub 公开发布信息，不发送账户数据；下载和安装需手动操作。", "update-privacy", TradingColors.Muted)
}

@Composable
private fun UpdateWorkRow(title: String, detail: String?, fraction: Float?, onCancel: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("update-progress"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                detail?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TradingColors.Muted) }
            }
            onCancel?.let { TextButton(it, Modifier.testTag("update-cancel")) { Text("取消") } }
        }
        if (fraction != null) LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun UpdateNote(text: String, tag: String, color: androidx.compose.ui.graphics.Color) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag(tag), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
internal fun transferTitle(download: UpdateProgress.Downloading) = when (download.mode) {
    TransferMode.CHECKING_FILES -> reviewText("正在检查本地文件", "Checking local files")
    TransferMode.INCREMENTAL -> reviewText("正在下载增量更新", "Downloading changes")
    TransferMode.FALLBACK -> reviewText("已切换到完整包", "Downloading full package")
    TransferMode.FULL -> reviewText("正在下载", "Downloading")
}

internal fun megabytes(bytes: Long): String {
    if (bytes in 1..104857) return "${(bytes + 1023) / 1024} KB"
    val tenths = bytes * 10 / (1L shl 20)
    return "${tenths / 10}.${tenths % 10} MB"
}

/** From source the version number says nothing about how recent the checkout is, so [manual] runs do not claim to be current. */
private fun checkText(check: UpdateCheck, manual: Boolean): String = when (check) {
    UpdateCheck.Idle -> "尚未检查"
    UpdateCheck.Checking -> "正在检查…"
    is UpdateCheck.Current -> if (manual) "没有更高的正式版本" else "已是最新版本"
    is UpdateCheck.Ahead -> "高于最新正式版 ${check.latest}"
    is UpdateCheck.Available -> "发现新版本 ${check.release.version}"
    is UpdateCheck.Failed -> when (check.code) {
        "UPDATE_RATE_LIMITED" -> "GitHub 暂时限流，请稍后再试"
        "UPDATE_NOT_PUBLIC" -> "未找到已发布的版本"
        "UPDATE_INVALID" -> "更新信息无法核实，未使用返回内容"
        else -> "暂时无法检查，请确认网络后重试"
    }
}

internal fun blockText(block: UpdateBlock): String = when (block) {
    UpdateBlock.OPEN_TRADES -> "账户有持仓或挂单时不能更新，请先平仓、撤单。"
    UpdateBlock.ACCOUNT_UNCONFIRMED -> "账户未连接或未同步完成，无法确认没有持仓和挂单，暂时不能更新。"
}

internal fun failureText(code: String): String = when (code) {
    "UPDATE_DOWNLOAD" -> "下载失败，请检查网络和磁盘空间后重试。"
    "UPDATE_CORRUPT" -> "下载的文件大小或 SHA-256 与发布信息不符，已丢弃。"
    "UPDATE_PACKAGE" -> "新版本校验未通过，当前版本没有改动。"
    "UPDATE_SIGNATURE" -> "安装包的签名与当前应用不同，系统不允许覆盖安装，需要卸载后手动安装。"
    "UPDATE_LOCATION" -> "程序所在文件夹无法写入，或磁盘空间不足。"
    "UPDATE_HANDOFF" -> "更新程序没有启动，当前版本没有改动。"
    "UPDATE_INSTALLER" -> "无法打开系统安装界面。"
    "UPDATE_FILES_BUSY" -> "程序文件被占用，当前版本没有改动。关闭占用的程序后重试。"
    "UPDATE_STILL_RUNNING" -> "旧版本没有及时退出，当前版本没有改动。"
    "UPDATE_TRADING_ACTIVE" -> "账户有持仓或挂单，或状态无法确认，没有开始更新。"
    else -> "请稍后重试。"
}
