package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.*

private fun delivery(symbol: String) = copyDelivery(symbol) ?: symbol

/** Use the leader's labels but compare expiry + product, including H7 vs H27.
 * Never net different contracts together or hide out-of-scope holdings. */
internal fun CopyView.comparisonSymbols(g: CopyGroup): List<String> = buildList {
    val setup = trialSetups[g.id]
    setup?.selections?.forEach { add(it.symbol) }
    if (setup == null) addAll(bound[g.master].orEmpty().sorted())
    for (key in g.members()) addAll(books[key]?.rows.orEmpty().map { it.symbol })
    if (isEmpty()) for (key in g.members()) addAll(bound[key].orEmpty().sorted())
}.distinctBy(::delivery)

internal data class ComparedPosition(val net: Long, val prices: CopyPositionPrices?, val row: CopyExposureRow?)

internal fun CopyView.comparedPosition(key: CopyAccount, symbol: String?): ComparedPosition? {
    val book = books[key]?.takeIf { it.complete } ?: return null
    if (accounts.singleOrNull { it.account == key }?.ready != true) return null
    val rows = book.rows.filter { symbol == null || delivery(it.symbol) == delivery(symbol) }
    if (rows.size > 1 || rows.any { it.unresolved }) return null
    val row = rows.singleOrNull()
    return ComparedPosition(row?.net ?: 0L, row?.let { positionPrices[CopyRouteKey(key, it.symbol)] }, row)
}

@Composable
internal fun ComparisonContracts(symbols: List<String>, selected: String?, modifier: Modifier, change: (String) -> Unit) {
    val c = TradingColors
    Row(modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
        for (s in symbols) key(s) {
            val active = selected == s
            val shape = RoundedCornerShape(6.dp)
            Text(s, Modifier.testTag("copy-compare-$s").clip(shape)
                .background(if (active) c.Selection else c.Raised)
                .clickable(role = Role.Tab) { change(s) }.padding(horizontal = 9.dp, vertical = 6.dp),
                color = if (active) c.Accent else c.Muted, style = MaterialTheme.typography.labelMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}

private val ratioWidth = 34.dp
private val positionWidth = 76.dp
private val switchWidth = 100.dp
private val arrowWidth = 20.dp

@Composable
internal fun CopyComparisonHeader() {
    val t = copyWords()
    val c = TradingColors
    Row(Modifier.fillMaxWidth().background(c.Raised).padding(start = 8.dp, end = arrowWidth).heightIn(min = 30.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val type = MaterialTheme.typography.labelSmall
        Text(t("账户", "Account"), Modifier.weight(1f), color = c.Muted, style = type)
        Text(t("倍数", "Ratio"), Modifier.width(ratioWidth), color = c.Muted, style = type, textAlign = TextAlign.Center)
        Text(t("持仓 / 均价", "Qty / Avg"), Modifier.width(positionWidth), color = c.Muted, style = type, textAlign = TextAlign.Center)
        if (LocalCopyAccountSelection.current != null)
            Text(t("账户切换", "Switch"), Modifier.width(switchWidth), color = c.Muted, style = type, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun CopyComparisonRow(
    g: CopyGroup, view: CopyView, latestView: () -> CopyView, key: CopyAccount, follower: CopyFollower?, index: Int,
    symbol: String?, problem: Boolean, expanded: Boolean, expand: () -> Unit,
) {
    val c = TradingColors
    val t = copyWords()
    val type = MaterialTheme.typography
    val leader = follower == null
    val me = LocalCopyAccountSelection.current.matches(key)
    val a = view.accounts.singleOrNull { it.account == key }
    val name = a?.alias?.takeIf { it.isNotBlank() } ?: key.account
    val login = a?.login?.takeIf { it.isNotBlank() } ?: key.broker
    val position = view.comparedPosition(key, symbol)
    val net = position?.net
    val tag = if (leader) g.id else "${g.id}-$index"
    val role = if (leader) t("主", "L") else t("跟", "F")
    val status = when {
        a?.ready != true -> t("未就绪", "Unavailable")
        problem || view.books[key]?.complete == false -> t("待核对", "Review")
        follower?.paused == true -> t("已暂停", "Paused")
        position?.row?.noStop == true -> t("无止损", "No stop")
        else -> null
    }
    val bg = when {
        problem -> c.Caution.copy(alpha = .06f)
        me -> c.Selection.copy(alpha = .65f)
        leader -> c.Accent.copy(alpha = .045f)
        else -> c.Surface
    }
    Row(Modifier.fillMaxWidth().background(bg).heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val action = if (expanded) t("收起详情", "Collapse") else t("展开详情", "Expand")
        Row(Modifier.weight(1f).testTag(if (leader) "copy-expand-leader-$tag" else "copy-expand-$tag")
            .clickable(role = Role.Button, onClickLabel = action, onClick = expand)
            .padding(start = 8.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(role, Modifier.background(if (leader) c.Selection else c.Raised, RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp), style = type.labelSmall,
                        color = if (leader) c.Accent else c.Muted, fontWeight = FontWeight.Bold)
                    Text(name, style = type.labelMedium, fontWeight = FontWeight.SemiBold, color = c.Ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(if (name == key.account) login else "$login · ${key.account}",
                    color = if (a?.live == true) c.Loss else c.Muted, style = type.labelSmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                if (a?.live == true) Text(t("实盘", "LIVE"), color = c.Loss, style = type.labelSmall)
            }
            Text(follower?.multiple(t) ?: "—", Modifier.width(ratioWidth), color = c.Muted,
                style = type.labelMedium, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis, maxLines = 1)
            Column(Modifier.width(positionWidth), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val side = when {
                    net == null -> t("未确认", "Unknown")
                    net == 0L -> t("空仓", "Flat")
                    else -> {
                        val size = net.toBigDecimal().movePointLeft(2).abs().stripTrailingZeros().toPlainString()
                        if (net > 0) t("多 $size 手", "Long $size") else t("空 $size 手", "Short $size")
                    }
                }
                val tone = when {
                    net == null -> c.Caution
                    net > 0L -> c.Profit
                    net < 0L -> c.Loss
                    else -> c.Muted
                }
                Text(side, Modifier.testTag("copy-position-$tag"), color = tone, style = type.labelLarge,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                if (net != null && net != 0L) Text(position.prices?.entry ?: "—", Modifier.testTag("copy-avg-$tag"),
                    color = c.Muted, style = type.bodySmall, textAlign = TextAlign.Center)
                if (status != null) Text(status, style = type.labelSmall, color = if (problem || position?.row?.noStop == true) c.Caution else c.Muted)
            }
        }
        CopySwitchAction(g, key, tag, view, latestView, Modifier.width(switchWidth))
        Box(Modifier.width(arrowWidth).height(38.dp).clickable(role = Role.Button, onClick = expand),
            contentAlignment = Alignment.Center) {
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, action, Modifier.size(17.dp), c.Muted)
        }
    }
    if (expanded) {
        Column(Modifier.fillMaxWidth().background(c.Raised).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(listOf(name, login, key.account, if (a?.live == true) t("实盘", "LIVE") else if (a != null)
                t("模拟", "SIM") else t("未连接", "Offline")).distinct().joinToString(" · "),
                style = type.bodySmall, color = if (a?.live == true) c.Loss else c.Muted)
            val px = position?.prices
            if (px != null) Text("${position.row?.symbol}   SL  ${px.stop ?: "—"}     TP  ${px.target ?: "—"}",
                style = type.labelMedium, color = c.Ink)
        }
    }
}

@Composable
internal fun CopyGroupDetails(g: CopyGroup, view: CopyView) {
    val c = TradingColors
    val t = copyWords()
    val setup = view.trialSetups[g.id]
    val limit = view.limits[g.id]
    val bindingChanged = g.id in view.active && setup?.bindingCurrent(view.trialContracts[g.master.broker].orEmpty()) == false
    val capacityIssue = bindingChanged || g.members().any { account ->
        val cap = view.capacities[account] ?: return@any false
        !cap.valid || (cap.rms?.ratio ?: 101) < (setup?.ratios?.get(account) ?: 1) ||
            setup?.selections?.any { choice ->
                (cap.byContract[choice.contract] ?: cap).crossedTradingDay(choice.symbol)
            } == true
    }
    var limitsOpen by remember(bindingChanged) { mutableStateOf(bindingChanged) }
    var rulesOpen by remember { mutableStateOf(false) }
    val amount = if (setup != null && limit != null) {
        val ratio = limit.limiting.firstOrNull()?.let { setup.ratios[it] }
        val pool = if (isCopyMicro(setup.symbol)) limit.max.toLong() else ratio?.let { it.toLong() * limit.max }
        if (pool != null && pool > 0) "${limit.held.toLong() + limit.working + limit.pending} / $pool Micro" else null
    } else null
    @Composable fun row(tag: String, name: String, summary: String, expanded: Boolean, toggle: () -> Unit) {
        DividerLine()
        Row(Modifier.fillMaxWidth().testTag("copy-$tag-${g.id}").clickable(role = Role.Button, onClick = toggle)
            .heightIn(min = 43.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (tag == "quota") AppIcons.Rule else AppIcons.Tune, null, Modifier.size(17.dp), tint = c.Muted)
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            Text(summary, color = c.Muted, style = MaterialTheme.typography.bodySmall)
            Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp), tint = c.Muted)
        }
    }
    row("quota", t("组额度", "Limits"), if (capacityIssue) t("待核对", "Review") else amount ?: t("查看详情", "Details"),
        limitsOpen) { limitsOpen = !limitsOpen }
    if (limitsOpen) CopyLimitSummary(g, view)
    row("rules", t("跟单设置", "Copy settings"), t.mode(), rulesOpen) { rulesOpen = !rulesOpen }
    if (rulesOpen) Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(g.name, style = MaterialTheme.typography.titleSmall)
        setup?.let { Text(it.displaySymbol, style = MaterialTheme.typography.bodySmall, color = c.Accent) }
        Text(t("同品种同月 · 止盈止损跟随价格", "Same contract · Match protective prices"), style = MaterialTheme.typography.bodySmall)
        Text(t.stopRule(g.requireStop), color = if (g.requireStop) c.Ink else c.Caution, style = MaterialTheme.typography.bodySmall)
        Text(t("同一组请仅在一台设备运行。", "Use one device per group."), color = c.Muted, style = MaterialTheme.typography.bodySmall)
    }
}
