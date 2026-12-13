package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.BrokerPlugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Authentication is a settings action; it never submits an order or chooses a market feed. */
@Composable
internal fun HyperpropConnectionDialog(runtime: TradingRuntime, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var entered by remember { mutableStateOf("") }
    var savedKey by remember { mutableStateOf<String?>(null) }
    var keep by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(runtime) {
        savedKey = runtime.savedLogins.hyperpropKey()
        loading = false
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("连接 Hyperprop") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("在 Hyperprop 创建个人 API 密钥。需要下单时请选择“读写”权限；行情来自另行选择的 Tradovate 或 Rithmic。")
            OutlinedTextField(entered, { entered = it; message = null }, Modifier.fillMaxWidth().testTag("hyperprop-key"),
                label = { Text(if (savedKey != null) "更换密钥（留空使用已保存密钥）" else "个人 API 密钥") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(), enabled = !busy)
            if (runtime.savedLogins.available) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(keep, { keep = it }, enabled = !busy, modifier = Modifier.testTag("hyperprop-save-key"))
                Text("加密保存在本机")
            } else Text("本设备的安全存储不可用，密钥本次不会保存。", color = MaterialTheme.colorScheme.error)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        } },
        confirmButton = { Button(onClick = {
            val key = entered.trim().ifEmpty { savedKey.orEmpty() }
            busy = true; message = null
            scope.launch {
                var session: HyperpropPersonalSession? = null
                try {
                    session = HyperpropPersonalSession.connect(key)
                    if (runtime.savedLogins.available && !runtime.savedLogins.saveHyperpropKey(if (keep) key else null)) {
                        message = "密钥保存失败，请检查设备安全存储后重试。"
                    } else {
                        (runtime.registry.plugins.firstOrNull { it.descriptor.id == HYPERPROP_BROKER_ID } as? HyperpropChartBroker)
                            ?.takeSession()?.close()
                        runtime.registry.register(HyperpropUnboundBroker(session))
                        session = null
                        onDismiss()
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: HyperpropConnectionException) { message = error.message }
                catch (_: Exception) { message = "连接失败，请检查网络或账户权限后重试。" }
                finally { session?.close(); busy = false }
            }
        }, enabled = !busy && !loading && (entered.isNotBlank() || savedKey != null), modifier = Modifier.testTag("hyperprop-connect")) { Text("连接") } },
        dismissButton = { TextButton(onDismiss, enabled = !busy) { Text("取消") } },
    )
}

/** Nothing is preselected, including when there is only one available login. */
@Composable
internal fun HyperpropSourceDialog(sources: List<BrokerPlugin>, error: String? = null, busy: Boolean = false, onDismiss: () -> Unit, onSelected: (BrokerPlugin, String) -> Unit) {
    val aliases = LocalAccountAliases.current
    var chosen by remember { mutableStateOf<Pair<BrokerPlugin, String>?>(null) }
    AlertDialog(onDismissRequest = { if (!busy) onDismiss() }, title = { Text("选择行情数据源") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Hyperprop 用于交易；行情、图表和回放历史由所选账户提供。")
            if (sources.isEmpty()) Text("请先在设置中连接 Tradovate 或 Rithmic。", color = MaterialTheme.colorScheme.error)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                sources.forEach { source -> key(source) {
                    val state by source.market.collectAsState()
                    val catalog by source.catalog.collectAsState()
                    catalog.accounts.forEach { account -> key(account.id) {
                        val selected = chosen?.let { it.first === source && it.second == account.id } == true
                        Row(Modifier.fillMaxWidth().selectable(selected, enabled = state.connected, role = Role.RadioButton) { chosen = source to account.id }
                            .padding(vertical = 5.dp).testTag("hyperprop-source-${source.descriptor.id}-${account.id}"), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected, onClick = null, enabled = state.connected)
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                androidx.compose.material3.Text(aliases.account(source.descriptor.id, account))
                                androidx.compose.material3.Text(aliases.login(source.descriptor) + " · " + source.descriptor.environment.label +
                                    if (state.connected) " · 已连接" else " · 已断开", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    } }
                } }
            }
        }
    }, confirmButton = { Button({ chosen?.let { onSelected(it.first, it.second) } }, enabled = !busy && chosen?.let { (source, accountId) ->
        sources.any { it === source } && source.market.value.connected && source.catalog.value.accounts.any { it.id == accountId }
    } == true,
        modifier = Modifier.testTag("hyperprop-source-confirm")) { Text("使用此数据源") } },
        dismissButton = { TextButton(onDismiss, enabled = !busy) { Text("取消") } })
}
