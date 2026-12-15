package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.broker.*
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AlertEditor(controller: AlertController, initial: AlertRule, player: TradeSoundPlayer, onSaved: () -> Unit, cancel: () -> Unit,
    pine: List<Pair<String, String>> = emptyList()) {
    val scope = rememberCoroutineScope()
    var rule by remember(initial.id) { mutableStateOf(initial) }
    var price by remember { mutableStateOf(formatFixed(initial.price, initial.decimals)) }
    var upper by remember { mutableStateOf(initial.upper?.let { formatFixed(it, initial.decimals) }.orEmpty()) }
    var cooldown by remember { mutableStateOf(initial.cooldownSeconds.toString()) }
    var hours by remember { mutableIntStateOf(if (rule.expires != null) -1 else 0) }
    var configuring by remember { mutableStateOf<AlertChannel?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var editingPart by remember { mutableStateOf<Int?>(null) }
    val language = LocalLanguage.current
    val linked = rule.drawing
    val editing = controller.book.value.rules.any { it.id == initial.id }
    fun save() {
        val low = parseFixed(price, rule.decimals)
        if (low == null && linked == null && rule.signal == null) { error = "请检查价格和小数位数"; return }
        val end = if (hours < 0) initial.expires else if (hours == 0) null else alertNow() + hours * 3_600_000L
        if (end != null && end <= alertNow()) { error = "请重新选择有效期"; return }
        val next = rule.copy(name = rule.name.trim(), price = low ?: initial.price,
            upper = if (linked == null && rule.signal == null && rule.condition.zone) parseFixed(upper, rule.decimals) else null,
            cooldownSeconds = if (rule.frequency == AlertFrequency.ONCE) 0 else cooldown.toIntOrNull() ?: -1,
            expires = end, firedAt = null, firedBar = null, firedKey = null, enabled = true,
            firedOrdinal = 0, scriptOnceBar = null, firedGaps = emptyMap())
        next.validation()?.let { error = it; return }
        saving = true
        scope.launch {
            try {
                val remote = next.channels.filter { it.remote }
                if (remote.isNotEmpty()) {
                    val settings = controller.loadDestinations()
                    if (remote.any { !settings.valid(it, controller.platform?.startTls == true) }) {
                        error = "请先配置所选通知渠道"
                        configuring = remote.first { !settings.valid(it, controller.platform?.startTls == true) }
                        return@launch
                    }
                }
                if (controller.save(next)) onSaved() else error = "警报保存失败，请检查本机存储"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "无法读取通知渠道" }
            finally { saving = false }
        }
    }
    val c = TradingColors
    val scroll = rememberScrollState()
    configuring?.let { channel ->
        AlertChannelSettings(controller, initialChannel = channel) { configuring = null; error = null }
        return
    }
    editingPart?.let { index ->
        val initialPart = rule.additional.getOrNull(index)
        val part = initialPart ?: AlertClause(rule.frame, AlertCondition.ABOVE,
            parseFixed(price, rule.decimals) ?: initial.price)
        val seed = part.asRule(rule).fresh().copy(name = rule.symbol, frequency = AlertFrequency.BAR,
            cooldownSeconds = 0, channels = setOf(AlertChannel.POPUP), template = "")
        AlertPartEditor(seed, initialPart == null, save = { value ->
            rule = rule.copy(additional = rule.additional.toMutableList().apply {
                if (initialPart == null) add(value) else set(index, value)
            })
            error = null
            editingPart = null
        }, cancel = { editingPart = null })
        return
    }
    @Composable fun conditions(modifier: Modifier) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AlertHeading("触发规则", AppIcons.Rule)
            if (linked == null) AlertTypePicker(rule, initial) { rule = it; error = null }
            AlertInput("警报名称", "alert-name", rule.name, placeholder = "输入警报名称") {
                rule = rule.copy(name = it.take(80))
            }
            if (rule.signal != null) {
                AlertSignalFields(rule, initial, pine) { rule = it; error = null }
            } else {
                AlertSelect("价格来源", "alert-source", rule.source, AlertPrice.entries, { it.label }) { rule = rule.copy(source = it) }
                val choices = AlertCondition.entries.filter { linked == null || it.zone == (linked.tool == DrawingTool.RECTANGLE) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AlertSelect("触发条件", "alert-condition", rule.condition, choices, { it.label }, Modifier.weight(1f)) {
                        rule = rule.copy(condition = it)
                    }
                    if (linked == null) AlertSelect("周期", "alert-frame", rule.frame, (listOf(initial.frame) + Timeframe.presets).distinct(),
                        { it.label }, Modifier.weight(1f)) { rule = rule.copy(frame = it) }
                }
                if (linked == null) {
                    if (rule.condition.zone) {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            AlertInput("区间下限", "alert-price", price, Modifier.weight(1f), numeric = true) { price = it }
                            AlertInput("区间上限", "alert-upper", upper, Modifier.weight(1f), numeric = true) { upper = it }
                        }
                    } else {
                        AlertInput("目标价格", "alert-price", price, numeric = true, trailing = {
                            val value = parseFixed(price, rule.decimals)
                            listOf(false, true).forEach { up ->
                                val valid = value != null && if (up) value <= Long.MAX_VALUE - rule.tick else value >= Long.MIN_VALUE + rule.tick
                                val tag = if (up) "alert-price-plus" else "alert-price-minus"
                                IconButton({
                                    if (value != null && valid) price = formatFixed(if (up) value + rule.tick else value - rule.tick, rule.decimals)
                                }, Modifier.size(34.dp).testTag(tag), enabled = valid) {
                                    Icon(if (up) AppIcons.Add else AppIcons.Remove, if (up) "增加一个最小跳动" else "减少一个最小跳动", Modifier.size(17.dp))
                                }
                            }
                        }) { price = it }
                    }
                } else {
                    Column(Modifier.fillMaxWidth().background(alertFill, AlertShape).padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(linked.tool.label, color = c.Accent, fontWeight = FontWeight.SemiBold)
                        AlertNote("警报跟随原绘图，删除绘图后将停止触发。", icon = AppIcons.Link)
                        if (linked.tool in listOf(DrawingTool.TREND_LINE, DrawingTool.INFO_LINE, DrawingTool.RECTANGLE)) {
                            AlertCheck("向右延展监控", "alert-extend", rule.extend) { rule = rule.copy(extend = it) }
                        }
                    }
                }
            }
            if (linked == null && rule.signal?.dynamic != true)
                CombinationControls(rule, { editingPart = it }) { rule = it; error = null }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AlertSelect("触发频率", "alert-frequency", rule.frequency, AlertFrequency.entries, { it.label }, Modifier.weight(1f)) {
                    rule = rule.copy(frequency = it)
                    if (it == AlertFrequency.INTERVAL && cooldown == "0") cooldown = "60"
                }
                val options = if (initial.expires != null) listOf(-1, 0, 1, 24, 168, 720) else listOf(0, 1, 24, 168, 720)
                AlertSelect("有效期", "alert-expiry", hours, options, { when (it) {
                    -1 -> alertTime(initial.expires!!); 0 -> "永久有效"; 1 -> "1小时"; 24 -> "1天"; 168 -> "7天"; else -> "30天"
                } }, Modifier.weight(1f)) { hours = it }
            }
            if (rule.frequency != AlertFrequency.ONCE) AlertInput("冷却时间（秒）", "alert-cooldown", cooldown, numeric = true) {
                cooldown = it.filter(Char::isDigit).take(5)
            }
            if (rule.frequency == AlertFrequency.CLOSE) AlertNote("收到下一周期报价后，用上一周期最后一笔已接收报价确认。")
        }
    }

    @Composable fun delivery(modifier: Modifier) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            AlertHeading("通知方式", AppIcons.Notifications) {
                Text("配置渠道", Modifier.clip(AlertShape).testTag("alert-configure").clickable(role = Role.Button) {
                    configuring = rule.channels.firstOrNull { it.remote } ?: AlertChannel.EMAIL
                }.padding(vertical = 6.dp, horizontal = 4.dp), color = c.Accent, style = MaterialTheme.typography.labelLarge)
            }
            @Composable fun options(channels: List<AlertChannel>, stacked: Boolean) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    channels.forEach { channel ->
                        val selected = channel in rule.channels
                        val ink = if (selected) c.Accent else c.Muted
                        val tile = Modifier.weight(1f).clip(AlertShape)
                            .background(if (selected) c.Accent.copy(alpha = .10f) else alertFill)
                            .border(1.dp, if (selected) c.Accent.copy(alpha = .75f) else alertBorder, AlertShape)
                            .testTag("alert-channel-$channel").toggleable(selected, role = Role.Checkbox) { on ->
                                rule = rule.copy(channels = if (on) rule.channels + channel else rule.channels - channel)
                            }
                        if (stacked) {
                            Box(tile.heightIn(min = 78.dp), contentAlignment = Alignment.Center) {
                                Column(Modifier.padding(vertical = 10.dp, horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                    Icon(channel.glyph, null, Modifier.size(21.dp), ink)
                                    Text(channel.label, color = if (selected) c.Accent else c.Ink, fontSize = 13.sp,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                                if (selected) Icon(AppIcons.CheckCircle, null, Modifier.align(Alignment.TopEnd).padding(6.dp).size(14.dp), c.Accent)
                            }
                        } else {
                            Row(tile.heightIn(min = 42.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Icon(channel.glyph, null, Modifier.size(17.dp), ink)
                                Text(channel.label, Modifier.weight(1f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (selected) Icon(AppIcons.CheckCircle, null, Modifier.size(15.dp), c.Accent)
                            }
                        }
                    }
                }
            }
            options(AlertChannel.entries.filterNot { it.remote }, true)
            if (AlertChannel.SOUND in rule.channels) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AlertSelect("提示音", "alert-tone", rule.tone, AlertTone.entries, { it.label }, Modifier.weight(1f)) { rule = rule.copy(tone = it) }
                    Row(Modifier.height(42.dp).clip(AlertShape).background(alertFill).border(1.dp, alertBorder, AlertShape)
                        .testTag("alert-preview-sound").clickable(role = Role.Button) {
                            scope.launch {
                                try { player.play(rule.tone.path) } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { error = "无法播放提示音" }
                            }
                        }.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.PlayArrow, null, Modifier.size(18.dp), c.Accent)
                        Text("试听", color = c.Accent, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AlertLabel("外部通知")
                AlertChannel.entries.filter { it.remote }.chunked(2).forEach { options(it, false) }
            }
            var tokens by remember { mutableStateOf(false) }
            AlertInput("自定义消息（可选）", "alert-message", rule.template, placeholder = "留空使用默认警报消息", multi = true,
                labelAction = {
                    Box {
                        Text("插入变量", Modifier.clip(AlertShape).testTag("alert-tokens")
                            .clickable(role = Role.Button) { tokens = true }.padding(vertical = 4.dp),
                            color = c.Accent, style = MaterialTheme.typography.labelLarge)
                        DropdownMenu(tokens, { tokens = false }) {
                            listOf("ticker" to "商品代码", "interval" to "周期", "condition" to "触发条件",
                                "alert_price" to "目标价格", "close" to "触发价格", "time" to "时间", "value" to "指标值",
                                "message" to "脚本消息", "matched" to "满足的条件").forEach { (token, label) ->
                                val value = "{{$token}}"
                                DropdownMenuItem({ Text(language.render(label) + "   " + value) }, {
                                    tokens = false
                                    rule = rule.copy(template = rule.template + value)
                                }, Modifier.testTag("alert-token-$token"), enabled = rule.template.length + value.length <= 1000)
                            }
                        }
                    }
                }) { rule = rule.copy(template = it.take(1000)) }
            if (rule.channels.any { it.remote }) AlertNote("触发后将向所选渠道发送警报内容，请勿在消息中填写密码或交易凭据。")
        }
    }

    AlertShell(if (editing) "编辑警报" else "创建警报", AppIcons.Notifications, "alert-editor", "alert-cancel",
        cancel, 824.dp, 802.dp, rule.symbol + "  ·  " + language.render(rule.frame.label), !saving) { wide ->
        val content = Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll)
        val divider = alertBorder
        if (wide) {
            Row(content.drawBehind { drawLine(divider, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx()) }
                .testTag("alert-editor-columns")) {
                conditions(Modifier.weight(1f).padding(horizontal = 24.dp, vertical = 18.dp))
                delivery(Modifier.weight(1f).padding(horizontal = 24.dp, vertical = 18.dp))
            }
        } else {
            Column(content.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                conditions(Modifier.fillMaxWidth())
                HorizontalDivider(color = divider)
                delivery(Modifier.fillMaxWidth())
            }
        }
        AlertActions("保存并启用", "alert-save", true, saving, ::save, cancel, error) {
            if (wide) AlertNote("本机运行，退出应用、休眠或行情断开后停止监控。", modifier = Modifier.widthIn(max = 370.dp))
        }
    }
}
