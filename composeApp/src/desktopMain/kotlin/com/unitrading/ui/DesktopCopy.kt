package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import kotlinx.coroutines.delay

internal class CopyWords(private val english: Boolean) {
    operator fun invoke(zh: String, en: String) = if (english) en else zh
    fun mode(mode: CopyMode) = when (mode) {
        CopyMode.FILL -> invoke("成交跟单", "On fill")
        CopyMode.ORDER -> invoke("委托跟单", "On order")
    }
    fun size(size: CopySize) = when (size) {
        CopySize.SAME -> invoke("相同手数", "Same quantity")
        CopySize.FIXED -> invoke("固定手数", "Fixed quantity")
        CopySize.RATIO -> invoke("倍数跟单", "Multiplier")
        CopySize.CONTRACT -> invoke("合约转换", "Contract conversion")
        CopySize.RISK -> invoke("固定风险", "Fixed risk")
    }
    fun protection(mode: CopyProtection) = when (mode) {
        CopyProtection.DISTANCE -> invoke("跟随距离", "Same distance")
        CopyProtection.PRICE -> invoke("跟随价格", "Same price")
        CopyProtection.INDEPENDENT -> invoke("独立保护", "Independent")
    }
    fun detail(f: CopyFollower): String {
        val v = f.value.toBigDecimal().stripTrailingZeros().toPlainString()
        val size = when (f.size) {
            CopySize.FIXED -> invoke("固定 $v 张", "Fixed $v")
            CopySize.RATIO -> "${v}×"
            CopySize.RISK -> invoke("风险 $v USD", "Risk $v USD")
            else -> size(f.size)
        }
        val protection = if (f.protection != CopyProtection.INDEPENDENT) protection(f.protection)
            else "SL ${f.stopTicks} / TP ${f.targetTicks.takeIf { it > 0 } ?: "—"} ticks"
        return "$size · " + invoke("上限 ${f.maxContracts} 张", "Max ${f.maxContracts}") + " · $protection"
    }
    fun account(choice: CopyChoice): String = choice.label +
        (if (choice.live) invoke(" · 实盘", " · LIVE") else invoke(" · 模拟", " · SIM")) +
        (if (choice.ready) "" else invoke(" · 未就绪", " · Unavailable"))
}

@Composable
internal fun copyWords(): CopyWords {
    val language = LocalLanguage.current
    return remember(language) { CopyWords(language == UiLanguage.ENGLISH) }
}

private fun String.copyFault() = startsWith("暂停 ·") || startsWith("未确认 ·")

internal fun CopyView.copyFaults(): Set<CopyAccount> {
    val failures = status.filterValues { it.copyFault() }.keys
    if (failures.isEmpty()) return emptySet()
    return failures.filterTo(mutableSetOf()) { key ->
        groups.any { it.master == key || it.followers.any { f -> f.account == key } }
    }
}

/** Notify even when the rail isn't composed (e.g. fullscreen). Keep credentials and account data out of the tray. */
@Composable
internal fun CopyAlarmEffect(controller: CopyController, notify: (String) -> Unit) {
    val currentNotify by rememberUpdatedState(notify)
    val warning by rememberUpdatedState(reviewText("跟单异常，请打开跟单面板核对各账户的委托和仓位。",
        "Copy trading needs attention. Check orders and positions in the Copy panel."))
    LaunchedEffect(controller) {
        var previous = emptySet<CopyAccount>()
        controller.state.collect { view ->
            val faults = view.copyFaults()
            val raised = faults.any { it !in previous }
            previous = faults
            if (raised) {
                runCatching { currentNotify(warning) }
                // A connection loss may suspend many followers together. Coalesce bursts.
                delay(2000)
            }
        }
    }
}

@Composable
internal fun DesktopCopyRail(controller: CopyController) {
    var open by remember { mutableStateOf(false) }
    val view by controller.state.collectAsState()
    val running by remember(controller) { derivedStateOf { view.active.size } }
    val alert by remember(controller) { derivedStateOf { view.copyFaults().isNotEmpty() } }
    val name = reviewText("跟单", "Copy")
    RailToggle(if (alert) AppIcons.ErrorOutline else AppIcons.Link, when {
        alert -> "$name !"
        running > 0 -> "$name · $running"
        else -> name
    }, "rail-copy", open) { open = true }
    if (open) CopyManager(controller, view) { open = false }
}

@Composable
internal fun CopyExitDialog(onDismiss: () -> Unit, onExit: () -> Unit) {
    val t = copyWords()
    ActionDialog(t("跟单仍在运行", "Copy trading is running"), AppIcons.Pause,
        t("暂停并退出", "Pause and exit"), onDismiss, onExit, danger = true, tag = "copy-exit-confirm") {
        Text(t("退出将停止本机跟单。持仓、未成交委托和保护单仍由券商处理，请核对各账户。重新打开后需手动启动。",
            "Exiting stops local copying. Positions and working orders, including protective orders, remain at the broker. Review each account. Restart copying manually."))
    }
}

private enum class CopyAction { START, REMOVE, FOLLOWERS, ALL }

private data class CopyReview(val action: CopyAction, val group: CopyGroup, val bindings: List<CopyChoice?>)

private fun CopyView.bindings(g: CopyGroup) =
    (listOf(g.master to g.symbol) + g.followers.map { it.account to it.symbol }).map { (key, symbol) ->
        accounts.find { it.account == key }?.let { it.copy(symbols = it.symbols.filter { s -> s == symbol }) }
    }

private fun CopyReview.current(view: CopyView) = group in view.groups && when (action) {
    CopyAction.REMOVE -> group.id !in view.active
    CopyAction.START -> group.id !in view.active && view.bindings(group) == bindings
    else -> view.bindings(group) == bindings
}

@Composable
private fun CopyManager(controller: CopyController, view: CopyView, close: () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    var logs by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<CopyDraft?>(null) }
    var review by remember { mutableStateOf<CopyReview?>(null) }
    var requested by remember { mutableStateOf<CopyGroup?>(null) }
    // Keep the draft on a broker or storage error. Saving never starts the group.
    LaunchedEffect(requested, view.groups) {
        val submitted = requested ?: return@LaunchedEffect
        if (submitted in view.groups) {
            editor = null
            requested = null
        }
    }
    fun cancel() {
        if (editor == null) close() else { editor = null; requested = null }
    }
    Dialog(::cancel, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 860.dp).heightIn(max = 690.dp).fillMaxSize()
            .testTag("copy-manager"), shape = RoundedCornerShape(16.dp), color = c.Surface, contentColor = c.Ink,
            border = BorderStroke(1.dp, c.Border), shadowElevation = 10.dp) {
            Column {
                val draft = editor
                PanelHeader(if (draft == null) t("本地跟单", "Local Copy") else t("跟单组设置", "Group settings"),
                    subtitle = if (draft == null) t("${view.active.size} 组运行中 · 仅本机执行", "${view.active.size} active · This computer only")
                        else t("保存后仍需手动启动", "Start manually after saving")) {
                    if (draft == null) {
                        TextButton({ logs = !logs }, Modifier.testTag("copy-log-toggle")) {
                            Icon(if (logs) AppIcons.Layers else AppIcons.History, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (logs) t("跟单组", "Groups") else t("跟单日志", "Activity"))
                        }
                        if (!logs) FilledTonalButton({ editor = CopyDraft() }, Modifier.testTag("copy-new"),
                            shape = MaterialTheme.shapes.small) {
                            Icon(AppIcons.Add, null, Modifier.size(17.dp))
                            Text(t("新建跟单组", "New group"))
                        }
                    }
                    ActionIcon(AppIcons.Close, t("关闭", "Close"), "copy-close", onClick = ::cancel)
                }
                DividerLine()
                if (view.message.isNotBlank()) {
                    Text(view.message, Modifier.fillMaxWidth().background(c.Raised).padding(16.dp, 8.dp).testTag("copy-message"),
                        color = c.Ink, style = MaterialTheme.typography.bodySmall, maxLines = 3)
                }
                if (draft != null) {
                    CopyEditor(draft, view, { editor = it; requested = null }, ::cancel) {
                        requested = it
                        controller.save(it)
                    }
                } else if (logs) {
                    if (view.logs.isEmpty()) EmptyState(t("暂无日志", "No activity"), t("所有组的跟单事件按时间倒序显示。", "Events from all groups appear newest first."))
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("copy-log")) {
                        items(view.logs) {
                            SelectionContainer { Text(it, Modifier.padding(16.dp, 9.dp), style = MaterialTheme.typography.bodySmall) }
                            DividerLine()
                        }
                    }
                } else {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("copy-groups"), contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (view.groups.isEmpty()) item {
                            EmptyState(t("新建第一个跟单组", "Set up your first group"),
                                t("连接至少两个交易账户，选择主账户和实际到期合约，然后配置每个跟随账户的手数及保护方式。",
                                    "Connect two or more accounts, choose a leader and a dated contract, then set size and protection for each follower."),
                                Modifier.padding(top = 64.dp), AppIcons.Link)
                        }
                        items(view.groups, key = { it.id }) { group ->
                            CopyGroupCard(group, view, controller, edit = { editor = CopyDraft(group) }) {
                                review = CopyReview(it, group, view.bindings(group))
                            }
                        }
                    }
                    DividerLine()
                    Text(t("关闭面板后继续跟单。暂停或退出不会撤单或平仓。请勿在其他设备同时运行同一组。",
                        "Closing this panel keeps copying active. Pausing or exiting leaves positions and orders intact. Run a group on one device only."),
                        Modifier.padding(16.dp, 10.dp), color = c.Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        review?.let { snapshot ->
            CopyActionReview(snapshot, view, onDismiss = { review = null }) {
                if (!snapshot.current(controller.state.value)) return@CopyActionReview
                review = null
                val id = snapshot.group.id
                when (snapshot.action) {
                    CopyAction.START -> controller.start(id)
                    CopyAction.REMOVE -> controller.remove(id)
                    CopyAction.FOLLOWERS -> controller.flatten(id, false)
                    CopyAction.ALL -> controller.flatten(id, true)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CopyGroupCard(g: CopyGroup, view: CopyView, controller: CopyController,
                          edit: () -> Unit, review: (CopyAction) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val active = g.id in view.active
    Surface(Modifier.fillMaxWidth().testTag("copy-group-${g.id}"), shape = RoundedCornerShape(10.dp),
        color = c.Surface, contentColor = c.Ink, border = BorderStroke(1.dp, c.Border)) {
        Column {
            Row(Modifier.fillMaxWidth().background(c.Raised).padding(start = 14.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(g.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(t.mode(g.mode), color = c.Muted, style = MaterialTheme.typography.labelMedium)
                if (active) StatusBadge(t("运行中", "Running"), c.Profit) else StatusBadge(t("已暂停", "Paused"), c.Muted)
                ActionIcon(AppIcons.Edit, t("编辑跟单组", "Edit group"), "copy-edit-${g.id}", enabled = !active, iconSize = 18.dp, onClick = edit)
                ActionIcon(AppIcons.Delete, t("删除跟单组", "Delete group"), "copy-delete-${g.id}", enabled = !active, iconSize = 18.dp) {
                    review(CopyAction.REMOVE)
                }
            }
            CopyAccountRow(view, g.master, g.symbol)
            g.followers.forEach { f ->
                DividerLine(Modifier.padding(horizontal = 14.dp))
                CopyAccountRow(view, f.account, f.symbol, f)
            }
            DividerLine()
            FlowRow(Modifier.fillMaxWidth().padding(12.dp, 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ review(CopyAction.FOLLOWERS) }, Modifier.testTag("copy-flatten-followers-${g.id}")) {
                    Text(t("跟随账户平仓", "Flatten followers"), color = c.Loss)
                }
                TextButton({ review(CopyAction.ALL) }, Modifier.testTag("copy-flatten-all-${g.id}")) {
                    Text(t("整组平仓", "Flatten all"), color = c.Loss)
                }
                OutlinedButton({ controller.checkGroup(g.id) }, Modifier.testTag("copy-check-${g.id}"), shape = MaterialTheme.shapes.small) {
                    Text(t("核对仓位", "Check positions"))
                }
                Button({ if (active) controller.pause(g.id) else review(CopyAction.START) },
                    Modifier.testTag("copy-toggle-${g.id}"), shape = MaterialTheme.shapes.small,
                    colors = if (active) ButtonDefaults.buttonColors(containerColor = c.Selection, contentColor = c.Accent) else brandButtonColors()) {
                    Icon(if (active) AppIcons.Pause else AppIcons.PlayArrow, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(if (active) t("暂停跟单", "Pause") else t("启动跟单", "Start copying"))
                }
            }
        }
    }
}

@Composable
private fun CopyAccountRow(view: CopyView, account: CopyAccount, symbol: String, follower: CopyFollower? = null) {
    val t = copyWords()
    val c = TradingColors
    val choice = view.accounts.find { it.account == account }
    Row(Modifier.fillMaxWidth().padding(14.dp, 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusBadge(if (follower == null) t("主账户", "Leader") else t("跟随", "Follower"), if (follower == null) c.Accent else c.Muted)
        Column(Modifier.weight(1.45f)) {
            Text(choice?.label ?: "${account.broker} · ${account.account}", style = MaterialTheme.typography.bodyMedium)
            if (follower != null) Text(t.detail(follower), style = MaterialTheme.typography.bodySmall, color = c.Muted)
        }
        Text(symbol, Modifier.weight(.42f), style = MaterialTheme.typography.labelLarge)
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            if (choice == null || !choice.ready) Text(t("未连接", "Unavailable"), color = c.Loss, style = MaterialTheme.typography.labelSmall)
            else if (choice.live) Text(t("实盘", "LIVE"), color = c.Loss, style = MaterialTheme.typography.labelSmall)
            else Text(t("模拟", "SIM"), color = c.Accent, style = MaterialTheme.typography.labelSmall)
            view.status[account]?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.copyFault()) c.Loss else c.Ink) }
        }
    }
}

@Composable
private fun CopyActionReview(review: CopyReview, view: CopyView, onDismiss: () -> Unit, confirm: () -> Unit) {
    val t = copyWords()
    val g = review.group
    val action = when (review.action) {
        CopyAction.START -> t("启动跟单", "Start copying")
        CopyAction.REMOVE -> t("删除跟单组", "Delete group")
        CopyAction.FOLLOWERS -> t("跟随账户平仓", "Flatten followers")
        CopyAction.ALL -> t("整组平仓", "Flatten all")
    }
    val same = review.current(view)
    val ready = review.action != CopyAction.START || review.bindings.all { it?.ready == true && it.symbols.isNotEmpty() }
    ActionDialog(action, AppIcons.ErrorOutline, action, onDismiss, confirm, danger = true, enabled = same && ready,
        width = 620.dp, tag = "copy-confirm-${review.action.name}") {
        ReviewSummary(g.name, t.mode(g.mode))
        when (review.action) {
            CopyAction.REMOVE -> Text(t("仅删除本地配置。持仓和委托不会被修改。", "Deletes local settings only. Positions and orders stay unchanged."))
            CopyAction.START -> ReviewNote(t("将自动向以下跟随账户发送交易指令。启动前请确认所有所选合约空仓且无挂单，并关闭其他跟单工具。成交价格可能不同。",
                "Orders will be sent automatically to the followers below. Start flat with no working orders on these contracts. Disable other copiers. Fill prices may differ."),
                TradingColors.Loss)
            else -> ReviewNote(t("将暂停跟单，并尝试撤销以下合约的挂单、平掉该合约的全部持仓，包括手动交易。请逐户核对结果。",
                "Copying will pause. This attempts to cancel orders and close the full positions on the contracts below, including manual trades. Verify every account."),
                TradingColors.Loss)
        }
        if (review.action != CopyAction.FOLLOWERS) CopyAccountRow(view, g.master, g.symbol)
        g.followers.forEach { CopyAccountRow(view, it.account, it.symbol, it) }
        if (!ready) ReviewNote(t("请先连接所有账户，并将到期合约加入对应通道的自选。", "Connect all accounts and add dated contracts to their watchlists."), TradingColors.Loss)
        if (!same) ReviewNote(t("账户或配置已变更，请返回重新核对。", "Account or configuration changed. Review again."), TradingColors.Loss)
    }
}
