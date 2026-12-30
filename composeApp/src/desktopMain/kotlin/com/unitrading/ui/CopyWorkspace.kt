package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*

private val outline = RoundedCornerShape(10.dp)

@Composable
internal fun CopyWorkspaceDialog(logs: Boolean, dismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(20.dp).widthIn(max = if (logs) 840.dp else 680.dp)
            .heightIn(max = 780.dp).fillMaxSize(), shape = MaterialTheme.shapes.large,
            color = TradingColors.Surface, contentColor = TradingColors.Ink, border = BorderStroke(1.dp, TradingColors.Border)) {
            content()
        }
    }
}

private val LocalOpenCopyGroups = staticCompositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun CopyWorkspace(
    view: CopyView, selected: CopyGroup?, flagged: Set<String>, choose: (String) -> Unit,
    create: () -> Unit, logs: () -> Unit, switch: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit,
) {
    val c = TradingColors
    val t = copyWords()
    val navigation = LocalCopyDock.current?.navigation
    var query by remember(navigation) { navigation?.search ?: mutableStateOf("") }
    var drawer by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("copy-workspace")) {
        val size = CopySizing(maxWidth, maxHeight, LocalLanguage.current == UiLanguage.ENGLISH)
        @Composable fun groups() {
            GroupList(view, selected, flagged, query, { query = it }, { drawer = false; choose(it) },
                { drawer = false; create() }, { drawer = false; logs() },
                switch?.let { action -> { drawer = false; action() } }, { drawer = false })
        }
        val open: (() -> Unit)? = if (size.drawer) ({ drawer = true }) else null
        CompositionLocalProvider(LocalCopySizing provides size, LocalOpenCopyGroups provides open) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (!size.drawer) {
                        groups()
                        VerticalDivider(color = c.copyBorder)
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        content()
                        if (selected == null) {
                            if (open != null) TextButton(open, Modifier.testTag("copy-open-groups")) {
                                Icon(CopyGlyph.List, null, Modifier.size(16.dp))
                                Text(t("  复制组", "  Groups"))
                            }
                            Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(AppIcons.CopyTrading, null, Modifier.size(42.dp), c.Accent)
                                Spacer(Modifier.height(16.dp))
                                Text(t("让其他账户跟随主账户", "Follow a leader account"), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                                Text(t("连接 TDV 或 Rithmic 模拟账户，在启动时确认合约和额度。",
                                    "Connect demo accounts on TDV or Rithmic. Review contracts and limits at start."),
                                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium, color = c.Muted)
                                Button(create, Modifier.testTag("copy-first-group"), colors = brandButtonColors(), shape = outline) {
                                    Text(t("新建复制组", "Create a group"))
                                }
                            }
                        }
                    }
                }
                CopyFooter(view, selected)
            }
            if (drawer && size.drawer) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .20f)).clickable { drawer = false })
                Surface(Modifier.width(size.side).fillMaxHeight(), color = c.Surface, shadowElevation = 8.dp) { groups() }
            }
        }
    }
}

@Composable
private fun GroupList(view: CopyView, selected: CopyGroup?, flagged: Set<String>, query: String,
                      search: (String) -> Unit, choose: (String) -> Unit, create: () -> Unit,
                      logs: () -> Unit, switch: (() -> Unit)?, close: () -> Unit) {
    val c = TradingColors
    val t = copyWords()
    val size = LocalCopySizing.current
    val shape = RoundedCornerShape(7.dp)
    val short = size.height < 600.dp
    Column(Modifier.width(size.side).fillMaxHeight().testTag("copy-groups")
        .padding(horizontal = if (size.tight) 8.dp else 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).padding(top = if (short) 10.dp else 20.dp,
            bottom = if (short) 9.dp else 15.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (size.drawer) ActionIcon(AppIcons.Close, t("收起复制组", "Close groups"), "copy-close-groups",
                Modifier.size(26.dp), tint = c.Muted, iconSize = 16.dp, onClick = close)
            Text(t("复制组", "Groups"), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            CopyBadge(view.groups.size.toString(), count = true)
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(31.dp).clip(shape).background(c.Brand)
                .testTag("copy-new").clickable(role = Role.Button, onClick = create), contentAlignment = Alignment.Center) {
                Icon(CopyGlyph.Plus, t("新建复制组", "New copy group"), Modifier.size(19.dp), c.OnBrand)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).background(c.copyRaised, shape)
            .height(33.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Icon(CopyGlyph.Search, null, Modifier.size(15.dp), c.Muted)
            BasicTextField(query, { search(it.take(96)) }, Modifier.weight(1f).testTag("copy-groups-search"),
                singleLine = true, textStyle = MaterialTheme.typography.bodySmall.copy(color = c.Ink, fontSize = 12.sp),
                cursorBrush = SolidColor(c.Accent), decorationBox = { input ->
                    Box {
                        if (query.isEmpty()) Text(t("搜索组名或合约", "Group or contract"), color = c.Muted,
                            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        input()
                    }
                })
            if (query.isNotEmpty()) Icon(AppIcons.Close, t("清除搜索", "Clear search"),
                Modifier.size(16.dp).clickable { search("") }, c.Muted)
        }
        val groups = view.groups.filter { g ->
            val q = query.trim()
            g.name.contains(q, true) || view.trialSetups[g.id]?.scope.orEmpty().any { it.contains(q, true) } ||
                view.bound[g.master].orEmpty().any { it.contains(q, true) }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(groups, key = { it.id }) { g ->
                val active = selected?.id == g.id
                val symbol = view.trialSetups[g.id]?.symbol ?: view.bound[g.master]?.sorted()?.firstOrNull()
                val product = symbol?.let { (copyDelivery(it)?.dropLast(5) ?: it).take(4) }
                val hue = when (product) {
                    "ES", "MES" -> if (c.Surface.luminance() > .4f) Color(0xff7256be) else Color(0xffbea6ff)
                    "GC", "MGC" -> c.Caution
                    else -> c.Accent
                }
                val marker = when { g.id in flagged -> c.Caution; g.id in view.active -> c.Profit; else -> c.Muted.copy(alpha = .75f) }
                Row(Modifier.fillMaxWidth().heightIn(min = if (size.large) 74.dp else 68.dp).clip(outline)
                    .background(if (active) c.copyTint else c.Surface)
                    .border(1.dp, if (active) c.Accent.copy(alpha = .23f) else Color.Transparent, outline)
                    .clickable(role = Role.Button) { choose(g.id) }.testTag("copy-select-${g.id}")
                    .padding(if (size.tight) 7.dp else 11.dp, 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (size.tight) 7.dp else 10.dp)) {
                    Box(Modifier.size(if (size.tight) 30.dp else 34.dp).background(hue.copy(alpha = .095f), outline),
                        contentAlignment = Alignment.Center) {
                        if (product == null) Icon(AppIcons.CopyTrading, null, Modifier.size(17.dp), hue)
                        else Text(product, fontSize = if (product.length > 3) 10.sp else 12.sp, color = hue, fontWeight = FontWeight.Bold)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(g.name, fontSize = 14.sp, lineHeight = 20.sp, color = if (active) c.Accent else c.Ink, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val n = g.followers.size
                        Text((symbol?.let { "$it · " } ?: "") + t("$n 个跟随", "$n followers"),
                            fontSize = 12.sp, lineHeight = 17.sp, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    StatusDot(marker, size = 7.dp)
                }
            }
            if (groups.isEmpty() && query.isNotBlank()) item {
                Text(t("没有匹配的复制组", "No matching groups"), Modifier.padding(10.dp), color = c.Muted, fontSize = 12.sp)
            }
        }
        if (switch != null) CopyButton(t("切换主账户", "Switch leader"), AppIcons.CopyTrading,
            "copy-open-leaders", height = 36.dp, fontSize = 13.sp, onClick = switch)
        CopyButton(t("日志与提醒", "Logs & alerts"), CopyGlyph.Adjust, "copy-log-toggle", height = 38.dp,
            fontSize = 13.sp, onClick = logs)
        ModalHelpButton("16-01", "copy-guide", t("复制交易指南", "Copy trading guide"), t("复制交易指南", "Copy trading guide"))
        Column(Modifier.padding(2.dp, if (short) 6.dp else 12.dp).fillMaxWidth()
            .background(c.Caution.copy(alpha = .085f), outline).padding(horizontal = 13.dp, vertical = if (short) 7.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(CopyGlyph.Warn, null, Modifier.size(15.dp), c.Caution)
                Text(t("测试阶段", "In testing"), color = c.Caution, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold)
            }
            Text(t("仅使用模拟账户测试，请勿使用实盘账户。", "Use demo accounts only. Avoid live accounts."),
                color = c.Caution, fontSize = 12.sp, lineHeight = 19.sp)
        }
    }
}

@Composable
private fun CopyFooter(view: CopyView, g: CopyGroup?) {
    val t = copyWords()
    val c = TradingColors
    val size = LocalCopySizing.current
    val members = g?.members().orEmpty()
    val choices = view.accounts.filter { it.account in members }
    val channels = choices.groupBy { it.channel(it.account) }
    HorizontalDivider(color = c.copyBorder)
    Row(Modifier.fillMaxWidth().height(27.dp).padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        if (!size.drawer && channels.isNotEmpty()) {
            channels.entries.take(if (size.tight) 1 else 2).forEach { (name, accounts) ->
                StatusDot(if (accounts.all { it.ready }) c.Profit else c.Caution, size = 6.dp)
                Text(name, Modifier.widthIn(max = 146.dp), fontSize = 11.5.sp, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            VerticalDivider(Modifier.height(13.dp), color = c.copyBorder)
        }
        Icon(AppIcons.CopyTrading, null, Modifier.size(14.dp), c.Muted)
        Text(t("${view.active.size} 组运行中", "${view.active.size} running"), color = c.Muted, fontSize = 11.5.sp)
        if (view.archiveError) Text(t("日志保存失败", "Log save failed"), color = c.Loss, fontSize = 11.5.sp)
        Spacer(Modifier.weight(1f))
        if (choices.any { it.live }) CopyBadge(t("实盘", "LIVE"), c.Loss)
        Text(t("关闭标签页后继续复制，暂停不会撤单或平仓。", "Closing this tab keeps copying. Pausing leaves orders and positions."),
            Modifier.widthIn(max = size.width * .52f), color = c.Muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun CopyGroupWorkspace(
    g: CopyGroup, view: CopyView, latest: () -> CopyView, status: String, tint: Color, issues: Set<CopyAccount>,
    edit: () -> Unit, delete: () -> Unit, toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit,
    actions: @Composable () -> Unit, details: @Composable (CopyAccount, CopyFollower?) -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    val setup = view.trialSetups[g.id]
    val contracts = remember(g, setup, view.bound, view.books) {
        (setup?.scope.orEmpty() + view.comparisonSymbols(g)).distinctBy { copyDelivery(it) ?: it }
    }
    val events = remember(g.id, view.events) { view.events.filter { it.group == g.id } }
    val active = g.id in view.active
    val size = LocalCopySizing.current
    val open = LocalOpenCopyGroups.current
    val pad = size.inset
    val navigation = LocalCopyDock.current?.navigation
    val page = remember(navigation, g.id) { navigation?.page?.takeIf { it.id == g.id } ?: CopyGroupPage(g.id) }
    SideEffect { navigation?.page = page }
    var full by page.expanded
    var delivery by page.symbol
    var tab by page.section
    var filter by page.filter
    var logFilter by page.logFilter
    var logOwner by page.logAccount
    var limits by remember { mutableStateOf(false) }
    var config by remember { mutableStateOf(false) }
    var account by remember(g) { mutableStateOf<CopyAccount?>(null) }
    val symbol = contracts.firstOrNull { it == delivery } ?: contracts.firstOrNull()
    val members = g.members()
    val logAccount = logOwner?.let { (broker, id) -> members.singleOrNull { it.broker == broker && it.account == id } }
    val rows = members.mapIndexed { i, key ->
        val f = g.followers.getOrNull(i - 1)
        val position = view.comparedPosition(key, symbol)
        val diff = if (f == null || symbol == null || position == null) null else view.difference(g, f, symbol)
        WorkspaceAccount(key, f, i - 1, view.accounts.singleOrNull { it.account == key }, position, diff, key in issues)
    }
    val paused = !active && g.id !in view.preparing && g.id in view.startedGroups
    val master = view.books[g.master]
    val reason = when {
        g.needsReview -> null
        paused && master?.rows?.any { it.net != 0L } == true ->
            t("整组已暂停，主账户仍有持仓。空仓后才可恢复。", "Group paused. Close leader positions before resuming.")
        issues.isNotEmpty() -> t("${issues.size} 个账户待核对。请查看账户详情。", "Review ${issues.size} accounts. Open account details.")
        rows.any { it.mismatch } -> t("跟随账户实际持仓与目标不一致。请核对主从净仓。", "Follower position differs from its target. Review net positions.")
        view.limits[g.id]?.pending?.let { it > 0 } == true -> t("主账户委托回报待确认，已保留对应额度。", "Pending leader order. Its capacity is reserved.")
        else -> null
    }
    val working = master?.rows?.sumOf { it.entries } ?: 0
    BoxWithConstraints(Modifier.fillMaxSize().testTag("copy-group-${g.id}")) {
        val short = maxHeight < 570.dp
        val stacked = maxWidth < (if (LocalLanguage.current == UiLanguage.ENGLISH) 790.dp else 660.dp)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = pad)
                .padding(top = if (short) 7.dp else if (size.compact) 13.dp else 20.dp,
                    bottom = if (short) 7.dp else if (size.compact) 12.dp else 17.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (size.compact) 3.dp else 6.dp)) {
                    Row(Modifier.height(30.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (open != null) ActionIcon(CopyGlyph.List, t("选择复制组", "Groups"), "copy-open-groups",
                            Modifier.size(27.dp), iconSize = 17.dp, onClick = open)
                        Text(g.name, Modifier.weight(1f, fill = false), fontSize = if (size.tight) 18.sp else 21.sp, lineHeight = 27.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        CopyBadge(status, tint, dot = true)
                        if (active || g.id in view.preparing) {
                            ActionIcon(CopyGlyph.Gear, t("查看复制设置", "Group settings"), "copy-settings-${g.id}",
                                Modifier.size(28.dp), tint = c.Muted, iconSize = 17.dp) { config = true }
                        } else {
                            ActionIcon(AppIcons.Edit, t("编辑复制组", "Edit group"), "copy-edit-${g.id}", Modifier.size(28.dp),
                                tint = c.Muted, iconSize = 17.dp, onClick = edit)
                            ActionIcon(AppIcons.Delete, t("删除复制组", "Delete group"), "copy-delete-${g.id}", Modifier.size(28.dp),
                                tint = c.Muted, iconSize = 17.dp, onClick = delete)
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text(setup?.scope?.joinToString(" / ") ?: t("启动时选约", "Select at start"),
                            fontWeight = FontWeight.SemiBold, color = c.Ink.copy(alpha = .80f), fontSize = 12.sp, lineHeight = 18.sp)
                        Text("   ·   ${t.mode()}   ·   " + t("止盈止损跟随价格", "Follow stop and target prices"),
                            fontSize = 12.sp, lineHeight = 18.sp, color = c.Muted)
                    }
                }
                if (!g.needsReview && !stacked) actions()
            }
            if (g.needsReview) actions()
            else if (stacked) Row(Modifier.padding(start = pad, bottom = 6.dp, end = pad)) { actions() }
            if (!full) {
                Column(Modifier.fillMaxWidth().padding(horizontal = pad)) {
                    if (!short) CopyMetrics(g, view, events, rows, { account = g.master }, { filter = if (filter == 4) 0 else 4 },
                        { limits = true }, { tab = 2 })
                    else TextButton({ limits = true }, Modifier.height(30.dp), contentPadding = PaddingValues(0.dp)) {
                        Text(t("查看整组额度", "Group limits"))
                    }
                    if (reason != null || working > 0) {
                        val ink = if (reason == null) c.Accent else c.Caution
                        Row(Modifier.padding(top = 8.dp).fillMaxWidth().background(ink.copy(alpha = .075f), RoundedCornerShape(7.dp))
                            .padding(10.dp, 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Icon(CopyGlyph.Info, null, Modifier.size(15.dp), ink)
                            Text(reason ?: t("主账户有 $working 笔入场挂单，成交后才复制。", "$working leader entries pending. Only fills are copied."),
                                Modifier.weight(1f), color = ink, fontSize = 12.sp, lineHeight = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(t("查看详情", "Details"), Modifier.testTag("copy-alert-details").clickable {
                                if (issues.isNotEmpty()) account = issues.first()
                                else { tab = 1; full = true }
                            }, color = ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val gap = if (size.compact) 14.dp else 20.dp
                val minimum = if (short) 112.dp else if (size.compact) 178.dp else 200.dp
                val available = (maxHeight - minimum - gap - 5.dp).coerceAtLeast(126.dp)
                Column(Modifier.fillMaxSize()) {
                    if (!full) {
                        Column(Modifier.fillMaxWidth().heightIn(max = available).padding(horizontal = pad)) {
                            AccountTable(g, view, rows, contracts, symbol, { delivery = it }, filter, { filter = it },
                                { account = it }, toggle, resume)
                        }
                        Spacer(Modifier.fillMaxWidth().padding(top = gap).height(5.dp).background(c.Shell))
                    }
                    CopyHistory(g, view, events, contracts, full, { full = !full },
                        Modifier.weight(1f).fillMaxWidth().padding(horizontal = pad), tab, { tab = it },
                        logFilter, logAccount, { number, owner -> logFilter = number; logOwner = owner?.let { it.broker to it.account } }, { account = it })
                }
            }
        }
    }
    if (limits) TradingFormDialog(onDismissRequest = { limits = false }, title = { Text(t("整组额度", "Group limits")) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { CopyLimitSummary(g, view) } },
        confirmButton = { DialogActionButton({ limits = false }) { Text(t("关闭", "Close")) } })
    if (config) GroupSettings(g, view) { config = false }
    rows.firstOrNull { it.key == account }?.let { row ->
        AccountDetails(row, g, view, latest, contracts, { account = null }, {
            account = null; logOwner = row.key.broker to row.key.account; logFilter = 0; tab = 0; full = true
        }, toggle) { details(row.key, row.follower) }
    }
}

@Composable
private fun CopyMetrics(g: CopyGroup, view: CopyView, events: List<CopyEvent>, rows: List<WorkspaceAccount>,
                        leaderDetails: () -> Unit, followers: () -> Unit, limits: () -> Unit, execution: () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val size = LocalCopySizing.current
    val leader = rows.first()
    val active = g.id in view.active
    val n = if (active) view.runningFollowers[g.id]?.size else 0
    val synced = rows.count { row ->
        val f = row.follower ?: return@count false
        if (!row.synced || row.key !in view.runningFollowers[g.id].orEmpty()) return@count false
        val routes = view.routes.filterKeys { it.account == row.key }
        routes.isNotEmpty() && routes.all { (key, state) ->
            state.mode == CopyRouteMode.READY && view.difference(g, f, key.symbol)?.difference == 0L
        }
    }
    val paused = g.followers.count { it.paused }
    val recent = todayFollowerFills(g, events)
    val stats = remember(recent) { recent.copyStats() }
    val samples = remember(recent) { recent.asSequence()
        .mapNotNull { it.receipt?.takeIf { r -> r.cumulative == r.requested }?.latencyMs }.take(28).toList().asReversed() }
    val cap = view.displayLimits(g).limit
    val setup = view.trialSetups[g.id]
    val ratio = cap?.limiting?.firstOrNull()?.let { setup?.ratios?.get(it) }?.takeIf { it > 0 }
    val shared = setup != null && setup.scope.any { isCopyMicro(it) } && setup.scope.any { !isCopyMicro(it) }
    val weighted = cap?.takeIf { leader.choice?.ready == true && view.books[g.master]?.complete == true &&
        view.books[g.master]?.rows?.none { it.unresolved } == true }?.let { it.held.toLong() + it.working + it.pending }
    // Do not round shared Micro usage down to a whole Mini or add product limits together.
    val asMini = setup != null && !isCopyMicro(setup.symbol) && ratio != null &&
        weighted != null && weighted % ratio == 0L
    val micro = !asMini && (shared || setup?.symbol?.let(::isCopyMicro) == true)
    val unit = if (micro) "Micro" else if (shared) "Mini" else t("张", "contracts")
    val used = if (asMini) weighted / ratio else weighted
    val max = cap?.let { if (micro) it.microMax else it.miniMax }
    val room = cap?.let { if (micro) it.microRoom else it.miniRoom }
    val binding = cap?.limiting?.joinToString(" / ") { view.label(it) }
    val note = when {
        cap == null -> t("查看额度明细", "View limits")
        weighted == null -> t("占用待核对", "Usage unconfirmed")
        cap.pending > 0 -> t("含待确认委托", "Includes pending orders")
        cap.working > 0 -> t("含入场挂单", "Includes working entries")
        else -> t("剩余 $room 张", "$room left") + if (binding.isNullOrBlank()) "" else t("  ·  $binding 限制", "  ·  $binding")
    }
    val low = size.compact
    @Composable fun RowScope.metric(title: String, value: String, caption: String, weight: Float, tag: String,
        click: () -> Unit, suffix: String = "", info: Boolean = false, marker: Color? = null, graph: (@Composable () -> Unit)? = null) {
        Column(Modifier.weight(weight).testTag(tag).clickable(role = Role.Button, onClick = click)
            .padding(horizontal = when { size.large -> 24.dp; size.tight -> 10.dp; size.width < 1328.dp -> 15.dp; else -> 20.dp })) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (info) Icon(CopyGlyph.Info, null, Modifier.size(13.dp), c.Muted)
            }
            Spacer(Modifier.height(if (low) 5.dp else 7.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = if (low) 25.dp else 28.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                    Text(value, Modifier.weight(1f, fill = false), fontSize = when { size.tight -> 18; low -> 21; else -> 23 }.sp,
                        fontWeight = FontWeight.Bold, lineHeight = 28.sp, letterSpacing = (-.45).sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (suffix.isNotEmpty()) Text(suffix, Modifier.padding(bottom = 1.dp), fontSize = if (info || tag == "copy-metric-followers") 15.sp else 13.sp,
                        color = c.Muted, maxLines = 1, lineHeight = 21.sp)
                }
                if (graph != null && !size.tight) graph()
            }
            Spacer(Modifier.height(if (low) 3.dp else 4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (marker != null) StatusDot(marker, size = 6.dp)
                Text(caption, fontSize = 11.5.sp, lineHeight = 17.sp, color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Row(Modifier.fillMaxWidth().clip(outline).border(1.dp, c.copyBorder, outline)
        .padding(2.dp, if (low) 11.dp else if (size.large) 18.dp else 15.dp).testTag("copy-metrics"),
        verticalAlignment = Alignment.CenterVertically) {
        metric(t("主账户余额  USD", "Leader balance  USD"), copyBalance(leader.choice?.balanceMicros),
            view.label(g.master) + "  ·  " + leader.choice.channel(g.master).substringBefore(" · "), 1.05f, "copy-metric-leader", leaderDetails)
        VerticalDivider(Modifier.height(if (low) 66.dp else 74.dp), color = c.copyBorder)
        val complete = n == synced && n > 0
        metric(t("跟随账户", "Followers"), n?.toString() ?: "—", when {
            g.id in view.preparing -> t("正在准备", "Preparing")
            !active && g.id !in view.startedGroups -> t("尚未启动", "Not started")
            !active -> t("整组已暂停", "Group paused")
            n == null -> t("状态待确认", "Awaiting status")
            complete -> t("$synced 个已同步　$paused 个已暂停", "$synced synced · $paused paused")
            else -> t("$n 个运行中　$paused 个已暂停", "$n active · $paused paused")
        }, .98f, "copy-metric-followers", followers, " / ${g.followers.size}",
            marker = when { !active -> null; complete -> c.Profit; else -> c.Caution })
        VerticalDivider(Modifier.height(if (low) 66.dp else 74.dp), color = c.copyBorder)
        metric(t("整组额度 · $unit", "Group limit · $unit"), used?.toString() ?: "—", note, 1.14f, "copy-metric-limit", limits,
            if (max != null) t(" / $max 张", " / $max") else "", info = true) {
            if (max != null && max > 0 && used != null) {
                val segments = kotlin.math.ceil(10.0 * used / max).toInt().coerceIn(0, 10)
                Row(Modifier.fillMaxWidth(.43f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    repeat(10) { i -> Spacer(Modifier.weight(1f).height(9.dp)
                        .background(if (i < segments) c.Brand else c.Border, RoundedCornerShape(2.dp))) }
                }
            }
        }
        VerticalDivider(Modifier.height(if (low) 66.dp else 74.dp), color = c.copyBorder)
        metric(t("平均复制耗时", "Mean latency"), stats.mean?.toString() ?: "—",
            if (stats.samples == 0) t("暂无完整成交", "No completed fills") else t("本组今日成交  ·  ${stats.samples} 笔", "${stats.samples} fills today"),
            1f, "copy-metric-latency", execution, if (stats.mean != null) " ms" else "") {
            if (samples.size >= 2) LatencySpark(samples, c.Profit, Modifier.fillMaxWidth(.44f).height(30.dp))
        }
    }
}

@Composable
internal fun LatencySpark(samples: List<Long>, ink: Color, modifier: Modifier) {
    Canvas(modifier) {
        if (samples.size < 2) return@Canvas
        val min = samples.min()
        val span = (samples.max() - min).coerceAtLeast(1)
        val line = Path()
        samples.forEachIndexed { i, ms ->
            val x = size.width * i / samples.lastIndex
            val y = 2f + (size.height - 5f) * (1f - (ms - min).toFloat() / span)
            if (i == 0) line.moveTo(x, y) else line.lineTo(x, y)
        }
        drawPath(line, ink, style = Stroke(width = 1.4.dp.toPx()))
        line.lineTo(size.width, size.height)
        line.lineTo(0f, size.height)
        line.close()
        drawPath(line, Brush.verticalGradient(listOf(ink.copy(alpha = .17f), Color.Transparent)))
    }
}
