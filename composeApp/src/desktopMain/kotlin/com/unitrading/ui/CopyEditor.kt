package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import kotlinx.coroutines.launch
import java.util.UUID

/** Keep partial edits as text. A blank or malformed number must never silently restore an old quantity. */
internal data class CopyLegDraft(
    val account: CopyAccount? = null,
    val symbol: String = "",
    val size: CopySize = CopySize.SAME,
    val value: String = "",
    val max: String = "10",
    val protection: CopyProtection = CopyProtection.DISTANCE,
    val stop: String = "",
    val target: String = "0",
    val key: String = UUID.randomUUID().toString(),
) {
    constructor(f: CopyFollower) : this(f.account, f.symbol, f.size,
        f.value.toBigDecimal().stripTrailingZeros().toPlainString(), f.maxContracts.toString(),
        f.protection, f.stopTicks.toString(), f.targetTicks.toString())

    fun follower(t: CopyWords): CopyFollower {
        val independent = protection == CopyProtection.INDEPENDENT
        val amount = when (size) {
            CopySize.SAME, CopySize.CONTRACT -> 1.0
            CopySize.FIXED -> value.toIntOrNull()?.toDouble()
            else -> value.toBigDecimalOrNull()?.toDouble()
        }
        return CopyFollower(requireNotNull(account) { t("请选择跟随账户", "Choose a follower") }, symbol, size,
            amount ?: 0.0, max.toIntOrNull() ?: 0, protection, if (independent) stop.toIntOrNull() ?: -1 else 0,
            if (independent) target.toIntOrNull() ?: -1 else 0)
    }
}

internal data class CopyDraft(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val master: CopyAccount? = null,
    val symbol: String = "",
    val mode: CopyMode = CopyMode.FILL,
    val legs: List<CopyLegDraft> = listOf(CopyLegDraft()),
) {
    constructor(g: CopyGroup) : this(g.id, g.name, g.master, g.symbol, g.mode, g.followers.map(::CopyLegDraft))

    fun group(view: CopyView, t: CopyWords): CopyGroup {
        val leader = requireNotNull(master) { t("请选择主账户", "Choose a leader") }
        val group = CopyGroup(id, name.trim(), leader, symbol, legs.map { it.follower(t) }, mode)
        group.validate(view.groups)
        require(id !in view.active) { t("请先暂停此组", "Pause the group first") }
        fun ready(key: CopyAccount, symbol: String) = requireNotNull(view.accounts.find {
            it.account == key && it.ready && symbol in it.symbols
        }) { t("请连接账户并选择已加载的到期合约", "Connect the account and choose a loaded dated contract") }
        val source = ready(leader, symbol)
        for (leg in group.followers) {
            val dest = ready(leg.account, leg.symbol)
            require(source.live || !dest.live) { t("模拟账户不能带实盘跟单", "A simulated account cannot lead a live account") }
        }
        return group
    }
}

@Composable
internal fun ColumnScope.CopyEditor(draft: CopyDraft, view: CopyView, update: (CopyDraft) -> Unit,
                                    cancel: () -> Unit, save: (CopyGroup) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val reserved = view.groups.filter { it.id != draft.id }.flatMap { g ->
        listOf(g.master) + g.followers.map { it.account }
    }.toSet()
    val used = draft.legs.mapNotNull { it.account }.toSet() + listOfNotNull(draft.master)
    val choices = view.accounts.filter { it.ready && it.account !in reserved }
    val leader = choices.find { it.account == draft.master }
    val validated = runCatching { draft.group(view, t) }
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("copy-editor"), state = list,
        contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                CopyInput(t("组名", "Group name"), draft.name, Modifier.weight(1f), "copy-name", number = false) {
                    update(draft.copy(name = it))
                }
                SegmentedChoice(CopyMode.entries, draft.mode, t::mode, { "copy-mode-${it.name}" },
                    { update(draft.copy(mode = it)) }, Modifier.weight(1f), height = 36.dp)
            }
            Spacer(Modifier.height(10.dp))
            ReviewNote(if (draft.mode == CopyMode.FILL)
                t("主账户成交后按净仓差额跟单，成交价格可能不同。",
                    "Follow the leader’s filled net position. Execution prices can differ.")
            else t("同步挂单、改价与撤单。各账户可能独立成交，请留意仓位偏差。",
                "Mirror working orders, changes and cancellations. Fills can differ between accounts."))
        }
        item {
            CopyBinding(t("主账户", "Leader"), "copy-master", draft.master, draft.symbol,
                choices.filter { it.account == draft.master || it.account !in used },
                changeAccount = { update(draft.copy(master = it, symbol = "")) },
                changeSymbol = { update(draft.copy(symbol = it)) })
            Spacer(Modifier.height(8.dp))
            Text(t("每个账户只能绑定一个组。请选择同一到期月份，并将合约加入对应通道的自选。",
                "Use an account in one group only. Match the expiry month and add the contracts to their watchlists."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
        }
        items(draft.legs, key = { it.key }) { leg ->
            val i = draft.legs.indexOf(leg)
            val eligible = choices.filter { (leader?.live != false || !it.live) && (it.account !in used || it.account == leg.account) }
            CopyLegEditor(leg, i, eligible, draft.legs.size > 1, remove = { update(draft.copy(legs = draft.legs - leg)) }) { replacement ->
                update(draft.copy(legs = draft.legs.map { if (it.key == leg.key) replacement else it }))
            }
        }
        item {
            TextButton({
                update(draft.copy(legs = draft.legs + CopyLegDraft()))
                scope.launch { list.animateScrollToItem(2 + draft.legs.size) }
            }, Modifier.testTag("copy-add-follower")) {
                Icon(AppIcons.AddCircle, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("添加跟随账户", "Add follower"))
            }
        }
    }
    DividerLine()
    Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(validated.exceptionOrNull()?.message ?: t("保存不会触发交易。", "Saving sends no orders."),
            Modifier.weight(1f).testTag("copy-validation"), style = MaterialTheme.typography.bodySmall,
            color = if (validated.isSuccess) c.Muted else c.Loss)
        OutlinedButton(cancel, Modifier.testTag("copy-cancel"), shape = MaterialTheme.shapes.small) { Text(t("取消", "Cancel")) }
        Button({ validated.getOrNull()?.let(save) }, Modifier.testTag("copy-save"), enabled = validated.isSuccess,
            colors = brandButtonColors(), shape = MaterialTheme.shapes.small) { Text(t("保存", "Save")) }
    }
}

@Composable
private fun CopyLegEditor(f: CopyLegDraft, i: Int, choices: List<CopyChoice>, removable: Boolean,
                          remove: () -> Unit, change: (CopyLegDraft) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-follower-$i"
    Surface(Modifier.fillMaxWidth().testTag(tag), shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, c.Border), color = c.Surface, contentColor = c.Ink) {
        Column(Modifier.padding(14.dp, 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t("跟随账户 ${i + 1}", "Follower ${i + 1}"), Modifier.weight(1f), color = c.Accent, style = MaterialTheme.typography.titleSmall)
                if (removable) TextButton(remove, Modifier.testTag("$tag-remove").height(32.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp)) { Text(t("移除", "Remove"), color = c.Loss) }
            }
            CopyBinding(t("交易账户", "Account"), tag, f.account, f.symbol, choices,
                { change(f.copy(account = it, symbol = "")) }, { change(f.copy(symbol = it)) })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CopyMenu(t("手数方式", "Sizing"), f.size, CopySize.entries, t::size, Modifier.weight(1.3f), "$tag-size") {
                    change(f.copy(size = it, value = ""))
                }
                if (f.size != CopySize.SAME && f.size != CopySize.CONTRACT) {
                    val label = when (f.size) {
                        CopySize.FIXED -> t("手数（张）", "Contracts")
                        CopySize.RATIO -> t("倍数", "Multiplier")
                        else -> t("风险金额（USD）", "Risk (USD)")
                    }
                    CopyInput(label, f.value, Modifier.weight(1f), "$tag-value", decimal = f.size != CopySize.FIXED) {
                        change(f.copy(value = it))
                    }
                }
                CopyInput(t("上限（张）", "Max contracts"), f.max, Modifier.weight(1f), "$tag-max") { change(f.copy(max = it)) }
                CopyMenu(t("止损止盈", "Protection"), f.protection, CopyProtection.entries, t::protection,
                    Modifier.weight(1.3f), "$tag-protection") { change(f.copy(protection = it)) }
            }
            if (f.protection == CopyProtection.INDEPENDENT) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CopyInput(t("止损 Tick", "Stop ticks"), f.stop, Modifier.weight(1f), "$tag-sl") { change(f.copy(stop = it)) }
                    CopyInput(t("止盈 Tick（0 关闭）", "Target ticks (0 = off)"), f.target, Modifier.weight(1f), "$tag-tp") { change(f.copy(target = it)) }
                }
            }
            if (f.protection != CopyProtection.INDEPENDENT) {
                Text(t("主账户需有止损。5 秒内未收到止损回报时，将暂停此账户跟单。",
                    "A leader stop is required. Copying pauses for this follower if the stop is missing after 5 seconds."),
                    color = c.Muted, style = MaterialTheme.typography.bodySmall)
            }
            val note = when (f.size) {
                CopySize.RISK -> t("按止损距离估算张数。滑点及手续费可能使实际亏损大于预算。",
                    "Size uses stop distance. Slippage and fees may increase actual losses.")
                CopySize.RATIO -> t("按主账户净仓乘倍数，向零取整。", "Multiply the leader’s net position and round toward zero.")
                CopySize.CONTRACT -> t("按合约每 Tick 价值换算张数，向零取整。", "Convert by tick value and round toward zero.")
                CopySize.FIXED -> t("主账户有仓位时，目标为固定张数。", "Target a fixed position while the leader has exposure.")
                CopySize.SAME -> null
            }
            if (note != null) Text(note, color = c.Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun CopyInput(label: String, value: String, modifier: Modifier, tag: String,
                      number: Boolean = true, decimal: Boolean = false, edit: (String) -> Unit) {
    OutlinedTextField(value, { s ->
        if (!number) {
            if (s.length <= 48) edit(s)
        } else if (s.length <= 16 && s.all { it in '0'..'9' || (decimal && it == '.') } && s.count { it == '.' } <= 1) edit(s)
    }, modifier.testTag(tag), singleLine = true, label = { Text(label, maxLines = 1) },
        shape = MaterialTheme.shapes.small, textStyle = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun CopyBinding(label: String, tag: String, account: CopyAccount?, symbol: String, choices: List<CopyChoice>,
                        changeAccount: (CopyAccount) -> Unit, changeSymbol: (String) -> Unit) {
    val t = copyWords()
    val selected = choices.find { it.account == account }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CopySearch(label, choices, selected?.let(t::account) ?: account?.let { "${it.account} · " + t("不可用", "Unavailable") },
            t::account, Modifier.weight(1.7f), "$tag-account",
            t("没有可用账户，请检查登录、组绑定及实盘权限。", "Check login, group membership and live permissions.")) {
            if (it.account != account) changeAccount(it.account)
        }
        CopySearch(t("到期合约", "Dated contract"), selected?.symbols.orEmpty(), symbol.ifBlank { null }, { it },
            Modifier.weight(1f), "$tag-symbol", t("请先选择账户并加载到期合约。", "Choose an account and load a dated contract."), changeSymbol)
    }
}

@Composable
private fun ChoiceButton(label: String, value: String?, modifier: Modifier, tag: String, open: () -> Unit) {
    val c = TradingColors
    Surface(onClick = open, modifier = modifier.testTag(tag), shape = MaterialTheme.shapes.small,
        color = c.Surface, contentColor = c.Ink, border = BorderStroke(1.dp, c.Border)) {
        Row(Modifier.heightIn(min = 54.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = c.Muted)
                Text(value ?: reviewText("请选择", "Select"), style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                    color = if (value == null) c.Muted else c.Ink, overflow = TextOverflow.Ellipsis)
            }
            Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp), tint = c.Muted)
        }
    }
}

@Composable
private fun <T> CopyMenu(label: String, selected: T, options: List<T>, name: (T) -> String, modifier: Modifier, tag: String, choose: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        ChoiceButton(label, name(selected), Modifier.fillMaxWidth(), tag) { open = true }
        DropdownMenu(open, { open = false }) {
            options.forEach { option ->
                DropdownMenuItem({ Text(name(option)) }, { open = false; choose(option) }, Modifier.testTag("$tag-$option"))
            }
        }
    }
}

@Composable
private fun <T> CopySearch(label: String, options: List<T>, value: String?, name: (T) -> String,
                           modifier: Modifier, tag: String, empty: String, choose: (T) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    ChoiceButton(label, value, modifier, tag) { open = true }
    if (!open) return
    var query by remember { mutableStateOf("") }
    val matches = options.filter { name(it).contains(query.trim(), ignoreCase = true) }
    Dialog({ open = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 500.dp).heightIn(max = 490.dp).fillMaxSize(),
            shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, c.Border), color = c.Surface, contentColor = c.Ink) {
            Column {
                PanelHeader(label) { ActionIcon(AppIcons.Close, t("关闭", "Close")) { open = false } }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 14.dp).testTag("$tag-search"),
                    placeholder = { Text(t("搜索", "Search")) }, singleLine = true, leadingIcon = { Icon(AppIcons.Search, null) })
                Spacer(Modifier.height(8.dp))
                if (matches.isEmpty()) Text(if (options.isEmpty()) empty else t("没有匹配项", "No matches"), Modifier.padding(16.dp))
                key(query) {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(matches) { option ->
                            Text(name(option), Modifier.fillMaxWidth().clickable { open = false; choose(option) }
                                .padding(18.dp, 12.dp), style = MaterialTheme.typography.bodyMedium, color = c.Ink)
                            DividerLine()
                        }
                    }
                }
            }
        }
    }
}
