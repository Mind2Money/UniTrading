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
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(if (browser) reviewText("清除全部已保存登录？", "Clear all saved logins?") else "清除已保存登录？") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (browser) ReviewNote(reviewText("涉及全部已保存连接及 Demo 和 Live 网页记录。不会平仓或撤单。",
                "Includes both Demo and Live. Orders and positions will remain open."), TradingColors.Loss)
            Text(when {
            browser && english -> "Disconnect saved Tradovate, Rithmic and Hyperprop accounts. Remove saved sign-ins, API keys and cached closed trades, including saved passwords, form entries and site data in both Tradovate sign-in windows (Demo and Live). External browsers, orders and positions are unaffected."
            browser -> "将断开本机已保存的 Tradovate、Rithmic 和 Hyperprop 连接，删除登录状态、API 密钥和本机缓存的平仓记录。\n\n同时清除 Tradovate 模拟和实盘登录窗口中的所有账号、密码和网站数据。外部浏览器、服务器订单和仓位不受影响。"
            else -> "清除后将断开本机已保存的 Tradovate、Rithmic 和 Hyperprop 连接，并删除保存的登录状态、API 密钥和本机缓存的交易分析平仓记录。浏览器密码、服务器订单和仓位不受影响。"
        }) } },
        confirmButton = { TextButton({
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
        }, modifier = Modifier.reviewConfirmation(), colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(if (browser) reviewText("断开并全部清除", "Disconnect and clear all") else "确认清除") } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}
