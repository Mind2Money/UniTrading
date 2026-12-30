package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.unitrading.app.TradingRuntime
import com.unitrading.rithmic.*
import kotlinx.coroutines.*

/** Common choices remain available while the gateway list is loading or temporarily unavailable. */
private val commonRithmicSystems = listOf(
    "Rithmic Paper Trading", "Rithmic 01", "Apex", "BluSky", "Bulenox", "BoxcarTrading",
    "DayTraders.com", "Leeloo Trading", "MES Capital", "FundedFuturesNetwork", "TheTradingPit",
    "Neurostreet Funding", "PropShopTrader", "4PropTrader", "10XFutures", "LucidTrading",
    "ThriveTrading", "LegendsTrading", "Earn2Trade", "Profit Trade",
)

/** System discovery and login use the same selected R | Protocol access point. */
@Composable
internal fun RithmicConnectionDialog(
    runtime: TradingRuntime,
    onConnected: (String) -> Unit,
    onDismiss: () -> Unit,
    systemLookup: suspend (String) -> List<String> = { rithmicSystemNames(it) },
    signIn: suspend (RithmicCredentials, Boolean, (String) -> Unit) -> String = runtime.savedLogins::signInRithmic,
) {
    var environment by remember { mutableStateOf(RithmicEnvironment.PAPER) }
    var systemName by remember { mutableStateOf("LucidTrading") }
    var gateway by remember { mutableStateOf(RithmicGateway.HONG_KONG) }
    var gatewayMenu by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var remember by remember { mutableStateOf(false) }
    var systems by remember(gateway) { mutableStateOf<List<String>>(emptyList()) }
    var systemMenu by remember { mutableStateOf(false) }
    var systemSearch by remember { mutableStateOf("") }
    var systemListUnavailable by remember(gateway) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val restoring by runtime.savedLogins.restoring.collectAsState()
    val liveColor = MaterialTheme.colorScheme.error
    LaunchedEffect(gateway) {
        try {
            systems = withTimeout(20_000) { systemLookup(gateway.url) }
            systemListUnavailable = systems.isEmpty()
        } catch (cancel: TimeoutCancellationException) {
            systemListUnavailable = true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            systemListUnavailable = true
        }
    }
    fun dismiss() { attempt?.cancel(); onDismiss() }
    fun choose(env: RithmicEnvironment) {
        if (busy || env == environment) return
        environment = env
        error = null
    }
    val credentials = remember(environment, gateway, systemName, user, password) {
        runCatching { RithmicCredentials(environment, gateway.url, systemName, user, password) }
    }
    TradingFormDialog(
        onDismissRequest = ::dismiss,
        title = { Text("连接 Rithmic") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SegmentedChoice(listOf(RithmicEnvironment.PAPER, RithmicEnvironment.LIVE), environment, { it.label.removePrefix("Rithmic ").substringBefore(' ') }, { "rithmic-env-${it.wire}" },
                ::choose, Modifier.fillMaxWidth(), enabled = !busy, activeColor = { env -> liveColor.takeIf { env.live } })
            Text("自营公司名称", style = MaterialTheme.typography.labelMedium)
            Box(Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { systemSearch = ""; systemMenu = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("rithmic-system"), contentPadding = PaddingValues(horizontal = 16.dp)) {
                    Text(systemName, Modifier.weight(1f))
                    Icon(AppIcons.ExpandMore, contentDescription = null)
                }
                WorkspaceDropdown(systemMenu && !busy, { systemMenu = false },
                    Modifier.widthIn(min = 260.dp, max = 400.dp).heightIn(max = 400.dp).testTag("rithmic-system-menu")) {
                    OutlinedTextField(systemSearch, { systemSearch = it }, label = { Text("搜索公司或系统") },
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("rithmic-system-search"))
                    // Server spellings take precedence; fallback names make the menu usable while offline.
                    val available = (systems + commonRithmicSystems).map { it.trim() }.filter { it.isNotEmpty() && !it.equals("Rithmic Test", true) }
                        .distinctBy { it.lowercase() }
                    available.filter { it.contains(systemSearch.trim(), ignoreCase = true) }.forEach { name ->
                        WorkspaceMenuItem(checked = name == systemName, text = { androidx.compose.material3.Text(name) }, onClick = { systemName = name; systemMenu = false; error = null },
                            modifier = Modifier.testTag("rithmic-system-option-$name"))
                    }
                    val custom = systemSearch.trim()
                    if (custom.isNotEmpty() && available.none { it.equals(custom, ignoreCase = true) }) {
                        WorkspaceMenuItem(text = { Text("使用：$custom") }, onClick = { systemName = custom; systemMenu = false; error = null },
                            modifier = Modifier.testTag("rithmic-system-custom"))
                    }
                }
            }
            Text("网关地区", style = MaterialTheme.typography.labelMedium)
            Box(Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { gatewayMenu = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("rithmic-gateway"), contentPadding = PaddingValues(horizontal = 16.dp)) {
                    Text(gateway.label, Modifier.weight(1f))
                    Icon(AppIcons.ExpandMore, contentDescription = null)
                }
                WorkspaceDropdown(gatewayMenu && !busy, { gatewayMenu = false },
                    Modifier.widthIn(min = 260.dp, max = 400.dp).heightIn(max = 400.dp)) {
                    RithmicGateway.entries.forEach { region ->
                        WorkspaceMenuItem(checked = gateway == region, text = { Text(region.label) }, onClick = {
                            gateway = region
                            gatewayMenu = false
                            error = null
                        }, modifier = Modifier.testTag("rithmic-gateway-${region.name}"))
                    }
                }
            }
            OutlinedTextField(user, { user = it }, label = { Text("用户名（Rithmic 登录 ID）") }, singleLine = true, enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("rithmic-user"))
            OutlinedTextField(password, { password = it }, label = { Text("密码") }, singleLine = true, enabled = !busy,
                visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = { ActionIcon(if (showPassword) AppIcons.VisibilityOff else AppIcons.Visibility, if (showPassword) "隐藏密码" else "显示密码") { showPassword = !showPassword } },
                modifier = Modifier.fillMaxWidth().testTag("rithmic-password"))
            if (runtime.savedLogins.available) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(remember, { remember = it }, enabled = !busy, modifier = Modifier.testTag("rithmic-remember"))
                Text("在本机加密保存密码，下次启动自动恢复登录", style = MaterialTheme.typography.bodySmall)
            }
            Text("凭据只发送到 Rithmic。连接后不会自动下单；账户是否为实盘由服务端决定。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            if (systemListUnavailable) Text("暂时无法读取系统列表，已显示常用系统；登录时将由服务器验证。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            when (environment) {
                RithmicEnvironment.TEST -> Text("Rithmic Test 是开发系统：行情可能缺失或延迟，账户为测试账户。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                RithmicEnvironment.PAPER -> Text("应用未通过 Rithmic conformance 时登录可能被拒绝。", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                RithmicEnvironment.LIVE -> Text("Live：后续确认的订单会发送到真实账户。", color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall)
            }
            if (busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(progress, Modifier.testTag("rithmic-progress"), style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(it, color = TradingColors.Loss, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("rithmic-error")) }
        } },
        confirmButton = { Button({
            val value = credentials.getOrNull() ?: run { error = credentials.exceptionOrNull()?.message ?: "请检查输入"; return@Button }
            busy = true; error = null; progress = "正在连接 Rithmic（${gateway.label}）…"
            attempt = scope.launch {
                val report: (String) -> Unit = { message -> scope.launch { progress = message } }
                try {
                    val id = withTimeout(180_000) { signIn(value, remember, report) }
                    onConnected(id)
                    onDismiss()
                } catch (_: TimeoutCancellationException) {
                    error = "连接超时：$progress。未发送交易指令。"
                } catch (cancel: CancellationException) { throw cancel }
                catch (e: Exception) {
                    error = "$progress\n${e.message ?: "登录失败，请检查网关、系统名称和凭据"}"
                } finally { busy = false }
            }
        }, enabled = !busy && !restoring, modifier = Modifier.testTag("rithmic-connect").dialogButtonSize(),
            shape = dialogButtonShape, colors = brandButtonColors()) { Text("登录") } },
        dismissButton = { DialogCancelButton(::dismiss, Modifier.testTag("cancel-rithmic-login")) { Text(if (busy) "取消连接" else "取消") } },
    )
}
