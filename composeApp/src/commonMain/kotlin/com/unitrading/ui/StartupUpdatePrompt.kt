package com.unitrading.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import kotlinx.coroutines.flow.first

/** One check per app runtime, including when the UI is recreated during a pending check. */
@Composable
internal fun StartupUpdatePrompt(runtime: TradingRuntime, updates: AppUpdates, busy: Boolean = false) {
    val release by runtime.startupUpdateRelease.collectAsState()
    val preferences by runtime.tradingPreferences.preferences.collectAsState()
    val links = LocalUriHandler.current
    var showProgress by rememberSaveable { mutableStateOf(false) }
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
    val current = release
    if (current != null && preferences.autoCheckUpdates) {
        val progress by updates.progress.collectAsState()
        val block by rememberUpdateBlock(runtime.registry)
        val file = current.packageFile.takeUnless { updates.install == UpdateInstall.MANUAL }
        val reason = when {
            updates.install == UpdateInstall.MANUAL -> "此运行方式请从发布页手动下载。"
            file == null -> "这个版本没有可核实的安装包，请从发布页下载。"
            busy -> "请先完成当前交易操作。"
            else -> block?.let(::blockText)
        }
        val ready = file != null && (progress as? UpdateProgress.Ready)?.version == file.version
        val restart = updates.install == UpdateInstall.RESTART
        fun dismiss() { runtime.startupUpdateRelease.value = null }
        TradingFormDialog(
            onDismissRequest = ::dismiss,
            modifier = Modifier.testTag("startup-update-dialog"),
            title = { Text("发现新版本 ${current.version}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("当前版本 ${updates.currentVersion}")
                    if (restart && file != null) Text(if (ready)
                        reviewText("校验完成，请先保存布局并核对交易连接。", "Verified. Save layouts and check connections before restarting.")
                    else reviewText("下载并校验后，需再次确认才会重启。", "You’ll confirm the restart after verification."))
                    reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            },
            confirmButton = {
                DialogActionButton(onClick = {
                    if (file == null || busy || runtime.registry.updateBlock() != null) return@DialogActionButton
                    dismiss()
                    showProgress = true
                    if (ready) updates.finish()
                    else updates.start(file)
                }, enabled = reason == null && !progress.isWorking,
                    modifier = Modifier.testTag("startup-update-install")) {
                        Text(when {
                            !restart -> "立即更新"
                            ready -> reviewText("重启并更新", "Restart and update")
                            else -> reviewText("下载更新", "Download update")
                        })
                    }
            },
            dismissButton = {
                Row {
                    DialogCancelButton(onClick = ::dismiss, modifier = Modifier.testTag("startup-update-later")) { Text("稍后") }
                    TextButton(onClick = {
                        dismiss()
                        runCatching { links.openUri(current.pageUrl) }
                    }, modifier = Modifier.testTag("startup-update-open")) { Text("查看更新说明") }
                }
            },
        )
    }
    if (showProgress) TradingFormDialog(
        onDismissRequest = { showProgress = false },
        modifier = Modifier.testTag("startup-update-progress"),
        title = { Text("应用更新") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                AppUpdateRows(updates, runtime.registry, busy)
            }
        },
        confirmButton = { DialogActionButton(onClick = { showProgress = false }) { Text(if (updates.install == UpdateInstall.RESTART) "稍后" else "关闭") } },
    )
}
