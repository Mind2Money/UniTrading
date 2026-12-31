package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*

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

@Composable
internal fun CopyGroupWorkspace(
    g: CopyGroup, view: CopyView, latest: () -> CopyView, status: String, tint: Color, issues: Set<CopyAccount>,
    edit: () -> Unit, delete: () -> Unit, toggle: (CopyFollower) -> Unit, resume: (CopyFollower) -> Unit,
    actions: @Composable () -> Unit, details: @Composable (CopyAccount, CopyFollower?) -> Unit,
) {
    val t = copyWords()
    val setup = view.trialSetups[g.id]
    val contracts = remember(g, setup, view.bound, view.books) {
        (setup?.scope.orEmpty() + view.comparisonSymbols(g)).distinctBy { copyDelivery(it) ?: it }
    }
    val events = remember(g.id, view.events) { view.events.filter { it.group == g.id } }
    val active = g.id in view.active
    val size = LocalCopySizing.current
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
    val logAccount = logOwner?.let { (broker, id) -> CopyAccount(broker, id) }
    val rows = members.mapIndexed { i, key ->
        val f = g.followers.getOrNull(i - 1)
        val position = view.comparedPosition(key, symbol)
        val diff = if (f == null || symbol == null || position == null) null else view.difference(g, f, symbol)
        WorkspaceAccount(key, f, i - 1, view.accounts.singleOrNull { it.account == key }, position, diff, key in issues)
    }
    var pnl by remember { mutableStateOf(false) }
    val locked = active || g.id in view.preparing
    fun activity(key: CopyAccount?, orders: Boolean) {
        logOwner = key?.let { it.broker to it.account }
        logFilter = 0
        tab = if (orders) 0 else 3
        full = true
    }
    val errors = rows.count { it.needsCheck }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("copy-group-${g.id}").padding(horizontal = pad)) {
        val dpi = androidx.compose.ui.platform.LocalDensity.current
        val stacked = with(dpi) { constraints.maxWidth.toDp() } < (if (size.english) 945.dp else 742.dp)
        val short = with(dpi) { constraints.maxHeight.toDp() } < if (stacked) 555.dp else 436.dp
        val gap = if (short) 7.dp else size.gap
        Column(Modifier.fillMaxSize()) {
            if (!full) {
                val top = when { short -> 6.dp; size.compact -> 14.dp; else -> gap + 5.dp }
                Spacer(Modifier.height(top))
                @Composable fun settings() {
                    WorkbenchButton(t("组设置", "Group settings"), "settings",
                        if (locked) "copy-settings-${g.id}" else "copy-edit-${g.id}") {
                        if (locked) config = true else edit()
                    }
                }
                @Composable fun buttons() {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        settings()
                        if (!g.needsReview) actions()
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    WorkbenchTitle(g, view, symbol, status, tint, locked, delete, { limits = true }, Modifier.weight(1f))
                    if (!stacked) buttons()
                }
                if (stacked) {
                    Spacer(Modifier.height(7.dp))
                    buttons()
                }
                if (g.needsReview) actions()
                Spacer(Modifier.height(gap + if (size.compact) 1.dp else 3.dp))
                if (!short) {
                    CopyMetrics(g, view, events, rows, errors, { pnl = true },
                        { filter = if (errors == 0 || filter == 1) 0 else 1 },
                        { logOwner = null; logFilter = 0; tab = 4; full = true })
                    Spacer(Modifier.height(gap))
                }
            } else Spacer(Modifier.height(gap))
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val historyMin = when {
                    maxHeight < 332.dp -> 100.dp
                    size.width <= 760.dp -> 167.dp
                    size.compact -> 130.dp
                    else -> 163.dp
                }
                val accountMax = (maxHeight - historyMin - gap).coerceAtLeast(116.dp)
                Column(Modifier.fillMaxSize()) {
                    if (!full) {
                        Column(Modifier.fillMaxWidth().heightIn(max = accountMax)) {
                            AccountTable(g, view, rows, contracts, symbol, { delivery = it }, filter, { filter = it },
                                { account = it }, toggle, resume, edit = edit, activity = ::activity)
                        }
                        Spacer(Modifier.height(gap))
                    }
                    CopyHistory(g, view, events, contracts, full, { full = !full },
                        Modifier.weight(1f).fillMaxWidth(), tab, { tab = it },
                        logFilter, logAccount, { number, owner -> logFilter = number; logOwner = owner?.let { it.broker to it.account } }, { account = it })
                }
            }
        }
    }
    if (pnl) WorkbenchPnlDetails(view, g, { pnl = false }) {
        pnl = false
        logOwner = null
        logFilter = 0
        tab = 1
        full = true
    }
    if (limits) TradingFormDialog(onDismissRequest = { limits = false }, title = { Text(t("整组额度", "Group limits")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LimitUsage(g, view)
                CopyLimitSummary(g, view)
            }
        }, confirmButton = { DialogActionButton({ limits = false }) { Text(t("关闭", "Close")) } })
    if (config) GroupSettings(g, view) { config = false }
    rows.firstOrNull { it.key == account }?.let { row ->
        AccountDetails(row, g, view, latest, contracts, { account = null }, {
            account = null
            activity(row.key, false)
        }, toggle, orders = { account = null; activity(row.key, true) }) { details(row.key, row.follower) }
    }
}

@Composable
private fun WorkbenchTitle(g: CopyGroup, view: CopyView, symbol: String?, status: String, tint: Color, locked: Boolean,
                           delete: () -> Unit, limits: () -> Unit, modifier: Modifier) {
    val t = copyWords()
    val p = LocalWorkbenchPalette.current
    val size = LocalCopySizing.current
    val active = g.id in view.active && g.followers.any { !it.paused }
    val warning = tint == TradingColors.Loss
    val tone = when { warning -> p.amber; active -> p.green; else -> p.sub }
    Row(modifier.height(34.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Text(g.name, Modifier.weight(1f, fill = false), fontSize = if (size.width <= 760.dp) 20.sp else 23.sp, lineHeight = 32.sp,
            letterSpacing = (-.5).sp, fontWeight = FontWeight.Bold, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(Modifier.background(when { warning -> p.amberBg; active -> p.greenBg; else -> p.track.copy(alpha = .46f) },
            RoundedCornerShape(6.dp)).padding(9.dp, 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (warning) WorkbenchIcon("warn", tone, 13.dp)
            else if (active) StatusDot(tone, size = 7.dp)
            else WorkbenchIcon("pause", tone, 13.dp)
            Text(if (active && !warning) t("跟单中", "Copying") else status,
                color = tone, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
        }
        VerticalDivider(Modifier.height(16.dp).padding(horizontal = 3.dp), color = p.border)
        val hint = t("查看整组额度与合约范围", "Group limits and contracts")
        DesktopHint(hint) {
            Row(Modifier.testTag("copy-open-limits").clickable(role = Role.Button, onClick = limits),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(symbol ?: t("启动时选约", "Contracts"), fontSize = 13.sp, color = p.sub, fontWeight = FontWeight.SemiBold)
                if (size.width > 920.dp && !size.english) Text("·　成交跟单", fontSize = 13.sp, color = p.sub)
                if (view.limits[g.id]?.pending?.let { it > 0 } == true) WorkbenchIcon("clock", p.amber, 15.dp)
            }
        }
        if (!locked) ActionIcon(AppIcons.Delete, t("删除复制组", "Delete group"), "copy-delete-${g.id}",
            Modifier.size(27.dp), tint = p.dim, iconSize = 15.dp, onClick = delete)
    }
}

@Composable
private fun LimitUsage(g: CopyGroup, view: CopyView) {
    val t = copyWords()
    val leader = view.accounts.singleOrNull { it.account == g.master }
    val cap = view.displayLimits(g).limit
    val setup = view.trialSetups[g.id]
    val ratio = cap?.limiting?.firstOrNull()?.let { setup?.ratios?.get(it) }?.takeIf { it > 0 }
    val shared = setup != null && setup.scope.any { isCopyMicro(it) } && setup.scope.any { !isCopyMicro(it) }
    val weighted = cap?.takeIf { leader?.ready == true && view.books[g.master]?.complete == true &&
        view.books[g.master]?.rows?.none { it.unresolved } == true }?.let { it.held.toLong() + it.working + it.pending }
    // Do not round shared Micro usage down to a whole Mini or add product limits together.
    val asMini = setup != null && !isCopyMicro(setup.symbol) && ratio != null &&
        weighted != null && weighted % ratio == 0L
    val micro = !asMini && (shared || setup?.symbol?.let(::isCopyMicro) == true)
    val unit = if (micro) "Micro" else if (shared) "Mini" else t("张", "contracts")
    val used = if (asMini) weighted / ratio else weighted
    val max = cap?.let { if (micro) it.microMax else it.miniMax }
    Row(Modifier.fillMaxWidth().testTag("copy-metric-limit").semantics(mergeDescendants = true) {}.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(t("整组额度 · $unit", "Group limit · $unit"), Modifier.weight(1f))
        Text(used?.toString() ?: "—", fontWeight = FontWeight.Bold)
        if (max != null) Text(t(" / $max 张", " / $max"))
    }
}
