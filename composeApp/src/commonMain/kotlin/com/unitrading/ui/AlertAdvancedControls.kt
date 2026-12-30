package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

internal fun AlertRule.summary(language: UiLanguage): String {
    val level = signal?.description ?: drawing?.let { language.render(it.tool.label) }
        ?: (formatFixed(price, decimals) + (upper?.let { " – " + formatFixed(it, decimals) } ?: ""))
    val action = if (signal?.fixedCondition == true) "" else language.render(condition.label) + "  "
    return language.render(frame.label) + "  ·  " + action + level
}

@Composable
internal fun AlertMonitorDetails(rule: AlertRule, health: AlertHealth?, status: String, summary: String?) {
    val c = TradingColors
    val language = LocalLanguage.current
    var expanded by remember(rule.id) { mutableStateOf(false) }
    val inset = if (summary == null) Modifier.clip(AlertShape).background(alertFill) else Modifier
    Column(Modifier.fillMaxWidth().then(inset).testTag("alert-health-${rule.id}")
        .clickable(onClickLabel = language.render("运行详情")) { expanded = !expanded }
        .padding(horizontal = if (summary == null) 10.dp else 0.dp, vertical = if (summary == null) 7.dp else 2.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (summary == null) Text("运行详情", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = c.Accent)
            else Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.Muted,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp), c.Muted)
        }
        if (expanded) {
            if (summary != null) AlertLabel(rule.feed + "  ·  " + language.render(rule.frequency.label))
            fun stamp(time: Long?) = time?.let(::alertTime) ?: "—"
            AlertLabel(language.render("最后行情") + "   " + stamp(health?.quoteTime))
            AlertLabel(language.render("最后计算") + "   " + stamp(health?.calculated))
            AlertLabel(language.render("已过滤重复或乱序行情") + "   " + (health?.ignored ?: 0))
            when (status) {
                "行情已断开" -> AlertNote("请检查行情源连接。收到新报价后重新建立基准，不补发断线期间的警报。")
                "行情静默" -> AlertNote("超过两分钟没有新报价，可能休市或行情中断。")
                "等待行情" -> AlertNote("请检查行情连接、合约映射和数据权限。")
                "指标暂不可用" -> AlertNote("请检查脚本、参数和当前周期是否受支持。")
                "等待指标数据" -> AlertNote("等待历史数据、成交量或下一次收盘确认。")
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
                    AlertLabel(rule.summary(LocalLanguage.current))
                    rule.schedule?.let { AlertLabel(it.summary(LocalLanguage.current)) }
                    if (draft == null) AlertNote("价格超出目标品种支持的范围。")
                    else if (rule.decimals != entry.spec.priceDecimals || rule.tick != entry.spec.tickSize)
                        AlertNote("价格会按目标品种的最小跳动单位取整，请核对。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ remove(preset.id) }, Modifier.testTag("template-remove-${preset.id}"),
                            colors = if (workspaceDialogs) ButtonDefaults.textButtonColors(contentColor = c.Loss)
                                else ButtonDefaults.textButtonColors()) { Text("删除") }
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
