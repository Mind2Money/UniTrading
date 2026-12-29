package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.broker.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun AccountRiskSettings(
    controller: AccountRiskController, plugin: BrokerPlugin, account: AccountInfo, busy: Boolean,
    navigation: SettingsNavigation = remember(plugin, account.id) { SettingsNavigation() },
) {
    if (!plugin.capabilities.allowLocalPnlRules) {
        if (navigation.detail == SettingsDetail.RISK) LaunchedEffect(navigation) { navigation.finish() }
        return
    }
    val rules by controller.rules.collectAsState()
    val unreadable by controller.storageUnreadable.collectAsState()
    val rule = rules[plugin.descriptor.id]?.get(account.id) ?: AccountRiskRule()
    val supported = plugin.capabilities.tradingDayPnl
    // A freeze ends with a broker trading day, which arrives with the account's P&L snapshots and not with a rule change.
    val frozen by produceState(controller.frozen(plugin, account.id), controller, plugin, account.id, rule.frozenUntil) {
        while (true) {
            value = controller.frozen(plugin, account.id)
            delay(1_000)
        }
    }
    val open = navigation.detail == SettingsDetail.RISK
    val detail = when {
        unreadable -> "本机风控记录无法读取"
        !supported -> PNL_LOCK_UNSUPPORTED + if (rule.limits != null) "；已保存的规则不生效，可在此停用" else ""
        frozen -> "规则已冻结，券商交易日 ${rule.frozenUntil} 起可修改"
        rule.limits != null -> listOfNotNull(
            rule.limits.loss?.let { "亏损上限 ${money(it)} ${account.currency}" },
            rule.limits.profit?.let { "盈利目标 ${money(it)} ${account.currency}" },
        ).joinToString(" · ")
        else -> "未启用"
    }
    // Without the broker's day P&L and trading day there is nothing to set up; a rule left by an older file can still be cleared.
    if (!open) RiskSettingRow("交易锁定", detail, AppIcons.Key, "edit-account-risk", { navigation.detail = SettingsDetail.RISK },
        enabled = !busy && !unreadable && (supported || rule.limits != null),
        summary = "设置当日亏损上限、盈利目标和触发操作", active = rule.limits != null, unavailable = unreadable || !supported, frozen = frozen)
    if (open) AccountRiskDialog(plugin, account, rule, frozen, supported, navigation, navigation::finish) { limits, freeze ->
        controller.configure(plugin, account.id, limits, freeze)
    }
}

@Composable
private fun AccountRiskDialog(
    plugin: BrokerPlugin, account: AccountInfo, rule: AccountRiskRule, frozen: Boolean, supported: Boolean,
    navigation: SettingsNavigation, onDismiss: () -> Unit, onSave: suspend (RiskLimits?, RiskFreeze?) -> String?,
) {
    val scope = rememberCoroutineScope()
    val type = MaterialTheme.typography
    val scheme = MaterialTheme.colorScheme
    val muted = TradingColors.Muted
    val accountName = LocalAccountAliases.current.account(plugin.descriptor.id, account)
    var loss by remember { mutableStateOf(rule.limits?.loss?.let { money(it) }.orEmpty()) }
    var profit by remember { mutableStateOf(rule.limits?.profit?.let { money(it) }.orEmpty()) }
    var action by remember { mutableStateOf(rule.limits?.action ?: RiskAction.LOCK) }
    var freeze by remember { mutableStateOf(RiskFreeze.DAY) }
    var confirm by remember { mutableStateOf(false) }
    var freezeOnSave by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // A freeze may first wait up to 12 s for the broker's trading day. The form says so until the save ends and can still be
    // closed: the save goes with the form, so closing while the broker is asked gives up the wait and writes nothing; once
    // the answer is in, the write is not interrupted and the freeze is saved all the same.
    var fetchingDay by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val parsedLoss = riskAmount(loss)
    val parsedProfit = riskAmount(profit)
    val limits = RiskLimits(parsedLoss, parsedProfit, action).takeIf {
        it.valid() && (loss.isBlank() || parsedLoss != null) && (profit.isBlank() || parsedProfit != null)
    }
    val editable = supported && !frozen && !saving
    fun save(value: RiskLimits?, period: RiskFreeze?) {
        saving = true
        fetchingDay = period != null
        error = null
        scope.launch {
            val message = onSave(value, period)
            saving = false
            fetchingDay = false
            if (message == null) onDismiss() else error = message
        }
    }
    fun requestSave(freezeSettings: Boolean) {
        val value = limits ?: return
        if (freezeSettings || value.action == RiskAction.FLATTEN) {
            freezeOnSave = freezeSettings
            confirm = true
        } else save(value, null)
    }
    SettingsForm(navigation, "交易锁定", editable && limits != null, { requestSave(false) },
        "risk-editor", "cancel-risk-settings", "save-risk-settings", dismissEnabled = !saving || fetchingDay) {
        if (desktopReview) ReviewNote("$accountName  ·  ${account.id}  /  ${plugin.descriptor.environment.label}", TradingColors.Accent)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RiskIntro(accountName, account, LocalAccountAliases.current.login(plugin.descriptor),
                "使用券商当日总盈亏。触发后本应用暂停开仓、加仓和放宽止损；仍可平仓、撤单、收紧止损或挂减仓单。")
            if (!supported) Text("$PNL_LOCK_UNSUPPORTED。已保存的规则不生效，可以停用。", style = type.bodySmall, color = scheme.error)
            RiskGroup("当日盈亏阈值", AppIcons.TrendingUp) {
                RiskPair({
                    RiskField(loss, { loss = it }, "risk-loss", "亏损上限", account.currency, editable,
                        loss.isNotBlank() && parsedLoss == null, accent = TradingColors.Loss)
                }, {
                    RiskField(profit, { profit = it }, "risk-profit", "盈利目标", account.currency, editable,
                        profit.isNotBlank() && parsedProfit == null, accent = TradingColors.Profit)
                })
            }
            RiskGroup("触发后", AppIcons.Bolt, phoneTitle = true) {
                SegmentedChoice(listOf(RiskAction.LOCK, RiskAction.FLATTEN), action, { if (it == RiskAction.LOCK) "只锁定" else "平仓并锁定" },
                    { if (it == RiskAction.LOCK) "risk-action-lock" else "risk-action-flatten" }, { action = it }, Modifier.fillMaxWidth(), enabled = editable)
                Text(if (action == RiskAction.LOCK) "保留券商已有挂单和持仓。"
                    else "先撤会开仓、加仓或反手的挂单，再请求平仓并核对结果；止损等减仓单由应用保留到平仓确认后再撤。" +
                        "Tradovate 的平仓请求本身也会撤掉该合约的挂单，平仓失败后请到券商核对止损。",
                    style = type.bodySmall, color = muted)
            }
            RiskGroup("冻结", AppIcons.Lock, phoneTitle = true) {
                SegmentedChoice(listOf(RiskFreeze.DAY, RiskFreeze.WEEK), freeze, { if (it == RiskFreeze.DAY) "当日" else "当周" },
                    { if (it == RiskFreeze.DAY) "risk-freeze-day" else "risk-freeze-week" }, { freeze = it }, Modifier.fillMaxWidth(), enabled = editable)
                if (frozen) Text("已冻结：券商交易日到 ${rule.frozenUntil} 之前无法修改或停用。", style = type.bodySmall, color = muted)
                else OutlinedButton({ requestSave(true) }, Modifier.fillMaxWidth().testTag("freeze-risk-settings"), enabled = editable && limits?.loss != null) {
                    Text(if (freeze == RiskFreeze.DAY) "冻结到下一交易日" else "冻结到下周一")
                }
                if (fetchingDay) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在向券商获取交易日…", Modifier.testTag("risk-fetching-day"), style = type.bodySmall)
                }
                Text("按券商交易日计算。冻结前必须设置亏损上限，并且已收到券商的交易日数据。", style = type.bodySmall, color = muted)
            }
            Text("仅在应用运行且连接有效时监控。其他客户端仍可下单。", style = type.bodySmall, color = muted)
            if (rule.limits != null && !frozen && !saving) TextButton({ save(null, null) }, Modifier.testTag("disable-risk-settings"),
                colors = ButtonDefaults.textButtonColors(contentColor = scheme.error)) { Text("停用规则") }
            error?.let { Text(it, color = scheme.error, style = type.bodySmall) }
        }
    }
    // Over the form, which it goes back to; with "平仓并锁定" chosen a freeze also switches on the automatic flatten.
    if (confirm) ActionDialog(
        if (freezeOnSave) "冻结交易锁定规则？" else "启用自动平仓？", AppIcons.Lock,
        if (freezeOnSave) "冻结" else "启用自动平仓",
        onDismiss = { confirm = false }, onAction = {
            confirm = false
            save(limits, freeze.takeIf { freezeOnSave })
        }, tag = if (freezeOnSave) "confirm-risk-freeze" else "confirm-risk-flatten",
        danger = true, busy = saving, enabled = limits != null, cancel = "返回", width = 460.dp) {
        ConfirmationAccount(plugin, account, null)
        limits?.let { value ->
            value.loss?.let { EstimateRow("亏损上限", "${money(it)} ${account.currency}") }
            value.profit?.let { EstimateRow("盈利目标", "${money(it)} ${account.currency}") }
            EstimateRow(reviewText("触发动作", "On trigger"), if (value.action == RiskAction.FLATTEN) "平仓并锁定" else "只锁定")
        }
        if (freezeOnSave) ReviewSummary(if (freeze == RiskFreeze.DAY) "冻结到下一交易日" else "冻结到下周一",
            "规则在券商进入${if (freeze == RiskFreeze.DAY) "下一个交易日" else "下周一的交易日"}之前无法修改或关闭，调整本机时间不会提前解除。")
        if (action == RiskAction.FLATTEN) Text("一旦券商当日总盈亏达到任一额度，应用会锁定开仓、撤销挂单并提交平仓，可能立即触发。",
            style = type.bodySmall, color = TradingColors.Loss)
    }
}

@Composable
private fun cooldownCountdown(
    controller: AccountRiskController, plugin: BrokerPlugin, id: String, saved: LossCooldown?,
): State<Long> {
    if (saved?.lossAtMs == null) return remember { mutableStateOf(0L) }
    // Only tick while a cooldown is active. The controller publishes new triggers through rules.
    return key(controller, plugin, id, saved) {
        produceState(remember { controller.savedRemainingMs(saved) }) {
            while (value > 0) {
                delay(minOf(1_000L, value))
                value = controller.savedRemainingMs(saved)
            }
        }
    }
}

/** Only start and expiry invalidate the main ticket's preview, never the intermediate seconds. */
@Composable
internal fun ticketCooling(
    controller: AccountRiskController, plugin: BrokerPlugin, id: String, saved: LossCooldown?,
): Boolean {
    val remaining = cooldownCountdown(controller, plugin, id, saved)
    return remember(remaining) { derivedStateOf { remaining.value > 0L } }.value
}

@Composable
internal fun LossCooldownSettings(
    controller: AccountRiskController, plugin: BrokerPlugin, account: AccountInfo, busy: Boolean,
    navigation: SettingsNavigation,
) {
    val rules by controller.rules.collectAsState()
    val unreadable by controller.storageUnreadable.collectAsState()
    val saved = rules[plugin.descriptor.id]?.get(account.id)?.cooldown
    val remaining by cooldownCountdown(controller, plugin, account.id, saved)
    val title = reviewText("亏损后冷静期", "Post-loss cooldown")
    val softLabel = reviewText("软冻结", "Soft freeze")
    val hardLabel = reviewText("硬冻结", "Hard freeze")
    val unit = reviewText("分钟", "min")
    val thresholdTitle = reviewText("平仓后余额降幅", "Balance drop after close")
    val anyDrop = reviewText("任意余额下降", "Any balance drop")
    fun thresholdLabel(amount: Long) = if (amount == 0L) anyDrop else "≥ ${money(amount)} ${account.currency}"
    val countdown = reviewText("冷静期剩余", "Time left") + " " + cooldownClock(remaining)
    if (navigation.detail != SettingsDetail.COOLDOWN) {
        val detail = when {
            unreadable -> "本机风控记录无法读取"
            saved == null -> "未启用"
            else -> thresholdLabel(saved.minLossMicros) + " · " + (if (saved.hard) hardLabel else softLabel) + " · " +
                (if (remaining > 0) countdown else "${saved.minutes} $unit")
        }
        RiskSettingRow(title, detail, AppIcons.LossCooldown, "edit-loss-cooldown", { navigation.detail = SettingsDetail.COOLDOWN },
            enabled = !busy && !unreadable, active = saved != null, unavailable = unreadable, frozen = remaining > 0,
            summary = reviewText("平仓或减仓后余额降幅达到设定金额，暂停开仓和加仓", "Pause new entries and additions when the balance drops by the set amount after a full or partial close"))
        return
    }

    val locked = saved?.hard == true && remaining > 0
    val scope = rememberCoroutineScope()
    val accountName = LocalAccountAliases.current.account(plugin.descriptor.id, account)
    var thresholdInput by remember(locked) { mutableStateOf(saved?.let { money(it.minLossMicros) } ?: "100") }
    val threshold = cooldownAmount(thresholdInput)
    var input by remember(locked) { mutableStateOf((saved?.minutes ?: 10).toString()) }
    var hard by remember(locked) { mutableStateOf(saved?.hard == true) }
    var confirm by remember(locked) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val minutes = input.toIntOrNull()?.takeIf { it in 1..10_080 && input.all(Char::isDigit) }
    val editable = !locked && !saving && !busy && !unreadable
    fun save(duration: Int?) {
        if (!editable || (duration != null && threshold == null)) return
        saving = true
        error = null
        scope.launch {
            error = controller.configureCooldown(plugin, account.id, duration, hard, threshold ?: 0L)
            saving = false
            if (error == null) navigation.finish()
        }
    }
    val hardNote = reviewText("硬冻结一旦触发，到期前无法修改或停用。", "Once triggered, a hard freeze cannot be changed or disabled until it expires.")
    val durationTitle = reviewText("冷静时长", "Duration")
    SettingsForm(navigation, title, editable && minutes != null && threshold != null, {
        if (hard) confirm = true else minutes?.let { save(it) }
    }, "cooldown-editor", "cancel-cooldown-settings", "save-cooldown-settings", dismissEnabled = !saving) {
        if (desktopReview) ReviewNote("$accountName  ·  ${account.id}  /  ${plugin.descriptor.environment.label}", TradingColors.Accent)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RiskIntro(accountName, account, LocalAccountAliases.current.login(plugin.descriptor),
                reviewText("仅比较该子账户平仓或减仓前后的余额。余额减少达到设定金额时开始冷静，再次达到时重新计时。",
                    "Only this subaccount’s balance before and after a full or partial close is compared. Each drop at or above the threshold starts or restarts the timer."))
            RiskGroup(reviewText("触发条件与时长", "Trigger and duration"), AppIcons.LossCooldown) {
                if (remaining > 0) Text(countdown, Modifier.testTag("cooldown-remaining"), color = TradingColors.Accent,
                    style = MaterialTheme.typography.titleMedium)
                RiskPair({
                    RiskField(thresholdInput, { thresholdInput = it }, "cooldown-loss", thresholdTitle, account.currency,
                        editable, threshold == null, hint = if (threshold == null)
                            reviewText("请输入非负金额，最多两位小数", "Enter a non-negative amount with up to two decimals")
                        else reviewText("填 0 表示余额只要下降就触发", "Enter 0 for any balance drop"))
                }, {
                    RiskField(input, { input = it }, "cooldown-minutes", durationTitle, unit, editable,
                        minutes == null, keyboard = KeyboardType.Number, hint = reviewText("请输入 1 至 10080 的整数", "Enter 1 to 10,080 whole minutes"))
                })
                Text(reviewText("不看浮亏、订单盈亏或当日累计盈亏。券商合并回报多笔平仓时，按一次余额变化判断。",
                    "Unrealized losses, order P&L and daily P&L are excluded. If the broker reports several closes together, they count as one balance change."),
                    style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            }
            RiskGroup(reviewText("冻结模式", "Freeze mode"), AppIcons.Lock, phoneTitle = true) {
                SegmentedChoice(listOf(false, true), hard, { if (it) hardLabel else softLabel },
                    { if (it) "cooldown-hard" else "cooldown-soft" }, { hard = it }, Modifier.fillMaxWidth(), enabled = editable)
                Text(if (hard) hardNote else reviewText("软冻结可随时停用或调整时长，调整后从原触发时刻重新计算。",
                    "Change or disable a soft freeze at any time. The new duration runs from the original trigger."),
                    style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            }
            Text(reviewText("冷静期间，本应用暂停开仓、加仓、反手和放宽止损。仍可平仓、撤单和收紧止损。已有挂单不会自动撤销。",
                "This app blocks new entries, additions, reversals and looser stops. You can close positions, cancel orders and tighten stops. Working orders remain in place."),
                style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            if (saved != null && !locked) TextButton({ save(null) }, Modifier.testTag("disable-cooldown-settings"),
                enabled = editable, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                Text("停用规则")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
    if (confirm && minutes != null && threshold != null) ActionDialog(
        reviewText("启用硬冻结？", "Enable hard freeze?"), AppIcons.LossCooldown, reviewText("启用硬冻结", "Enable hard freeze"),
        onDismiss = { confirm = false }, onAction = { confirm = false; save(minutes) },
        tag = "confirm-hard-cooldown", danger = true, busy = saving, enabled = editable, cancel = "返回", width = 460.dp) {
        ConfirmationAccount(plugin, account, null)
        EstimateRow(thresholdTitle, thresholdLabel(threshold))
        EstimateRow(durationTitle, "$minutes $unit")
        Text(hardNote, style = MaterialTheme.typography.bodySmall, color = TradingColors.Loss)
    }
}

/** Shown while the saved risk rules cannot be read: the way on is to start over with none, which the user has to confirm. */
@Composable
internal fun AccountRiskRecovery(controller: AccountRiskController, busy: Boolean,
) {
    val unreadable by controller.storageUnreadable.collectAsState()
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    if (!unreadable) return
    SettingsRow("重置风控设置", if (failed) "重置失败，请检查本机存储后重试" else "本机风控记录无法读取，已暂停开仓和改单",
        AppIcons.RestartAlt, "reset-account-risk", { confirm = true }, enabled = !busy && !resetting, destructive = true)
    if (confirm) ActionDialog("重置风控设置？", AppIcons.RestartAlt, "清除并重置",
        onDismiss = { confirm = false }, onAction = {
            confirm = false
            resetting = true
            scope.launch {
                failed = !controller.resetUnreadable()
                resetting = false
            }
        }, danger = true, tag = "confirm-reset-account-risk", width = 460.dp) {
        ReviewSummary(reviewText("本机所有子账户", "All subaccounts on this device"),
            reviewText("交易锁定  ·  亏损后冷静期  ·  手数与品种限制  ·  金额止损止盈",
                "Trading locks, loss cooldowns, size and symbol limits, and cash-based protection"))
        Text(reviewText("重置将清除以上规则，之后需要重新设置。", "All listed rules will be cleared and must be configured again."),
            color = TradingColors.Loss)
        Text(reviewText("本机风控记录无法读取。应用会尝试另存一份原记录备查。",
            "The risk file is unreadable. The app will try to back it up before resetting."), color = TradingColors.Muted)
    }
}

internal fun FlattenStatus.text() = when (this) {
    FlattenStatus.WAITING -> "等待执行撤单和平仓"
    FlattenStatus.IN_PROGRESS -> "平仓结果待核对，请检查券商持仓和挂单"
    FlattenStatus.FAILED -> "未确认全部撤单和平仓，请检查券商持仓和挂单"
    FlattenStatus.FLAT -> "券商已确认无持仓、无挂单"
    FlattenStatus.UNSAVED -> "锁定未能保存，请检查存储并手动核对持仓"
}

/** Isolate timer invalidations here so the whole chart need not recompose every second. */
@Composable
internal fun LiveAccountRiskNotice(
    controller: AccountRiskController, plugin: BrokerPlugin, session: AccountSession, modifier: Modifier = Modifier,
) {
    val rules by controller.rules.collectAsState()
    val unreadable by controller.storageUnreadable.collectAsState()
    val id = session.account.id
    val rule = rules[plugin.descriptor.id]?.get(id)
    if (!unreadable && rule == null) return
    val snapshot by session.state.collectAsState()
    val remaining by cooldownCountdown(controller, plugin, id, rule?.cooldown)
    val message = key(unreadable, remaining, snapshot.dailyPnl) {
        controller.displayRestriction(plugin, session, remaining)
    }
    AccountRiskNotice(message, controller.lockingTrigger(plugin, session), session.account.currency, modifier)
}

@Composable
internal fun AccountRiskNotice(message: String?, trigger: RiskTrigger?, currency: String, modifier: Modifier = Modifier) {
    if (message == null) return
    Surface(modifier.fillMaxWidth().testTag("account-risk-notice"), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(message, style = MaterialTheme.typography.titleSmall)
            if (trigger != null) Text("触发盈亏 ${money(trigger.pnl, true)} $currency", style = MaterialTheme.typography.bodySmall)
            trigger?.flattenStatus?.let { Text(it.text(), style = MaterialTheme.typography.bodySmall) }
        }
    }
}
