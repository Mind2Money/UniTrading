package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AlertChannelSettings(controller: AlertController, initialChannel: AlertChannel = AlertChannel.EMAIL, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var initial by remember { mutableStateOf<AlertDestinations?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val secure = controller.platform?.vault != null
    var attempt by remember(controller) { mutableIntStateOf(0) }
    LaunchedEffect(controller, attempt) {
        message = null
        try { initial = controller.loadDestinations() }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { message = "无法读取通知渠道" }
    }
    val seed = initial
    if (seed == null) {
        AlertShell("通知渠道", WorkspaceIcons.channels, "channels-loading", "channels-cancel", dismiss,
            754.dp, 676.dp, "所有警报共用此设备的渠道配置") {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                if (message == null) CircularProgressIndicator()
                else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(message.orEmpty(), color = TradingColors.Loss)
                    DialogActionButton({ attempt++ }, Modifier.testTag("channels-retry")) { Text("重试") }
                }
            }
        }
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
    var selected by remember { mutableStateOf(initialChannel) }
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
    fun AlertDestinations.configured() = listOfNotNull(
        AlertChannel.EMAIL.takeIf { listOf(smtpHost, sender, recipient, username, password).any(String::isNotBlank) },
        AlertChannel.TELEGRAM.takeIf { bot.isNotBlank() || chat.isNotBlank() },
        AlertChannel.NTFY.takeIf { ntfy.isNotBlank() || ntfyToken.isNotBlank() },
        AlertChannel.WEBHOOK.takeIf { webhook.isNotBlank() || webhookToken.isNotBlank() })
    fun save() {
        val v = values()
        val configured = v.configured()
        val bad = configured.firstOrNull { !v.valid(it, tls) }
        if (bad != null) { selected = bad; message = "请检查渠道配置"; return }
        persist(v)
    }

    val options = listOf(AlertChannel.EMAIL, AlertChannel.TELEGRAM, AlertChannel.NTFY, AlertChannel.WEBHOOK, AlertChannel.SYSTEM)
    fun select(channel: AlertChannel) { selected = channel; message = null }
    fun test() {
        val v = values()
        val target = selected
        if (!v.valid(target, tls)) { message = "请检查渠道配置"; return }
        busy = true
        message = "正在发送测试消息"
        scope.launch {
            try { message = controller.test(target, v) } finally { busy = false }
        }
    }
    val c = TradingColors
    AlertShell("通知渠道", WorkspaceIcons.channels, "alert-channels", "channels-cancel", dismiss,
        754.dp, 676.dp, "所有警报共用此设备的渠道配置", !busy) { wide ->
        Row(Modifier.fillMaxWidth().weight(1f)) {
            if (wide) {
                Column(Modifier.width(186.dp).fillMaxHeight().background(alertFill).verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 18.dp).testTag("channel-navigation"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    options.forEach { channel ->
                        val active = selected == channel
                        val ink = if (active) c.Accent else c.Muted
                        Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(AlertShape)
                            .background(if (active) c.Accent.copy(alpha = .13f) else androidx.compose.ui.graphics.Color.Transparent)
                            .testTag("channel-type-$channel").selectable(active, !busy, Role.Tab) { select(channel) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(channel.glyph, null, Modifier.size(19.dp), ink)
                            Text(channel.label, Modifier.weight(1f), color = ink, fontSize = 14.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                            if (channel.remote && values().valid(channel, tls)) Icon(AppIcons.CheckCircle, "已填写", Modifier.size(15.dp), c.Profit)
                        }
                    }
                }
                VerticalDivider(color = alertBorder)
            }
            key(selected) {
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())
                    .padding(if (wide) 22.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
                    if (wide) AlertHeading(if (selected == AlertChannel.EMAIL) "邮件通知" else selected.label, selected.glyph)
                    else AlertSelect("渠道", "channel-type", selected, options, { it.label }, enabled = !busy, choose = ::select)
                    if (!secure) AlertNote("此环境不支持保存通知凭据", true)
                    @Composable fun field(label: String, tag: String, value: String, secret: Boolean = false,
                        modifier: Modifier = Modifier, hint: String = "", change: (String) -> Unit) {
                        AlertInput(label, "channel-$tag", value, modifier, hint, secret, !busy, numeric = tag == "smtp-port") {
                            message = null
                            change(it.take(2048))
                        }
                    }
                    when (selected) {
                        AlertChannel.EMAIL -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                field("SMTP 服务器", "smtp-host", host, modifier = Modifier.weight(1f), hint = "smtp.example.com") { host = it }
                                field("端口", "smtp-port", port, modifier = Modifier.width(90.dp)) { port = it.filter(Char::isDigit).take(5) }
                            }
                            if (tls) AlertCheck("使用 STARTTLS（通常为 587）", "channel-starttls", upgrade, !busy) {
                                message = null
                                upgrade = it
                                if (port == "465" || port == "587") port = if (it) "587" else "465"
                            }
                            field("发件邮箱", "sender", sender, hint = "name@example.com") { sender = it }
                            @Composable fun login(m: Modifier) {
                                field("登录名（可选）", "user", username, modifier = m, hint = "默认使用发件邮箱") { username = it }
                            }
                            @Composable fun passwordField(m: Modifier) {
                                field("邮箱授权码", "password", password, true, m) { password = it }
                            }
                            if (wide) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                login(Modifier.weight(1f))
                                passwordField(Modifier.weight(1f))
                            } else {
                                login(Modifier.fillMaxWidth())
                                passwordField(Modifier.fillMaxWidth())
                            }
                            field("收件邮箱", "recipient", recipient, hint = "name@example.com") { recipient = it }
                            AlertNote("默认使用隐式 TLS（465）。支持 SMTP LOGIN 或 PLAIN，请使用邮箱授权码。")
                        }
                        AlertChannel.TELEGRAM -> {
                            field("Bot Token", "bot", bot, true) { bot = it }
                            field("Chat ID", "chat", chat) { chat = it }
                            AlertNote("请先在 Telegram 向机器人发送 /start，或把机器人加入目标群组。")
                        }
                        AlertChannel.NTFY -> {
                            field("ntfy HTTPS 主题地址", "ntfy", ntfy, true) { ntfy = it }
                            field("访问令牌（可选）", "ntfy-token", ntfyToken, true) { ntfyToken = it }
                            AlertNote("请在手机端订阅相同主题。公共主题无法保证消息私密，建议使用受保护的主题。")
                        }
                        AlertChannel.WEBHOOK -> {
                            field("Webhook HTTPS URL", "webhook", webhook, true) { webhook = it }
                            field("Bearer Token（可选）", "webhook-token", webhookToken, true) { webhookToken = it }
                            AlertNote("仅向指定的 HTTPS 地址发送 JSON。测试请求包含 test=true，也可能触发对方的自动化操作。")
                        }
                        else -> AlertNote("请允许 UniTrading 发送系统通知，并检查设备的勿扰模式。")
                    }
                    if (selected.remote) AlertNote("临时失败最多重试两次。测试消息和送达结果不明的消息不会重试。")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(::test, Modifier.testTag("channel-test"), shape = AlertShape, enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                            Icon(AppIcons.Send, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(7.dp))
                            Text("发送测试消息")
                        }
                        Text("测试只发送示例数据", Modifier.weight(1f), color = c.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        message?.let { status ->
            val failed = status !in listOf("已发送", "正在发送测试消息")
            AlertNote(status, failed, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("channel-feedback"),
                icon = if (failed) AppIcons.ErrorOutline else if (busy) AppIcons.Send else AppIcons.CheckCircle,
                tint = if (failed) c.Loss else if (busy) c.Accent else c.Profit)
        }
        AlertActions("保存", "channels-save", secure, busy, ::save, dismiss) {
            if (secure) TextButton({ clearing = true }, Modifier.testTag("channel-clear"), enabled = !busy) {
                Text("清除配置", color = c.Loss)
            }
            if (wide && secure) AlertNote("本机加密存储", modifier = Modifier.padding(start = 14.dp), icon = AppIcons.Lock)
        }
    }
    if (clearing) {
        val channels = (seed.configured() + values().configured()).distinct().joinToString("  ·  ") { it.label }
        ActionDialog(reviewText("清除通知渠道", "Clear notification channels"), AppIcons.DeleteSweep,
            reviewText("清除配置", "Clear settings"), onDismiss = { clearing = false },
            onAction = { clearing = false; persist(null) }, danger = true, tag = "channel-clear-confirm") {
            ReviewSummary(channels.ifBlank { reviewText("本机外部通知配置", "External channels on this device") })
            Text("已创建的外部通知将无法发送，直至重新配置。")
        }
    }
}
