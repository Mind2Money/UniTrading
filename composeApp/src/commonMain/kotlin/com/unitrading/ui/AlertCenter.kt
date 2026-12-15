package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

internal class AlertEntry(val feed: String, val chart: String, val spec: Instrument, val frame: Timeframe,
    val quote: Quote?, val price: Long? = null, val drawing: Drawing? = null) {
    fun newRule(): AlertRule {
        val level = price ?: drawing?.points?.firstOrNull()?.price?.roundToLong() ?: quote?.lastTrade ?: quote?.bid ?: 0
        return AlertRule(alertId(), feed, spec.symbol, spec.priceDecimals, spec.tickSize, frame,
            "${spec.symbol} · ${drawing?.tool?.label ?: spec.formatPrice(level)}",
            if (drawing?.tool == DrawingTool.RECTANGLE) AlertCondition.ENTER else AlertCondition.CROSS, level,
            drawing = drawing?.let { DrawingTarget(chart, spec.symbol, it.id, it.tool) },
            extend = drawing?.tool in listOf(DrawingTool.TREND_LINE, DrawingTool.INFO_LINE, DrawingTool.RECTANGLE))
    }
}

@Composable
internal fun AlertButton(open: () -> Unit) {
    ActionIcon(AppIcons.Notifications, "警报", "open-alerts", iconSize = 21.dp, onClick = open)
}

@Composable
internal fun AlertNotice(controller: AlertController) {
    val popup by controller.popup.collectAsState()
    popup?.let { event ->
        FloatingNoticeCard(TradingNotice(event.id.hashCode().toLong(), event.body), "alert-notice",
            { controller.popup.compareAndSet(event, null) }, title = event.title)
    }
    val error by controller.storageError.collectAsState()
    error?.let { FloatingNoticeCard(TradingNotice(-2, it, NoticeTone.ATTENTION, true), "alert-save-error", null, title = "警报") }
}

@Composable
internal fun AlertHint(text: String, error: Boolean = false) {
    Text(text, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun <T> AlertSelect(title: String, tag: String, selected: T, items: List<T>, label: (T) -> String, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ expanded = true }, Modifier.fillMaxWidth().testTag(tag), shape = MaterialTheme.shapes.small) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            Text(label(selected))
            Icon(AppIcons.ChevronRight, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded, { expanded = false }) {
            items.forEach { option ->
                DropdownMenuItem({ Text(label(option)) }, onClick = { choose(option); expanded = false },
                    modifier = Modifier.testTag("$tag-$option"))
            }
        }
    }
}

@Composable
internal fun AlertCenter(controller: AlertController, entry: AlertEntry, player: TradeSoundPlayer, dismiss: () -> Unit) {
    var editor by remember(entry) { mutableStateOf(if (entry.price != null || entry.drawing != null) entry.newRule() else null) }
    var channels by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    val book by controller.book.collectAsState()
    val states by controller.status.collectAsState()
    val scope = rememberCoroutineScope()
    val language = LocalLanguage.current
    if (channels) { AlertChannelSettings(controller) { channels = false }; return }
    editor?.let { rule ->
        AlertEditor(controller, rule, player, onSaved = { editor = null; history = false },
            cancel = { editor = null })
        return
    }
    var now by remember { mutableLongStateOf(alertNow()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); now = alertNow() } }
    var removing by remember { mutableStateOf<String?>(null) }
    removing?.let { id ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text(if (id.isEmpty()) "清空警报历史？" else "删除这条警报？") },
            confirmButton = { TextButton({ scope.launch {
                if (id.isEmpty()) controller.clearHistory() else controller.delete(id)
                removing = null
            } }, Modifier.testTag("alert-confirm-remove")) { Text("确认") } },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
    FormDialog("警报", "新建警报", true, { editor = entry.newRule() }, dismiss, "alert-center", "alert-close", "alert-new") {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(!history, { history = false }, { Text("警报列表") }, Modifier.testTag("alert-list"))
            FilterChip(history, { history = true }, { Text("触发历史") }, Modifier.testTag("alert-history"))
            TextButton({ channels = true }, Modifier.testTag("alert-settings")) { Text("通知渠道") }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("${entry.spec.symbol} · ${language.render(entry.frame.label)}", style = MaterialTheme.typography.titleMedium)
            AlertHint("本机运行，退出应用、休眠或行情断开后停止监控。")
            controller.storageError.collectAsState().value?.let { AlertHint(it, true) }
        }
        if (history) {
            if (book.history.isEmpty()) Text("暂无触发记录", Modifier.padding(16.dp))
            else TextButton({ removing = "" }, Modifier.padding(horizontal = 8.dp).testTag("alert-clear")) { Text("清空历史") }
            LazyColumn(Modifier.weight(1f).testTag("alert-events"), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(book.history, key = { it.id }) { record ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(record.title, style = MaterialTheme.typography.titleSmall)
                            AlertHint(alertTime(record.time))
                            Text(record.message, style = MaterialTheme.typography.bodyMedium)
                            record.results.forEach { (channel, result) ->
                                AlertHint(language.render(channel.label) + " · " + language.render(result), result !in setOf("已发送", "待发送"))
                            }
                        }
                    }
                }
            }
        } else {
            if (book.rules.isEmpty()) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("暂无警报", style = MaterialTheme.typography.titleMedium)
                AlertHint("点「新建警报」监控当前品种。也可在图表上右键或长按价格、水平线、趋势线、射线或矩形创建警报。")
            }
            LazyColumn(Modifier.weight(1f).testTag("alert-rules"), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(book.rules, key = { it.id }) { rule ->
                    val expired = rule.expires?.let { it <= now } == true
                    val status = when {
                        expired -> "已过期"
                        !rule.enabled && rule.frequency == AlertFrequency.ONCE && rule.firedAt != null -> "已触发"
                        !rule.enabled -> "已暂停"
                        else -> states[rule.id] ?: "等待行情"
                    }
                    Card(Modifier.fillMaxWidth().testTag("alert-rule-${rule.id}")) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(rule.name, style = MaterialTheme.typography.titleMedium)
                            Text(status, color = if (status == "监控中") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("alert-state-${rule.id}"))
                            val level = rule.drawing?.let { language.render(it.tool.label) } ?: (formatFixed(rule.price, rule.decimals) +
                                (rule.upper?.let { " – " + formatFixed(it, rule.decimals) } ?: ""))
                            Text(listOf(rule.symbol, language.render(rule.frame.label), language.render(rule.condition.label), level).joinToString(" · "))
                            AlertHint(rule.feed + " · " + language.render(rule.frequency.label))
                            AlertHint(rule.channels.joinToString(" · ") { language.render(it.label) })
                            rule.firedAt?.let { AlertHint(language.render("最近触发") + "  " + alertTime(it)) }
                            rule.expires?.let { AlertHint(language.render("到期时间") + "  " + alertTime(it)) }
                            Row(Modifier.horizontalScroll(rememberScrollState())) {
                                TextButton({ scope.launch { controller.toggle(rule.id) } }, Modifier.testTag("alert-toggle-${rule.id}"), enabled = !expired) {
                                    Text(if (rule.enabled) "暂停" else "重新启用")
                                }
                                TextButton({ editor = rule }, Modifier.testTag("alert-edit-${rule.id}")) { Text("编辑") }
                                TextButton({ removing = rule.id }, Modifier.testTag("alert-delete-${rule.id}")) { Text("删除") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlertEditor(controller: AlertController, initial: AlertRule, player: TradeSoundPlayer, onSaved: () -> Unit, cancel: () -> Unit) {
    val scope = rememberCoroutineScope()
    var rule by remember(initial.id) { mutableStateOf(initial) }
    var price by remember { mutableStateOf(formatFixed(initial.price, initial.decimals)) }
    var upper by remember { mutableStateOf(initial.upper?.let { formatFixed(it, initial.decimals) }.orEmpty()) }
    var cooldown by remember { mutableStateOf(initial.cooldownSeconds.toString()) }
    var hours by remember { mutableIntStateOf(if (rule.expires != null) -1 else 0) }
    var configuring by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val language = LocalLanguage.current
    val linked = rule.drawing
    val editing = controller.book.value.rules.any { it.id == initial.id }
    fun save() {
        val low = parseFixed(price, rule.decimals)
        if (low == null && linked == null) { error = "请检查价格和小数位数"; return }
        val end = if (hours < 0) initial.expires else if (hours == 0) null else alertNow() + hours * 3_600_000L
        if (end != null && end <= alertNow()) { error = "请重新选择有效期"; return }
        val next = rule.copy(name = rule.name.trim(), price = low ?: initial.price,
            upper = if (linked == null && rule.condition.zone) parseFixed(upper, rule.decimals) else null,
            cooldownSeconds = if (rule.frequency == AlertFrequency.ONCE) 0 else cooldown.toIntOrNull() ?: -1,
            expires = end, firedAt = null, firedBar = null, enabled = true)
        next.validation()?.let { error = it; return }
        saving = true
        scope.launch {
            try {
                val remote = next.channels.filter { it.remote }
                if (remote.isNotEmpty()) {
                    val settings = controller.loadDestinations()
                    if (remote.any { !settings.valid(it, controller.platform?.startTls == true) }) {
                        error = "请先配置所选通知渠道"
                        return@launch
                    }
                }
                if (controller.save(next)) onSaved() else error = "警报保存失败，请检查本机存储"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法读取通知渠道" }
            finally { saving = false }
        }
    }
    FormDialog(if (editing) "编辑警报" else "创建警报", "保存并启用", !saving, ::save, cancel, "alert-editor", "alert-cancel",
        "alert-save", dismissEnabled = !saving) {
        error?.let { Box(Modifier.padding(12.dp).testTag("alert-error")) { AlertHint(it, true) } }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(rule.symbol + " · " + language.render(rule.frame.label), style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(rule.name, { rule = rule.copy(name = it.take(80)) }, Modifier.fillMaxWidth().testTag("alert-name"),
                label = { Text("警报名称") }, singleLine = true)
            AlertSelect("价格来源", "alert-source", rule.source, AlertPrice.entries, { it.label }) { rule = rule.copy(source = it) }
            val choices = AlertCondition.entries.filter { linked == null || it.zone == (linked.tool == DrawingTool.RECTANGLE) }
            AlertSelect("触发条件", "alert-condition", rule.condition, choices, { it.label }) { rule = rule.copy(condition = it) }
            if (linked == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(price, { price = it }, Modifier.weight(1f).testTag("alert-price"), singleLine = true,
                        label = { Text(if (rule.condition.zone) "区间下限" else "目标价格") })
                    if (rule.condition.zone) OutlinedTextField(upper, { upper = it }, Modifier.weight(1f).testTag("alert-upper"),
                        label = { Text("区间上限") }, singleLine = true)
                }
                AlertSelect("周期", "alert-frame", rule.frame, (listOf(initial.frame) + Timeframe.presets).distinct(), { it.label }) {
                    rule = rule.copy(frame = it)
                }
            } else {
                Text(linked.tool.label)
                AlertHint("警报跟随原绘图，删除绘图后将停止触发。")
                if (linked.tool in listOf(DrawingTool.TREND_LINE, DrawingTool.INFO_LINE, DrawingTool.RECTANGLE)) {
                    AlertCheck("向右延展监控", "alert-extend", rule.extend) { rule = rule.copy(extend = it) }
                }
            }
            AlertSelect("触发频率", "alert-frequency", rule.frequency, AlertFrequency.entries, { it.label }) {
                rule = rule.copy(frequency = it)
                if (it == AlertFrequency.INTERVAL && cooldown == "0") cooldown = "60"
            }
            if (rule.frequency == AlertFrequency.CLOSE) AlertHint("收到下一周期报价后，用上一周期最后一笔已接收报价确认。")
            if (rule.frequency != AlertFrequency.ONCE) OutlinedTextField(cooldown, { cooldown = it.filter(Char::isDigit).take(5) },
                Modifier.fillMaxWidth().testTag("alert-cooldown"), label = { Text("冷却时间（秒）") }, singleLine = true)
            val options = if (initial.expires != null) listOf(-1, 0, 1, 24, 168, 720) else listOf(0, 1, 24, 168, 720)
            AlertSelect("有效期", "alert-expiry", hours, options, { when (it) {
                -1 -> alertTime(initial.expires!!); 0 -> "永久有效"; 1 -> "1小时"; 24 -> "1天"; 168 -> "7天"; else -> "30天"
            } }) { hours = it }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("通知方式", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton({ configuring = true }, Modifier.testTag("alert-configure")) { Text("配置渠道") }
            }
            AlertChannel.entries.chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth()) { pair.forEach { channel ->
                    Box(Modifier.weight(1f)) {
                        AlertCheck(channel.label, "alert-channel-$channel", channel in rule.channels) { on ->
                            rule = rule.copy(channels = if (on) rule.channels + channel else rule.channels - channel)
                        }
                    }
                } }
            }
            if (AlertChannel.SOUND in rule.channels) {
                AlertSelect("提示音", "alert-tone", rule.tone, AlertTone.entries, { it.label }) { rule = rule.copy(tone = it) }
                TextButton({ scope.launch {
                    try { player.play(rule.tone.path) } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = "无法播放提示音" }
                } }, Modifier.testTag("alert-preview-sound")) { Text("试听") }
            }
            OutlinedTextField(rule.template, { rule = rule.copy(template = it.take(1000)) }, Modifier.fillMaxWidth().testTag("alert-message"),
                label = { Text("自定义消息（可选）") }, minLines = 2, maxLines = 5)
            AlertHint("{{ticker}}  {{interval}}  {{condition}}  {{alert_price}}  {{close}}  {{time}}")
            if (rule.channels.any { it.remote }) AlertHint("触发后将向所选渠道发送警报内容，请勿在消息中填写密码或交易凭据。")
        }
    }
    if (configuring) AlertChannelSettings(controller) { configuring = false }
}

@Composable
internal fun AlertCheck(label: String, tag: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).testTag(tag).toggleable(value = on, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(on, null)
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}
