package com.unitrading.ui

import androidx.compose.foundation.layout.*
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.TradingRuntime
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Retry and forget for the saved logins, on every page that offers them. Forgetting also deletes the closed trades
 * cached for the analytics page, which are kept per login.
 */
@Composable
internal fun SavedLoginControls(runtime: TradingRuntime, grouped: Boolean = false, onForgotten: () -> Unit) {
    val saved = runtime.savedLogins
    if (!saved.available) return
    val rawMessage by saved.message.collectAsState()
    val english = LocalLanguage.current == com.unitrading.app.UiLanguage.ENGLISH
    val browser = saved.hasBrowserDataControl
    val message = if (english && rawMessage == com.unitrading.app.BROWSER_CLEAR_FAILED)
        "Could not clear Tradovate browser data. Close the sign-in window and retry. App logins are still saved."
    else rawMessage
    val restoring by saved.restoring.collectAsState()
    val count by saved.savedCount.collectAsState()
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val retry: () -> Unit = { scope.launch { busy = true; try { saved.retry() } finally { busy = false } } }
    if (grouped) {
        var managing by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(if (restoring || busy) "正在处理…" else "本机已保存 $count 个登录", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            TextButton(retry, Modifier.testTag("settings-restore-logins"), enabled = !restoring && !busy) {
                Text(reviewText("恢复登录", "Restore"))
            }
            TextButton({ managing = !managing }, Modifier.testTag("settings-manage-logins")) {
                Text(reviewText("管理", "Manage"))
            }
        }
        message?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted) }
        if (managing) SettingsRow("清除已保存登录", if (!browser) "删除本机登录状态并断开连接"
            else if (english) "Disconnect and clear saved logins and Tradovate browser data"
            else "断开并清除本机登录，含 Tradovate 网页记录", AppIcons.DeleteSweep, "forget-saved-logins",
            { confirm = true }, enabled = !restoring && !busy, destructive = true)
    } else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("本机已保存 $count 个登录", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(retry, enabled = !restoring && !busy) { Text("重试恢复登录") }
            TextButton({ confirm = true }, enabled = !restoring && !busy, modifier = Modifier.testTag("forget-saved-logins"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("清除已保存登录") }
        }
    }
    if (confirm) ActionDialog(if (browser) reviewText("清除全部已保存登录？", "Clear all saved logins?") else "清除已保存登录？",
        AppIcons.Logout, if (browser) reviewText("断开并全部清除", "Disconnect and clear all") else "确认清除",
        onDismiss = { confirm = false }, onAction = {
            confirm = false
            busy = true
            scope.launch {
                try {
                    // Finish the confirmed cleanup even when disconnecting removes this page.
                    withContext(NonCancellable) {
                        if (saved.forgetAll()) {
                            onForgotten()
                            runtime.analyticsCache.clear()
                        }
                    }
                } finally { busy = false }
            }
        }, danger = true, enabled = !restoring && !busy, width = 480.dp) {
        ReviewSummary(reviewText("将断开本机保存的 $count 个登录", "Disconnect $count saved logins on this device"),
            "Tradovate  ·  Rithmic  ·  Hyperprop")
        Text(reviewText("将删除登录状态、API 密钥和本机缓存的交易分析平仓记录，包括历史补查和对账单导入数据。",
            "Saved sign-ins, API keys and locally cached trade analytics will be removed, including history checks and imported trades."))
        if (browser) Text(reviewText("同时清除 Tradovate Demo 和 Live 登录窗口内的账号、密码和网站数据。",
            "This also clears usernames, passwords and site data in both Tradovate sign-in windows (Demo and Live)."))
        Text(reviewText("外部浏览器不受影响。不会平仓或撤单。",
            "External browsers, positions and orders are unaffected."), color = TradingColors.Muted)
    }
}
