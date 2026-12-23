package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.TradingRuntime
import com.unitrading.tradovate.*
import kotlinx.coroutines.*

@Composable
internal fun TradovateConnectionDialog(runtime: TradingRuntime, login: TradovateLogin?, onConnected: (String) -> Unit, onDismiss: () -> Unit) {
    var environment by remember { mutableStateOf(TradovateEnvironment.DEMO) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("请打开官方登录页") }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val restoring by runtime.savedLogins.restoring.collectAsState()
    val english = LocalLanguage.current == com.unitrading.app.UiLanguage.ENGLISH
    var clearTarget by remember { mutableStateOf<TradovateEnvironment?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf<TradovateEnvironment?>(null) }
    val liveColor = MaterialTheme.colorScheme.error
    fun dismiss() { if (!clearing) { attempt?.cancel(); onDismiss() } }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("连接 Tradovate") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SegmentedChoice(TradovateEnvironment.entries, environment, { it.wire.replaceFirstChar(Char::uppercase) }, { "tradovate-env-${it.wire}" },
                { if (!busy && !clearing) { environment = it; error = null } }, Modifier.fillMaxWidth(), enabled = !busy && !clearing,
                activeColor = { env -> liveColor.takeIf { env == TradovateEnvironment.LIVE } })
            if (desktopReview) ReviewNote(if (english)
                "Sign in with Tradovate. You will return to UniTrading automatically. Connecting does not submit an order."
                else "在 Tradovate 官方窗口登录后将自动返回 UniTrading。连接不会自动下单。")
            else Text(
                if (english)
                    "Sign in on the official page. If your browser or device offers to save or update your password, choose it before returning."
                else "请在官方网页登录。如浏览器或系统提示保存或更新密码，请先确认，再返回应用。",
                style = MaterialTheme.typography.bodySmall
            )
            if (!desktopReview) Text("登录由 Tradovate 认证服务处理。账户和行情使用你选择的 Demo/Live 环境，连接后不会自动下单。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            if (runtime.savedLogins.available) Text("应用会在本机加密保存登录状态，下次启动时恢复仍有效的登录。可在设置页清除。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            if (environment == TradovateEnvironment.LIVE) Text("Live：后续确认的订单会发送到真实账户。", color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
            if (runtime.savedLogins.hasBrowserDataControl && !busy) {
                val label = if (environment == TradovateEnvironment.DEMO) "Demo" else "Live"
                HorizontalDivider(color = TradingColors.Border)
                Text(reviewText("切换账号", "Switch accounts"), style = MaterialTheme.typography.titleSmall)
                Text(reviewText("仅清除 $label 网页记录，保留当前交易连接和应用会话。",
                    "Only clear $label browser data. Keep connections and saved sessions."), style = MaterialTheme.typography.bodySmall)
                OutlinedButton({ clearTarget = environment }, enabled = !clearing && !restoring,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TradingColors.Loss),
                    modifier = Modifier.testTag("clear-tdv-browser")) {
                    Text(when {
                        clearing -> if (english) "Clearing…" else "正在清除…"
                        english -> "Clear $label sign-in page data"
                        else -> "清除 $label 网页登录记录"
                    })
                }
                if (cleared == environment)
                    Text(if (english) "Cleared $label sign-in page data." else "已清除 $label 网页登录记录。",
                        style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            }
            if (login == null) Text("当前平台尚未配置官方网页登录组件。", color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(progress, Modifier.testTag("login-progress"), style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(it, color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall) }
        } },
        confirmButton = { Button({
            busy = true; cleared = null; error = null; progress = "正在打开官方登录窗口…"
            attempt = scope.launch {
                val report: (String) -> Unit = { message -> scope.launch { progress = message } }
                try {
                    val session = withTimeout(600_000) { login!!.signIn(environment, report) }
                    progress = "网页登录已完成，正在连接服务器账户…"
                    val id = runtime.savedLogins.signIn(session, report)
                    onConnected(id)
                    onDismiss()
                } catch (_: TimeoutCancellationException) {
                    error = "连接超时：$progress。未发送交易指令。"
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) {
                    error = if (e is TradovateRemoteException) "$progress\n${e.message}" else "$progress\n登录信息未能传回应用，请关闭旧登录窗口后重试。"
                } finally { busy = false }
            }
        }, enabled = !busy && !clearing && !restoring && login != null, colors = brandButtonColors()) { Text("打开官方登录页") } },
        dismissButton = { TextButton(::dismiss, Modifier.testTag("cancel-login"), enabled = !clearing) { Text(if (busy) "取消连接" else "取消") } },
    )
    clearTarget?.let { target ->
        val label = if (target == TradovateEnvironment.DEMO) "Demo" else "Live"
        AlertDialog(
            onDismissRequest = { clearTarget = null },
            title = { Text(if (english) "Clear $label sign-in page data?" else "清除 $label 网页登录记录？") },
            text = { Text(if (english)
                "Remove all saved usernames, passwords and site data in the $label Tradovate window. App connections, saved sessions and the other environment are unaffected."
            else "将删除 Tradovate $label 登录窗口内的所有账号、密码和网站数据。不会断开连接，也不会清除应用保存的会话或另一个环境的记录。") },
            confirmButton = { TextButton({
                clearTarget = null
                cleared = null
                error = null
                clearing = true
                scope.launch {
                    try {
                        if (runtime.savedLogins.clearLoginPage(target)) cleared = target
                        else error = if (english) "Close the Tradovate sign-in window and try again."
                            else "清除失败，请关闭 Tradovate 登录窗口后重试。"
                    } finally { clearing = false }
                }
            }, Modifier.testTag("confirm-clear-tdv-browser").reviewConfirmation()) { Text(reviewText("清除 $label 记录", "Clear $label data"), color = TradingColors.Loss) } },
            dismissButton = { TextButton({ clearTarget = null }) { Text("取消") } }
        )
    }
}
