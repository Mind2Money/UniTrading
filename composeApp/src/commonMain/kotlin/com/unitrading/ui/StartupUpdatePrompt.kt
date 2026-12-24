package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import com.unitrading.broker.BrokerRegistry
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.flow.first

/** One check per app runtime, including when the UI is recreated during a pending check. */
@Composable
internal fun StartupUpdatePrompt(runtime: TradingRuntime, updates: AppUpdates, busy: Boolean = false) {
    val release by runtime.startupUpdateRelease.collectAsState()
    val preferences by runtime.tradingPreferences.preferences.collectAsState()
    LaunchedEffect(runtime, updates) {
        if (!runtime.startupUpdateAttempted) {
            runtime.startupUpdateAttempted = true
            if (runtime.tradingPreferences.preferences.value.autoCheckUpdates && updates.check.value == UpdateCheck.Idle) {
                runtime.startupUpdateWaiting = true
                updates.checkNow()
            }
        }
        if (runtime.startupUpdateWaiting) {
            val result = updates.check.first { it != UpdateCheck.Idle && it != UpdateCheck.Checking }
            runtime.startupUpdateWaiting = false
            if (runtime.tradingPreferences.preferences.value.autoCheckUpdates && result is UpdateCheck.Available)
                runtime.startupUpdateRelease.value = result.release
        }
    }
    if (preferences.autoCheckUpdates) release?.let { current ->
        UpdateDialog(current, updates, runtime.registry, busy) { runtime.startupUpdateRelease.value = null }
    }
}

@Composable
internal fun UpdateDialog(release: AppRelease, updates: AppUpdates, registry: BrokerRegistry, busy: Boolean, dismiss: () -> Unit) {
    val progress by updates.progress.collectAsState()
    val block by rememberUpdateBlock(registry)
    val links = LocalUriHandler.current
    var started by rememberSaveable(release.version) { mutableStateOf(false) }
    val file = release.packageFile.takeUnless { updates.install == UpdateInstall.MANUAL }
    val reason = when {
        updates.install == UpdateInstall.MANUAL -> reviewText("请从发布页下载并安装这个版本。", "Download and install this version from the release page.")
        file == null -> reviewText("未找到可校验的安装包，请前往发布页。", "No verifiable package available. Visit the release page.")
        busy -> reviewText("请先完成当前交易操作。", "Finish the current trading action first.")
        else -> block?.let(::blockText)
    }
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        UpdatePanel(release, updates.currentVersion, updates.install, progress, reason, started,
            dismiss = dismiss, open = { dismiss(); runCatching { links.openUri(release.pageUrl) } },
            cancel = { updates.cancel(); started = false },
            proceed = {
                if (file != null && !busy && registry.updateBlock() == null && !updates.progress.value.isWorking) {
                    started = true
                    if ((updates.progress.value as? UpdateProgress.Ready)?.version == file.version) updates.finish()
                    else updates.start(file)
                }
            })
    }
}

/** Only render the chosen language's release bullets. Never render remote HTML, images or clickable Markdown. */
internal fun releaseHighlights(notes: String, english: Boolean): List<String> {
    val lines = notes.lineSequence().map { it.trim() }.toList()
    val heading = if (english) "English" else "简体中文"
    val start = lines.indexOfFirst { it.startsWith('#') && it.trimStart('#', ' ').equals(heading, true) }
    if (start < 0 && lines.any { it.startsWith('#') }) return emptyList()
    return lines.asSequence().drop(start + 1).takeWhile { !it.startsWith('#') }
        .filter { it.startsWith("- ") || it.startsWith("* ") }
        .map { it.drop(2).trim().replace("**", "").replace("`", "") }
        .filter { it.isNotBlank() && "http" !in it && '<' !in it }
        .take(3).map { it.take(240) }.toList()
}

@Composable
internal fun UpdatePanel(
    release: AppRelease, current: String, install: UpdateInstall, progress: UpdateProgress,
    reason: String?, started: Boolean, dismiss: () -> Unit, open: () -> Unit, cancel: () -> Unit, proceed: () -> Unit,
) {
    val colors = TradingColors
    val version = release.version
    val desktop = install == UpdateInstall.RESTART
    val file = release.packageFile.takeUnless { install == UpdateInstall.MANUAL }
    val ready = (progress as? UpdateProgress.Ready)?.takeIf { it.version == version }
    val failed = (progress as? UpdateProgress.Failed)?.takeIf { it.version == version }
    val download = progress as? UpdateProgress.Downloading
    val working = progress.isWorking
    val tone = when {
        failed != null -> colors.Loss
        ready != null -> colors.Profit
        else -> colors.Accent
    }
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val highlights = remember(release.notes, english) { releaseHighlights(release.notes, english) }
    val title = when {
        ready != null -> reviewText("更新已就绪", "Update ready")
        failed != null -> reviewText("更新未完成", "Update interrupted")
        progress is UpdateProgress.Preparing -> reviewText("正在校验更新", "Verifying update")
        progress is UpdateProgress.Restarting -> reviewText("正在重启并更新", "Restarting to update")
        download != null -> transferTitle(download)
        else -> reviewText("发现新版本 $version", "New version $version")
    }
    val stamp = "v" + current.removePrefix("v")
    Surface(Modifier.padding(12.dp).widthIn(max = 486.dp).fillMaxWidth()
        .testTag(if (started || working) "startup-update-progress" else "startup-update-dialog"),
        shape = RoundedCornerShape(18.dp), color = colors.Surface, contentColor = colors.Ink,
        border = BorderStroke(1.dp, colors.Border)) {
        Column {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(22.dp, 20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).background(tone.copy(alpha = .11f), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                        Icon(when {
                            ready != null -> AppIcons.CheckCircle
                            failed != null -> AppIcons.ErrorOutline
                            working -> AppIcons.Sync
                            else -> AppIcons.Download
                        }, null, Modifier.size(26.dp), tint = tone)
                    }
                    Spacer(Modifier.width(13.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(title, fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (!working && failed == null && ready == null)
                            reviewText("UniTrading   ·   当前版本 $stamp", "UniTrading   ·   Current $stamp")
                            else "UniTrading   ·   $stamp   →   $version", color = colors.Muted, fontSize = 13.sp)
                    }
                    IconButton(dismiss, Modifier.size(34.dp)) {
                        Icon(AppIcons.Close, reviewText("关闭", "Close"), Modifier.size(18.dp), tint = colors.Muted)
                    }
                }

                when {
                    working -> TransferPanel(download, file?.bytes, cancel)
                    ready != null -> {
                        val bytes = ready.incrementalBytes
                        if (bytes != null && file != null) {
                            Surface(shape = RoundedCornerShape(12.dp), color = tone.copy(alpha = .07f)) {
                                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(reviewText("实际下载", "Downloaded"), fontSize = 12.sp, color = colors.Muted)
                                        Text(megabytes(bytes), fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(reviewText("节省流量", "Data saved"), fontSize = 12.sp, color = colors.Muted)
                                        Text(megabytes(file.bytes - bytes), fontWeight = FontWeight.SemiBold, fontSize = 19.sp, color = tone)
                                    }
                                }
                            }
                        }
                    }
                    failed != null -> Text(failureText(failed.code), color = tone, fontSize = 14.sp)
                    else -> {
                        if (highlights.isNotEmpty()) {
                            Column(Modifier.fillMaxWidth().background(colors.Shell, RoundedCornerShape(12.dp)).padding(15.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(reviewText("本次更新", "What’s new"), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                highlights.forEach { item ->
                                    Row {
                                        Box(Modifier.padding(top = 8.dp).size(5.dp).background(colors.Accent, CircleShape))
                                        Spacer(Modifier.width(10.dp))
                                        Text(item, fontSize = 13.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        if (file != null) {
                            val size = megabytes(file.bytes)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (file.index != null) {
                                    Text(reviewText("优先增量更新", "Incremental preferred"), fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp, color = colors.Accent, modifier = Modifier.weight(1f))
                                }
                                Text(reviewText("完整包  $size", "Full package  $size"), color = colors.Muted, fontSize = 13.sp)
                            }
                        }
                    }
                }
                val hint = when {
                    working && progress !is UpdateProgress.Restarting -> reviewText("可在设置中查看更新进度。", "You can follow progress in Settings.")
                    working -> null
                    reason != null -> reason
                    ready != null && desktop -> reviewText("校验已通过。重启前请保存布局，确认交易连接可以断开。", "Verified. Save your layout and check that it’s safe to disconnect.")
                    ready != null -> reviewText("校验已通过，点击安装以继续。", "Verified. Choose Install to continue.")
                    desktop -> reviewText("下载并校验完成后，需再次确认才会重启。", "You’ll confirm the restart after the download is verified.")
                    else -> null
                }
                hint?.let { Text(it, fontSize = 13.sp, lineHeight = 19.sp, color = if (!working && reason != null) colors.Caution else colors.Muted) }
            }
            HorizontalDivider(color = colors.Border)
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!working && file != null) {
                    TextButton(open, Modifier.weight(1f).testTag("startup-update-open"), contentPadding = PaddingValues(horizontal = 6.dp)) {
                        Text(reviewText("查看更新说明", "Release notes"), color = colors.Accent, fontSize = 13.sp)
                        Spacer(Modifier.width(5.dp))
                        Icon(AppIcons.OpenInNew, null, Modifier.size(14.dp), tint = colors.Accent)
                        Spacer(Modifier.weight(1f))
                    }
                } else Spacer(Modifier.weight(1f))
                TextButton(dismiss, Modifier.testTag("startup-update-later")) {
                    Text(if (working) reviewText("收起", "Hide") else reviewText("稍后", "Later"), color = colors.Muted, fontSize = 14.sp)
                }
                if (!working) {
                    val manual = file == null
                    Button(if (manual) open else proceed, enabled = manual || reason == null,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.Brand, contentColor = colors.OnBrand),
                        shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(18.dp, 10.dp),
                        modifier = Modifier.testTag(if (manual) "startup-update-open" else "startup-update-install")) {
                        Text(when {
                            manual -> reviewText("前往下载", "Get update")
                            ready != null && desktop -> reviewText("重启并更新", "Restart and update")
                            ready != null -> reviewText("安装", "Install")
                            failed != null -> reviewText("重试", "Retry")
                            desktop -> reviewText("下载更新", "Download update")
                            else -> reviewText("立即更新", "Update now")
                        }, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferPanel(download: UpdateProgress.Downloading?, full: Long?, cancel: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("update-progress"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (download == null || download.mode == TransferMode.CHECKING_FILES || download.total <= 0) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = TradingColors.Accent)
        } else {
            val fraction = (download.received.toFloat() / download.total).coerceIn(0f, 1f)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${megabytes(download.received)} / ${megabytes(download.total)}", Modifier.weight(1f), fontSize = 14.sp)
                Text("${(fraction * 100).toInt()}%", color = TradingColors.Accent, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
            LinearProgressIndicator({ fraction }, Modifier.fillMaxWidth().height(6.dp), color = TradingColors.Accent, trackColor = TradingColors.Border)
        }
        if (download != null) Row(verticalAlignment = Alignment.CenterVertically) {
            val info = when (download.mode) {
                TransferMode.INCREMENTAL -> full?.let { reviewText("预计节省 ${megabytes(it - download.total)}", "Saving ${megabytes(it - download.total)}") }
                TransferMode.CHECKING_FILES -> reviewText("正在比对本机文件", "Comparing installed files")
                TransferMode.FALLBACK -> reviewText("增量更新不可用，已切换至完整包。", "Incremental unavailable. Using the full package.")
                else -> null
            }
            Text(info.orEmpty(), Modifier.weight(1f), fontSize = 13.sp, color = TradingColors.Muted)
            TextButton(cancel, Modifier.testTag("update-cancel")) { Text(reviewText("取消", "Cancel"), color = TradingColors.Loss) }
        }
    }
}
