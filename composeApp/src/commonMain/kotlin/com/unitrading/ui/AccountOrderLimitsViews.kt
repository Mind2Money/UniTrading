package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.window.DialogProperties
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.launch

@Composable
internal fun AccountOrderLimitSettings(
    controller: AccountRiskController, broker: BrokerPlugin, account: AccountInfo, busy: Boolean,
    navigation: SettingsNavigation = remember(broker, account.id) { SettingsNavigation() },
) {
    val rules by controller.rules.collectAsState()
    val unreadable by controller.storageUnreadable.collectAsState()
    val catalog by broker.catalog.collectAsState()
    val unit = LotCapUnit.of(catalog.instruments)
    val saved = rules[broker.descriptor.id]?.get(account.id)
    val limits = saved?.orderLimits ?: AccountOrderLimits()
    val until = saved?.lotFrozenUntil
    val frozen = until != null
    val accountName = LocalAccountAliases.current.account(broker.descriptor.id, account)
    val editing = navigation.detail == SettingsDetail.LIMITS
    LaunchedEffect(controller, broker, account.id, until, editing) {
        if (frozen) controller.checkLotFreeze(broker, account.id, refresh = editing)
    }
    val unlock = if (until == null) null else reviewText("交易日 $until 起可修改", "Editable from trading day $until")
    val summary = when {
        unreadable -> "本机风控记录无法读取"
        limits.maxLots == null && limits.blockedSymbols.isEmpty() -> "未设置限制"
        else -> listOfNotNull(
            limits.maxLots?.let { "最大 ${unit.format(it)} ${unit.label}" },
            unlock,
            limits.blockedSymbols.size.takeIf { it > 0 }?.let { "禁用 $it 个品种" },
        ).joinToString(" · ")
    }
    if (!editing) RiskSettingRow("手数与品种限制", summary, AppIcons.Rule, "edit-account-order-limits", { navigation.detail = SettingsDetail.LIMITS },
        enabled = !busy && !unreadable, summary = "限制最大持仓，或禁止交易指定品种",
        active = limits.maxLots != null || limits.blockedSymbols.isNotEmpty(), unavailable = unreadable, frozen = frozen)
    if (editing) key(broker, account.id) {
        val scope = rememberCoroutineScope()
        val type = MaterialTheme.typography
        // Fixed while the editor is open: a login can list its accounts before its contracts, and the cap is read in
        // the unit it was filled in, not one that arrives later.
        val editUnit = remember { unit }
        var lots by remember(until, limits.maxLots) { mutableStateOf(limits.maxLots?.let(editUnit::format).orEmpty()) }
        var locking by remember(until) { mutableStateOf(false) }
        var period by remember(until) { mutableStateOf(RiskFreeze.DAY) }
        var confirm by remember(until) { mutableStateOf(false) }
        val phone = LocalPhoneRiskForm.current
        var symbols by remember { mutableStateOf(limits.blockedSymbols.sorted().joinToString(", ")) }
        val restrictions = remember { SymbolRestrictions(limits.blockedSymbols) }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val editable = !saving && !busy && !unreadable
        val max = if (frozen) limits.maxLots else editUnit.parse(lots)
        val blocked = if (phone) parseRestrictedSymbols(symbols) else restrictions.forSave
        val valid = (lots.isBlank() && !locking || max != null) && blocked != null
        val periodLabel = if (period == RiskFreeze.DAY) "冻结到下一交易日" else "冻结到下周一"
        val note = reviewText("到期前不能调高、调低或取消最大持仓。解冻后保留原上限。品种限制可单独修改。",
            "You cannot raise, lower or remove the cap until it expires. The cap remains in effect afterwards. Symbol restrictions stay editable.")
        fun save() {
            if (!editable || !valid) return
            val freeze = period.takeIf { locking }
            saving = true
            error = null
            scope.launch {
                error = controller.configureOrders(broker, account.id, AccountOrderLimits(max, blocked), freeze)
                saving = false
                if (error == null) navigation.finish()
            }
        }
        // On a hedging account every order opens a position of its own: both sides add up, and no order reduces one.
        val hedging = broker.capabilities.hedging
        SettingsForm(navigation, "手数与品种限制", valid && editable, {
            if (locking) confirm = true else save()
        }, "account-order-limits-editor", "cancel-account-order-limits", "save-account-order-limits", dismissEnabled = !saving) {
            if (desktopReview) ReviewNote("$accountName  ·  ${account.id}  /  ${broker.descriptor.environment.label}", TradingColors.Accent)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RiskIntro(accountName, account, LocalAccountAliases.current.login(broker.descriptor),
                    if (hedging) "限制只在本应用生效，仍可手动撤单和平仓。" else "限制只在本应用生效。平仓、撤单和减仓单不受限制。")
                RiskGroup("持仓限制", AppIcons.Rule) {
                    RiskField(lots, { lots = it }, "account-max-lots", "最大持仓", editUnit.label, editable && !frozen,
                        lots.isNotBlank() && max == null, keyboard = if (editUnit.whole) KeyboardType.Number else KeyboardType.Decimal,
                        hint = if (hedging) "持仓、未成交开仓挂单和新单合计，多空不抵扣。"
                            else "按每个品种的持仓加未成交开仓挂单可能形成的最大持仓合计。止损、止盈等减仓单不占额度。", unlimited = !frozen && !locking)
                    val supported = controller.supportsLotFreeze(broker)
                    if (frozen || supported) {
                        val enabled = editable && !frozen && supported
                        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("lot-hard-freeze")
                            .toggleable(frozen || locking, enabled, Role.Switch) { locking = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(reviewText("硬冻结最大持仓", "Hard freeze position cap"), Modifier.weight(1f), style = type.bodyMedium)
                            CompactSwitch(frozen || locking, null, enabled = enabled)
                        }
                        if (unlock != null) Text(unlock, Modifier.testTag("lot-frozen-until"), style = type.bodyMedium, color = TradingColors.Accent)
                        else if (locking) {
                            SegmentedChoice(listOf(RiskFreeze.DAY, RiskFreeze.WEEK), period,
                                { if (it == RiskFreeze.DAY) "冻结到下一交易日" else "冻结到下周一" },
                                { if (it == RiskFreeze.DAY) "lot-freeze-day" else "lot-freeze-week" },
                                { period = it }, Modifier.fillMaxWidth(), enabled = editable)
                            if (max == null) Text("硬冻结前请先设置最大持仓。", style = type.bodySmall, color = TradingColors.Loss)
                        }
                        if (frozen || locking) Text(note, style = type.bodySmall, color = TradingColors.Muted)
                        if (frozen) Text(reviewText("尚未收到有效的新交易日数据时，继续冻结。",
                            "The cap stays frozen until a new trading day is verified."), style = type.bodySmall, color = TradingColors.Muted)
                        if (saving && locking) LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else Text(reviewText("此登录不提供可核验的交易日，无法硬冻结最大持仓。",
                        "A verified trading day is required to freeze the cap on this login."), style = type.bodySmall, color = TradingColors.Muted)
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = type.bodySmall) }
                }
                RiskGroup("品种限制", AppIcons.Candlestick) {
                    if (phone) RiskField(symbols, { symbols = it }, "account-blocked-symbols", "禁止交易品种", null, !saving,
                        blocked == null, keyboard = KeyboardType.Text,
                        hint = "用逗号或换行分隔。MES 禁止 MES 连续合约及各月份合约，MESZ6 只禁该合约。", unlimited = true)
                    else SymbolRestrictionEditor(restrictions, catalog.instruments, enabled = !saving)
                }
            }
        }
        if (confirm && max != null) ActionDialog(
            reviewText("硬冻结最大持仓？", "Hard freeze the position cap?"), AppIcons.Lock,
            reviewText("确认硬冻结", "Confirm freeze"), onDismiss = { confirm = false },
            onAction = { confirm = false; save() }, tag = "confirm-lot-hard-freeze", danger = true,
            busy = saving, enabled = editable && valid, cancel = "返回", width = 460.dp) {
            ConfirmationAccount(broker, account, null)
            EstimateRow("最大持仓", "${editUnit.format(max)} ${editUnit.label}")
            ReviewSummary(periodLabel, note)
            Text(reviewText("仅本机生效。券商交易日未确认时继续冻结。不会自动平仓或撤销已有挂单。",
                "This device only. The cap stays frozen until the trading day is verified. Existing positions and orders are left in place."),
                style = type.bodySmall, color = TradingColors.Loss)
        }
    }
}

/** What a flatten is about to act on. The [skipped] accounts are listed with the reason and left alone. */
internal data class FlattenReview(
    val all: Boolean, val targets: List<FlattenTarget>, val skipped: List<Pair<FlattenTarget, FlattenSkip>> = emptyList(),
)

/**
 * One account in a confirmation or its result: alias, login and environment on the first line, then its id and what
 * applies to it in [detail]. [muted] is for an account the action leaves alone; the lines read as one item.
 */
@Composable
internal fun ConfirmationAccount(
    broker: BrokerPlugin, account: AccountInfo, detail: String?, detailColor: Color = TradingColors.Muted, muted: Boolean = false,
    titleColor: Color = if (muted) TradingColors.Muted else MaterialTheme.colorScheme.onSurface,
) {
    val names = LocalAccountAliases.current
    val descriptor = broker.descriptor
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("${names.account(descriptor.id, account)} · ${names.login(descriptor)} · ${descriptor.environment.label}",
            style = MaterialTheme.typography.titleSmall, color = titleColor)
        Text(listOfNotNull(account.id, detail).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = detailColor)
    }
}

/** What a target of a flatten holds as the dialog shows it; null where its login cannot open the account. */
@Composable
private fun holdings(target: FlattenTarget): AccountSnapshot? {
    val state = remember(target) { runCatching { target.broker.openSession(target.account.id).state }.getOrNull() } ?: return null
    val snapshot by state.collectAsState()
    val connected by target.broker.market.collectAsState()
    return snapshot.takeIf { connected.connected && it.accountId == target.account.id && it.holdingsComplete }
}

@Composable
private fun FlattenAccountRow(target: FlattenTarget, wide: Boolean, snapshot: AccountSnapshot?) {
    val detail = snapshot?.let { "持仓 ${it.positions.size} · 挂单 ${it.orders.size}" } ?: "数据待核对"
    val names = LocalAccountAliases.current
    val descriptor = target.broker.descriptor
    val type = MaterialTheme.typography
    val colors = TradingColors
    if (!wide) {
        ConfirmationAccount(target.broker, target.account, detail)
        return
    }
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            androidx.compose.material3.Text(names.account(descriptor.id, target.account), style = type.titleSmall, color = colors.Ink)
            Text("${target.account.id} · ${names.login(descriptor)} · ${descriptor.environment.label}",
                style = type.bodySmall, color = colors.Muted)
        }
        // A missing session is unknown. Never display a fabricated zero balance of positions or orders.
        if (desktopReview && snapshot != null) {
            Text(snapshot.positions.size.toString(), Modifier.width(64.dp), style = type.titleSmall)
            Text(snapshot.orders.size.toString(), Modifier.width(64.dp), style = type.titleSmall)
        } else Text(detail, Modifier.widthIn(max = 206.dp), style = type.bodyMedium, color = colors.Ink)
    }
}

@Composable
internal fun FlattenConfirmation(review: FlattenReview, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val type = MaterialTheme.typography
    val colors = TradingColors
    val fill = actionFill(MaterialTheme.colorScheme.error)
    TabletPanelDialog(onCancel, DialogProperties(usePlatformDefaultWidth = false), width = 624.dp, height = 776.dp) {
        Surface(Modifier.padding(12.dp).widthIn(max = 600.dp).fillMaxWidth().heightIn(max = 752.dp)
            .testTag("flatten-review"), shape = RoundedCornerShape(16.dp), color = colors.Surface,
            border = BorderStroke(1.dp, colors.Border), shadowElevation = 8.dp) {
            BoxWithConstraints {
                val tablet = LocalTabletWorkspace.current
                val wide = maxWidth >= 460.dp && (!tablet || maxWidth >= 500.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale)
                val inset = if (wide) 18.dp else 14.dp
                Column(Modifier.padding(horizontal = inset)) {
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Icon(AppIcons.ErrorOutline, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.error)
                        Text(if (review.all) "平仓全部子账户？" else "平仓此子账户？", Modifier.weight(1f).semantics { heading() },
                            style = type.titleMedium, color = colors.Ink)
                    }
                    // Only the review scrolls. The action always retains its explicit scope and requires a user tap.
                    Column(Modifier.weight(1f, fill = false).testTag("flatten-review-list").verticalScroll(rememberScrollState())) {
                        Text(if (review.all) "范围包括所有已接入券商中列出的可交易子账户" else "仅处理下列子账户的全部持仓和挂单",
                            style = type.bodyMedium, color = colors.Muted)
                        val snapshots = review.targets.map { target -> key(target) { holdings(target) } }
                        if (snapshots.isNotEmpty()) {
                            val complete = snapshots.all { it != null }
                            Surface(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("flatten-summary"),
                                color = colors.Raised, shape = RoundedCornerShape(10.dp)) {
                                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    @Composable fun RowScope.metric(title: String, value: Int?) {
                                        Column(Modifier.weight(1f)) {
                                            Text(title, style = type.labelMedium, color = colors.Muted)
                                            Text(value?.toString() ?: "—", style = type.titleLarge, color = colors.Ink)
                                        }
                                    }
                                    metric("子账户", snapshots.size)
                                    metric("持仓", if (complete) snapshots.sumOf { it!!.positions.size } else null)
                                    metric("挂单", if (complete) snapshots.sumOf { it!!.orders.size } else null)
                                }
                            }
                        }
                        @Composable fun protectionNotice() {
                            Text("先撤会开仓、加仓或反手的挂单；止损、止盈等减仓单由应用保留到平仓确认后再撤。" +
                                "Tradovate 的平仓请求本身也会撤掉该合约的挂单，平仓失败后请到券商核对止损。",
                                Modifier.padding(top = 7.dp, bottom = 12.dp), style = if (tablet) type.bodyMedium else type.bodySmall, color = colors.Muted)
                        }
                        // For many accounts the end of the list can be several screens away.
                        // Show the execution warning before the first account on tablet.
                        val showFirst = tablet && review.all && review.targets.isNotEmpty()
                        if (showFirst) {
                            Text(reviewText(
                                "将处理下列 ${review.targets.size} 个子账户的全部持仓和未成交挂单，包括确认后、执行前新增的订单。",
                                "All positions and working orders for the ${review.targets.size} accounts below are included, even orders received before execution."
                            ), Modifier.testTag("tablet-flatten-scope"), style = type.bodyMedium, color = colors.Loss)
                            protectionNotice()
                            DividerLine()
                        }
                        if (wide && desktopReview && snapshots.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(reviewText("子账户 / 环境", "Account / Environment"), Modifier.weight(1f), color = colors.Muted)
                                Text("持仓", Modifier.width(64.dp), color = colors.Muted)
                                Text("挂单", Modifier.width(64.dp), color = colors.Muted)
                            }
                        }
                        review.targets.forEachIndexed { index, target ->
                            if (index > 0) HorizontalDivider(color = colors.Border.copy(alpha = .55f))
                            Box(Modifier.padding(vertical = 10.dp)) { FlattenAccountRow(target, wide, snapshots[index]) }
                        }
                        if (review.targets.isEmpty()) Text("没有可以处理的子账户。", Modifier.padding(vertical = 12.dp),
                            style = type.bodyMedium, color = colors.Muted)
                        else if (!showFirst) {
                            if (desktopReview) ReviewNote(reviewText(
                                "范围为以上 ${review.targets.size} 个账户，包含确认后、执行前新增的订单。",
                                "Includes orders received before execution across ${review.targets.size} listed accounts."), colors.Loss)
                            else Text("将处理以上 ${review.targets.size} 个子账户的全部持仓和未成交挂单，包括确认后在执行前进入券商快照的订单。",
                                Modifier.padding(top = 12.dp), style = type.bodyMedium, color = colors.Ink)
                            protectionNotice()
                        }
                        if (review.skipped.isNotEmpty()) {
                            DividerLine()
                            Text("以下 ${review.skipped.size} 个子账户不处理：", Modifier.padding(top = 12.dp), style = type.titleSmall, color = colors.Ink)
                            review.skipped.forEach { (target, reason) ->
                                Box(Modifier.padding(vertical = 8.dp)) {
                                    ConfirmationAccount(target.broker, target.account,
                                        if (reason == FlattenSkip.READ_ONLY) "只读，跳过" else "未连接，跳过", muted = true)
                                }
                            }
                        }
                    }
                    DividerLine()
                    FlowRow(Modifier.fillMaxWidth().padding(vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(if (tablet) 6.dp else 0.dp)) {
                        OutlinedButton(onCancel, Modifier.testTag("cancel-bulk-flatten").reviewConfirmation(false), shape = RoundedCornerShape(8.dp)) {
                            Text("取消", color = colors.Ink)
                        }
                        Button(onConfirm, Modifier.testTag("confirm-bulk-flatten").reviewConfirmation(), enabled = review.targets.isNotEmpty(),
                            shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = fill, contentColor = contentOn(fill))) {
                            Text(if ((desktopReview || tablet) && review.all) reviewText("确认平仓全部 ${review.targets.size} 个子账户", "Flatten all ${review.targets.size} subaccounts")
                                else if (review.all) "确认平仓全部子账户" else "确认平仓此子账户")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlattenResults(outcomes: List<FlattenOutcome>, skipped: List<Pair<FlattenTarget, FlattenSkip>> = emptyList(),
    onClose: () -> Unit) {
    val count = outcomes.count { it.confirmed }
    ActionDialog("平仓结果", if (count == outcomes.size) AppIcons.CheckCircle else AppIcons.ErrorOutline,
        "关闭", onClose, onClose, cancel = null, width = 520.dp,
        modifier = if (LocalTabletWorkspace.current) Modifier.testTag("tablet-flatten-results") else Modifier) {
        if (outcomes.any { it.checkProtection })
            Text(PROTECTION_WARNING, Modifier.testTag("flatten-protection-warning"),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        Text("已确认空仓且无挂单 $count / ${outcomes.size} 个子账户", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
        Text("子账户总数 ${outcomes.size + skipped.size} · 未确认或失败 ${outcomes.size - count} · 跳过 ${skipped.size}",
            Modifier.testTag("flatten-result-counts"), style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ReviewLabel(reviewText("待核对 ${outcomes.size-count}", "Check ${outcomes.size-count}"), TradingColors.Caution)
            ReviewLabel(reviewText("已确认 $count", "Confirmed $count"), TradingColors.Profit)
            ReviewLabel(reviewText("跳过 ${skipped.size}", "Skipped ${skipped.size}"), TradingColors.Muted)
        }
        val ordered = outcomes.sortedBy { it.confirmed }
        ordered.forEach { result ->
            val (broker, child) = result.target
            val message = listOfNotNull(result.note ?: (if (result.confirmed) FlattenStatus.FLAT else FlattenStatus.FAILED).text(),
                result.cancellation, if (!result.confirmed) "请立即核对" else null).joinToString(" · ")
            val error = MaterialTheme.colorScheme.error
            if (result.confirmed) ConfirmationAccount(broker, child, message)
            else ConfirmationAccount(broker, child, message, detailColor = error, titleColor = error)
        }
        skipped.forEach { (target, why) ->
            ConfirmationAccount(target.broker, target.account, if (why == FlattenSkip.READ_ONLY) "只读，跳过" else "未连接，跳过", muted = true)
        }
    }
}

@Composable
internal fun ResetLayoutConfirmation(onCancel: () -> Unit, onConfirm: () -> Unit) {
    ActionDialog("重置布局？", AppIcons.ViewQuilt, "确定重置", onCancel, onConfirm,
        danger = true, tag = "confirm-reset-desktop-layout", cancelTag = "cancel-reset-desktop-layout", width = 440.dp) {
        ReviewSummary("面板位置和尺寸将恢复默认。", "图表内容、指标和绘图会保留。")
    }
}
