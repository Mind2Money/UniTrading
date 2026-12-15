package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

@Composable
internal fun CombinationControls(rule: AlertRule, edit: (Int) -> Unit, change: (AlertRule) -> Unit) {
    val c = TradingColors
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("组合条件", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton({ edit(rule.additional.size) }, Modifier.testTag("alert-add-clause")) {
                Icon(AppIcons.Add, null, Modifier.size(16.dp))
                Text("添加条件")
            }
        }
        if (rule.combined) {
            Row(Modifier.fillMaxWidth().clip(AlertShape).background(alertFill).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (logic in AlertLogic.entries) {
                    val selected = rule.logic == logic
                    Box(Modifier.weight(1f).heightIn(min = 36.dp).clip(AlertShape)
                        .background(if (selected) c.Accent.copy(alpha = .16f) else alertFill)
                        .testTag("alert-logic-$logic").selectable(selected, role = Role.Tab) {
                            change(rule.copy(logic = logic))
                        }.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                        Text(logic.label, color = if (selected) c.Accent else c.Muted, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            rule.additional.forEachIndexed { index, clause ->
                Row(Modifier.fillMaxWidth().clip(AlertShape).border(1.dp, alertBorder, AlertShape)
                    .testTag("alert-clause-$index").clickable { edit(index) }.padding(start = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 2}", style = MaterialTheme.typography.labelMedium, color = c.Accent)
                    Text(clause.label(rule.decimals), Modifier.weight(1f).padding(horizontal = 9.dp),
                        maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    ActionIcon(AppIcons.Edit, "编辑", "alert-clause-edit-$index", iconSize = 16.dp) { edit(index) }
                    ActionIcon(AppIcons.Delete, "删除", "alert-clause-delete-$index", iconSize = 16.dp) {
                        change(rule.copy(additional = rule.additional.filterIndexed { i, _ -> i != index }))
                    }
                }
            }
            if (rule.frames.size > 1) AlertNote("按最短周期判断，较长周期只使用已收盘的 K 线。")
            AlertNote(if (rule.logic == AlertLogic.ALL) "全部条件同时满足才提醒。穿越信号在所属周期内有效，匹配后消耗。"
                else "任一条件触发即可提醒。同一笔行情只发送一次。")
        }
    }
}

/** A separate draft keeps cancel/back from changing the parent rule or activating anything. */
@Composable
internal fun AlertPartEditor(initial: AlertRule, add: Boolean, save: (AlertClause) -> Unit, cancel: () -> Unit) {
    var draft by remember { mutableStateOf(initial) }
    var price by remember { mutableStateOf(formatFixed(initial.price, initial.decimals)) }
    var upper by remember { mutableStateOf(initial.upper?.let { formatFixed(it, initial.decimals) }.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() {
        val lower = parseFixed(price, draft.decimals)
        if (lower == null && draft.signal == null) { error = "请检查价格和小数位数"; return }
        val result = draft.copy(price = lower ?: initial.price,
            upper = if (draft.signal == null && draft.condition.zone) parseFixed(upper, draft.decimals) else null)
        result.validation()?.let { error = it; return }
        save(result.clause())
    }
    AlertShell(if (add) "添加条件" else "编辑条件", AppIcons.Rule, "clause-editor", "clause-cancel",
        cancel, 470.dp, 615.dp, initial.symbol) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            AlertTypePicker(draft, initial) { draft = it; error = null }
            if (draft.signal != null) AlertSignalFields(draft, initial, emptyList()) { draft = it; error = null }
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AlertSelect("触发条件", "alert-condition", draft.condition, AlertCondition.entries, { it.label },
                        Modifier.weight(1f)) { draft = draft.copy(condition = it) }
                    AlertSelect("周期", "alert-frame", draft.frame, (listOf(initial.frame) + Timeframe.presets).distinct(),
                        { it.label }, Modifier.weight(1f)) { draft = draft.copy(frame = it) }
                }
                AlertInput(if (draft.condition.zone) "区间下限" else "目标价格", "alert-price", price, numeric = true) { price = it }
                if (draft.condition.zone) AlertInput("区间上限", "alert-upper", upper, numeric = true) { upper = it }
                AlertNote("同一警报内的条件使用相同品种和价格来源。")
            }
        }
        AlertActions("确认", "clause-save", true, false, ::submit, cancel, error)
    }
}

@Composable
internal fun AlertMonitorDetails(rule: AlertRule, health: AlertHealth?, status: String) {
    val c = TradingColors
    val language = LocalLanguage.current
    var expanded by remember(rule.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(AlertShape).background(alertFill).testTag("alert-health-${rule.id}")
        .clickable { expanded = !expanded }.padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("运行详情", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = c.Accent)
            if (rule.combined) Text(rule.logic.label, color = c.Muted, style = MaterialTheme.typography.labelSmall)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp), c.Muted)
        }
        if (expanded) {
            fun stamp(time: Long?) = time?.let(::alertTime) ?: "—"
            AlertLabel(language.render("最后行情") + "   " + stamp(health?.quoteTime))
            AlertLabel(language.render("最后计算") + "   " + stamp(health?.calculated))
            AlertLabel(language.render("已过滤重复或乱序行情") + "   " + (health?.ignored ?: 0))
            when (status) {
                "行情静默" -> AlertNote("超过两分钟没有新报价，可能休市或行情中断。")
                "等待行情" -> AlertNote("请检查行情连接、合约映射和数据权限。")
                "指标暂不可用" -> AlertNote("请检查脚本、参数和当前周期是否受支持。")
                "等待指标数据", "部分条件待数据" -> AlertNote("等待历史数据、成交量或下一次收盘确认。")
            }
            if (rule.combined) rule.parts().forEachIndexed { i, part ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(part.label(rule.decimals), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    val active = health?.conditions?.getOrNull(i)
                    Text(when (active) { true -> "满足"; false -> "未满足"; null -> "等待数据" },
                        style = MaterialTheme.typography.labelSmall, color = if (active == true) c.Profit else c.Muted)
                }
            }
        }
    }
}

@Composable
internal fun TemplateList(templates: List<AlertPreset>, entry: AlertEntry, use: (AlertRule) -> Unit, remove: (String) -> Unit,
    close: () -> Unit) {
    val c = TradingColors
    AlertShell("警报模板", AppIcons.Rule, "alert-templates", "templates-close", close, 570.dp, 560.dp, entry.spec.symbol) {
        AlertNote("套用后先检查品种、价格和通知渠道，保存后才启动监控。", modifier = Modifier.padding(16.dp))
        if (templates.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f).padding(24.dp), contentAlignment = Alignment.Center) {
            Text("在警报列表选择「存为模板」，即可在其他品种使用。", color = c.Muted)
        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(11.dp)) {
            items(templates, key = { it.id }) { preset ->
                val rule = preset.rule
                val draft = remember(preset, entry.feed, entry.spec) {
                    try { preset.apply(entry.feed, entry.spec) } catch (_: IllegalArgumentException) { null }
                }
                Column(Modifier.fillMaxWidth().background(alertFill, AlertShape).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(rule.name, fontWeight = FontWeight.SemiBold)
                    if (rule.combined) AlertLabel(rule.logic.label)
                    rule.parts().forEach { AlertLabel(it.label(rule.decimals)) }
                    if (draft == null) AlertNote("价格超出目标品种支持的范围。")
                    else if (rule.decimals != entry.spec.priceDecimals || rule.tick != entry.spec.tickSize)
                        AlertNote("价格会按目标品种的最小跳动单位取整，请核对。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ remove(preset.id) }, Modifier.testTag("template-remove-${preset.id}")) { Text("删除") }
                        Spacer(Modifier.weight(1f))
                        if (draft != null) AlertAction("套用到当前品种", "template-use-${preset.id}", AppIcons.Add) {
                            use(draft)
                        }
                    }
                }
            }
        }
    }
}
