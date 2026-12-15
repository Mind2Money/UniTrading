package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AlertChannelSettings(controller: AlertController, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var initial by remember { mutableStateOf<AlertDestinations?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val secure = controller.platform?.vault != null
    LaunchedEffect(controller) {
        try { initial = controller.loadDestinations() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { message = "无法读取通知渠道" }
    }
    val seed = initial
    if (seed == null) {
        AlertDialog(onDismissRequest = dismiss, title = { Text("通知渠道") },
            text = { if (message == null) CircularProgressIndicator() else Text(message.orEmpty()) },
            confirmButton = { TextButton(dismiss) { Text("关闭") } })
        return
    }
    // These fields intentionally don't use rememberSaveable, preferences or workspace snapshots.
    var host by remember { mutableStateOf(seed.smtpHost) }
    var port by remember { mutableStateOf(seed.smtpPort) }
    var upgrade by remember { mutableStateOf(seed.startTls) }
    var sender by remember { mutableStateOf(seed.sender) }
    var username by remember { mutableStateOf(seed.username) }
    var password by remember { mutableStateOf(seed.password) }
    var recipient by remember { mutableStateOf(seed.recipient) }
    var bot by remember { mutableStateOf(seed.bot) }
    var chat by remember { mutableStateOf(seed.chat) }
    var ntfy by remember { mutableStateOf(seed.ntfy) }
    var ntfyToken by remember { mutableStateOf(seed.ntfyToken) }
    var webhook by remember { mutableStateOf(seed.webhook) }
    var webhookToken by remember { mutableStateOf(seed.webhookToken) }
    var selected by remember { mutableStateOf(AlertChannel.EMAIL) }
    var clearing by remember { mutableStateOf(false) }
    val tls = controller.platform?.startTls == true
    fun values() = AlertDestinations(host.trim(), port.trim(), upgrade, sender.trim(), username.trim(), password,
        recipient.trim(), bot.trim(), chat.trim(), ntfy.trim(), ntfyToken.trim(), webhook.trim(), webhookToken.trim())
    fun persist(value: AlertDestinations?) {
        busy = true
        scope.launch {
            if (controller.setDestinations(value)) dismiss() else message = "加密保存失败，原配置保持不变"
            busy = false
        }
    }
    fun save() {
        val v = values()
        val configured = listOfNotNull(
            AlertChannel.EMAIL.takeIf { listOf(host, sender, recipient, username, password).any(String::isNotBlank) },
            AlertChannel.TELEGRAM.takeIf { bot.isNotBlank() || chat.isNotBlank() },
            AlertChannel.NTFY.takeIf { ntfy.isNotBlank() || ntfyToken.isNotBlank() },
            AlertChannel.WEBHOOK.takeIf { webhook.isNotBlank() || webhookToken.isNotBlank() })
        val bad = configured.firstOrNull { !v.valid(it, tls) }
        if (bad != null) { selected = bad; message = "请检查渠道配置"; return }
        persist(v)
    }
    FormDialog("通知渠道", "保存", secure && !busy, ::save, dismiss, "alert-channels", "channels-cancel", "channels-save",
        dismissEnabled = !busy) {
        message?.let { Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("channel-feedback")) {
            AlertHint(it, it != "已发送" && it != "正在发送测试消息")
        } }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AlertHint("通知渠道由本机所有警报共用。密钥使用系统凭据存储加密，发送测试只使用示例数据。")
            if (!secure) AlertHint("此环境不支持保存通知凭据", true)
            AlertSelect("渠道", "channel-type", selected, listOf(AlertChannel.EMAIL, AlertChannel.TELEGRAM,
                AlertChannel.NTFY, AlertChannel.WEBHOOK, AlertChannel.SYSTEM), { it.label }) {
                if (!busy) { selected = it; message = null }
            }
            key(selected) {
                @Composable fun field(label: String, tag: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
                    OutlinedTextField(value, { message = null; change(it.take(2048)) }, Modifier.fillMaxWidth().testTag("channel-$tag"),
                        label = { Text(label) }, singleLine = true, enabled = !busy,
                        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
                }
                when (selected) {
                    AlertChannel.EMAIL -> {
                        field("SMTP 服务器", "smtp-host", host) { host = it }
                        field("端口", "smtp-port", port) { port = it.filter(Char::isDigit).take(5) }
                        if (tls) AlertCheck("使用 STARTTLS（通常为 587）", "channel-starttls", upgrade) {
                            upgrade = it
                            if (port == "465" || port == "587") port = if (it) "587" else "465"
                        }
                        AlertHint("默认使用隐式 TLS（465）。支持 SMTP LOGIN 或 PLAIN，请使用邮箱授权码。")
                        field("发件邮箱", "sender", sender) { sender = it }
                        field("登录名（留空使用发件邮箱）", "user", username) { username = it }
                        field("邮箱授权码", "password", password, true) { password = it }
                        field("收件邮箱", "recipient", recipient) { recipient = it }
                    }
                    AlertChannel.TELEGRAM -> {
                        field("Bot Token", "bot", bot, true) { bot = it }
                        field("Chat ID", "chat", chat) { chat = it }
                        AlertHint("请先在 Telegram 向机器人发送 /start，或把机器人加入目标群组。")
                    }
                    AlertChannel.NTFY -> {
                        field("ntfy HTTPS 主题地址", "ntfy", ntfy, true) { ntfy = it }
                        field("访问令牌（可选）", "ntfy-token", ntfyToken, true) { ntfyToken = it }
                        AlertHint("请在手机端订阅相同主题。公共主题无法保证消息私密，建议使用受保护的主题。")
                    }
                    AlertChannel.WEBHOOK -> {
                        field("Webhook HTTPS URL", "webhook", webhook, true) { webhook = it }
                        field("Bearer Token（可选）", "webhook-token", webhookToken, true) { webhookToken = it }
                        AlertHint("仅向指定的 HTTPS 地址发送 JSON。测试请求包含 test=true，也可能触发对方的自动化操作。")
                    }
                    else -> AlertHint("请允许 UniTrading 发送系统通知，并检查设备的勿扰模式。")
                }
            }
            OutlinedButton({
                val v = values()
                val target = selected
                if (!v.valid(target, tls)) message = "请检查渠道配置"
                else {
                    busy = true
                    message = "正在发送测试消息"
                    scope.launch {
                        try { message = controller.test(target, v) } finally { busy = false }
                    }
                }
            }, Modifier.fillMaxWidth().testTag("channel-test"), enabled = !busy) { Text("发送测试消息") }
            if (secure) TextButton({ clearing = true }, Modifier.testTag("channel-clear"), enabled = !busy) { Text("清除所有渠道配置") }
        }
    }
    if (clearing) AlertDialog(onDismissRequest = { clearing = false }, title = { Text("清除所有渠道配置？") },
        text = { Text("已创建的外部通知将无法发送，直至重新配置。") },
        confirmButton = { TextButton({ clearing = false; persist(null) }) { Text("确认") } },
        dismissButton = { TextButton({ clearing = false }) { Text("取消") } })
}
