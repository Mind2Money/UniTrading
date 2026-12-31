package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal class CopyCapacityActions(
    val recheck: (CopyAccount, String) -> Unit,
    val confirm: (CopyAccount, Int, String) -> Unit,
    val clear: ((CopyAccount, String) -> Unit)? = null,
)

internal data class DisplayLimits(val limit: CopyLimit?, val blocked: Set<String>, val changed: Boolean)

// Keep the headline and details on identical, read-only capacity and delivery checks.
internal fun CopyView.displayLimits(group: CopyGroup): DisplayLimits {
    val view = this
    val setup = trialSetups[group.id]
    val blocked = view.routes.filter { (key, route) ->
        key.account in view.runningFollowers[group.id].orEmpty() && route.mode != CopyRouteMode.READY
    }.keys.mapNotNull { copyDelivery(it.symbol) }.toSet()
    val catalog = view.trialContracts[group.master.broker].orEmpty()
    val changed = setup != null && group.id in view.active && !setup.bindingCurrent(catalog)
    val limit = view.limits[group.id]?.let { cap ->
        if (setup == null || blocked.isEmpty() && !changed) cap else {
            val open = setup.scope.filter { copyDelivery(it) !in blocked && (!changed || setup.bindingCurrent(catalog, it)) }
            val mini = if (open.any { !isCopyMicro(it) }) cap.miniRemaining else 0
            val micro = if (open.any { isCopyMicro(it) }) cap.microRemaining else 0
            cap.copy(remaining = if (isCopyMicro(setup.symbol)) micro else mini,
                miniRemaining = mini, microRemaining = micro,
                miniRoom = if (mini > 0) cap.miniRoom else 0, microRoom = if (micro > 0) cap.microRoom else 0)
        }
    }
    return DisplayLimits(limit, blocked, changed)
}

/** Only render snapshots here. Opening the panel and looking up details cannot start a trial. */
@Composable
internal fun CopyLimitSummary(group: CopyGroup, view: CopyView, showSelection: Boolean = true) {
    val t = copyWords()
    val c = TradingColors
    val setup = view.trialSetups[group.id]
    val multiple = setup != null && setup.additional.isNotEmpty()
    val (limit, blocked, changed) = view.displayLimits(group)
    Column(Modifier.fillMaxWidth().testTag("copy-limits-${group.id}").padding(12.dp, 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (setup != null) {
            if (showSelection) {
                val explicit = setup.selections.map { it.contract }.toSet()
                val peers = setup.scope.filterNot { copyDelivery(it) in explicit }
                Text(t("复制及试算 · ", "Copy & trial · ") + setup.displaySymbol,
                    color = c.Ink, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                if (peers.isNotEmpty()) Text(t("同月配对 · ", "Same-month pairs · ") + peers.joinToString("、"),
                    color = c.Muted, style = MaterialTheme.typography.bodySmall)
                if (multiple) Text(t("多合约共用额度，按折算后的最小上限计算。", "Contracts share the lowest converted limit."),
                    color = c.Muted, style = MaterialTheme.typography.bodySmall)
            }
            if (multiple && blocked.isNotEmpty()) Text(t("部分合约已限制开仓，剩余额度仅供可交易合约使用。",
                "Remaining capacity applies only to available contracts."), color = c.Caution, style = MaterialTheme.typography.bodySmall)
            if (changed)
                Text(t("绑定已变化或待确认，相关合约已限制开仓和加仓。请核对持仓，空仓后暂停并重新选约。",
                    "The binding changed or is unavailable. Affected entries and increases are blocked. Pause and reselect when flat."),
                    color = c.Caution, style = MaterialTheme.typography.bodySmall)
            val cached = group.members().mapNotNull { key -> view.capacities[key]?.let { key to it } }
            val stale = cached.count { (_, cap) -> cap.valid && if (!multiple) cap.crossedTradingDay(setup.symbol)
                else setup.selections.any { cap.byContract[it.contract]?.crossedTradingDay(it.symbol) == true } }
            if (stale > 0) Text(t("$stale 个账户的额度已跨交易日，建议核对。", "$stale saved limits are from an earlier session. Review recommended."),
                style = MaterialTheme.typography.bodySmall, color = c.Caution)
            val tighter = cached.count { (key, cap) -> (cap.rms?.ratio ?: 101) < (setup.ratios[key] ?: 1) }
            if (tighter > 0) Text(t("$tighter 个账户的通道比例更严，已按较低额度限制。", "$tighter broker ratios are stricter. Lower limits apply."),
                style = MaterialTheme.typography.bodySmall, color = c.Caution)
        }
        if (setup == null && limit == null) {
            AlertNote(t("启动时请选择试算合约，并填写各账户的 Mini / Micro 换算比例。",
                "Select a trial contract and enter each account’s Mini / Micro ratio at start."))
        } else if (limit == null) {
            val invalid = (group.followers.map { it.account } + group.master).any { view.capacities[it]?.valid == false }
            if (invalid) AlertNote(t("账户额度待核对，请点按账户上限重新试算或确认。",
                "Check the account limits below. Recheck or confirm each flagged limit."), error = true)
            else AlertNote(t("启动时只试算缺少额度的账户。也可点按账户上限，手动确认额度。",
                "Starting only checks accounts without a cached limit. Select a limit to confirm it manually."))
        } else {
            val names = limit.limiting.map { key ->
                view.accounts.find { it.account == key }?.alias?.takeIf { it.isNotBlank() } ?: key.account
            }
            if (setup != null) {
                if (setup.scope.size == 1 || setup.scope.none { isCopyMicro(it) }) {
                    Row(Modifier.fillMaxWidth()) {
                        LimitMetric("max", t("组上限（张）", "Limit (contracts)"), limit.max, true)
                        LimitMetric("room", t("剩余额度", "Room"), if (isCopyMicro(setup.symbol)) limit.microRoom else limit.miniRoom)
                        LimitMetric("remaining", t("单次可开（张）", "Per order"), limit.remaining, true)
                    }
                } else {
                    // Exposure is already weighted by the limiting member's ratio. The two
                    // independently clamped product maxima must never be added together.
                    val ratio = limit.limiting.firstOrNull()?.let { setup.ratios[it] }
                    if (ratio != null && ratio > 0) {
                        val used = limit.held.toLong() + limit.working + limit.pending
                        val pool = limit.usageDetail?.pool ?: limit.microMax * 100L
                        val total = java.math.BigDecimal.valueOf(pool, 2).stripTrailingZeros().toPlainString()
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(t("共享额度 · 折合 Micro", "Shared · Micro equivalent"), Modifier.weight(1f),
                                color = c.Muted, style = MaterialTheme.typography.labelMedium)
                            Text("$used / $total", Modifier.testTag("copy-shared-${group.id}"),
                                fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                        }
                        if (pool > 0) LinearProgressIndicator(
                            progress = { (used * 100f / pool).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(4.dp), color = if (used * 100L >= pool) c.Caution else c.Accent,
                            trackColor = c.Selection)
                    }
                    LimitUnits("max", t("组上限", "Limit"), limit.miniMax, limit.microMax)
                    LimitUnits("room", t("剩余额度", "Room"), limit.miniRoom, limit.microRoom)
                    LimitUnits("remaining", t("单次可开", "Per order"), limit.miniRemaining, limit.microRemaining)
                    limit.usageDetail?.let { detail ->
                        if (limit.miniRemaining == detail.mini.contracts)
                            ConstraintRow("Mini", detail.mini, view)
                        if (limit.microRemaining == detail.micro.contracts)
                            ConstraintRow("Micro", detail.micro, view)
                    }
                    Text(t("两种规格共用额度，可开数量不能相加。", "Mini and Micro share a limit. Do not add the two amounts."),
                        style = MaterialTheme.typography.bodySmall, color = c.Muted)
                }
                val basis = names.firstOrNull() ?: t("限制账户", "limiting account")
                val ratio = limit.limiting.firstOrNull()?.let { setup.ratios[it] }
                Text(t("用量按 $basis 折算为 Micro", "Usage in Micro equivalents for $basis") +
                    (ratio?.let { " · 1 Mini = $it Micro" } ?: ""),
                    color = c.Muted, style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (setup == null) LimitMetric("max", t("组上限", "Limit"), limit.max, true)
                LimitMetric("held", t("持仓", "Held"), limit.held)
                LimitMetric("working", t("挂单", "Orders"), limit.working)
                LimitMetric("pending", t("在途", "Sent"), limit.pending)
                if (setup == null) LimitMetric("remaining", t("单次可开", "Per order"), limit.remaining, true)
            }
            if (names.isNotEmpty()) {
                Text(t("试算合约限制账户 · ", "Trial contract limited by · ") + names.joinToString(" / "),
                    Modifier.testTag("copy-limiting-${group.id}"), color = c.Accent,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    DividerLine(Modifier.padding(horizontal = 12.dp))
}

@Composable
private fun ConstraintRow(unit: String, binding: CopyBinding, view: CopyView) {
    val t = copyWords()
    if (binding.causes.isEmpty()) return
    val reasons = binding.causes.entries.joinToString(" / ", limit = 3) { (key, cause) ->
        val name = view.accounts.find { it.account == key }?.alias?.takeIf { it.isNotBlank() } ?: key.account
        val description = when (cause) {
            CopyConstraint.TICKET -> t("单笔", "Order")
            CopyConstraint.PRODUCT -> t("品种", "Product")
            CopyConstraint.TOTAL -> t("总张数", "Total")
            CopyConstraint.ACCOUNT -> t("账户", "Account")
            CopyConstraint.SHARED -> t("共享", "Shared")
        }
        "$name · $description"
    }
    Text(t("$unit 限制 · ", "$unit limited by · ") + reasons,
        Modifier.testTag("copy-constraint-$unit"), color = TradingColors.Muted,
        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun LimitUnits(tag: String, label: String, mini: Int, micro: Int) {
    val c = TradingColors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(.8f), color = c.Muted, style = MaterialTheme.typography.labelMedium)
        Text("$mini Mini", Modifier.weight(1f).testTag("copy-limit-$tag-mini"),
            color = c.Accent, style = MaterialTheme.typography.titleSmall)
        Text(copyWords()("或", "or"), Modifier.padding(horizontal = 6.dp),
            color = c.Muted, style = MaterialTheme.typography.labelMedium)
        Text("$micro Micro", Modifier.weight(1.4f).testTag("copy-limit-$tag-micro"),
            color = c.Accent, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
internal fun capacityText(value: CopyCapacity): String {
    val t = copyWords()
    val unit = if (value.unit == "张") t("张", "contracts") else value.unit
    return "${value.max} $unit"
}

@Composable
private fun RowScope.LimitMetric(tag: String, label: String, amount: Int, emphasize: Boolean = false) {
    val c = TradingColors
    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = c.Muted, style = MaterialTheme.typography.labelMedium)
        Text(amount.toString(), Modifier.testTag("copy-limit-$tag"),
            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            color = if (emphasize) c.Accent else c.Ink)
    }
}

@Composable
internal fun CopyCapacityLabel(account: CopyAccount, cached: CopyCapacity?, limiting: Boolean,
                               inspect: ((CopyAccount) -> Unit)?) {
    val t = copyWords()
    val c = TradingColors
    val label = when {
        cached == null -> t("上限待确认", "Set limit")
        !cached.valid -> t("上限待核对", "Check limit")
        else -> t("上限 ", "Limit ") + capacityText(cached)
    }
    val tint = when {
        cached?.valid == false -> c.Loss
        limiting || inspect != null -> c.Accent
        else -> c.Ink
    }
    Row(Modifier.clip(MaterialTheme.shapes.small)
        .then(if (limiting) Modifier.background(c.Selection) else Modifier)
        .then(if (inspect == null) Modifier else Modifier.clickable(role = Role.Button) { inspect(account) })
        .testTag("copy-limit-${account.broker}-${account.account}").padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = tint, style = MaterialTheme.typography.labelMedium,
            fontWeight = if (limiting) FontWeight.SemiBold else FontWeight.Normal)
        if (inspect != null) Icon(AppIcons.ChevronRight, null, Modifier.size(15.dp), tint)
    }
}

private val timeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

@Composable
internal fun CopyCapacityDialog(account: CopyAccount, group: CopyGroup, view: CopyView,
                                actions: CopyCapacityActions?, dismiss: () -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val choice = view.accounts.find { it.account == account }
    val combined = view.capacities[account]
    val active = group.id in view.active
    val reviewed = view.trialSetups[group.id]
    val options = remember(reviewed) { reviewed?.trials().orEmpty() }
    var index by remember(reviewed, account) {
        mutableIntStateOf(options.indexOfFirst { combined?.byContract?.get(it.contract)?.valid != true }.coerceAtLeast(0))
    }
    val setup = options.getOrNull(index)
    val cached = if (options.size > 1) setup?.let { combined?.byContract?.get(it.contract) } else combined
    val ratio = setup?.ratios?.get(account)
    val editable = actions != null && !active && choice?.ready == true && !choice.blocked && setup != null && ratio != null
    var value by remember(account, cached, setup, editable) { mutableStateOf("") }
    val quantity = value.toIntOrNull()?.takeIf { it in 1..COPY_QTY_CEILING }
    val manual = cached?.ceilings?.manual
    var removing by remember(account, cached, setup, editable) { mutableStateOf(false) }
    val validChange = if (removing) manual != null && actions?.clear != null else quantity != null
    // Reconfirm every changed value, including edits after switching accounts.
    var confirmed by remember(value, cached, account, setup, editable, removing) { mutableStateOf(false) }
    ActionDialog(t("账户开仓上限", "Account limit"), AppIcons.Rule,
        when {
            !editable -> t("关闭", "Close")
            removing -> t("解除并试算", "Remove & recheck")
            else -> t("确认额度", "Save limit")
        }, dismiss, {
            if (!editable) dismiss() else if (validChange && confirmed) {
                dismiss()
                if (removing) actions.clear?.invoke(account, setup.contract)
                else if (quantity != null) actions.confirm(account, quantity, setup.contract)
            }
        }, tag = "copy-limit-confirm", cancelTag = "copy-limit-cancel", width = 448.dp,
        cancel = if (editable) t("取消", "Cancel") else null,
        enabled = !editable || (validChange && confirmed)) {
        CopyIdentity(account, choice, follower = account != group.master, showRole = true)
        if (options.size > 1 && setup != null) {
            CopySelect(t("核对合约", "Contract to review"), "copy-limit-contract", index, options.indices.toList(),
                { options[it].displaySymbol }, Modifier.fillMaxWidth()) { index = it }
        }
        if (setup != null && ratio != null) ReviewNote(t("试算合约", "Trial contract") + " · ${setup.displaySymbol}    1 Mini = $ratio Micro")
        if (cached != null) {
            val source = when {
                cached.source.startsWith("自定义") && cached.rms != null -> t("Rithmic RMS · 手动上限", "Rithmic RMS · Manual cap")
                cached.source.startsWith("自定义") && cached.ceilings?.broker != null -> t("TDV 缓存 · 手动上限", "TDV cache · Manual cap")
                cached.source.startsWith("自定义") -> t("手动确认", "Manual")
                else -> cached.source
            }
            val time = Instant.ofEpochMilli(cached.checkedAt).atZone(ZoneId.systemDefault()).format(timeFormat)
            val status = when {
                !cached.valid -> t("待核对", "Needs review")
                setup != null && cached.crossedTradingDay(setup.symbol) -> t("已跨交易日，建议核对", "Review previous session")
                else -> t("缓存有效", "Valid")
            }
            ReviewSummary("${capacityText(cached)} · $status",
                t("来源  $source\n上次确认  $time", "Source  $source\nLast checked  $time"))
            cached.ceilings?.let { limits ->
                val unit = setup?.symbol.orEmpty()
                val broker = limits.broker?.toString() ?: "—"
                val cap = limits.manual?.toString() ?: "—"
                val applied = limits.effective?.toString() ?: "—"
                Text(t("$unit · 券商 $broker   手动 $cap   生效 $applied 张",
                    "$unit · Broker $broker   Manual $cap   Effective $applied"),
                    Modifier.testTag("copy-limit-breakdown"), style = MaterialTheme.typography.bodyMedium, color = c.Ink)
            }
            cached.probedAdditional?.let { quantity ->
                ReviewNote(t("上次试算可新增 $quantity 张。当前可开量还会扣除挂单和在途委托，并受整组额度限制。",
                    "Last trial allowed $quantity additional contracts. Working orders, pending requests and group limits also apply."))
            }
            cached.rms?.let { rms ->
                ReviewNote(t("通道换算  1 Mini = ${rms.ratio} Micro，未识别比例时按 1 计算。",
                    "Broker basis  1 Mini = ${rms.ratio} Micro. Unknown ratios count as 1."))
                if (rms.miniOrder != null || rms.microOrder != null) ReviewNote(t("通道单笔上限", "Per-order limit") +
                    "  ${rms.miniOrder ?: "—"} Mini · ${rms.microOrder ?: "—"} Micro")
            }
            cached.productMax?.let { max -> ReviewNote(t("该品种上限 $max 张", "Product limit · $max contracts")) }
            if (cached.liveBalanceMicros != null) ReviewNote(t("实盘账户在开仓或加仓前核对余额，仅余额变化时重新试算此账户。",
                "Before increasing exposure, only live accounts with a changed cash balance are rechecked."))
            if (cached.source.startsWith("TDV")) ReviewNote(t("试算仅反映当时的合约和方向，实际下单仍须通过交易通道检查。",
                "This estimate only covers the tested contract and side at that time. Broker checks still apply."), c.Caution)
        } else ReviewNote(t("此账户暂无缓存。", "No saved limit for this account."))
        if (editable) {
            OutlinedButton({
                dismiss()
                actions.recheck(account, setup.contract)
            }, Modifier.testTag("copy-limit-recheck").fillMaxWidth(), enabled = !removing, shape = MaterialTheme.shapes.small) {
                Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("仅重新试算此账户", "Recheck this account only"))
            }
            DividerLine()
            if (manual != null && actions.clear != null) {
                ReviewNote(t("重新试算会保留手动上限 $manual 张。",
                    "Rechecking preserves your $manual-contract limit."))
                AlertCheck(t("解除手动上限并重新试算", "Remove the manual limit and recheck"),
                    "copy-limit-clear", removing) { removing = it }
            }
            if (!removing) {
                AlertInput(t("手动确认上限（${setup.symbol} 张数）", "Manual limit (${setup.symbol} contracts)"), "copy-limit-input", value,
                    numeric = true, placeholder = "1 – $COPY_QTY_CEILING") { s ->
                    if (s.length <= 5 && s.all { it in '0'..'9' }) value = s
                }
                if (value.isNotEmpty() && quantity == null)
                    AlertNote(t("请输入 1 至 $COPY_QTY_CEILING 的整数。", "Enter a whole number from 1 to $COPY_QTY_CEILING."), error = true)
                ReviewNote(t("手动上限仅用于本机的复制交易，移出组或更换主账户后仍会保留。",
                    "This local copy limit stays with the account when removed or reassigned."))
            }
            val raises = manual != null && (removing || quantity != null && quantity > manual)
            if (raises) ReviewNote(t("这可能提高整组可开数量。", "This may increase the group’s opening limit."), c.Caution)
            AlertCheck(if (raises) t("我已核对并同意提高上限", "I reviewed and approve the higher limit")
                else t("已核对该账户的开仓上限", "I verified this account’s limit"), "copy-limit-ack",
                confirmed, enabled = validChange) { confirmed = it }
        } else ReviewNote(when {
            active -> t("请先暂停整组，再重新试算或修改上限。", "Pause the group to recheck or change this limit.")
            setup == null || ratio == null -> t("请先在启动复制时选择试算合约并填写换算比例。",
                "Select the trial contract and enter the conversion ratio when starting the group first.")
            else -> t("账户暂不可用，请检查连接及风控状态。", "Check the connection and account risk settings.")
        })
    }
}
