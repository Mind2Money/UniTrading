package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.broker.ContinuousContractBinding
import com.unitrading.broker.ContinuousContractOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

@Composable
internal fun ContinuousContractBindingDialog(
    binding: ContinuousContractBinding, symbol: String, currentContract: String?, onDismiss: () -> Unit,
) {
    var options by remember(symbol) { mutableStateOf<List<ContinuousContractOption>?>(null) }
    var selected by remember(symbol) { mutableStateOf<String?>(null) }
    var loadError by remember(symbol) { mutableStateOf<String?>(null) }
    var bindingError by remember(symbol) { mutableStateOf<String?>(null) }
    var retry by remember(symbol) { mutableIntStateOf(0) }
    var saving by remember(symbol) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(binding, symbol, retry) {
        options = null
        selected = null
        loadError = null
        bindingError = null
        try { options = withTimeout(25_000) { binding.continuousContractOptions(symbol) } }
        catch (_: TimeoutCancellationException) { loadError = "读取合约超时，请重试" }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { loadError = "无法读取未到期合约，请检查行情连接" }
    }

    TradingFormDialog(
        modifier = Modifier.testTag("manual-contract-binding"),
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("绑定 $symbol 的到期合约") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("绑定后，从 $symbol 发起的新订单将使用所选合约。")
                when {
                    loadError != null -> {
                        Text(loadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { retry++ }) { Text("重新加载") }
                    }
                    options == null -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("正在读取未到期合约…")
                    }
                    options.orEmpty().isEmpty() -> Text("当前没有可绑定的未到期合约")
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                        items(options.orEmpty(), key = { it.symbol }) { contract ->
                            Row(Modifier.fillMaxWidth().testTag("binding-option-${contract.symbol}")
                                .selectable(selected == contract.symbol, enabled = !saving, role = Role.RadioButton) {
                                    selected = contract.symbol
                                    bindingError = null
                                }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                RadioButton(selected == contract.symbol, onClick = null, enabled = !saving)
                                Column {
                                    Text(contract.symbol + if (contract.symbol == currentContract) " · 当前绑定" else "")
                                    val expiry = Instant.fromEpochMilliseconds(contract.expiresAtMs).toLocalDateTime(TimeZone.UTC).date
                                    Text("到期日 $expiry UTC", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                bindingError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(enabled = selected != null && !saving, modifier = Modifier.testTag("binding-confirm").dialogButtonSize(), shape = dialogButtonShape, onClick = {
                val contract = selected ?: return@Button
                saving = true
                bindingError = null
                scope.launch {
                    try {
                        binding.bindContinuousContract(symbol, contract)
                        onDismiss()
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) { bindingError = "绑定失败，请检查连接与合约是否到期" }
                    finally { saving = false }
                }
            }) { Text(if (saving) "正在绑定…" else "确认绑定") }
        },
        dismissButton = { DialogCancelButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
    )
}
