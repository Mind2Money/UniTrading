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
    val recheck: (CopyAccount) -> Unit,
    val confirm: (CopyAccount, Int) -> Unit,
)

/** Only render snapshots here. Opening the panel and looking up details cannot start a trial. */
@Composable
internal fun CopyLimitSummary(group: CopyGroup, view: CopyView) {
    val t = copyWords()
    val c = TradingColors
    val blocked = view.routes.filter { (key, route) ->
        key.account in view.runningFollowers[group.id].orEmpty() && route.mode != CopyRouteMode.READY
    }.keys.map { isCopyMicro(it.symbol) }.toSet()
    val limit = view.limits[group.id]?.let { cap ->
        if (blocked.isEmpty()) cap else cap.copy(
            remaining = 0,
            miniRemaining = if (false in blocked) 0 else cap.miniRemaining,
            microRemaining = if (true in blocked) 0 else cap.microRemaining)
    }
    val setup = view.trialSetups[group.id]
    val peer = setup?.let { copyTrialPeer(it.symbol) }
    Column(Modifier.fillMaxWidth().testTag("copy-limits-${group.id}").padding(12.dp, 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (setup != null) {
            Text(t("跟单及试算 · ", "Copy & trial · ") + setup.symbol + (peer?.let { t("  同月配对 · ", "  Pair · ") + it } ?: ""),
                color = c.Ink, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        }
        if (setup != null) {
            val cached = group.members().mapNotNull { key -> view.capacities[key]?.let { key to it } }
            val stale = cached.count { (_, cap) -> cap.valid && cap.crossedTradingDay(setup.symbol) }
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
                if (peer == null) {
                    Row(Modifier.fillMaxWidth()) {
                        LimitMetric("max", t("组上限（张）", "Limit (contracts)"), limit.max, true)
                        LimitMetric("remaining", t("单次可开（张）", "Per order"), limit.remaining, true)
                    }
                } else {
                    LimitUnits("max", t("组上限", "Limit"), limit.miniMax, limit.microMax)
                    LimitUnits("remaining", t("单次可开", "Per order"), limit.miniRemaining, limit.microRemaining)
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
private fun capacityText(value: CopyCapacity): String {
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
    val cached = view.capacities[account]
    val active = group.id in view.active
    val setup = view.trialSetups[group.id]
    val ratio = setup?.ratios?.get(account)
    val editable = actions != null && !active && choice?.ready == true && !choice.blocked && setup != null && ratio != null
    var value by remember(account, cached, setup, editable) { mutableStateOf("") }
    val quantity = value.toIntOrNull()?.takeIf { it in 1..COPY_QTY_CEILING }
    // Reconfirm every changed value, including edits after switching accounts.
    var confirmed by remember(value, cached, account, setup, editable) { mutableStateOf(false) }
    ActionDialog(t("账户开仓上限", "Account limit"), AppIcons.Rule,
        if (editable) t("确认额度", "Save limit") else t("关闭", "Close"), dismiss, {
            if (!editable) dismiss() else if (quantity != null && confirmed) {
                dismiss()
                actions.confirm(account, quantity)
            }
        }, tag = "copy-limit-confirm", cancelTag = "copy-limit-cancel", width = 448.dp,
        cancel = if (editable) t("取消", "Cancel") else null,
        enabled = !editable || (quantity != null && confirmed)) {
        CopyIdentity(account, choice, follower = account != group.master, showRole = true)
        if (setup != null && ratio != null) ReviewNote(t("试算合约", "Trial contract") + " · ${setup.symbol}    1 Mini = $ratio Micro")
        if (cached != null) {
            val source = if (cached.source == "自定义") t("手动确认", "Manual") else cached.source
            val time = Instant.ofEpochMilli(cached.checkedAt).atZone(ZoneId.systemDefault()).format(timeFormat)
            val status = when {
                !cached.valid -> t("待核对", "Needs review")
                setup != null && cached.crossedTradingDay(setup.symbol) -> t("已跨交易日，建议核对", "Review previous session")
                else -> t("缓存有效", "Valid")
            }
            ReviewSummary("${capacityText(cached)} · $status",
                t("来源  $source\n上次确认  $time", "Source  $source\nLast checked  $time"))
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
                actions.recheck(account)
            }, Modifier.testTag("copy-limit-recheck").fillMaxWidth(), shape = MaterialTheme.shapes.small) {
                Icon(AppIcons.Sync, null, Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("仅重新试算此账户", "Recheck this account only"))
            }
            DividerLine()
            AlertInput(t("手动确认上限（${setup.symbol} 张数）", "Manual limit (${setup.symbol} contracts)"), "copy-limit-input", value,
                numeric = true, placeholder = "1 – $COPY_QTY_CEILING") { s ->
                if (s.length <= 5 && s.all { it in '0'..'9' }) value = s
            }
            if (value.isNotEmpty() && quantity == null)
                AlertNote(t("请输入 1 至 $COPY_QTY_CEILING 的整数。", "Enter a whole number from 1 to $COPY_QTY_CEILING."), error = true)
            ReviewNote(t("请按交易通道允许的额度保守填写。此上限只用于本机跟单，移出组或更换主账户后仍会保留。",
                "Use a conservative limit permitted by your broker. This local copy limit stays with the account when removed or reassigned."))
            AlertCheck(t("已核对该账户的开仓上限", "I verified this account’s limit"), "copy-limit-ack",
                confirmed, enabled = quantity != null) { confirmed = it }
        } else ReviewNote(when {
            active -> t("请先暂停整组，再重新试算或修改上限。", "Pause the group to recheck or change this limit.")
            setup == null || ratio == null -> t("请先在启动跟单时选择试算合约并填写换算比例。",
                "Select the trial contract and enter the conversion ratio when starting the group first.")
            else -> t("账户暂不可用，请检查连接及风控状态。", "Check the connection and account risk settings.")
        })
    }
}
