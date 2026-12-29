package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.unitrading.app.*
import com.unitrading.broker.*

private data class Firm(val broker: BrokerPlugin, val name: String, val children: List<AccountInfo>, val online: Boolean) {
    val id get() = broker.descriptor.id
    val needsFeed get() = broker is HyperpropUnboundBroker
    val environment get() = broker.descriptor.environment
    val short get() = when (name.lowercase()) {
        "lucid trading" -> "Lucid"
        "take profit trader" -> "TPT"
        "myfundedfutures" -> "MFF"
        "apex trader funding" -> "Apex"
        else -> name
    }
}

private fun AccountInfo.tail() = id.takeLast(4)
private fun String.normalized() = lowercase().filterNot { it.isWhitespace() || it == '-' || it == '·' }

private fun loginLabel(broker: BrokerPlugin, brokers: List<BrokerPlugin>, names: AccountAliases): String {
    val name = names.login(broker.descriptor)
    return if (brokers.any { it !== broker && names.login(it.descriptor).equals(name, true) })
        "$name · " + broker.descriptor.id.takeLast(4) else name
}

@Composable
private fun FirmMark(label: String, size: Dp = 19.dp) {
    val palette = listOf(0xff205be0, 0xff32304e, 0xff1b3552, 0xff007c6c, 0xff5342ae, 0xff136893)
    val color = when (label.substringBefore(" · ").lowercase()) {
        "fundednext" -> 0xff1853ee
        "lucid trading", "lucid" -> 0xff302d52
        "apex" -> 0xff243552
        else -> palette[(label.hashCode() and Int.MAX_VALUE) % palette.size]
    }
    Box(Modifier.size(size).background(Color(color), RoundedCornerShape(size * .27f)), contentAlignment = Alignment.Center) {
        Text(label.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 14.sp, maxLines = 1)
    }
}

private class PickerPosition(val spacing: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val right = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val bottom = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        return IntOffset((anchorBounds.right - popupContentSize.width + spacing).coerceIn(0, right),
            anchorBounds.bottom.coerceIn(0, bottom))
    }
}

@Composable
internal fun DesktopAccountPicker(
    registry: BrokerRegistry, active: BrokerPlugin, accountId: String, controller: AccountAliasesController,
    modifier: Modifier, enabled: Boolean, main: Boolean,
    onSelect: (BrokerPlugin, String) -> Unit,
    onConnect: () -> Unit, onRithmic: (() -> Unit)?, onHyperprop: () -> Unit,
) {
    val brokers by registry.state.collectAsState()
    val names by controller.aliases.collectAsState()
    val catalog = key(active) { active.catalog.collectAsState() }
    val accounts by remember(active) { derivedStateOf { catalog.value.accounts } }
    val company = loginLabel(active, brokers, names)
    val child = accounts.firstOrNull { it.id == accountId }
    val alias = child?.let { names.account(active.descriptor.id, it) } ?: reviewText("选择子账户", "Select account")
    val scope = rememberCoroutineScope()
    val community = LocalCommunity.current
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val state = remember(controller, community, english) { PickerAliases(controller, community, scope, english) }
    var open by remember(active, accountId, enabled) { mutableStateOf(false) }
    val colors = TradingColors
    val env = active.descriptor.environment
    val toolbar = desktopReview || LocalTabletWorkspace.current
    val shape = if (toolbar) MaterialTheme.shapes.small else RoundedCornerShape(9.dp)
    val height = if (toolbar) chartToolHeight() else 39.dp
    fun close() { open = false; state.edit = null }
    Box(modifier.guideAnchor(GuideTarget.ACCOUNT)) {
        Row(Modifier.widthIn(max = 280.dp).height(height).clip(shape).background(colors.Surface)
            .border(1.dp, if (open) colors.Accent else colors.Border, shape)
            .testTag("quick-account-picker").clickable(enabled, role = Role.Button) { state.edit = null; open = true }
            .padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FirmMark(company, 18.dp)
            Text(company, Modifier.weight(1.17f, fill = false), fontSize = 14.sp, lineHeight = 18.sp,
                color = if (enabled) colors.Ink else colors.Muted, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!main) Icon(AppIcons.Lock, reviewText("主账户由主窗口切换", "Login locked to main window"),
                Modifier.size(13.dp).testTag("picker-login-locked"), tint = colors.Muted)
            if (env.live && env != BrokerEnvironment.HYPERPROP) Text("Live", color = colors.Loss, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            Box(Modifier.width(1.dp).height(16.dp).background(colors.Border))
            Text(alias, Modifier.weight(1f, fill = false), fontSize = 14.sp, lineHeight = 18.sp,
                color = if (enabled) colors.Ink else colors.Muted, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (child != null && !alias.endsWith(child.tail())) Text("· " + child.tail(), fontSize = 12.sp, color = colors.Muted, maxLines = 1)
            Icon(if (open) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(16.dp), tint = if (open) colors.Accent else colors.Muted)
        }
        if (open && enabled) {
            val spacing = with(LocalDensity.current) { 8.dp.roundToPx() }
            Popup(popupPositionProvider = remember(spacing) { PickerPosition(spacing) }, onDismissRequest = ::close,
                properties = PopupProperties(focusable = true, dismissOnBackPress = false, dismissOnClickOutside = true)) {
                BoxWithConstraints(Modifier.padding(8.dp)) {
                    PickerContents(if (main) brokers else listOf(active), active, accountId, names, state, main,
                        Modifier.width(minOf(444.dp, maxWidth)).heightIn(max = minOf(646.dp, (maxHeight - 56.dp).coerceAtLeast(220.dp))),
                        ::close, { target, id ->
                            if (!state.busy && registry.plugins.any { it === target } && target.catalog.value.accounts.any { it.id == id } &&
                                (target is HyperpropUnboundBroker || target.market.value.let { it.connected && it.tradingReady })) {
                                close()
                                if (main && brokers.size > 4) state.preference { controller.desktopPicker.visit(target.descriptor.id) }
                                onSelect(target, id)
                            }
                        }, onConnect, onRithmic, onHyperprop)
                }
            }
        }
    }
}

@Composable
private fun observeFirm(plugin: BrokerPlugin, name: String): Firm = key(plugin) {
    // Only changes to accounts or availability should redraw a company, not individual ticks.
    val catalog = plugin.catalog.collectAsState()
    val market = plugin.market.collectAsState()
    val children by remember(plugin) { derivedStateOf { catalog.value.accounts } }
    val online by remember(plugin) { derivedStateOf { market.value.connected && market.value.tradingReady } }
    Firm(plugin, name, children, online)
}

@Composable
private fun PickerContents(
    plugins: List<BrokerPlugin>, active: BrokerPlugin, accountId: String, names: AccountAliases, state: PickerAliases,
    main: Boolean, modifier: Modifier, close: () -> Unit, choose: (BrokerPlugin, String) -> Unit,
    onConnect: () -> Unit, onRithmic: (() -> Unit)?, onHyperprop: () -> Unit,
) {
    val colors = TradingColors
    val settings = state.controller.desktopPicker
    val prefs by settings.settings.collectAsState()
    val activeId = active.descriptor.id
    val all = plugins.map { observeFirm(it, loginLabel(it, plugins, names)) }.associateBy { it.id }
    var filter by remember { mutableStateOf(activeId) }
    val firm = all[filter] ?: all[activeId] ?: return
    val ids = all.keys.toList()
    val chips = prefs.shortcuts(ids, activeId, firm.id)
    var more by remember { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var companies by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val search = remember { FocusRequester() }
    var searchFocused by remember { mutableStateOf(false) }
    val q = (if (more) companies else query).normalized()
    val global = q.isNotEmpty() && !more && all.size > 1
    val ranked = prefs.ranked(ids).map(all::getValue)
    val groups = (if (global) ranked else listOf(firm)).mapNotNull { f ->
        val matchesName = q.isEmpty() || listOf(f.name, f.short, f.broker.descriptor.name).any { it.normalized().contains(q) }
        val matches = f.children.filter { a ->
            val selected = f.broker === active && a.id == accountId
            val show = !prefs.hideReadOnly || !a.readOnly || selected || f.needsFeed
            show && (matchesName || listOf(a.name, a.id, names.account(f.id, a)).any { it.normalized().contains(q) })
        }
        if (matches.isEmpty()) null else f to matches
    }
    val count = groups.sumOf { it.second.size }
    val edit = state.edit
    val currentEdit = edit?.takeIf { it.login === firm.broker && it.child == null }
    LaunchedEffect(filter, q, more, prefs.hideReadOnly) {
        val index = if (!more && q.isEmpty() && firm.id == activeId)
            groups.firstOrNull()?.second?.indexOfFirst { it.id == accountId } ?: 0 else 0
        list.scrollToItem((index - 3).coerceAtLeast(0))
    }
    LaunchedEffect(plugins, edit, prefs.hideReadOnly) {
        if (ids.size <= 4) more = false
        if (filter !in ids) filter = activeId
        if (edit != null && (plugins.none { it === edit.login } || (edit.child != null &&
            groups.none { (f, rows) -> f.broker === edit.login && rows.any { it.id == edit.child } }))) state.edit = null
    }
    fun browse(f: Firm) {
        state.edit = null; filter = f.id; query = ""; companies = ""; more = false
    }
    fun back() {
        when {
            edit != null -> state.edit = null
            add -> add = false
            more && companies.isNotEmpty() -> companies = ""
            more -> more = false
            query.isNotEmpty() -> query = ""
            else -> close()
        }
    }
    Surface(modifier.testTag("quick-account-menu").onPreviewKeyEvent {
        when {
            it.key == Key.Escape -> { if (it.type == KeyEventType.KeyDown) back(); true }
            !add && !more && !state.busy && edit == null && query.isNotBlank() && count == 1 &&
                it.key == Key.Enter && searchFocused -> {
                val (target, children) = groups.single()
                if (it.type == KeyEventType.KeyDown && (target.online || target.needsFeed)) choose(target.broker, children.single().id)
                true
            }
            !add && edit == null && it.isCtrlPressed && it.key == Key.K -> { search.requestFocus(); true }
            else -> false
        }
    }, shape = RoundedCornerShape(15.dp), shadowElevation = 8.dp,
        border = BorderStroke(1.dp, colors.Border), color = colors.Surface) {
        Column {
            Row(Modifier.fillMaxWidth().height(51.dp).padding(start = 16.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (add) IconButton({ add = false }, Modifier.size(28.dp)) {
                    Icon(AppIcons.ArrowBack, reviewText("返回", "Back"), Modifier.size(17.dp))
                }
                Text(when {
                    add -> reviewText("连接新账户", "Connect account")
                    more -> reviewText("选择公司", "Choose firm")
                    else -> reviewText("切换账户", "Switch account")
                }, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = colors.Ink)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!add) {
                        Box(Modifier.size(7.dp).background(if (firm.online) colors.Profit else colors.Muted, CircleShape))
                        Text(LocalLanguage.current.render(firm.environment.label), Modifier.weight(1f, false), color = if (firm.environment.live) colors.Loss else colors.Muted,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(close, Modifier.size(26.dp).testTag("picker-close")) {
                    Icon(AppIcons.Close, reviewText("关闭", "Close"), Modifier.size(17.dp), tint = colors.Muted)
                }
            }
            if (add) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((name, action) in listOf("Tradovate" to onConnect, "Rithmic" to onRithmic, "Hyperprop" to onHyperprop)) {
                        if (action != null) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(colors.Shell)
                            .clickable { close(); action() }.testTag("picker-connect-$name").padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FirmMark(name, 24.dp)
                            Text(name, Modifier.weight(1f), color = colors.Ink, fontSize = 15.sp)
                            Icon(AppIcons.Add, null, Modifier.size(18.dp), tint = colors.Accent)
                        }
                    }
                }
                return@Column
            }
            if (chips.size > 1) FirmChips(chips.map(all::getValue), all.size - chips.size,
                if (!global && !more) firm.id else null, activeId, more, ::browse) {
                state.edit = null; companies = ""; more = !more
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(1f).focusRequester(search).onFocusChanged { searchFocused = it.hasFocus }) {
                    PanelSearch(if (more) companies else query, when {
                        more -> reviewText("搜索公司名称", "Search firms")
                        all.size > 1 -> reviewText("跨公司搜索别名、账号或尾号", "Search all aliases or numbers")
                        else -> reviewText("搜索别名、账号或尾号", "Alias or account number")
                    }, "account-search") { text ->
                        state.edit = null
                        if (more) companies = text.take(80) else query = text.take(80)
                    }
                }
                if (!more) Row(Modifier.height(36.dp).testTag("picker-hide-readonly")
                    .toggleable(prefs.hideReadOnly, role = Role.Switch) { value -> state.preference { settings.hideReadOnly(value) } },
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(reviewText("隐藏只读", "Hide read-only"), fontSize = 13.sp, color = colors.Muted)
                    CompactSwitch(prefs.hideReadOnly, null, Modifier.size(33.dp, 18.dp), checkedTrack = colors.Accent)
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 19.dp, end = 16.dp).height(34.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (currentEdit != null) {
                    PickerAliasInput(state, currentEdit, Modifier.weight(1f))
                    PickerEditActions(state)
                } else {
                    val label = when {
                        more -> reviewText("全部公司 · " + all.size, "All firms · " + all.size)
                        global -> reviewText("${groups.size} 家公司 · $count 个子账户", "${groups.size} firms · $count accounts")
                        else -> firm.name + reviewText(" · 子账户 $count", " · $count accounts")
                    }
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(label, Modifier.weight(1f, false), fontSize = 13.sp, color = colors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (main && !more && !global) IconButton({ state.start(firm.broker, null, firm.broker.descriptor.name) },
                            Modifier.size(23.dp).testTag("rename-login-${firm.id}"), enabled = !state.busy) {
                            Icon(AppIcons.Edit, reviewText("编辑登录别名", "Rename login"), Modifier.size(14.dp), tint = colors.Muted)
                        }
                    }
                    Text(if (more) reviewText("星标置顶", "Pin firms") else reviewText("余额 / 状态", "Balance / status"),
                        Modifier.padding(end = if (more || !main) 0.dp else 31.dp), color = colors.Muted, fontSize = 12.sp)
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("picker-rows"), state = list,
                contentPadding = PaddingValues(start = 9.dp, end = 9.dp, bottom = 7.dp)) {
                if (more) {
                    val found = ranked.filter { f -> listOf(f.name, f.short, f.broker.descriptor.name).any { it.normalized().contains(q) } }
                    if (found.isEmpty()) item { NoResults(reviewText("没有匹配的公司", "No matching firms")) }
                    val sections = if (q.isEmpty()) listOf(found.filter { it.id !in chips }, chips.map(all::getValue)) else listOf(found)
                    sections.forEachIndexed { index, entries ->
                        if (q.isEmpty()) item {
                            Text((if (index == 0) reviewText("更多公司", "More firms") else reviewText("快捷栏", "Quick access")) + " · " + entries.size,
                                Modifier.padding(10.dp, 5.dp), fontSize = 12.sp, color = colors.Muted)
                        }
                        items(entries, key = { it.id }) { f ->
                            FirmRow(f, f.id == firm.id, f.id == activeId, f.id in prefs.pinned,
                                { browse(f) }, { state.preference { settings.pin(f.id) } })
                        }
                    }
                } else {
                    if (!global && !firm.online && !firm.needsFeed && main) item {
                        val connect = when {
                            firm.id.startsWith("tradovate-") -> onConnect
                            firm.id.startsWith("rithmic-") -> onRithmic
                            firm.id == HYPERPROP_BROKER_ID -> onHyperprop
                            else -> null
                        }
                        Row(Modifier.fillMaxWidth().padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(reviewText("连接尚未就绪", "Connection not ready"), Modifier.weight(1f), color = colors.Muted, fontSize = 13.sp)
                            if (connect != null) Text(reviewText("重新连接", "Reconnect"),
                                Modifier.clickable { close(); connect() }.padding(5.dp), fontSize = 13.sp, color = colors.Accent)
                        }
                    }
                    if (count == 0) item {
                        NoResults(if (q.isEmpty() && prefs.hideReadOnly && firm.children.isNotEmpty()) reviewText("只读账户已隐藏", "Read-only accounts hidden")
                            else reviewText("没有匹配的子账户", "No matching accounts"))
                    }
                    for ((f, entries) in groups) {
                        if (global) item {
                            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).background(colors.Shell, RoundedCornerShape(7.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                FirmMark(f.name, 17.dp)
                                Text(f.name, Modifier.weight(1f), fontSize = 14.sp, color = colors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (f.online || f.needsFeed) LocalLanguage.current.render(f.environment.label) else reviewText("未连接", "Offline"),
                                    fontSize = 12.sp, color = if (f.environment.live) colors.Loss else colors.Muted)
                            }
                        }
                        itemsIndexed(entries, key = { _, a -> f.id.length.toString() + ":" + f.id + a.id }) { index, a ->
                            if (index > 0) DividerLine(Modifier.padding(horizontal = 11.dp))
                            val selected = f.id == activeId && a.id == accountId
                            PickerAccountRow(f, a, names.account(f.id, a), selected, main, state, global) {
                                choose(f.broker, a.id)
                            }
                        }
                    }
                }
            }
            if (main) {
                DividerLine()
                PickerSyncStatus(state, close)
                PickerFooter(state) { state.edit = null; add = true }
            }
        }
    }
}

@Composable
private fun NoResults(label: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(label, fontSize = 14.sp, color = TradingColors.Muted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FirmChips(firms: List<Firm>, extra: Int, filter: String?, active: String, more: Boolean,
                      browse: (Firm) -> Unit, toggle: () -> Unit) {
    val colors = TradingColors
    val shape = RoundedCornerShape(18.dp)
    Row(Modifier.fillMaxWidth().padding(start = 15.dp, end = 15.dp, bottom = 7.dp).testTag("picker-firms"),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        firms.forEach { firm ->
            val chosen = firm.id == filter
            val weight = (firm.short.length.coerceIn(4, 12) + 6).toFloat()
            Box(Modifier.weight(weight)) {
                TooltipBox(TooltipDefaults.rememberPlainTooltipPositionProvider(), {
                    PlainTooltip { Text(firm.name + " · " + LocalLanguage.current.render(firm.environment.label)) }
                }, rememberTooltipState(), focusable = false) {
                    Row(Modifier.fillMaxWidth().height(34.dp).clip(shape)
                        .background(if (chosen) colors.Selection else colors.Surface)
                        .border(1.dp, if (chosen) colors.Accent else colors.Border, shape)
                        .testTag("quick-login-${firm.id}").semantics { selected = chosen; contentDescription = firm.name }
                        .clickable { browse(firm) }.padding(horizontal = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        FirmMark(firm.name, 17.dp)
                        Text(firm.short, Modifier.weight(1f, false), fontSize = 13.sp, lineHeight = 16.sp,
                            color = if (chosen) colors.Accent else colors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium)
                        if (!chosen && active == firm.id) Box(Modifier.size(5.dp).background(colors.Profit, CircleShape))
                    }
                }
            }
        }
        if (extra > 0) Row(Modifier.height(34.dp).clip(shape).background(if (more) colors.Selection else colors.Surface)
            .border(1.dp, if (more) colors.Accent else colors.Border, shape).testTag("picker-more").clickable(onClick = toggle)
            .padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(reviewText("更多 $extra", "More $extra"), color = if (more) colors.Accent else colors.Muted, fontSize = 13.sp)
            Icon(if (more) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(15.dp), tint = colors.Muted)
        }
    }
}

@Composable
private fun FirmRow(f: Firm, current: Boolean, active: Boolean, pinned: Boolean, browse: () -> Unit, pin: () -> Unit) {
    val colors = TradingColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(when {
        current -> colors.Selection
        hovered -> colors.Shell
        else -> Color.Transparent
    }).padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).height(49.dp).testTag("picker-company-${f.id}").clickable(source, null, onClick = browse),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FirmMark(f.name, 24.dp)
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(f.name, Modifier.weight(1f, false), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = colors.Ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(f.children.size.toString(), fontSize = 12.sp, color = colors.Muted)
            }
            Text(when {
                f.needsFeed -> reviewText("待选行情", "Choose feed")
                !f.online -> reviewText("未连接", "Offline")
                active -> reviewText("当前交易", "Current")
                f.environment.live -> "Live"
                else -> reviewText("已连接", "Connected")
            }, fontSize = 12.sp, color = if (!f.online) colors.Muted else if (f.environment.live) colors.Loss else colors.Profit)
        }
        IconButton(pin, Modifier.size(32.dp).testTag("picker-pin-${f.id}").semantics { selected = pinned }) {
            Icon(if (pinned) AppIcons.Star else AppIcons.StarBorder, if (pinned) reviewText("取消置顶", "Unpin") else reviewText("置顶", "Pin"),
                Modifier.size(18.dp), tint = if (pinned) colors.Accent else colors.Muted)
        }
    }
}

@Composable
private fun PickerAccountRow(f: Firm, a: AccountInfo, label: String, active: Boolean, main: Boolean,
                             state: PickerAliases, global: Boolean, choose: () -> Unit) {
    val colors = TradingColors
    val session = remember(f.broker, a) { runCatching { f.broker.openSession(a.id) }.getOrNull() }
    val snapshot = session?.state?.collectAsState()
    val summary by remember(session, a, f.online) { derivedStateOf { pickerBalance(snapshot?.value, a, f.online) } }
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val edit = state.edit?.takeIf { it.login === f.broker && it.child == a.id }
    val key = if (global) f.id + "-" + a.id else a.id
    val canPick = (f.online || f.needsFeed) && !state.busy && session != null
    val info = listOfNotNull(a.id, a.name.takeIf { it != a.id && it != label }).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).background(when {
        active || edit != null -> colors.Selection
        hovered -> colors.Shell
        else -> Color.Transparent
    }).padding(start = 11.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        val select = if (edit != null) Modifier else Modifier.testTag("quick-account-$key")
            .semantics { selected = active }.clickable(source, null, enabled = canPick, role = Role.Button, onClick = choose)
        Row(Modifier.weight(1f).then(select).heightIn(min = 59.dp).padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                if (edit != null) PickerAliasInput(state, edit, Modifier.fillMaxWidth())
                else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(label, Modifier.weight(1f, false), fontSize = 15.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold, color = if (active) colors.Accent else if (canPick) colors.Ink else colors.Muted)
                    if (active) Icon(AppIcons.Check, reviewText("当前交易子账户", "Current account"), Modifier.size(16.dp), tint = colors.Accent)
                    if (a.readOnly && !f.needsFeed) Text(reviewText("只读", "Read-only"), color = colors.Muted, fontSize = 12.sp)
                }
                Text(info, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 17.sp, color = colors.Muted)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(groupPriceDigits(summary.amount), Modifier.testTag("account-balance-$key"), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = colors.Ink)
                    Text(a.currency, fontSize = 12.sp, color = colors.Muted)
                }
                val positions = summary.positions
                val orders = summary.orders
                val status = when {
                    f.needsFeed -> reviewText("选择行情来源", "Choose feed")
                    !f.online -> reviewText("未连接", "Offline")
                    positions == null || orders == null -> reviewText("待同步", "Sync pending")
                    else -> (if (positions > 0) reviewText("持仓 $positions", "$positions pos.") else reviewText("空仓", "Flat")) + " · " +
                        (if (orders > 0) reviewText("挂单 $orders", "$orders orders") else reviewText("无挂单", "No orders"))
                }
                Text(status, fontSize = 12.sp, lineHeight = 17.sp, color = when {
                    (positions ?: 0) > 0 -> colors.Profit
                    (orders ?: 0) > 0 -> colors.Accent
                    else -> colors.Muted
                })
            }
        }
        if (edit != null) PickerEditActions(state)
        else if (main) IconButton({ state.start(f.broker, a.id, a.name) },
            Modifier.size(30.dp).testTag("rename-account-$key"), enabled = !state.busy) {
            Icon(AppIcons.Edit, reviewText("修改 $label 的别名", "Rename $label"), Modifier.size(16.dp), tint = colors.Muted)
        }
    }
}

@Composable
private fun PickerFooter(state: PickerAliases, connect: () -> Unit) {
    val colors = TradingColors
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp)) {
        val narrow = maxWidth < 373.dp || LocalDensity.current.fontScale > 1.1f
        Row(Modifier.fillMaxWidth().testTag("alias-management"), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            @Composable fun action(tag: String, title: String, add: Boolean = false, save: Boolean = false, click: () -> Unit) {
                val color = if (state.busy || (!add && !save)) colors.Muted else colors.Accent
                Row(Modifier.clip(RoundedCornerShape(7.dp)).testTag(tag).clickable(!state.busy, role = Role.Button, onClick = click)
                    .height(38.dp).padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(if (add) AppIcons.Add else AppIcons.Download, null, Modifier.size(17.dp).rotate(if (save) 180f else 0f), tint = color)
                    Text(title, fontSize = 13.sp, color = color, fontWeight = if (add || save) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1)
                    if (save && state.dirty) Box(Modifier.size(5.dp).background(colors.Accent, CircleShape))
                }
            }
            action("picker-connect", if (narrow) reviewText("连接", "Add") else reviewText("连接新账户", "Connect"), add = true, click = connect)
            action("aliases-false", if (narrow) reviewText("加载别名", "Load") else reviewText("从云端加载别名", "Load aliases")) { state.sync(false) }
            Box(Modifier.width(1.dp).height(15.dp).background(colors.Border))
            action("aliases-true", reviewText("保存别名到云端", if (narrow) "Save to cloud" else "Save aliases to cloud"), save = true) { state.sync(true) }
        }
    }
}
