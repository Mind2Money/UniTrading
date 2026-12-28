package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*

internal fun CopyView.needsAttention(key: CopyAccount, faults: Set<CopyAccount>): Boolean {
    val choice = accounts.firstOrNull { it.account == key }
    val book = books[key]
    return key in faults || status[key]?.startsWith("未确认") == true || choice?.ready != true || choice.blocked ||
        (choice.conflict && groups.any { it.followers.any { leg -> leg.account == key } }) ||
        capacities[key]?.valid == false || book?.complete == false ||
        book?.rows?.any { it.unresolved || !it.covered || !it.inScope } == true
}

private fun CopyFollower.multiple(t: CopyWords) = when {
    size == CopySize.SAME -> "1×"
    size == CopySize.RATIO && value.isFinite() -> value.toBigDecimal().stripTrailingZeros().toPlainString() + "×"
    else -> t("请核对", "Review")
}

private fun CopyView.followerStatus(t: CopyWords, g: CopyGroup, f: CopyFollower, issue: Boolean): String {
    val modes = routes.filterKeys { it.account == f.account }.values.map { it.mode }
    return when {
        f.paused -> t("已暂停", "Paused")
        g.needsReview -> t("待核对", "Review")
        g.id in preparing -> t("准备中", "Preparing")
        g.id !in active -> t("组未运行", "Inactive")
        modes.any { it != CopyRouteMode.READY } && CopyRouteMode.READY in modes -> t("部分受限", "Partial")
        issue || runningFollowers[g.id]?.contains(f.account) == false -> t("待核对", "Review")
        else -> t("跟随中", "Active")
    }
}

@Composable
internal fun CopyFollowerSummary(
    g: CopyGroup, view: CopyView, f: CopyFollower, index: Int, problem: Boolean, expanded: Boolean,
    expand: () -> Unit, toggle: () -> Unit,
) {
    val t = copyWords()
    val c = TradingColors
    val a = view.accounts.firstOrNull { it.account == f.account }
    val title = a?.alias?.takeIf { it.isNotBlank() } ?: f.account.account
    val login = a?.login?.takeIf { it.isNotBlank() } ?: f.account.broker
    val label = view.followerStatus(t, g, f, problem)
    val tint = when {
        problem -> c.Caution
        f.paused || g.id !in view.active -> c.Muted
        else -> c.Profit
    }
    Column(Modifier.fillMaxWidth().then(if (problem) Modifier.background(c.Caution.copy(alpha = .06f)) else Modifier)
        .padding(horizontal = 12.dp, vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth().testTag("copy-expand-${g.id}-$index")
            .clickable(role = Role.Button, onClickLabel = if (expanded) t("收起", "Collapse") else t("展开", "Expand"),
                onClick = expand).heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(t("余额", "Balance"), style = MaterialTheme.typography.labelSmall, color = c.Muted)
            Text(copyBalance(a?.balanceMicros), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ChevronRight, null, Modifier.size(16.dp), c.Muted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                a?.ready != true -> t("离线", "Offline")
                a.live -> t("实盘", "LIVE")
                else -> t("模拟", "SIM")
            }, color = if (a?.ready != true || a.live) c.Loss else c.Accent, style = MaterialTheme.typography.labelSmall)
            Text(if (title == f.account.account) login else "$login · ${f.account.account}",
                Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, color = c.Muted, style = MaterialTheme.typography.bodySmall)
            Text(f.multiple(t), style = MaterialTheme.typography.labelMedium)
            if (problem) Icon(AppIcons.ErrorOutline, t("待核对", "Review"), Modifier.size(14.dp), tint)
            Text(label, color = tint, style = MaterialTheme.typography.labelMedium)
            if (!g.needsReview) OutlinedButton(toggle,
                Modifier.testTag("copy-follower-toggle-${g.id}-$index").height(31.dp),
                shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(if (f.paused) t("恢复", "Resume") else t("暂停", "Pause"),
                    color = if (f.paused) c.Accent else c.Ink, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun CopyFlattenMenu(g: CopyGroup, active: Boolean, open: Boolean, close: () -> Unit, review: (CopyAction) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    DropdownMenu(open, close, modifier = Modifier.width(340.dp), shape = AlertShape, containerColor = c.Surface,
        tonalElevation = 0.dp, shadowElevation = 3.dp) {
        Text(t("选择平仓范围", "Choose flatten scope"), Modifier.padding(14.dp, 8.dp),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        for (followers in listOf(true, false)) {
            val id = if (followers) "followers" else "all"
            DividerLine()
            Column(Modifier.fillMaxWidth().testTag("copy-flatten-$id-${g.id}").clickable(role = Role.Button) {
                review(if (followers) CopyAction.FOLLOWERS else CopyAction.ALL)
            }.padding(14.dp, 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (followers) t("仅跟随账户平仓", "Flatten followers only") else
                        t("整组平仓（含主账户）", "Flatten group including leader"),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = c.Ink)
                    val state = when {
                        followers -> t("暂停整组", "Pause group")
                        active -> t("继续跟单", "Keep copying")
                        else -> t("不启动跟单", "Stay inactive")
                    }
                    StatusBadge(state, if (followers) c.Caution else c.Accent)
                }
                Text(if (followers) t("主账户保持原状。撤销跟随账户范围内的入场挂单并平仓。",
                    "Keep the leader unchanged. Cancel follower entry orders and close positions in scope.")
                    else t("保留主账户入场挂单，运行中的账户继续跟随后续成交。",
                        "Keep leader entry orders. Active followers continue copying future fills."),
                    color = c.Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        DividerLine()
        Text(t("两种操作都包含范围内已暂停的跟随账户。已暂停账户不会自动恢复。下一步请逐账户核对。",
            "Both choices include paused followers in scope. They stay paused. Review each account next."),
            Modifier.padding(14.dp, 10.dp).testTag("copy-flatten-notice"), style = MaterialTheme.typography.bodySmall, color = c.Caution)
    }
}

@Composable
internal fun DesktopRiskMembership(view: CopyView, broker: String, account: String) {
    val key = CopyAccount(broker, account)
    val group = view.groups.singleOrNull { it.followers.any { leg -> leg.account == key } } ?: return
    val f = group.followers.singleOrNull { it.account == key } ?: return
    val t = copyWords()
    val c = TradingColors
    var open by remember(key, group.id) { mutableStateOf(false) }
    val contracts = view.trialSetups[group.id]?.let { setup ->
        val explicit = setup.selections.map { it.contract }.toSet()
        val paired = setup.scope.filterNot { copyDelivery(it) in explicit }
        (setup.selections.map { it.label } + paired).joinToString(" / ")
    }
        ?: t("启动时选择", "Select at start")
    val faults = view.copyFaults()
    val status = view.followerStatus(t, group, f, view.needsAttention(key, faults))
    Column(Modifier.fillMaxWidth().testTag("copy-risk-group").padding(12.dp).background(c.Raised, MaterialTheme.shapes.medium)
        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(t("该账户由「${group.name}」管理", "Managed by ${group.name}"), color = c.Ink,
            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(t("跟随账户不能同时启用独立交易风控。仅暂停账户或整组仍会保持锁定。",
            "Followers cannot use separate trading risk controls. Pausing a follower or its group keeps the lock."),
            color = c.Muted, style = MaterialTheme.typography.bodySmall)
        DividerLine()
        listOf(t("跟随合约", "Contracts") to contracts,
            t("账户角色", "Role") to t("跟随账户 · ", "Follower · ") + f.multiple(t),
            t("跟单状态", "Copy status") to status).forEach { (label, value) ->
            Row(Modifier.fillMaxWidth()) {
                Text(label, Modifier.weight(1f), color = c.Muted, style = MaterialTheme.typography.bodyMedium)
                Text(value, style = MaterialTheme.typography.labelLarge, color = c.Ink)
            }
        }
        TextButton({ open = true }, Modifier.testTag("copy-risk-view")) {
            Text(t("查看所属跟单组", "View group"))
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp))
        }
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(group.name) },
        confirmButton = { TextButton({ open = false }, Modifier.testTag("copy-risk-close")) { Text(t("关闭", "Close")) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(t("只读详情 · ", "Read only · ") + contracts, color = c.Muted)
                CopyIdentity(group.master, view.accounts.find { it.account == group.master }, false, true)
                group.followers.forEach { member ->
                    DividerLine()
                    CopyIdentity(member.account, view.accounts.find { it.account == member.account }, true, true)
                    Text(member.multiple(t) + " · " +
                        view.followerStatus(t, group, member, view.needsAttention(member.account, faults)))
                }
            }
        })
}
