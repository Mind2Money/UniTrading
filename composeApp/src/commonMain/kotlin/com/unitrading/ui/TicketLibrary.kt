package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.launch

internal fun NamedTicket.fill(current: OrderDraft) = current.copy(kind = kind, quantity = size ?: current.quantity,
    entry = "", stopLoss = "", takeProfit = "",
    stopLossEnabled = terms.sl != TicketUnit.PRICE && terms.stop.isNotBlank(),
    takeProfitEnabled = terms.tp != TicketUnit.PRICE && terms.target.isNotBlank())

@Composable
internal fun TicketLibrary(editor: TicketEditor, spec: Instrument, draft: OrderDraft, busy: Boolean,
                          accountName: String?, change: (OrderDraft) -> Unit) {
    val library = editor.presets.named
    val key = library.key(editor.id, spec)
    val values by library.state.collectAsState()
    val rows = values[key].orEmpty()
    var dialog by remember(editor, key) { mutableStateOf(false) }
    var name by remember(editor, key) { mutableStateOf("") }
    var removing by remember(editor, key) { mutableStateOf<NamedTicket?>(null) }
    var writing by remember(editor, key) { mutableStateOf(false) }
    var failed by remember(editor, key) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val c = TradingColors
    val terms = editor.terms.relativeDefaults()
    val candidate = terms?.let { saved -> NamedTicket(name.trim(), draft.kind, draft.quantity.takeIf { saved.risk == null }, saved) }
    val old = rows.find { it.name == name.trim() }
    val enabled = !busy && !writing
    fun persist(before: NamedTicket?, after: NamedTicket?) {
        if (!enabled) return
        writing = true
        scope.launch {
            try {
                failed = !library.edit(editor.id, spec, before, after)
                if (!failed) { dialog = false; removing = null; name = "" }
            } finally { writing = false }
        }
    }
    Row(Modifier.fillMaxWidth().testTag("ticket-presets"), verticalAlignment = Alignment.CenterVertically) {
        if (rows.isNotEmpty()) Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            for (row in rows) {
                val selected = editor.appliedPreset == row && terms == row.terms && draft.kind == row.kind &&
                    (row.size == null || draft.quantity == row.size)
                val shape = RoundedCornerShape(7.dp)
                val ok = enabled && row.kind in editor.plugin?.capabilities?.orderKinds.orEmpty() && row.valid(spec)
                Text(row.name, Modifier.clip(shape).background(if (selected) c.Selection else c.Surface)
                    .border(1.dp, if (selected) c.Accent else c.Border, shape)
                    .testTag("ticket-preset-${row.name}").clickable(enabled = ok, role = Role.Button) {
                        if (ok) editor.applyPreset(row, draft, change)
                    }.padding(8.dp, 6.dp), fontSize = 12.sp, maxLines = 1,
                    color = if (!ok) c.Muted else if (selected) c.Accent else c.Ink)
            }
        }
        TextButton({ name = ""; removing = null; failed = false; dialog = true }, Modifier.testTag("ticket-manage-presets"),
            enabled = enabled, contentPadding = PaddingValues(horizontal = 6.dp)) {
            Text(if (rows.isEmpty()) reviewText("＋ 添加常用模板", "+ Add preset") else reviewText("常用模板", "Presets"), fontSize = 12.sp)
        }
    }
    if (!dialog) return
    val delete = removing
    TradingFormDialog(onDismissRequest = { if (!writing) dialog = false },
        title = { Text(reviewText("常用模板", "Order presets")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${accountName ?: editor.account.name} · ${spec.futures?.productCode ?: spec.symbol}", color = c.Muted)
                if (delete != null) Text(reviewText("删除模板「${delete.name}」？", "Delete ${delete.name}?"))
                else {
                    Text(reviewText("保存当前手数或风险设置、订单类型与相对止盈止损。切换时清空具体价格，方向不变。",
                        "Save size or risk, order type and relative exits. Switching clears prices and keeps the side."), color = c.Muted)
                    OutlinedTextField(name, { name = it.take(24); failed = false }, Modifier.fillMaxWidth().testTag("ticket-preset-name"),
                        singleLine = true, label = { Text(reviewText("模板名称", "Preset name")) })
                    if (name.isNotBlank() && candidate?.valid(spec) != true)
                        Text(reviewText("请检查手数、风险金额和止盈止损参数。", "Check the size, risk and exit settings."), color = c.Loss)
                    rows.forEach { row ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(row.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(row.size?.let { it + " " + spec.quantityUnit } ?: "${row.terms.risk} ${editor.account.currency}", color = c.Muted)
                            TextButton({ name = row.name }, enabled = enabled) { Text(reviewText("覆盖", "Replace")) }
                            TextButton({ removing = row }, enabled = enabled) { Text(reviewText("删除", "Delete"), color = c.Loss) }
                        }
                    }
                }
                if (failed) Text(reviewText("保存失败，请重新检查模板。", "Could not save. Check your preset."), color = c.Loss)
            }
        }, confirmButton = {
            DialogActionButton({ if (delete != null) persist(delete, null) else candidate?.let { persist(old, it) } },
                Modifier.testTag("ticket-preset-save"), enabled = enabled && (delete != null || candidate?.valid(spec) == true)) {
                Text(when {
                    delete != null -> reviewText("确认删除", "Delete")
                    old != null -> reviewText("确认覆盖", "Replace")
                    else -> reviewText("保存", "Save")
                })
            }
        }, dismissButton = {
            DialogCancelButton({ if (delete == null) dialog = false else removing = null }, enabled = !writing) { Text(reviewText("取消", "Cancel")) }
        })
}
