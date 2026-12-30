package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import java.util.Locale
import com.unitrading.app.*
import com.unitrading.broker.Instrument
import kotlinx.coroutines.delay

internal class CopyWords(private val english: Boolean) {
    operator fun invoke(zh: String, en: String) = if (english) en else zh
    fun mode() = invoke("成交复制", "On fill")
    fun stopRule(required: Boolean) = if (required)
        invoke("主账户须有足额止损才跟随开仓或加仓。缺少止损时保留已有止损。",
            "Entries and increases require full stop coverage. Existing follower stops are retained if the leader has no stop.")
    else invoke("允许无止损复制。主账户未设或撤销止损时，跟随账户也可能没有止损。",
        "A stop is optional. Followers may have no stop if the leader omits or cancels it.")
    fun size(size: CopySize) = when (size) {
        CopySize.SAME -> invoke("相同手数", "Same quantity")
        CopySize.RATIO -> invoke("倍数复制", "Multiplier")
        else -> invoke("请重新选择", "Choose again")
    }
    fun detail(f: CopyFollower): String {
        val sizing = if (f.size == CopySize.RATIO) f.value.toBigDecimal().stripTrailingZeros().toPlainString() + "×"
            else size(f.size)
        return if (f.maxContracts >= COPY_QTY_CEILING) sizing else
            "$sizing · " + invoke("复制上限 ${f.maxContracts} 张", "Copy cap ${f.maxContracts}")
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

private fun String.copyFault() = startsWith("暂停 ·") || startsWith("未确认 ·") || contains("仅管理持仓")

internal fun CopyView.copyFaults(): Set<CopyAccount> {
    val failures = alerts.map { it.key.account }.toSet() + disconnects.keys + status.filterValues { it.copyFault() }.keys +
        routes.filterValues { it.mode != CopyRouteMode.READY }.keys.map { it.account }
    if (failures.isEmpty()) return emptySet()
    return failures.filterTo(mutableSetOf()) { key ->
        groups.any { it.master == key || it.followers.any { f -> f.account == key } }
    }
}

/** Notify even when the rail isn't composed (e.g. fullscreen). Keep credentials and account data out of the tray. */
@Composable
internal fun CopyAlarmEffect(controller: CopyController, notify: (String) -> Unit) {
    val currentNotify by rememberUpdatedState(notify)
    val t by rememberUpdatedState(copyWords())
    LaunchedEffect(controller) {
        var previous = emptySet<CopyAccount>()
        var priorAlerts = emptySet<CopyAlert>()
        var last = controller.state.value.events.firstOrNull { it.receipt != null }
        val since = System.currentTimeMillis()
        controller.state.collect { view ->
            val faults = view.copyFaults()
            val fresh = view.alerts - priorAlerts
            val critical = fresh.any { it.issue.urgent }
            val raised = faults.any { it !in previous } || fresh.isNotEmpty()
            val fill = view.events.firstOrNull { it.receipt != null }
            val filled = fill != null && fill.at >= since && fill != last && view.preferences.notifyFills
            previous = faults
            priorAlerts = view.alerts
            last = fill
            val message = when {
                critical -> t("复制交易急需核对。请检查残留持仓、保护单或外部成交。", "Urgent Copy review. Check exposure, protection and outside trades.")
                raised -> t("复制交易异常，请打开复制标签页核对各账户的委托和仓位。", "Review orders and positions in the Copy tab.")
                filled -> t("跟随账户有新成交。", "New follower fill.")
                else -> return@collect
            }
            if (view.preferences.desktopAlerts || filled && !raised) runCatching { currentNotify(message) }
            if (critical && view.preferences.sound) runCatching { java.awt.Toolkit.getDefaultToolkit().beep() }
            // Coalesce bursts across accounts, but allow escalation on the same route.
            delay(2000)
        }
    }
}

@Composable
internal fun DesktopCopyRail(controller: CopyController, open: Boolean, toggle: () -> Unit) {
    val view by controller.state.collectAsState()
    val running by remember(controller) { derivedStateOf { view.active.size } }
    val alert by remember(controller) { derivedStateOf { view.copyFaults().isNotEmpty() } }
    val dock = LocalCopyDock.current
    SideEffect { dock?.status = when { alert -> -1; running > 0 -> 1; else -> 0 } }
    Box {
        CopyRailButton(open, running, alert, toggle)
        if (alert) StatusDot(TradingColors.Loss, Modifier.align(Alignment.TopEnd).padding(5.dp)
            .testTag("copy-alert-dot"), size = 8.dp)
    }
}

@Composable
internal fun CopyRailButton(open: Boolean, running: Int, alert: Boolean, toggle: () -> Unit) {
    // Only an inactive workspace needs the test-account acknowledgement.
    var warning by remember(open, running > 0) { mutableStateOf(false) }
    val name = reviewText("复制", "Copy")
    RailToggle(AppIcons.CopyTrading, when {
        alert -> "$name !"
        running > 0 -> "$name · $running"
        else -> name
    }, "rail-copy", open) {
        if (open || running > 0) toggle() else warning = true
    }
    if (warning) {
        val t = copyWords()
        val c = TradingColors
        val focus = remember { FocusRequester() }
        ActionDialog(t("复制交易风险提示", "Copy trading risk warning"), AppIcons.ErrorOutline,
            t("我已知晓，进入复制", "I understand, open Copy"), { warning = false }, {
                if (warning) {
                    warning = false
                    toggle()
                }
            }, danger = true, tag = "copy-warning-continue", cancelTag = "copy-warning-cancel",
            cancel = t("取消", "Cancel"), width = 448.dp,
            modifier = Modifier.focusRequester(focus).onPreviewKeyEvent {
                if (it.key != Key.Escape) return@onPreviewKeyEvent false
                if (it.type == KeyEventType.KeyDown) warning = false
                true
            }.focusable()) {
            LaunchedEffect(focus) { focus.requestFocus() }
            Text(t("复制交易仍在测试中，请勿使用实盘账户。", "Copy is still in testing. Do not use live accounts."),
                Modifier.testTag("copy-warning-message"), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold, color = c.Loss)
            Text(t("请确认主账户和跟随账户均为模拟或测试账户。延迟、断线或拒单可能导致漏跟或平仓不同步，造成资金损失。",
                "Use demo or test accounts for both the leader and all followers. Delays, disconnects or rejected orders can cause missed trades, missed exits and financial losses."))
            ReviewNote(t("进入面板不会自动启动复制。暂停复制不会自动撤单或平仓。",
                "Opening the panel does not start copying. Pausing leaves orders and positions in place."))
        }
    }
}

@Composable
internal fun CopyExitDialog(onDismiss: () -> Unit, onExit: () -> Unit) {
    val t = copyWords()
    ActionDialog(t("复制交易仍在运行", "Copy trading is running"), AppIcons.Pause,
        t("暂停并退出", "Pause and exit"), onDismiss, onExit, danger = true, tag = "copy-exit-confirm") {
        Text(t("退出将停止本机的复制交易。持仓、未成交委托和保护单仍由券商处理，请核对各账户。重新打开后需手动启动。",
            "Exiting stops local copying. Positions and working orders, including protective orders, remain at the broker. Review each account. Restart copying manually."))
    }
}

internal enum class CopyAction { START, REMOVE, FOLLOWERS, ALL }

/** A refresh of wallet balances or an unrelated watchlist must not invalidate an open review. */
internal data class CopyReview(
    val action: CopyAction,
    val group: CopyGroup,
    val bindings: List<CopyChoice?>,
    val bound: Map<CopyAccount, Set<String>>,
    val reviewedBooks: Map<CopyAccount, CopyBook> = emptyMap(),
    val includePaused: Boolean = false,
) {
    fun current(view: CopyView): Boolean {
        if (group !in view.groups) return false
        if (action == CopyAction.REMOVE) return group.id !in view.active
        if (group.needsReview || (action == CopyAction.START && group.id in view.active)) return false
        val latest = view.review(action, group, includePaused)
        // Positions change while the dialog is open. Recheck them live without unpinning identity.
        fun identities(rows: List<CopyChoice?>) = rows.map { it?.copy(exposure = CopyExposure.FLAT) }
        return bound == latest.bound && reviewedBooks == latest.reviewedBooks && identities(bindings) == identities(latest.bindings)
    }

    fun canStart() = !group.needsReview && group.followers.any { !it.paused } && startIssue() == null

    fun startIssue(): CopyStartIssue? {
        bindings.firstOrNull().startIssue(leader = true)?.let { return it }
        group.followers.forEachIndexed { index, follower ->
            val account = bindings.getOrNull(index + 1)
            if (!follower.paused || account?.blocked == true || account?.conflict == true)
                account.startIssue(leader = false)?.let { return it }
        }
        return null
    }
}

internal class CopyStartIssue(val account: CopyChoice?, val leader: Boolean) {
    fun message(t: CopyWords): String {
        val who = if (leader) t("主账户", "Leader") else t("跟随账户", "Follower")
        val name = account?.let { it.alias.ifBlank { it.account.account } }.orEmpty()
        val reason = when {
            account?.blocked == true -> t("账户已冻结或暂不可用，请检查交易风控。", "Check the account freeze and risk settings.")
            !leader && account?.conflict == true -> t("交易风控与复制互斥，请先移除此账户。",
                "Trading risk rules conflict with copying. Remove this follower first.")
            account?.ready != true -> t("交易或持仓数据未就绪，请核对连接。", "Check the connection and position data.")
            account.exposure == CopyExposure.POSITION -> t("仍有持仓，请在全部合约平仓后重试。", "Close all open positions before continuing.")
            leader -> t("委托状态待核对，请检查券商回报。", "Check outstanding orders with the broker.")
            account.exposure != CopyExposure.FLAT -> t("仍有挂单，请先处理。", "Resolve working orders before continuing.")
            else -> t("风控设置与复制冲突。", "Risk settings conflict with copying.")
        }
        return "$who $name · $reason"
    }
}

private fun CopyChoice?.startIssue(leader: Boolean) =
    if (this?.ready == true && !blocked && (if (leader) exposure.leaderReady else !conflict && exposure == CopyExposure.FLAT))
        null else CopyStartIssue(this, leader)

internal fun CopyView.review(action: CopyAction, group: CopyGroup, includePaused: Boolean = false): CopyReview {
    val members = listOf(group.master) + group.followers.map { it.account }
    val choices = members.map { key ->
        accounts.find { it.account == key }?.copy(balanceMicros = null, risk = "")
    }
    val flatten = action == CopyAction.FOLLOWERS || action == CopyAction.ALL
    val targets = members.filter { key ->
        (action != CopyAction.FOLLOWERS || key != group.master) &&
            (!flatten || includePaused || group.followers.none { it.account == key && it.paused })
    }
    val symbols = if (flatten) targets.associateWith { reviewSymbols(it) }.filterValues { it.isNotEmpty() }
        else bound.filterKeys { it in targets }
    return CopyReview(action, group, choices, symbols, if (flatten) books.filterKeys { it in targets } else emptyMap(), includePaused)
}

// The dock is part of the workspace. Inherit its surface, including custom light and dark colours.
@Composable
internal fun DesktopCopyPanel(controller: CopyController, close: () -> Unit) {
    val view = controller.state.collectAsState().value
    var review by remember { mutableStateOf<CopyReview?>(null) }
    CopyManager(view, close, controller::save, controller::pause, { id -> controller.checkGroup(id, view) },
        { id, account, paused -> controller.setFollowerPaused(id, account, paused, view) },
        CopyCapacityActions(controller::recheck, controller::confirmLimit, controller::clearLimit),
        latestView = { controller.state.value },
        savePreferences = { controller.preferences(it) },
        recover = { id, key -> controller.resumeRoute(id, key, view) }) { action, group ->
        review = view.review(action, group)
    }
    review?.let { snapshot ->
        CopyActionReview(snapshot, view, onDismiss = { review = null }, togglePaused = {
            review = view.review(snapshot.action, snapshot.group, it)
        }) { setup ->
            val latest = controller.state.value
            if (!snapshot.current(latest) || (snapshot.action == CopyAction.START &&
                    (setup == null || !latest.review(CopyAction.START, snapshot.group).canStart() ||
                        !latest.trialChoices(snapshot.group).map { it.symbol }.containsAll(setup.selections.map { it.symbol }) ||
                        !setup.bindingCurrent(latest.trialContracts[snapshot.group.master.broker].orEmpty())))) return@CopyActionReview
            review = null
            val id = snapshot.group.id
            when (snapshot.action) {
                CopyAction.START -> controller.start(id, requireNotNull(setup))
                CopyAction.REMOVE -> controller.remove(id)
                CopyAction.FOLLOWERS -> controller.flatten(id, false, snapshot.bound, snapshot.reviewedBooks, snapshot.includePaused)
                CopyAction.ALL -> controller.flatten(id, true, snapshot.bound, snapshot.reviewedBooks, snapshot.includePaused)
            }
        }
    }
}

@Composable
internal fun CopyManager(
    view: CopyView, close: () -> Unit, save: (CopyGroup) -> Unit,
    pause: (String) -> Unit, check: (String) -> Unit,
    setFollowerPaused: (String, CopyAccount, Boolean) -> Unit = { _, _, _ -> },
    capacities: CopyCapacityActions? = null,
    recover: ((String, CopyRouteKey) -> Unit)? = null,
    latestView: () -> CopyView = { view },
    savePreferences: (CopyPreferences) -> Unit = {},
    review: (CopyAction, CopyGroup) -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    var logs by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<CopyDraft?>(null) }
    var requested by remember { mutableStateOf<CopyGroup?>(null) }
    val picker = LocalCopyAccountSelection.current
    val running = view.groups.filter { it.id in view.active }
    val currentLeader = running.firstOrNull { picker.matches(it.master) }
    // Decide once per opening. Updates must not re-prompt, redirect a review, or
    // close a manually opened picker just because an account is already a leader.
    val navigation = LocalCopyDock.current?.navigation
    var chosen by remember { mutableStateOf(navigation?.group ?: currentLeader?.id) }
    var autoPick by remember {
        mutableStateOf(navigation?.group == null && picker != null && currentLeader == null && running.isNotEmpty())
    }
    var manualPick by remember { mutableStateOf(false) }
    fun dismissPicker() { autoPick = false; manualPick = false }
    LaunchedEffect(currentLeader?.id, running.isEmpty(), picker == null) {
        if (autoPick && currentLeader != null) {
            chosen = currentLeader.id
            autoPick = false
        }
        if (running.isEmpty() || picker == null) dismissPicker()
    }
    if (picker != null && running.isNotEmpty() && (manualPick || autoPick && currentLeader == null)) {
        CopyLeaderChooser(running, view, latestView, ::dismissPicker) {
            chosen = it
            dismissPicker()
        }
    }
    // Keep the draft on a broker or storage error. Saving never starts the group.
    LaunchedEffect(requested, view.groups) {
        val submitted = requested ?: return@LaunchedEffect
        if (submitted in view.groups) {
            chosen = submitted.id
            editor = null
            requested = null
        }
    }
    fun cancel() {
        editor = null
        requested = null
        logs = false
    }
    fun create() {
        val name = generateSequence(1) { it + 1 }.map { t("复制组 $it", "Group $it") }
            .first { candidate -> view.groups.none { it.name == candidate } }
        editor = CopyDraft(name = name)
    }
    val faults = view.copyFaults()
    val flagged = view.groups.filter { candidate ->
        candidate.needsReview || candidate.members().any { view.needsAttention(it, faults) }
    }.mapTo(mutableSetOf()) { it.id }
    // Select a fault on entry, but never change groups under the pointer on a live update.
    val group = view.groups.firstOrNull { it.id == chosen }
        ?: view.groups.firstOrNull { it.id in flagged } ?: view.groups.firstOrNull()
    LaunchedEffect(group?.id) { chosen = group?.id }
    SideEffect { navigation?.group = group?.id }
    @Composable fun groupView(group: CopyGroup, wide: Boolean) {
        key(group.id) {
            CopyGroupCard(group, view, latestView, capacities, recover, { editor = CopyDraft(group) }, { pause(group.id) },
                { check(group.id) }, { follower, paused -> setFollowerPaused(group.id, follower.account, paused) }, wide) {
                review(it, group)
            }
        }
    }
    Surface(Modifier.fillMaxSize().testTag("copy-manager"), color = c.Surface, contentColor = c.Ink) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // A narrow desktop tab collapses the group list instead of reverting to the dock.
            val tab = LocalCopyDock.current != null
            val wide = (maxWidth >= 900.dp || tab && maxWidth >= 620.dp) && maxHeight >= 460.dp
            if (wide) {
                CopyWorkspace(view, group, flagged, { chosen = it }, ::create, { logs = true },
                    if (picker != null && (running.size > 1 || running.isNotEmpty() && currentLeader == null)) ({ manualPick = true }) else null) {
                    if (view.message.isNotBlank() && editor == null && !logs) CopyMessage(view.message)
                    if (group != null) groupView(group, true)
                }
            }
            @Composable fun content() {
                Column(Modifier.fillMaxSize()) {
                    val draft = editor
                    val main = draft == null && !logs
                    val count = view.accounts.count { it.ready }
                    val title = when {
                        draft != null && wide && view.groups.none { it.id == draft.id } -> t("新建复制组", "New copy group")
                        draft != null -> t("复制组设置", "Group settings")
                        logs -> if (wide) t("日志与提醒", "Logs & alerts") else t("复制日志", "Activity")
                        else -> t("本地复制", "Local Copy")
                    }
                    PanelHeader(title, Modifier.testTag("copy-header"), onBack = if (main) null else ::cancel, backTag = "copy-back",
                        subtitle = if (main) t("${view.active.size} 组运行中 · $count 个账户就绪", "${view.active.size} active · $count accounts ready") else null) {
                        val guide = when {
                            logs -> "16-14"
                            draft != null -> "16-02"
                            else -> "16-01"
                        }
                        ModalHelpButton(guide, "copy-guide", t("复制交易指南", "Copy trading guide"), t("交易指南", "Guide"))
                        if (main) {
                            if (view.groups.isNotEmpty()) {
                                ActionIcon(AppIcons.Add, t("新建组", "New group"), "copy-new",
                                    Modifier.size(34.dp), iconSize = 20.dp, onClick = ::create)
                            }
                            ActionIcon(AppIcons.History, t("复制日志", "Activity"), "copy-log-toggle",
                                Modifier.size(38.dp), iconSize = 20.dp) { logs = true }
                        }
                        ActionIcon(AppIcons.Close, t("关闭", "Close"), "copy-close", Modifier.size(38.dp), iconSize = 20.dp, onClick = if (wide) ::cancel else close)
                    }
                    DividerLine()
                    if (view.message.isNotBlank() && !logs) CopyMessage(view.message)
                    when {
                        draft != null -> CopyEditor(draft, view, { editor = it; requested = null }, ::cancel, {
                            requested = it
                            save(it)
                        }, wide = wide)
                        logs -> CopyActivity(view, savePreferences)
                        else -> {
                            if (group != null) {
                                Column(Modifier.weight(1f).fillMaxWidth().testTag("copy-groups").padding(horizontal = 10.dp)) {
                                    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            view.groups.forEach { candidate ->
                                                FilterChip(candidate.id == group.id, { chosen = candidate.id }, {
                                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                                        if (candidate.id in flagged)
                                                            Icon(AppIcons.ErrorOutline, t("待核对", "Review"), Modifier.size(16.dp), c.Caution)
                                                        else if (candidate.id in view.active) StatusDot(c.Profit, size = 6.dp)
                                                        Text(candidate.name, Modifier.widthIn(max = 164.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    }
                                                }, Modifier.testTag("copy-select-${candidate.id}"))
                                            }
                                        }
                                        if (running.isNotEmpty() && picker != null) {
                                            TextButton({ manualPick = true }, Modifier.height(32.dp).testTag("copy-open-leaders"),
                                                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 8.dp),
                                                colors = ButtonDefaults.textButtonColors(containerColor = c.Selection, contentColor = c.Accent)) {
                                                Icon(AppIcons.CopyTrading, null, Modifier.size(16.dp))
                                                Spacer(Modifier.width(5.dp))
                                                Text(t("切换主账户", "Switch leader"), style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                    groupView(group, false)
                                }
                            } else LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("copy-groups"),
                                contentPadding = PaddingValues(12.dp)) {
                                item {
                                    Column(Modifier.fillParentMaxHeight(.88f).fillMaxWidth().padding(horizontal = 14.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                        Box(Modifier.size(58.dp).background(c.Selection, RoundedCornerShape(16.dp)),
                                            contentAlignment = Alignment.Center) { Icon(AppIcons.CopyTrading, null, Modifier.size(34.dp), c.Accent) }
                                        Spacer(Modifier.height(16.dp))
                                        Text(t("让其他账户跟随主账户", "Follow a leader account"), style = MaterialTheme.typography.titleMedium)
                                        Text(t("连接 TDV 或 Rithmic 账户，选择主账户和跟随账户。启动时核对所选合约及同月配对合约的行情，按主账户实际成交的合约复制交易。",
                                            "Connect TDV or Rithmic accounts and choose a leader and followers. Select the contract at start. Each fill copies the same product and expiry."),
                                            Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium, color = c.Muted)
                                        Button(::create, Modifier.testTag("copy-new"), shape = MaterialTheme.shapes.small,
                                            colors = brandButtonColors()) {
                                            Icon(AppIcons.Add, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(5.dp))
                                            Text(t("新建复制组", "New group"))
                                        }
                                    }
                                }
                            }
                            Text(t("收起后继续复制，暂停不会撤单或平仓。", "Hiding keeps copying. Pausing leaves positions and orders."),
                                Modifier.padding(horizontal = 14.dp, vertical = 7.dp), style = MaterialTheme.typography.bodySmall, color = c.Muted)
                        }
                    }
                }
            }
            if (!wide) content()
            else if (editor != null || logs) {
                CopyWorkspaceDialog(logs, ::cancel) { content() }
            }
        }
    }
}

@Composable
private fun CopyMessage(message: String) {
    val c = TradingColors
    val t = copyWords()
    // Keep the text the user opened, even if the next broker event arrives during review.
    var detail by remember { mutableStateOf<String?>(null) }
    val caution = listOf("未确认", "未恢复", "不完整", "操作未完成", "失败", "未通过", "人工核对").any { it in message }
    val tint = if (caution) c.Caution else c.Accent
    Row(Modifier.fillMaxWidth().background(c.Raised).testTag("copy-feedback")
        .clickable { detail = message }.padding(12.dp, 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (caution) AppIcons.ErrorOutline else AppIcons.History, null, Modifier.size(16.dp), tint)
        Text(message, Modifier.weight(1f).testTag("copy-message"), color = c.Ink,
            style = MaterialTheme.typography.bodySmall, maxLines = if (caution) 2 else 1, overflow = TextOverflow.Ellipsis)
        Text(t("详情", "Details"), color = tint, style = MaterialTheme.typography.labelMedium)
    }
    detail?.let { snapshot ->
        TradingFormDialog(onDismissRequest = { detail = null }, title = { Text(t("操作反馈", "Copy update")) },
            text = {
                SelectionContainer { Text(snapshot, Modifier.verticalScroll(rememberScrollState())) }
            }, confirmButton = {
                DialogActionButton({ detail = null }, Modifier.testTag("copy-feedback-close")) { Text(t("关闭", "Close")) }
            })
    }
}

private class PauseRequest(val lastFollower: CopyFollower? = null)

@Composable
private fun CopyGroupCard(g: CopyGroup, view: CopyView, latestView: () -> CopyView, capacities: CopyCapacityActions?,
                          recover: ((String, CopyRouteKey) -> Unit)?, edit: () -> Unit, pause: () -> Unit,
                          check: () -> Unit, setPaused: (CopyFollower, Boolean) -> Unit, wide: Boolean, review: (CopyAction) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val active = g.id in view.active
    val preparing = g.id in view.preparing
    val allPaused = g.followers.all { it.paused }
    val running = view.runningFollowers[g.id] ?: g.followers.filterNot { it.paused }.map { it.account }.toSet()
    var pendingPause by remember(g, active, running) { mutableStateOf<PauseRequest?>(null) }
    var resume by remember(g, active) { mutableStateOf<CopyFollower?>(null) }
    var selected by remember(g) { mutableStateOf<CopyAccount?>(null) }
    val limit = view.limits[g.id]
    val inspect: ((CopyAccount) -> Unit)? = if (g.needsReview) null else ({ selected = it })
    val faults = view.copyFaults()
    val issues = g.members().filterTo(mutableSetOf()) { view.needsAttention(it, faults) }
    val trouble = g.needsReview || issues.isNotEmpty()
    val status = when {
        preparing -> t("准备中", "Preparing")
        trouble -> t("待核对", "Review")
        active && !allPaused -> t("运行中", "Running")
        wide && !active && g.id !in view.startedGroups -> t("未启动", "Inactive")
        else -> t("已暂停", "Paused")
    }
    val tint = if (trouble) c.Loss else if (active && !allPaused) c.Profit else c.Muted
    fun toggle(follower: CopyFollower) {
        when {
            active && follower.paused -> resume = follower
            active && running.singleOrNull() == follower.account -> pendingPause = PauseRequest(follower)
            else -> setPaused(follower, !follower.paused)
        }
    }
    @Composable fun actions() {
        if (g.needsReview) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(t("旧规则已停用，请核对合约、手数和止盈止损。", "Review matching, sizing and protection."),
                    Modifier.weight(1f), color = c.Caution, style = MaterialTheme.typography.bodySmall)
                TextButton(edit, Modifier.testTag("copy-review-${g.id}")) { Text(t("去确认", "Review")) }
            }
        } else Row(if (wide) Modifier else Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(if (wide) 8.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            @Composable fun flattenMenu() {
                var flatten by remember { mutableStateOf(false) }
                Box {
                    if (wide) CopyButton(t("平仓", "Flatten"), CopyGlyph.Out, "copy-flatten-${g.id}",
                        tone = c.Loss, border = c.Loss.copy(alpha = .29f), down = true, height = 34.dp, fontSize = 13.sp,
                        padding = 12.dp) { flatten = true }
                    else TextButton({ flatten = true }, Modifier.testTag("copy-flatten-${g.id}"), contentPadding = PaddingValues(4.dp)) {
                        Text(t("平仓", "Flatten"), color = c.Loss)
                        Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), c.Loss)
                    }
                    CopyFlattenMenu(g, active, flatten, { flatten = false }) { action ->
                        flatten = false
                        review(action)
                    }
                }
            }
            val recoverable = active && view.routes.any { (key, route) -> key.account in running && route.mode != CopyRouteMode.READY }
            val label = when {
                active && wide -> t("暂停整组", "Pause group")
                active -> t("暂停复制", "Pause")
                preparing -> t("取消启动", "Cancel start")
                g.id in view.startedGroups -> t("恢复复制", "Resume")
                else -> t("启动复制", "Start")
            }
            val change: () -> Unit = { if (active) pendingPause = PauseRequest() else if (preparing) pause() else review(CopyAction.START) }
            if (wide) {
                CopyButton(if (recoverable) t("核对并恢复", "Check & resume") else t("核对", "Check"),
                    CopyGlyph.Sync, "copy-check-${g.id}", tone = c.Ink, border = c.copyBorder, height = 34.dp,
                    fontSize = 13.sp, padding = 12.dp, onClick = check)
                CopyButton(label, if (active) CopyGlyph.Pause else CopyGlyph.Play, "copy-toggle-${g.id}",
                    tone = c.OnBrand, fill = c.Brand, enabled = active || !allPaused, height = 34.dp, fontSize = 13.sp,
                    padding = 13.dp, onClick = change)
                flattenMenu()
            } else {
                flattenMenu()
                Spacer(Modifier.weight(1f))
                OutlinedButton(check, Modifier.testTag("copy-check-${g.id}").height(34.dp),
                    border = BorderStroke(1.dp, c.Border), shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Text(if (recoverable) t("核对并恢复", "Check & resume") else t("核对仓位", "Positions"), color = c.Ink)
                }
                Button(change, Modifier.testTag("copy-toggle-${g.id}").height(34.dp), enabled = active || !allPaused,
                    shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 10.dp),
                    colors = if (active) ButtonDefaults.buttonColors(containerColor = c.Selection, contentColor = c.Accent) else brandButtonColors()) {
                    Icon(if (active) AppIcons.Pause else AppIcons.PlayArrow, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(label)
                }
            }
        }
    }
    @Composable fun details(account: CopyAccount, follower: CopyFollower?) {
        if (follower != null && active && account in running) CopyRouteRows(view, g, account,
            recover?.let { action -> { key -> action(g.id, key) } })
        CopyAccountRow(view, account, follower?.symbol ?: g.symbol, follower, limit = limit, inspect = inspect,
            detailsOnly = true)
    }
    if (wide) CopyGroupWorkspace(g, view, latestView, status, tint, issues, edit, { review(CopyAction.REMOVE) },
        ::toggle, { resume = it }, { actions() }, { account, follower -> details(account, follower) })
    else Surface(Modifier.fillMaxSize().testTag("copy-group-${g.id}"), shape = MaterialTheme.shapes.medium,
        color = c.Surface, contentColor = c.Ink, border = BorderStroke(1.dp, c.Border)) {
        Column {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("copy-details-${g.id}")) {
                val symbols = remember(g, view.trialSetups[g.id], view.bound, view.books) { view.comparisonSymbols(g) }
                var selectedDelivery by remember { mutableStateOf<String?>(null) }
                val symbol = symbols.firstOrNull { it == selectedDelivery } ?: symbols.firstOrNull()
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp).heightIn(min = 46.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(t("持仓对照", "Positions"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    ComparisonContracts(symbols, symbol, Modifier.weight(1f)) { selectedDelivery = it }
                    if (!active && !preparing) {
                        ActionIcon(AppIcons.Edit, t("编辑复制组", "Edit group"), "copy-edit-${g.id}", Modifier.size(28.dp),
                            tint = c.Muted, iconSize = 17.dp, onClick = edit)
                        ActionIcon(AppIcons.Delete, t("删除复制组", "Delete group"), "copy-delete-${g.id}", Modifier.size(28.dp),
                            tint = c.Muted, iconSize = 17.dp) { review(CopyAction.REMOVE) }
                    }
                }
                CopyHealthHeader(view, g)
                CopyRecovery(view, g) { resume = it }
                CopyComparisonHeader()
                @Composable fun member(account: CopyAccount, follower: CopyFollower?, index: Int) {
                    val problem = account in issues
                    var expanded by remember(problem, g.needsReview) { mutableStateOf(problem || g.needsReview) }
                    DividerLine()
                    CopyComparisonRow(g, view, latestView, account, follower, index, symbol, problem, expanded,
                        expand = { expanded = !expanded })
                    if (expanded) {
                        details(account, follower)
                        if (follower != null && !g.needsReview) {
                            CopyFollowerControl(g, view, follower, index, problem) { toggle(follower) }
                        }
                    }
                }
                member(g.master, null, -1)
                g.followers.forEachIndexed { index, f -> key(f.account) { member(f.account, f, index) } }
                DividerLine()
                Row(Modifier.fillMaxWidth().padding(12.dp, 9.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusDot(tint, size = 7.dp)
                    Text(status, color = tint, style = MaterialTheme.typography.labelMedium)
                    val count = if (active) running.size else 0
                    Text(t("跟随账户  $count / ${g.followers.size}", "Following  $count / ${g.followers.size}"),
                        Modifier.weight(1f), color = c.Muted, style = MaterialTheme.typography.bodySmall)
                    val alerts = view.routes.count { (route, state) ->
                        route.account in running && state.mode != CopyRouteMode.READY
                    }
                    if (alerts > 0) Text(t("$alerts 个合约待核对", "$alerts routes to review"),
                        color = c.Caution, style = MaterialTheme.typography.bodySmall)
                }
                DividerLine()
                CopyOrderDetails(g, view, symbols)
                if (!g.needsReview) CopyGroupDetails(g, view)
            }
            DividerLine()
            actions()
        }
    }
    selected?.let { account ->
        CopyCapacityDialog(account, g, view, capacities) { selected = null }
    }
    pendingPause?.let { request ->
        val last = request.lastFollower
        ActionDialog(t("暂停整个复制组？", "Pause this copy group?"), AppIcons.Pause,
            t("确认暂停", "Pause group"), { pendingPause = null }, {
                if (pendingPause === request) {
                    pendingPause = null
                    if (last == null) pause() else setPaused(last, true)
                }
            }, danger = true, tag = "copy-confirm-pause", cancelTag = "copy-cancel-pause", cancel = t("取消", "Cancel")) {
            ReviewSummary(g.name, t("运行中的跟随账户 ${running.size} 个 · 确认前继续复制",
                "Active followers: ${running.size}. Copying continues until you confirm."))
            if (last != null) {
                CopyIdentity(last.account, view.accounts.find { it.account == last.account }, follower = true, showRole = true)
                Text(t("这是最后一个运行中的跟随账户。暂停后，整组将停止复制，此账户也会保持暂停。",
                    "This is the last active follower. Pausing it stops the group and leaves this account paused."))
            }
            Text(t("暂停后，整组不再跟随主账户开仓、加减仓或平仓，也不再同步止盈止损。",
                "Followers will stop copying entries, size changes, exits and updates to stops and targets."))
            ReviewNote(t("暂停不会平仓或撤单。已有挂单、止盈止损和在途委托仍可能执行，请自行管理各账户。",
                "Pausing leaves positions and orders in place. Working orders, stops, targets and orders already sent can still execute. Manage each account separately."), c.Loss)
        }
    }
    resume?.let { f ->
        val child = view.accounts.find { it.account == f.account }
        val leader = view.accounts.find { it.account == g.master }
        val issue = leader.startIssue(leader = true) ?: child.startIssue(leader = false)
        ActionDialog(t("恢复账户复制", "Resume follower"), AppIcons.PlayArrow,
            t("确认恢复", "Resume"), { resume = null }, {
                resume = null
                setPaused(f, false)
            }, danger = true, tag = "copy-confirm-resume", cancelTag = "copy-cancel-resume", enabled = issue == null) {
            ReviewSummary(g.name, t.mode())
            CopyIdentity(g.master, leader, follower = false, showRole = true)
            DividerLine()
            CopyIdentity(f.account, child, follower = true, showRole = true)
            Text(t.detail(f))
            IndependentPositionWarning(t)
            ReviewNote(t.stopRule(g.requireStop), if (g.requireStop) c.Muted else c.Caution)
            ReviewNote(t("主账户须空仓，可保留复制范围内且未超额度的入场挂单。此跟随账户须空仓且无挂单。只跟随恢复后的成交，止盈止损跟随主账户价格。",
                "The leader must be flat but may keep in-scope entry orders within the group limit. This follower must be flat with no orders. Only subsequent fills are copied, using the leader’s stop and target prices."))
            issue?.let { ReviewNote(it.message(t), c.Loss) }
        }
    }
}

@Composable
private fun IndependentPositionWarning(t: CopyWords) {
    ReviewNote(t("跟随账户请专用于复制交易。运行期间，第三方独立开仓会自动平仓，范围外合约也适用。同合约同方向仅减掉超出复制目标的部分。",
        "Use dedicated followers. Independent positions opened elsewhere are closed automatically, including other contracts. Only excess size is reduced on a same-direction addition."),
        TradingColors.Caution)
}

internal fun copyBalance(micros: Long?): String = micros?.let {
    // Match the trading terminal's truncation to cents, including negative balances.
    String.format(Locale.US, "\$%,.2f", (it / 10_000).toBigDecimal().movePointLeft(2))
} ?: "—"

@Composable
internal fun CopyIdentity(account: CopyAccount, choice: CopyChoice?, follower: Boolean, showRole: Boolean,
                          contract: String? = null,
                          extra: (@Composable () -> Unit)? = null) {
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    val id = account.account
    val title = choice?.alias?.takeIf { it.isNotBlank() } ?: id
    val login = choice?.login?.takeIf { it.isNotBlank() } ?: account.broker
    val offline = choice?.ready != true
    val live = choice?.live == true
    val conflict = choice?.blocked == true || (follower && choice?.conflict == true)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (showRole) StatusBadge(if (follower) t("跟随", "Copy") else t("主账户", "Leader"),
            if (follower) c.Muted else c.Accent)
        Text(title, Modifier.weight(1f), style = type.titleSmall, fontWeight = FontWeight.SemiBold, color = c.Ink,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(t("余额", "Balance"), color = c.Muted, style = type.labelSmall)
        Text(copyBalance(choice?.balanceMicros), style = type.titleSmall, fontWeight = FontWeight.SemiBold, color = c.Ink)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(if (offline) t("未连接", "Offline") else if (live) t("实盘", "LIVE") else t("模拟", "SIM"),
            style = type.labelSmall, color = if (offline || live) c.Loss else c.Accent)
        Text(if (title == id) login else "$login · $id", Modifier.weight(1f), style = type.bodySmall, color = c.Muted)
    }
    if (choice != null || contract != null || extra != null) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (choice != null) {
                val tint = if (conflict) c.Loss else c.Muted
                Icon(if (conflict) AppIcons.ErrorOutline else AppIcons.Rule, null, Modifier.size(15.dp), tint)
                val risk = when {
                    choice.blocked -> t("冻结或不可用", "Frozen or unavailable")
                    conflict -> t("已开启，不能跟随", "Enabled, cannot follow")
                    choice.risk == "金额保护与复制冲突" -> t("金额保护", "Account brackets")
                    choice.risk == "未开启" -> t(choice.risk, "Off")
                    else -> choice.risk
                }
                Text(t("风控 ", "Risk ") + risk, Modifier.weight(1f), style = type.bodySmall, color = tint)
            }
            if (contract != null) Text(contract, Modifier.weight(1f, fill = false), style = type.labelMedium, color = c.Accent)
            extra?.invoke()
        }
    }
}

@Composable
private fun CopyAccountRow(view: CopyView, account: CopyAccount, symbol: String, follower: CopyFollower? = null,
                           flatten: Boolean = false, limit: CopyLimit? = null, inspect: ((CopyAccount) -> Unit)? = null,
                           detailsOnly: Boolean = false) {
    val t = copyWords()
    val c = TradingColors
    val choice = view.accounts.find { it.account == account }
    val automatic = symbol == COPY_AUTO
    val target = symbol.takeUnless { it.startsWith("*") }
    Column(Modifier.fillMaxWidth().padding(12.dp, 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (detailsOnly) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t("余额", "Balance") + "  " + copyBalance(choice?.balanceMicros), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = c.Ink)
                if (automatic) CopyCapacityLabel(account, view.capacities[account], limit?.limiting?.contains(account) == true, inspect)
                else if (target != null) Text(target, color = c.Accent)
            }
            if (choice != null) Text(t("风控 · ", "Risk · ") + choice.risk, color = c.Muted,
                style = MaterialTheme.typography.bodySmall)
            if (choice?.blocked == true || choice?.conflict == true)
                Text(t("账户冻结或风控冲突，请核对。", "Frozen account or risk conflict. Review required."), color = c.Caution)
        } else CopyIdentity(account, choice, follower != null, showRole = true, contract = target,
            extra = if (!automatic || flatten) null else ({
                CopyCapacityLabel(account, view.capacities[account], limit?.limiting?.contains(account) == true, inspect)
            }))
        if (automatic) {
            val symbols = (if (flatten) view.reviewSymbols(account) else view.bound[account].orEmpty()).sorted()
            if (symbols.isNotEmpty()) Text((if (flatten) t("待处理  ", "In scope  ") else t("已匹配  ", "Matched  ")) + symbols.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium, color = c.Accent)
            else if (flatten) Text(t("无可处理合约，将跳过", "No contracts to process, skipped"), style = MaterialTheme.typography.bodySmall, color = c.Muted)
            val manual = if (follower == null) view.groups.none { account == it.master && it.id in view.active }
                else follower.paused || view.runningFollowers.values.none { account in it }
            val stopped = view.routes.filter { (route, state) ->
                route.account == account && state.mode == CopyRouteMode.STOPPED
            }.keys.mapTo(mutableSetOf()) { it.symbol }
            CopyBookSummary(view.books[account], manual, flatten, stopped)
        }
        if (follower != null && !detailsOnly) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(t.detail(follower), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = c.Muted)
                if (follower.paused) StatusBadge(t("已暂停", "Paused"), c.Caution)
            }
        }
        view.status[account]?.takeUnless {
            follower == null && (it == "主账户 · $symbol" || it.startsWith("自动 · ") && view.bound[account].orEmpty().isNotEmpty())
        }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.copyFault()) c.Loss else c.Ink)
        }
    }
}

private fun CopyView.trialChoices(group: CopyGroup): List<Instrument> =
    trialContracts[group.master.broker].orEmpty().copyTrialChoices()

private data class TrialSelection(val row: Instrument, val execution: Instrument)

@Composable
internal fun CopyActionReview(review: CopyReview, view: CopyView, onDismiss: () -> Unit,
                              togglePaused: (Boolean) -> Unit = {}, confirm: (CopyTrialSetup?) -> Unit) {
    val t = copyWords()
    val g = review.group
    val starting = review.action == CopyAction.START
    val resuming = starting && g.id in view.startedGroups
    val contracts = remember(review, view.trialContracts[g.master.broker]) {
        if (starting) view.trialChoices(g) else emptyList()
    }
    val saved = view.trialSetups[g.id]
    val choices = remember(contracts) {
        val bySymbol = contracts.associateBy { it.symbol }
        contracts.associateWith { TrialSelection(it, bySymbol.getValue(requireNotNull(it.executionSymbol))) }
    }
    // Pin every alias and dated row. Never restore a partial set or silently change expiry.
    var picked by remember(review) {
        val previous = saved?.selections.orEmpty()
        val restored = previous.mapNotNull { last ->
            choices.values.singleOrNull { it.row.symbol == (last.continuousSymbol ?: last.symbol) &&
                it.execution.symbol == last.symbol && copyDelivery(it.execution.symbol) == last.contract }
        }
        mutableStateOf(if (restored.size == previous.size) restored else emptyList())
    }
    val changed = picked.any { choices[it.row] != it }
    val items = picked.map { CopyTrialContract(it.execution.symbol, continuousSymbol = it.row.takeIf { row -> row.isContinuous }?.symbol) }
    val selected = items.firstOrNull()
    val members = remember(g) { listOf(g.master) + g.followers.map { it.account } }
    var inputs by remember(review) { mutableStateOf(members.associateWith { saved?.ratios?.get(it)?.toString().orEmpty() }) }
    val scope = selected?.let { CopyTrialSetup(it.symbol, inputs.mapNotNull { (key, value) ->
        value.copyRatio()?.let { ratio -> key to ratio }
    }.toMap(), it.contract, it.continuousSymbol, items.drop(1)) }
    val setup = scope?.takeIf { !changed && it.ratios.size == members.size }
    val preview = when {
        !starting || setup != null && setup == saved -> view
        !changed && items == saved?.selections -> view.copy(limits = emptyMap())
        else -> view.copy(limits = emptyMap(), capacities = emptyMap(), trialSetups = emptyMap())
    }
    val live = if (starting) view.review(CopyAction.START, g) else review
    val action = when (review.action) {
        CopyAction.START -> if (resuming) t("恢复复制", "Resume copying") else t("启动复制", "Start copying")
        CopyAction.REMOVE -> t("删除复制组", "Delete group")
        CopyAction.FOLLOWERS -> t("跟随账户平仓", "Flatten followers")
        CopyAction.ALL -> t("整组平仓", "Flatten all")
    }
    val same = review.current(view)
    val flatten = review.action == CopyAction.FOLLOWERS || review.action == CopyAction.ALL
    val ready = when {
        starting -> live.canStart() && setup != null
        flatten -> review.bound.values.any { it.isNotEmpty() }
        else -> true
    }
    ActionDialog(action, if (starting) AppIcons.PlayArrow else AppIcons.ErrorOutline,
        if (resuming) t("确认恢复", "Resume") else action, onDismiss, { confirm(setup) }, danger = true, enabled = same && ready,
        width = 560.dp, tag = "copy-confirm-${review.action.name}") {
        ReviewSummary(g.name, if (starting) t("成交复制 · 同品种同月 · 止盈止损跟随价格",
            "On fill · Same product and expiry · Leader’s stop and target prices") else t.mode())
        val warning = when (review.action) {
            CopyAction.REMOVE -> t("删除本地复制组后，账户额度缓存、持仓和委托均保留。", "Deletes the group. Cached limits, positions and orders stay unchanged.")
            CopyAction.START -> t("主账户须空仓，可保留复制范围内且未超额度的入场挂单。只跟随启动后的成交，不复制挂单、不补历史成交。参与跟随的账户须空仓且无挂单，已暂停的账户将跳过。",
                "The leader must be flat but may keep in-scope entry orders within the group limit. Only subsequent fills are copied. Working orders and past fills are skipped. Active followers must be flat with no orders. Paused followers are skipped.")
            CopyAction.ALL -> t("平掉所列账户在复制范围内的持仓。保留主账户入场挂单，运行中的账户继续复制后续成交。已暂停账户不会恢复。请核对通道回报。",
                "Close the listed positions in scope. Leader entry orders are kept. Active followers continue on future fills. Paused followers stay paused. Check broker reports.")
            CopyAction.FOLLOWERS -> t("将暂停整组，撤销所列跟随账户范围内的入场挂单并平仓，含手动交易。主账户保持不变。",
                "Pause copying, cancel in-scope follower entries and close the listed follower positions, including manual trades. Leader orders and positions stay unchanged.")
        }
        ReviewNote(warning, if (starting) TradingColors.Muted else TradingColors.Loss)
        if (flatten && g.followers.any { it.paused }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Checkbox(review.includePaused, togglePaused,
                    Modifier.testTag("copy-flatten-include-paused"))
                Text(t("本次也处理已暂停的跟随账户，操作后仍暂停", "Include paused followers this time. They will stay paused."),
                    color = TradingColors.Caution, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (starting && same) {
            IndependentPositionWarning(t)
            ReviewNote(t.stopRule(g.requireStop), if (g.requireStop) TradingColors.Muted else TradingColors.Caution)
            ReviewNote(t("新增第二条保护时，交易通道可能先撤原单再提交止盈止损组合，期间会短暂无保护。请核对回报。",
                "Adding a second exit may briefly leave the position unprotected while the broker replaces the first order with an OCO pair. Check the reports."))
            CopyTrialContractField(contracts, picked.map { it.row }, clear = { picked = emptyList() }) { row ->
                val current = choices[row] ?: return@CopyTrialContractField
                // An alias and its dated contract are two ways to select one order route.
                picked = if (current in picked) picked - current else picked.filterNot {
                    it.row.symbol == row.symbol || copyDelivery(it.execution.symbol) == copyDelivery(current.execution.symbol)
                } + current
            }
            if (changed)
                ReviewNote(t("所选合约已变化，请重新选择或清空。", "A contract changed. Reselect it or clear the list."), TradingColors.Caution)
            else if (picked.isEmpty() && saved != null && saved.selections.any { it.continuousSymbol != null })
                ReviewNote(t("上次选择 ${saved.displaySymbol}，请重新核对当前绑定。", "Last selection: ${saved.displaySymbol}. Check current bindings."), TradingColors.Caution)
            else if (items.any { it.continuousSymbol != null })
                ReviewNote(t("按绑定的到期合约试算和复制。绑定变化后请重新选约，不自动移仓。",
                    "Copy and capacity checks use the bound expiry. Review a new binding before copying it. Positions do not roll automatically."))
            val peer = selected?.let { copyTrialPeer(it.symbol) }
            ReviewNote(when {
                selected == null || scope == null || changed -> t("启动后，主账户只能开仓所选合约及其同月 Mini / Micro 配对合约（如有）。",
                    "The leader can open only selected contracts and their same-month Mini / Micro counterparts, if available.")
                items.size > 1 -> t("可开仓合约（含同月配对） · ", "Allowed contracts including pairs · ") + scope.scope.joinToString("、")
                peer == null -> t("启动后，主账户只能开仓 ${selected.symbol}，跟随账户仅跟随该合约的成交。",
                    "While copying, the leader can open only ${selected.symbol}. Followers copy only fills in this contract.")
                else -> t("启动后，主账户只能开仓 ${selected.symbol} 和 $peer。跟随账户按实际成交的合约复制交易，Mini 跟 Mini，Micro 跟 Micro。",
                    "While copying, the leader can open only ${selected.symbol} and $peer. Followers copy Mini fills as Mini and Micro fills as Micro.")
            }, TradingColors.Accent)
            if (items.size > 1) ReviewNote(t("所选合约分别试算，按各账户的换算比例取最小上限。所有合约共用整组额度。",
                "Each selection is checked separately. The lowest converted limit applies across all contracts."))
            else ReviewNote(t("按所选合约试算额度。请按各账户的规则填写换算比例，仅用于合计额度和持仓。",
                "Enter each account’s conversion ratio to calculate capacity and exposure."))
            if (setup != null && setup == saved) CopyLimitSummary(g, view, showSelection = false)
            else if (setup != null) ReviewNote(t("确认后核对全部合约的行情，仅补充缺少的试算额度。",
                "Quotes are checked for all contracts. Only missing limits are estimated."))
            val issue = live.startIssue()
            if (issue != null) ReviewNote(issue.message(t), TradingColors.Loss)
            else if (live.bindings.firstOrNull()?.exposure == CopyExposure.WORKING)
                ReviewNote(t("主账户已空仓。范围内的入场挂单在启动后成交才触发复制。",
                    "The leader is flat. In-scope entry orders trigger copying only on fills after start."), TradingColors.Accent)
        }
        if (starting) Text(t("请关闭其他复制交易工具。跟随账户的成交价可能不同。",
            "Disable other copiers. Fill prices may differ."), style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
        if (review.action != CopyAction.FOLLOWERS) {
            CopyAccountRow(preview, g.master, g.symbol, flatten = flatten, limit = preview.limits[g.id])
            if (starting && same) CopyRatioField(g.master, inputs.getValue(g.master), applyAll = {
                inputs = members.associateWith { inputs.getValue(g.master) }
            }) { inputs = inputs + (g.master to it) }
        }
        g.followers.filter { !flatten || review.includePaused || !it.paused }.forEach { follower ->
            DividerLine()
            CopyAccountRow(preview, follower.account, follower.symbol, follower, flatten, limit = preview.limits[g.id])
            if (starting && same) CopyRatioField(follower.account, inputs.getValue(follower.account)) {
                inputs = inputs + (follower.account to it)
            }
        }
        if (!ready && flatten) ReviewNote(t("当前没有范围内的持仓或挂单。", "No matched contracts."), TradingColors.Loss)
        if (!same) ReviewNote(t("账户、配置或已匹配合约有变，请返回重新核对。", "Account, configuration or matched contracts changed. Review again."), TradingColors.Loss)
    }
}
