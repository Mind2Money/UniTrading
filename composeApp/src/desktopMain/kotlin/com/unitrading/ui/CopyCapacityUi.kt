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
    val limit = view.limits[group.id]
    Column(Modifier.fillMaxWidth().testTag("copy-limits-${group.id}").padding(12.dp, 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (limit == null) {
            val invalid = (group.followers.map { it.account } + group.master).any { view.capacities[it]?.valid == false }
            if (invalid) AlertNote(t("账户额度待核对，请点按账户上限重新试算或确认。",
                "Check the account limits below. Recheck or confirm each flagged limit."), error = true)
            else AlertNote(t("启动时只试算缺少额度的账户。也可点按账户上限，手动确认额度。",
                "Starting only checks accounts without a cached limit. Select a limit to confirm it manually."))
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                LimitMetric("max", t("组上限", "Limit"), limit.max, true)
                LimitMetric("held", t("持仓", "Held"), limit.held)
                LimitMetric("working", t("挂单", "Orders"), limit.working)
                LimitMetric("pending", t("在途", "Sent"), limit.pending)
                LimitMetric("remaining", t("可开", "Left"), limit.remaining, true)
            }
            if (limit.limiting.isNotEmpty()) {
                val names = limit.limiting.map { key ->
                    view.accounts.find { it.account == key }?.alias?.takeIf { it.isNotBlank() } ?: key.account
                }
                Text(t("限制账户 · ", "Limited by · ") + names.joinToString(" / "),
                    Modifier.testTag("copy-limiting-${group.id}"), color = c.Accent,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    DividerLine(Modifier.padding(horizontal = 12.dp))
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
        else -> t("上限 ${cached.max} 张", "Limit ${cached.max}")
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
    val editable = actions != null && !active && choice?.ready == true && !choice.blocked
    var value by remember(account, cached, editable) { mutableStateOf("") }
    val quantity = value.toIntOrNull()?.takeIf { it in 1..COPY_QTY_CEILING }
    // Reconfirm every changed value, including edits after switching accounts.
    var confirmed by remember(value, cached, account, editable) { mutableStateOf(false) }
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
        if (cached != null) {
            val source = if (cached.source == "自定义") t("手动确认", "Manual") else cached.source
            val time = Instant.ofEpochMilli(cached.checkedAt).atZone(ZoneId.systemDefault()).format(timeFormat)
            val status = if (cached.valid) t("缓存有效", "Valid") else t("待核对", "Needs review")
            ReviewSummary(t("${cached.max} 张 · $status", "${cached.max} contracts · $status"),
                t("来源  $source\n上次确认  $time", "Source  $source\nLast checked  $time"))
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
            AlertInput(t("手动确认上限（张）", "Manual limit (contracts)"), "copy-limit-input", value,
                numeric = true, placeholder = "1 – $COPY_QTY_CEILING") { s ->
                if (s.length <= 5 && s.all { it in '0'..'9' }) value = s
            }
            if (value.isNotEmpty() && quantity == null)
                AlertNote(t("请输入 1 至 $COPY_QTY_CEILING 的整数。", "Enter a whole number from 1 to $COPY_QTY_CEILING."), error = true)
            ReviewNote(t("请按交易通道允许的额度保守填写。此上限只用于本机跟单，移出组或更换主账户后仍会保留。",
                "Use a conservative limit permitted by your broker. This local copy limit stays with the account when removed or reassigned."))
            AlertCheck(t("已核对该账户的开仓上限", "I verified this account’s limit"), "copy-limit-ack",
                confirmed, enabled = quantity != null) { confirmed = it }
        } else ReviewNote(if (active) t("请先暂停整组，再重新试算或修改上限。", "Pause the group to recheck or change this limit.")
            else t("账户暂不可用，请检查连接及风控状态。", "Check the connection and account risk settings."))
    }
}
