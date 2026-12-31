package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.*

/** Editing a selection is local. The controller rechecks the pinned setup before starting. */
@Composable
internal fun CopyStartForm(
    view: CopyView, live: CopyReview, same: Boolean, hasContracts: Boolean, changed: Boolean,
    saved: CopyTrialSetup?, scope: CopyTrialSetup?, setup: CopyTrialSetup?, inputs: Map<CopyAccount, String>,
    update: (CopyAccount, String) -> Unit, applyAll: () -> Unit, selector: @Composable () -> Unit,
) {
    val g = live.group
    val t = copyWords()
    val c = TradingColors
    val issue = live.startIssue()
    val leader = live.bindings.firstOrNull()
    val active = g.followers.count { !it.paused }
    val problem = when {
        !same -> t("账户或配置已变化，请关闭后重新核对。", "Account settings changed. Reopen to review.")
        active == 0 -> t("请先恢复至少一个跟随账户。", "Resume at least one follower first.")
        issue != null && issue.account?.ready != true && issue.account?.blocked != true && issue.account?.conflict != true -> {
            val role = if (issue.leader) t("主账户", "Leader") else t("跟随账户", "Follower")
            val name = issue.account?.account?.let { view.label(it) } ?: if (issue.leader) view.label(g.master) else ""
            t("请先连接$role $name，等持仓同步完成。", "Connect $role $name and wait for positions to sync.")
        }
        issue != null -> issue.message(t)
        changed -> t("合约绑定已变更，请重新选择。", "The binding changed. Reselect contracts.")
        !hasContracts -> t("请在主账户加载到期合约或绑定连续合约。", "Load a dated contract or bind a continuous contract on the leader.")
        scope == null && saved?.selections?.any { it.continuousSymbol != null } == true ->
            t("上次选择 ${saved.displaySymbol}，请重新核对当前绑定。", "Recheck the binding for ${saved.displaySymbol}.")
        else -> null
    }
    val liveMoney = live.bindings.any { it?.live == true }
    val paused = g.followers.size - active
    val cache = setup?.let { view.cachedFor(g, it) }.orEmpty()
    val cap = setup?.let { g.limit(cache, it, null, CopyReservations()) }
    var expanded by remember(g.id) { mutableStateOf(false) }
    val showFields = same && leader?.ready == true && (hasContracts || scope != null)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(g.name, Modifier.weight(1f), color = c.Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (liveMoney) StatusBadge(t("实盘", "LIVE"), c.Loss)
        Text(t("$active 个跟随账户", "$active followers") + if (paused == 0) "" else t(" · $paused 已暂停", " · $paused paused"),
            color = c.Muted, fontSize = 12.sp)
    }
    if (problem != null) {
        Row(Modifier.fillMaxWidth().testTag("copy-start-issue").background(c.Loss.copy(alpha = .07f), RoundedCornerShape(8.dp))
            .padding(12.dp, 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.ErrorOutline, null, Modifier.size(17.dp), tint = c.Loss)
            Text(problem, fontSize = 13.sp, lineHeight = 18.sp, color = c.Loss)
        }
    }
    if (showFields) {
        selector()
        if (scope != null && !changed) {
            val names = scope.scope.joinToString(if (scope.scope.size == 2) t(" 和 ", " and ") else t("、", ", "))
            Text(t("主账户只能开仓 $names，成交后按原合约复制。", "Leader entries limited to $names. Fills copy on the same contract."),
                color = c.Accent, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
    val editable = showFields && scope != null && !changed
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp)).border(1.dp, alertBorder, RoundedCornerShape(9.dp))) {
        Row(Modifier.fillMaxWidth().background(alertFill).padding(12.dp, 9.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(t("账户", "Account"), Modifier.weight(1f), color = c.Muted, fontSize = 12.sp)
            Text(if (editable) "1 Mini = ? Micro" else t("余额", "Balance"), color = c.Muted, fontSize = 12.sp)
        }
        g.members().forEach { key ->
            val account = view.accounts.firstOrNull { it.account == key }
            val follower = g.followers.firstOrNull { it.account == key }
            val ratio = inputs.getValue(key)
            DividerLine()
            Row(Modifier.fillMaxWidth().padding(12.dp, 9.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (follower == null) StatusBadge(t("主", "Lead"), c.Accent)
                        Text(view.label(key), Modifier.weight(1f, false), fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            color = c.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (account?.live == true) Text(t("实盘", "Live"), fontSize = 11.sp, color = c.Loss)
                        if (follower != null) Text(if (follower.paused) t("已暂停", "Paused") else
                            (if (follower.size == CopySize.RATIO) follower.value.toBigDecimal().stripTrailingZeros().toPlainString() else "1") + "×",
                            color = c.Muted, fontSize = 12.sp)
                    }
                    Text(listOfNotNull(account.channel(key), key.account.takeIf { view.label(key) != it },
                        if (editable) copyBalance(account?.balanceMicros) else null).joinToString(" · "),
                        color = c.Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (editable) CopyRatioField(key, ratio) { update(key, it) }
                else Text(copyBalance(account?.balanceMicros), color = c.Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp)
            }
        }
    }
    if (editable) {
        val valid = inputs.getValue(g.master).copyRatio() != null
        val invalid = inputs.any { it.value.isNotEmpty() && it.value.copyRatio() == null }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(when {
                invalid -> t("请输入 1 至 100 的整数", "Use integers from 1 to 100")
                cap != null -> t("整组上限预览  ${cap.max} 张", "Est. group limit  ${cap.max}")
                setup == null -> t("填写换算比例，仅用于额度", "Enter ratios for capacity")
                else -> t("启动时核对额度", "Limits verified on start")
            }, Modifier.weight(1f), color = if (invalid) c.Loss else c.Muted, fontSize = 12.sp)
            Text(t("主账户比例应用到全部", "Apply leader ratio to all"), Modifier.testTag("copy-trial-apply-all")
                .clickable(enabled = valid, role = Role.Button, onClick = applyAll).padding(4.dp, 6.dp),
                color = if (valid) c.Accent else c.Muted, fontSize = 12.sp)
        }
    }
    if (leader?.exposure == CopyExposure.WORKING)
        Text(t("主账户挂单将在启动后成交时触发复制。", "Leader entries are copied only on a fill after start."), fontSize = 12.sp, color = c.Accent)
    if (live.canStart() && same) {
        val stop = if (g.requireStop) t("仅复制带止损的成交。", "A stop is required.") else t("允许无止损复制。", "Copying without a stop is allowed.")
        Text(t("将自动平掉跟随账户的独立仓位，含范围外合约。同向只减超额。", "Independent follower positions auto-close even outside the group. Only excess same-side size is trimmed.") + " " + stop,
            Modifier.fillMaxWidth().background(c.Caution.copy(alpha = .07f), RoundedCornerShape(8.dp)).padding(10.dp),
            fontSize = 12.sp, lineHeight = 18.sp, color = c.Caution)
    }
    Row(Modifier.fillMaxWidth().testTag("copy-start-details").clickable(role = Role.Button) { expanded = !expanded }
        .padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(t("启动检查与复制规则", "Checks and copy rules"), Modifier.weight(1f), fontSize = 13.sp, color = c.Muted)
        Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(17.dp), tint = c.Muted)
    }
    if (expanded) {
        val followers = live.bindings.drop(1).filterIndexed { i, _ -> !g.followers[i].paused }
        val checked = listOf(leader) + followers
        val ready = checked.count { it?.ready == true }
        val clear = followers.count { it?.exposure == CopyExposure.FLAT && it.ready }
        @Composable fun check(label: String, value: String) {
            Row(Modifier.fillMaxWidth()) {
                Text(label, Modifier.weight(1f), color = c.Muted, fontSize = 12.sp)
                Text(value, color = c.Ink, fontSize = 12.sp)
            }
        }
        check(t("账户连接", "Connected"), "$ready / ${checked.size}")
        val ok = checked.all { it != null && !it.blocked } && followers.all { it?.conflict == false }
        check(t("风控与冻结", "Risk rules"), if (ok) t("正常", "OK") else t("需要核对", "Review"))
        check(t("跟随账户空仓且无挂单", "Followers flat, no orders"), "$clear / $active")
        if (setup != null) check(t("可用额度缓存", "Cached limits"), "${cache.size} / ${inputs.size}")
        Text(t("主账户须空仓，可保留范围内且未超额的入场挂单。仅复制启动后的成交，同月同规格，止盈止损跟随价格。暂停账户跳过。请关闭其他复制工具。",
            "The leader must be flat. Within-limit entries may remain. Copy only new fills on the same expiry and size class, using the same exit prices. Paused accounts are skipped. Disable other copiers."), fontSize = 12.sp, lineHeight = 18.sp, color = c.Muted)
        Text(t("多合约共用最小额度，连续合约不自动移仓。成交价可能不同，新增第二条保护时可能短暂无保护，请核对回报。",
            "Contracts share the lowest limit. No automatic roll. Fills may differ. Check reports when adding a second exit, as protection may briefly lapse."), color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp)
    }
}
