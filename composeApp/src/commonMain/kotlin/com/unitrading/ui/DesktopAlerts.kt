package com.unitrading.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch

private val alertSortIcon by lazy {
    ImageVector.Builder("SortAlerts", 20.dp, 20.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f) {
            moveTo(6f, 3f); verticalLineTo(20f)
            moveTo(2f, 16f); lineTo(6f, 20f); lineTo(10f, 16f)
            moveTo(11f, 5f); horizontalLineTo(22f)
            moveTo(11f, 10f); horizontalLineTo(19f)
            moveTo(11f, 15f); horizontalLineTo(16f)
        }
    }.build()
}

@Composable
internal fun AlertDockFrame(modifier: Modifier, content: @Composable () -> Unit) =
    SlidingDockFrame(modifier, "desktop-alerts", content)

@Composable
internal fun SlidingDockFrame(modifier: Modifier, tag: String, content: @Composable () -> Unit) {
    val slide = remember { Animatable(1f) }
    LaunchedEffect(Unit) { slide.animateTo(0f, tween(165)) }
    Box(modifier.clipToBounds()) {
        Surface(Modifier.fillMaxSize().graphicsLayer { translationX = size.width * slide.value }
            .testTag(tag), color = TradingColors.Surface, content = content)
    }
}

@Composable
internal fun AlertPanelList(
    controller: AlertController, book: AlertBook, history: Boolean, now: Long, symbol: String, phone: Boolean,
    onTab: (Boolean) -> Unit, add: () -> Unit, edit: (AlertRule) -> Unit, remove: (String) -> Unit,
    channels: () -> Unit, templates: () -> Unit, savedTemplate: String?, saveTemplate: (AlertRule) -> Unit,
    dismiss: () -> Unit,
) {
    val c = TradingColors
    val language = LocalLanguage.current
    val scope = rememberCoroutineScope()
    val toolSize = if (phone) 44.dp else 34.dp
    var expandedRule by remember { mutableStateOf<String?>(null) }
    val states by controller.status.collectAsState()
    val health by controller.health.collectAsState()
    var query by remember { mutableStateOf("") }
    var logQuery by remember { mutableStateOf("") }
    var alphabetical by remember { mutableStateOf(false) }
    var searching by remember(history) { mutableStateOf(false) }
    val input = if (history) logQuery else query
    val rulesState = rememberLazyListState()
    val logState = rememberLazyListState()
    val rules = remember(book.rules, query, alphabetical, language) {
        val term = query.trim()
        val filtered = if (term.isEmpty()) book.rules else book.rules.filter {
            it.name.contains(term, true) || it.symbol.contains(term, true) || it.summary(language).contains(term, true)
        }
        if (alphabetical) filtered.sortedBy { it.name.lowercase() } else filtered
    }
    // Saving prepends a rule. LazyColumn would otherwise keep the previous first row anchored.
    LaunchedEffect(rules.firstOrNull()?.id) {
        if (!alphabetical && rules.isNotEmpty()) rulesState.scrollToItem(0)
    }
    val days = remember(book.history, logQuery) {
        val term = logQuery.trim()
        book.history.filter {
            term.isEmpty() || it.title.contains(term, true) || it.message.contains(term, true) ||
                it.symbol.orEmpty().contains(term, true) || it.contract.orEmpty().contains(term, true)
        }.groupBy { alertTime(it.time).substringBefore(' ') }
    }
    Column(Modifier.fillMaxSize().testTag("alert-center")) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, top = if (phone) 0.dp else 9.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).height(if (phone) 46.dp else 36.dp).background(c.Shell, RoundedCornerShape(8.dp))
                .padding(3.dp).selectableGroup()) {
                @Composable fun RowScope.tab(past: Boolean, text: String, count: Int) {
                    val selected = history == past
                    val color = if (selected) c.Ink else c.Muted
                    Row(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(6.dp))
                        .background(if (selected) c.Surface else c.Shell)
                        .testTag(if (past) "alert-history" else "alert-list")
                        .selectable(selected, role = Role.Tab) { onTab(past) },
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        if (count > 0) Text(if (!past) "$count/$MAX_ALERT_RULES" else if (count > 99) "99+" else count.toString(),
                            Modifier.padding(start = 5.dp).background(c.Accent.copy(alpha = .10f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 5.dp), color = c.Accent, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                }
                tab(false, "警报", book.rules.size)
                tab(true, reviewText("日志", "Log"), book.history.size)
            }
            if (!phone) HelpShortcut(if (history) "12-07" else "12-01", "help-alerts", toolSize, "警报帮助")
            ActionIcon(AppIcons.Close, "关闭", "alert-close", Modifier.size(toolSize), iconSize = 18.dp, onClick = dismiss)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (history) {
                Text(reviewText("触发记录", "Alert events"), Modifier.weight(1f).padding(start = 6.dp), color = c.Muted, fontSize = 12.sp)
            } else {
                if (!phone && (book.rules.isNotEmpty() || input.isNotBlank())) ActionIcon(AppIcons.Add, "新建警报", "alert-new", Modifier.size(toolSize), tint = c.Accent, iconSize = 22.dp, onClick = add)
                Text(symbol, Modifier.weight(1f).padding(start = if (phone) 6.dp else 0.dp),
                    color = c.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ActionIcon(AppIcons.Search, reviewText("搜索", "Search"), "alert-search-toggle", Modifier.size(toolSize),
                iconSize = 19.dp) {
                if (searching || input.isNotEmpty()) {
                    if (history) logQuery = "" else query = ""
                    searching = false
                } else searching = true
            }
            if (!history) {
                if (!phone) ActionIcon(alertSortIcon, if (alphabetical) reviewText("恢复默认排序", "Restore default order")
                    else reviewText("按名称排序", "Sort by name"), "alert-sort",
                    Modifier.size(toolSize), tint = if (alphabetical) c.Accent else c.Muted, iconSize = 18.dp) {
                    alphabetical = !alphabetical
                    scope.launch { rulesState.scrollToItem(0) }
                }
                ActionIcon(AppIcons.Folder, "警报模板", "alert-open-templates", Modifier.size(toolSize), iconSize = 18.dp, onClick = templates)
            } else if (book.history.isNotEmpty() && input.isBlank()) {
                ActionIcon(AppIcons.DeleteSweep, reviewText("清空日志", "Clear log"), "alert-clear", Modifier.size(toolSize), iconSize = 19.dp) { remove("") }
            }
            ActionIcon(WorkspaceIcons.channels, "通知渠道", "alert-settings", Modifier.size(toolSize), iconSize = 19.dp, onClick = channels)
            if (phone && !history) ActionIcon(AppIcons.Add, "新建警报", "alert-new", Modifier.size(toolSize),
                tint = c.Accent, iconSize = 24.dp, onClick = add)
        }
        if (searching || input.isNotEmpty()) Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            PanelSearch(input, if (history) reviewText("搜索消息、名称或品种", "Search messages, names or symbols")
                else reviewText("搜索名称、品种或条件", "Search names, symbols or conditions"), "alert-search") {
                if (history) logQuery = it else query = it
                scope.launch { (if (history) logState else rulesState).scrollToItem(0) }
            }
        }
        HorizontalDivider(color = alertBorder)
        controller.storageError.collectAsState().value?.let { AlertNote(it, true, Modifier.padding(10.dp)) }
        if (!history && (book.archivedRules.isNotEmpty() || book.archivedTemplates.isNotEmpty())) {
            AlertNote("已停用不再支持的旧警报和模板，原配置已保留。", modifier = Modifier.padding(10.dp))
        }
        if (if (history) days.isEmpty() else rules.isEmpty()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 15.dp), contentAlignment = Alignment.Center) {
                if (input.isNotBlank()) Text(reviewText("没有匹配的结果", "No matches"), color = c.Muted)
                else AlertEmptyState(history, maxHeight < 280.dp, add, showCreate = !phone, currentSymbol = symbol)
            }
        } else if (history) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("alert-events"), state = logState) {
                days.forEach { (day, records) ->
                    item("date-$day") {
                        Text(day, Modifier.fillMaxWidth().background(c.Shell).padding(horizontal = 14.dp, vertical = 6.dp),
                            color = c.Muted, fontSize = 12.sp)
                    }
                    items(records, key = { it.id }) { record -> AlertLogRow(record, channels) }
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("alert-rules"), state = rulesState) {
                items(rules, key = { it.id }) { rule ->
                    val info = health[rule.id]
                    val status = rule.displayStatus(now, states[rule.id], info)
                    val open = expandedRule == rule.id
                    val row = if (!phone) Modifier else Modifier
                        .background(if (open) c.Accent.copy(alpha = .05f) else c.Surface)
                        .clickable { expandedRule = if (open) null else rule.id }
                    Column(Modifier.fillMaxWidth().testTag("alert-rule-${rule.id}").then(row)
                        .padding(horizontal = 12.dp, vertical = if (phone) 12.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(rule.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            StatusBadge(status, when (status) {
                                "监控中" -> c.Profit
                                "已触发" -> c.Accent
                                "绘图不存在或不可用", "指标暂不可用", "行情静默", "行情已断开" -> c.Loss
                                else -> c.Muted
                            }, Modifier.testTag("alert-state-${rule.id}").widthIn(max = 118.dp))
                            AlertVisibility(controller, book, rule.id, if (phone) 42 else 28)
                            if (phone) Icon(if (open) AppIcons.ExpandLess else AppIcons.ExpandMore,
                                null, Modifier.size(17.dp), c.Muted)
                        }
                        val summary = rule.symbol + "  ·  " + rule.summary(language)
                        if (phone) {
                            Text(summary, color = c.Muted, fontSize = 13.sp, maxLines = if (open) Int.MAX_VALUE else 2,
                                overflow = TextOverflow.Ellipsis)
                            if (!open) return@Column
                            Text(rule.feed + "  ·  " + language.render(rule.frequency.label) + "  ·  " +
                                rule.channels.joinToString(" / ") { language.render(it.label) },
                                color = c.Muted, fontSize = 12.sp)
                        } else if (rule.active(now)) AlertMonitorDetails(rule, info, status, summary)
                        else AlertLabel(summary + "  ·  " + language.render(rule.frequency.label))
                        rule.schedule?.let {
                            AlertLabel(it.summary(language))
                            if (status == OUTSIDE_SCHEDULE) ScheduleBoundary(it, now, rule.expires)
                        }
                        rule.firedAt?.let { AlertLabel(language.render("最近触发") + "  " + alertTime(it)) }
                        rule.expires?.let { AlertLabel(language.render("到期时间") + "  " + alertTime(it)) }
                        if (phone) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                val enabled = rule.expires?.let { it <= now } != true
                                TextButton({ scope.launch { controller.toggle(rule.id) } },
                                    Modifier.testTag("alert-toggle-${rule.id}"), enabled = enabled) {
                                    Text(if (rule.enabled) "暂停" else reviewText("启用", "Enable"))
                                }
                                TextButton({ edit(rule) }, Modifier.testTag("alert-edit-${rule.id}")) { Text("编辑") }
                                TextButton({ remove(rule.id) }, Modifier.testTag("alert-delete-${rule.id}")) {
                                    Text("删除", color = c.Loss)
                                }
                                ActionIcon(WorkspaceIcons.copy, "复制警报", "alert-duplicate-${rule.id}", Modifier.size(44.dp),
                                    iconSize = 18.dp) { edit(rule.fresh()) }
                                if (rule.drawing == null) {
                                    val saved = rule.id == savedTemplate
                                    ActionIcon(if (saved) AppIcons.Check else AppIcons.Folder, if (saved) "模板已保存" else "存为模板",
                                        "alert-preset-${rule.id}", Modifier.size(44.dp), enabled = !saved, iconSize = 18.dp) { saveTemplate(rule) }
                                }
                            }
                            if (rule.active(now)) AlertMonitorDetails(rule, info, status, summary = null)
                        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                rule.channels.forEach { Icon(it.glyph, it.label, Modifier.size(15.dp), c.Muted) }
                            }
                            val button = Modifier.size(30.dp)
                            ActionIcon(if (rule.enabled) AppIcons.Pause else AppIcons.PlayArrow, if (rule.enabled) "暂停" else "重新启用",
                                "alert-toggle-${rule.id}", button, enabled = rule.expires?.let { it <= now } != true, iconSize = 18.dp) {
                                scope.launch { controller.toggle(rule.id) }
                            }
                            ActionIcon(AppIcons.Edit, "编辑", "alert-edit-${rule.id}", button, iconSize = 16.dp) { edit(rule) }
                            ActionIcon(WorkspaceIcons.copy, "复制警报", "alert-duplicate-${rule.id}", button, iconSize = 17.dp) { edit(rule.fresh()) }
                            if (rule.drawing == null) {
                                val saved = rule.id == savedTemplate
                                ActionIcon(if (saved) AppIcons.Check else AppIcons.Folder, if (saved) "模板已保存" else "存为模板",
                                    "alert-preset-${rule.id}", button, enabled = !saved, iconSize = 17.dp) { saveTemplate(rule) }
                            }
                            ActionIcon(AppIcons.Delete, "删除", "alert-delete-${rule.id}", button, tint = c.Muted, iconSize = 17.dp) { remove(rule.id) }
                        }
                    }
                    HorizontalDivider(color = alertBorder)
                }
            }
        }
        HorizontalDivider(color = alertBorder)
        AlertNote("本机运行，退出应用、休眠或行情断开后停止监控。", modifier = Modifier.padding(10.dp))
    }
}

@Composable
private fun AlertLogRow(record: AlertRecord, channels: () -> Unit) {
    val c = TradingColors
    var expanded by remember(record.id) { mutableStateOf(false) }
    val issue = record.results.values.any { it != "已发送" && it != "待发送" }
    Column(Modifier.fillMaxWidth().testTag("alert-event-${record.id}")
        .background(if (expanded) c.Accent.copy(alpha = .06f) else c.Surface)
        .clickable { expanded = !expanded }.padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(record.title, Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
            if (issue) Icon(AppIcons.ErrorOutline, "警报通知异常", Modifier.size(16.dp), c.Caution)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp), c.Muted)
        }
        Text(record.message, fontSize = 13.sp, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
        AlertLabel(listOfNotNull(record.symbol, record.contract, alertTime(record.time).substringAfter(' '))
            .distinct().joinToString("  ·  "))
        if (expanded) {
            if (record.price != null && record.decimals != null && record.decimals in 0..8) {
                Text(reviewText("触发价", "Trigger price") + "  " + com.unitrading.broker.formatFixed(record.price, record.decimals),
                    Modifier.testTag("alert-log-price-${record.id}"), color = c.Accent, fontWeight = FontWeight.SemiBold)
            }
            AlertDeliveryDetails(record, channels)
        }
    }
    HorizontalDivider(color = alertBorder)
}

@Composable
internal fun AlertVisibility(controller: AlertController, book: AlertBook, id: String, size: Int) {
    val scope = rememberCoroutineScope()
    val hidden = id in book.hiddenChartIds
    ActionIcon(if (hidden) AppIcons.VisibilityOff else AppIcons.Visibility,
        if (hidden) reviewText("在图表显示此警报", "Show this alert on charts")
        else reviewText("隐藏此警报的图表标记，继续监控", "Hide only this alert on charts and keep monitoring"),
        "alert-chart-visibility-$id", Modifier.size(size.dp),
        tint = if (hidden) TradingColors.Accent else TradingColors.Muted, iconSize = 18.dp) {
        scope.launch { controller.toggleChartVisibility(id) }
    }
}
