package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.unitrading.ui.LocalizedIcon as Icon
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
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.drawing.Drawing
import com.unitrading.chart.drawing.DrawingTool
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToLong

internal class AlertEntry(val feed: String, val chart: String, val spec: Instrument, val frame: Timeframe,
    val quote: Quote?, val price: Long? = null, val drawing: Drawing? = null, val editId: String? = null,
    val signal: IndicatorSignal? = null, val pine: List<Pair<String, String>> = emptyList(), val copyId: String? = null) {
    val fromBell get() = price == null && drawing == null && signal == null && editId == null && copyId == null

    fun newRule(): AlertRule {
        val level = price ?: drawing?.points?.firstOrNull()?.price?.roundToLong() ?: quote?.lastTrade ?: quote?.bid ?: 0
        val base = AlertRule(alertId(), feed, spec.symbol, spec.priceDecimals, spec.tickSize, frame,
            "${spec.symbol} · ${drawing?.tool?.label ?: spec.formatPrice(level)}",
            if (drawing?.tool == DrawingTool.RECTANGLE) AlertCondition.ENTER else AlertCondition.CROSS, level,
            drawing = drawing?.let { DrawingTarget(chart, spec.symbol, it.id, it.tool) },
            extend = drawing?.tool in listOf(DrawingTool.TREND_LINE, DrawingTool.INFO_LINE, DrawingTool.RECTANGLE))
        return if (signal == null) base else base.withSignal(signal, pine.firstOrNull()?.second)
    }
}

@Composable
internal fun AlertButton(open: () -> Unit) {
    ActionIcon(AppIcons.Notifications, "警报", "open-alerts", Modifier.guideAnchor(GuideTarget.ALERTS, revealInScroll = true),
        iconSize = 21.dp, onClick = open)
}

@Composable
internal fun AlertNotice(controller: AlertController) {
    val language = LocalLanguage.current
    val popup by controller.popup.collectAsState()
    popup?.let { event ->
        FloatingNoticeCard(TradingNotice(event.id.hashCode().toLong(), event.body), "alert-notice",
            { controller.popup.compareAndSet(event, null) }, title = event.title)
    }
    val monitoring by controller.monitorNotice.collectAsState()
    monitoring?.let { notice ->
        val tone = if (notice.recovered) NoticeTone.INFO else NoticeTone.ATTENTION
        FloatingNoticeCard(TradingNotice(notice.id, notice.message(language::render), tone), "alert-monitor-notice",
            { controller.monitorNotice.compareAndSet(notice, null) }, title = "警报监控")
    }
    val failure by controller.deliveryFailure.collectAsState()
    failure?.let { problem ->
        val message = problem.symbol + " · " + language.render(problem.channel.label) + " · " + language.render(problem.reason)
        FloatingNoticeCard(TradingNotice(problem.id.hashCode().toLong(), message, NoticeTone.ATTENTION), "alert-delivery-notice",
            { controller.deliveryFailure.compareAndSet(problem, null) }, title = "警报通知异常")
    }
    val error by controller.storageError.collectAsState()
    error?.let { FloatingNoticeCard(TradingNotice(-2, it, NoticeTone.ATTENTION, true), "alert-save-error", null, title = "警报") }
}

@Composable
internal fun AlertCenter(controller: AlertController, entry: AlertEntry, player: TradeSoundPlayer,
    indicators: List<IndicatorConfig>, library: List<SavedPineIndicator>, docked: Boolean = false,
    editorOnly: Boolean = false, phone: Boolean, dismiss: () -> Unit) {
    var editor by remember(if (docked && !phone) null else entry) {
        mutableStateOf(when {
            entry.editId != null -> controller.book.value.rules.firstOrNull {
                it.id == entry.editId && it.feed == entry.feed && it.symbol == entry.spec.symbol
            }
            entry.copyId != null -> controller.book.value.rules.firstOrNull {
                it.id == entry.copyId && it.feed == entry.feed && it.symbol == entry.spec.symbol
            }?.fresh()
            entry.price != null || entry.drawing != null || entry.signal != null -> entry.newRule()
            else -> null
        })
    }
    var channels by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    val book by controller.book.collectAsState()
    var templates by remember { mutableStateOf(false) }
    var removeTemplate by remember { mutableStateOf<String?>(null) }
    var savedTemplate by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val language = LocalLanguage.current
    if (templates) {
        TemplateList(book.templates, entry, use = { editor = it; templates = false }, remove = { removeTemplate = it },
            close = { templates = false })
        removeTemplate?.let { id ->
            book.templates.firstOrNull { it.id == id }?.let { preset ->
                DeleteAlertDialog(preset.rule, "template-confirm-remove", template = true, dismiss = { removeTemplate = null }) {
                    controller.deleteTemplate(id)
                }
            }
        }
        if (!docked) return
    }
    if (channels) { AlertChannelSettings(controller) { channels = false }; if (!docked) return }
    if (editorOnly && editor == null) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    editor?.let { rule ->
        val snapshot = rule.signal?.takeIf { it.mode == SignalMode.PINE }?.config
        val choices by produceState(emptyList<PineAlertChoice>(), indicators, library, snapshot) {
            val configs = if (snapshot == null || snapshot in indicators) indicators else listOf(snapshot) + indicators
            value = withContext(Dispatchers.Default) { pineAlertChoices(configs, library) }
        }
        PhonePanelScale(phone, .88f) {
            AlertEditor(controller, rule, player, onSaved = { editor = null; history = false },
                cancel = { editor = null }, choices = choices,
                pine = entry.pine.takeIf { rule.signal?.config == entry.signal?.config }.orEmpty())
        }
        if (!docked) return
    }
    var now by remember { mutableLongStateOf(alertNow()) }
    LaunchedEffect(Unit) { while (true) { delay(5_000); now = alertNow() } }
    var removing by remember { mutableStateOf<String?>(null) }
    removing?.let { id ->
        if (id.isEmpty()) {
            ClearLogDialog(book.history.size, dismiss = { removing = null }, clear = controller::clearHistory)
        } else book.rules.firstOrNull { it.id == id }?.let { rule ->
            DeleteAlertDialog(rule, "alert-confirm-remove", dismiss = { removing = null }) { controller.delete(id) }
        }
    }
    val c = TradingColors
    val rowCount = if (history) book.history.size else book.rules.size
    val add = { editor = entry.newRule() }
    if (docked) {
        AlertPanelList(controller, book, history, now, entry.spec.symbol, phone, onTab = { history = it },
            add = add, edit = { editor = it }, remove = { removing = it },
            channels = { channels = true }, templates = { templates = true; savedTemplate = null },
            savedTemplate = savedTemplate, saveTemplate = { rule ->
                scope.launch { if (controller.saveTemplate(rule)) savedTemplate = rule.id }
            }, dismiss = dismiss)
        return
    }
    val states by controller.status.collectAsState()
    val health by controller.health.collectAsState()
    val compact = LocalPhonePanel.current
    val listHeight = when {
        !compact -> 574.dp
        rowCount == 0 -> 322.dp
        rowCount == 1 -> 420.dp
        else -> 560.dp
    }
    AlertShell("警报", AppIcons.Notifications, "alert-center", "alert-close", dismiss, 656.dp, listHeight,
        "${entry.spec.symbol}  ·  ${language.render(entry.frame.label)}", action = {
            if (book.rules.isNotEmpty() || history) AlertAction("新建警报", "alert-new", AppIcons.Add, click = add)
        }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = if (compact) 10.dp else 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            @Composable fun tab(label: String, tag: String, count: Int, past: Boolean) {
                val active = history == past
                val color = if (active) c.Accent else c.Muted
                Column(Modifier.testTag(tag).menuFeedback(enabled = !active).selectable(active, role = Role.Tab) { history = past }.drawBehind {
                    if (active) drawLine(color, Offset(0f, size.height - 1.dp.toPx()), Offset(size.width, size.height - 1.dp.toPx()), 2.dp.toPx())
                }) {
                    Row(Modifier.height(48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text(label, fontWeight = FontWeight.SemiBold, color = color, fontSize = 14.sp)
                        if (count > 0) Text(if (past) count.toString() else "$count/$MAX_ALERT_RULES", Modifier.background(color.copy(alpha = .12f), RoundedCornerShape(5.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp), color = color, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                tab("警报列表", "alert-list", book.rules.size, false)
                tab(reviewText("日志", "Log"), "alert-history", book.history.size, true)
            }
            if (compact) {
                ActionIcon(WorkspaceIcons.channels, "通知渠道", "alert-settings", iconSize = 20.dp) { channels = true }
            } else TextButton({ channels = true }, Modifier.testTag("alert-settings"), shape = AlertShape) {
                Icon(WorkspaceIcons.channels, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("通知渠道")
            }
        }
        HorizontalDivider(color = alertBorder)
        controller.storageError.collectAsState().value?.let { AlertNote(it, true, Modifier.padding(12.dp)) }
        if (!history && (book.archivedRules.isNotEmpty() || book.archivedTemplates.isNotEmpty())) {
            AlertNote("已停用不再支持的旧警报和模板，原配置已保留。", modifier = Modifier.padding(12.dp))
        }
        if (rowCount == 0) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                AlertEmptyState(history, compact = maxHeight < 280.dp, add)
            }
        } else if (history) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val desktop = desktopReview
            val wide = desktop && maxWidth >= 600.dp
            LazyColumn(Modifier.fillMaxSize().testTag("alert-events"), contentPadding = PaddingValues(horizontal = 20.dp)) {
                if (wide) item {
                    Row(Modifier.fillMaxWidth().background(c.Raised).padding(10.dp)) {
                        Text(reviewText("警报 / 触发时间", "Alert / Trigger time"), Modifier.weight(1.2f))
                        Text(reviewText("渠道 / 送达状态", "Channel / Delivery"), Modifier.weight(1f))
                    }
                }
                items(book.history, key = { it.id }) { record ->
                    if (desktop) {
                        val info: @Composable () -> Unit = {
                            Text(record.title, style = MaterialTheme.typography.titleSmall)
                            AlertLabel(alertTime(record.time))
                            Text(record.message, style = MaterialTheme.typography.bodySmall)
                        }
                        val results: @Composable () -> Unit = {
                            AlertDeliveryDetails(record) { channels = true }
                        }
                        if (wide) Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1.2f), verticalArrangement = Arrangement.spacedBy(5.dp)) { info() }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) { results() }
                        } else Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            info()
                            results()
                        }
                    } else {
                    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(record.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            AlertLabel(alertTime(record.time))
                        }
                        Text(record.message, style = MaterialTheme.typography.bodyMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            record.results.forEach { (channel, result) ->
                                val attempts = record.attempts[channel] ?: 1
                                val suffix = if (attempts > 1) " · " + language.render("尝试次数") + " " + attempts else ""
                                StatusBadge(language.render(channel.label) + " · " + language.render(result) + suffix, when (result) {
                                    "已发送" -> c.Profit
                                    "待发送" -> c.Muted
                                    "等待重试" -> c.Accent
                                    else -> c.Loss
                                })
                            }
                        }
                    }
                    }
                    HorizontalDivider(color = alertBorder)
                }
            }
            }
        } else {
            LazyColumn(Modifier.weight(1f).testTag("alert-rules"), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(book.rules, key = { it.id }) { rule ->
                    val expired = rule.expires?.let { it <= now } == true
                    val info = health[rule.id]
                    val status = rule.displayStatus(now, states[rule.id], info)
                    Column(Modifier.fillMaxWidth().testTag("alert-rule-${rule.id}").background(alertFill, AlertShape)
                        .border(1.dp, alertBorder, AlertShape).padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(rule.name, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            StatusBadge(status, when (status) {
                                "监控中" -> c.Profit
                                "已触发" -> c.Accent
                                "绘图不存在或不可用", "指标暂不可用", "行情静默", "行情已断开" -> c.Loss
                                else -> c.Muted
                            }, Modifier.testTag("alert-state-${rule.id}").widthIn(max = 150.dp))
                        }
                        Text(rule.symbol + "  ·  " + rule.summary(language), color = c.Accent, style = MaterialTheme.typography.bodyMedium)
                        AlertLabel(rule.feed + "  ·  " + language.render(rule.frequency.label))
                        rule.schedule?.let { schedule ->
                            AlertLabel(schedule.summary(language))
                            if (status == OUTSIDE_SCHEDULE) ScheduleBoundary(schedule, now, rule.expires)
                        }
                        rule.firedAt?.let { AlertLabel(language.render("最近触发") + "  " + alertTime(it)) }
                        rule.expires?.let { AlertLabel(language.render("到期时间") + "  " + alertTime(it)) }
                        if (rule.active(now)) AlertMonitorDetails(rule, info, status, summary = null)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton({ editor = rule.fresh() }, Modifier.testTag("alert-duplicate-${rule.id}")) { Text("复制警报") }
                            if (rule.drawing == null) TextButton({
                                scope.launch {
                                    if (controller.saveTemplate(rule)) savedTemplate = rule.id
                                }
                            }, Modifier.testTag("alert-preset-${rule.id}"), enabled = savedTemplate != rule.id) {
                                Text(if (savedTemplate == rule.id) "模板已保存" else "存为模板")
                            }
                        }
                        HorizontalDivider(Modifier.padding(top = 4.dp), color = alertBorder)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                rule.channels.forEach { Icon(it.glyph, it.label, Modifier.size(17.dp), c.Muted) }
                            }
                            AlertVisibility(controller, book, rule.id, 32)
                            ActionIcon(if (rule.enabled) AppIcons.Pause else AppIcons.PlayArrow, if (rule.enabled) "暂停" else "重新启用",
                                "alert-toggle-${rule.id}", enabled = !expired, iconSize = 19.dp) { scope.launch { controller.toggle(rule.id) } }
                            ActionIcon(AppIcons.Edit, "编辑", "alert-edit-${rule.id}", iconSize = 18.dp) { editor = rule }
                            ActionIcon(AppIcons.Delete, "删除", "alert-delete-${rule.id}", tint = c.Muted, iconSize = 18.dp) { removing = rule.id }
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = alertBorder)
        Row(Modifier.padding(horizontal = if (compact) 12.dp else 18.dp, vertical = if (compact) 5.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AlertNote("本机运行，退出应用、休眠或行情断开后停止监控。", modifier = Modifier.weight(1f))
            if (!history) TextButton({ templates = true; savedTemplate = null }, Modifier.testTag("alert-open-templates")) {
                Text("警报模板")
                if (book.templates.isNotEmpty()) Text("  ${book.templates.size}")
            }
            if (history && rowCount > 0) TextButton({ removing = "" }, Modifier.testTag("alert-clear")) {
                Text(reviewText("清空日志", "Clear log"), color = c.Loss)
            }
        }
    }
}

@Composable
internal fun AlertEmptyState(history: Boolean, compact: Boolean, add: () -> Unit, showCreate: Boolean = true, currentSymbol: String? = null) {
    val c = TradingColors
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(if (compact) 8.dp else 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        if (!compact) {
            Box(contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(168.dp, 72.dp)) {
                    val y = size.height / 2
                    drawLine(c.Accent.copy(alpha = .45f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())))
                    drawCircle(c.Accent.copy(alpha = .07f), y)
                    drawCircle(c.Surface, y * .82f)
                    drawCircle(c.Accent.copy(alpha = .14f), y * .82f)
                }
                Icon(if (history) AppIcons.History else AppIcons.Notifications, null, Modifier.size(29.dp), c.Accent)
            }
            Spacer(Modifier.height(14.dp))
        }
        Text(if (history) "暂无触发记录" else "暂无警报", style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
        if (!compact || history) {
            Text(if (history) "警报触发后，可在这里查看时间、消息和发送结果。" else "设置目标价格和通知方式，也可从绘图菜单创建警报。保存后，点图表上的铃铛价签可编辑警报。",
                Modifier.widthIn(max = 340.dp).padding(top = 6.dp), color = c.Muted,
                textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        }
        if (!history && showCreate) {
            Spacer(Modifier.height(if (compact) 8.dp else 20.dp))
            if (currentSymbol.isNullOrBlank()) AlertAction("新建警报", "alert-new", AppIcons.Add, click = add)
            else Button(add, Modifier.testTag("alert-new"), colors = brandButtonColors()) {
                Icon(AppIcons.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(reviewText("为 $currentSymbol 创建警报", "Create alert for $currentSymbol"))
            }
        }
    }
}

internal fun AlertRule.displayStatus(now: Long, state: String?, info: AlertHealth?): String {
    val expired = expires?.let { it <= now } == true
    val detail = state ?: "等待行情"
    return when {
        expired -> "已过期"
        !enabled && frequency == AlertFrequency.ONCE && firedAt != null -> "已触发"
        !enabled -> "已暂停"
        !monitoring(now) -> OUTSIDE_SCHEDULE
        detail == OUTSIDE_SCHEDULE -> "等待行情"
        else -> info?.state(detail, now) ?: detail
    }
}

@Composable
internal fun AlertDeliveryDetails(record: AlertRecord, channels: () -> Unit) {
    val c = TradingColors
    val language = LocalLanguage.current
    if (record.results.isEmpty()) Text("—", color = c.Muted)
    record.results.forEach { (channel, result) ->
        val attempts = record.attempts[channel]
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(channel.label, style = MaterialTheme.typography.bodySmall)
                if (attempts != null && attempts > 1) AlertLabel(reviewText("已尝试 $attempts 次", "$attempts attempts"))
            }
            ReviewLabel(language.render(result), when (result) {
                "已发送" -> c.Profit
                "待发送" -> c.Muted
                "等待重试" -> c.Caution
                else -> c.Loss
            })
        }
    }
    if (record.results.values.any { it != "已发送" && it != "待发送" }) TextButton(channels) {
        Text(reviewText("查看通知渠道","Check notification channels"))
    }
}
