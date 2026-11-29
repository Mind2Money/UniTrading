package com.unitrading.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import com.unitrading.app.*
import kotlinx.coroutines.flow.first

/** One check per app runtime, including when the UI is recreated during a pending check. */
@Composable
internal fun StartupUpdatePrompt(runtime: TradingRuntime, updates: AppUpdates) {
    val release by runtime.startupUpdateRelease.collectAsState()
    val preferences by runtime.tradingPreferences.preferences.collectAsState()
    val links = LocalUriHandler.current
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
    if (current != null && preferences.autoCheckUpdates) AlertDialog(
        onDismissRequest = { runtime.startupUpdateRelease.value = null },
        modifier = Modifier.testTag("startup-update-dialog"),
        title = { Text("发现新版本 ${current.version}") },
        text = { Text("当前版本 ${updates.currentVersion}，可前往发布页查看更新和下载。") },
        confirmButton = { TextButton(onClick = {
            runtime.startupUpdateRelease.value = null
            runCatching { links.openUri(current.pageUrl) }
        }, modifier = Modifier.testTag("startup-update-open")) { Text("查看更新") } },
        dismissButton = { TextButton(onClick = { runtime.startupUpdateRelease.value = null },
            modifier = Modifier.testTag("startup-update-later")) { Text("稍后") } },
    )
}
