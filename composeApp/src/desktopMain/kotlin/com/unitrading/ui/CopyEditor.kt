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
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.unit.*
import androidx.compose.ui.text.font.FontWeight
import com.unitrading.app.*
import kotlinx.coroutines.launch
import java.util.UUID

/** Keep partial edits as text. A blank or malformed number must never silently restore an old quantity. */
internal data class CopyLegDraft(
    val account: CopyAccount? = null,
    val symbol: String = COPY_AUTO,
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
    val symbol: String = COPY_AUTO,
    val mode: CopyMode = CopyMode.FILL,
    val legs: List<CopyLegDraft> = listOf(CopyLegDraft()),
) {
    constructor(g: CopyGroup) : this(g.id, g.name, g.master, g.symbol, g.mode, g.followers.map(::CopyLegDraft))

    val automatic get() = symbol == COPY_AUTO

    fun matching(auto: Boolean): CopyDraft {
        if (auto == automatic) return this
        val reset = if (auto) COPY_AUTO else ""
        return copy(symbol = reset, legs = legs.map { it.copy(symbol = reset) })
    }

    fun group(view: CopyView, t: CopyWords): CopyGroup {
        val leader = requireNotNull(master) { t("请选择主账户", "Choose a leader") }
        val group = CopyGroup(id, name.trim(), leader, symbol, legs.map { it.follower(t) }, mode)
        group.validate(view.groups)
        require(id !in view.active) { t("请先暂停此组", "Pause the group first") }
        fun ready(key: CopyAccount, symbol: String) = requireNotNull(view.accounts.find {
            it.account == key && it.ready && (automatic || symbol in it.symbols)
        }) {
            if (automatic) t("请检查账户连接", "Check account connections")
            else t("请连接账户并选择已加载的到期合约", "Connect the account and choose a loaded dated contract")
        }
        val source = ready(leader, symbol)
        for (leg in group.followers) {
            val dest = ready(leg.account, leg.symbol)
            require(!dest.conflict) { t("跟随账户风控冲突，请检查金额保护和风险手数。", "Check follower brackets and risk sizing.") }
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
        contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AlertInput(t("组名", "Group name"), "copy-name", draft.name, Modifier.weight(1f)) {
                    if (it.length <= 48) update(draft.copy(name = it))
                }
                Column(Modifier.weight(1.52f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AlertLabel(t("跟单方式", "Copy mode"))
                    SegmentedChoice(CopyMode.entries, draft.mode, t::mode, { "copy-mode-${it.name}" },
                        { update(draft.copy(mode = it)) }, Modifier.fillMaxWidth(), height = 42.dp)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(if (draft.mode == CopyMode.FILL)
                t("按主账户成交后的净仓跟随，成交价可能不同。", "Follow filled net positions. Fill prices may differ.")
            else t("同步委托、改价与撤单。各账户可能独立成交。", "Mirror orders, changes and cancellations. Fills can differ."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
        }
        item {
            DividerLine()
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("主账户", "Leader"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                SegmentedChoice(listOf(true, false), draft.automatic,
                    { if (it) t("自动匹配", "Auto match") else t("指定合约", "Fixed") },
                    { if (it) "copy-auto" else "copy-fixed" }, { update(draft.matching(it)) },
                    Modifier.width(192.dp), height = 34.dp)
            }
            CopyAccountField("copy-master", draft.master, choices.filter { it.account == draft.master || it.account !in used },
                follower = false) { update(draft.copy(master = it, symbol = if (draft.automatic) COPY_AUTO else "")) }
            Spacer(Modifier.height(6.dp))
            if (draft.automatic) Text(t("跟随主账户新交易的到期合约，自动匹配品种和月份。", "Match the product and expiry of new leader trades."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
            else CopySymbolField("copy-master", leader, draft.symbol, Modifier.fillMaxWidth()) {
                update(draft.copy(symbol = it))
            }
        }
        items(draft.legs, key = { it.key }) { leg ->
            val i = draft.legs.indexOf(leg)
            val eligible = choices.filter { (leader?.live != false || !it.live) && (it.account !in used || it.account == leg.account) }
            CopyLegEditor(leg, i, eligible, draft.automatic, draft.legs.size > 1, remove = { update(draft.copy(legs = draft.legs - leg)) }) { replacement ->
                update(draft.copy(legs = draft.legs.map { if (it.key == leg.key) replacement else it }))
            }
        }
        item {
            OutlinedButton({
                update(draft.copy(legs = draft.legs + CopyLegDraft(symbol = if (draft.automatic) COPY_AUTO else "")))
                scope.launch { list.animateScrollToItem(2 + draft.legs.size) }
            }, Modifier.fillMaxWidth().testTag("copy-add-follower"), shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, c.Border)) {
                Icon(AppIcons.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("添加跟随账户", "Add follower"))
            }
            Spacer(Modifier.height(8.dp))
            AlertNote(t("每个账户仅可加入一组。跟随账户可开启限额和亏损冷静，金额保护或风险手数会与跟单冲突。",
                "One group per account. Followers can keep limits and loss cooldowns. Account brackets and risk sizing conflict with copying."))
        }
    }
    DividerLine()
    Row(Modifier.fillMaxWidth().padding(14.dp, 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(validated.exceptionOrNull()?.message ?: t("保存后需手动启动。", "Start manually after saving."),
            Modifier.weight(1f).testTag("copy-validation"), style = MaterialTheme.typography.bodySmall,
            color = if (validated.isSuccess) c.Muted else c.Loss)
        TextButton(cancel, Modifier.testTag("copy-cancel")) { Text(t("取消", "Cancel"), color = c.Muted) }
        Button({ validated.getOrNull()?.let(save) }, Modifier.testTag("copy-save"), enabled = validated.isSuccess,
            colors = brandButtonColors(), shape = MaterialTheme.shapes.small) { Text(t("保存", "Save")) }
    }
}

@Composable
private fun CopyLegEditor(f: CopyLegDraft, i: Int, choices: List<CopyChoice>, automatic: Boolean, removable: Boolean,
                          remove: () -> Unit, change: (CopyLegDraft) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-follower-$i"
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DividerLine()
        Row(Modifier.heightIn(min = 26.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(t("跟随账户 ${i + 1}", "Follower ${i + 1}"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold)
            if (removable) TextButton(remove, Modifier.testTag("$tag-remove").height(28.dp),
                contentPadding = PaddingValues(horizontal = 8.dp)) { Text(t("移除", "Remove"), color = c.Loss) }
        }
        CopyAccountField(tag, f.account, choices, follower = true) { change(f.copy(account = it, symbol = if (automatic) f.symbol else "")) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (automatic) AlertSelect(t("合约匹配", "Match"), "$tag-symbol", f.symbol,
                listOf(COPY_AUTO, COPY_MICRO, COPY_STANDARD), t::contract, Modifier.weight(1f)) { change(f.copy(symbol = it)) }
            else CopySymbolField(tag, choices.find { it.account == f.account }, f.symbol, Modifier.weight(1f)) { change(f.copy(symbol = it)) }
            AlertSelect(t("止损止盈", "Protection"), "$tag-protection", f.protection, CopyProtection.entries, t::protection,
                Modifier.weight(1f)) { change(f.copy(protection = it)) }
        }
        if (f.protection == CopyProtection.INDEPENDENT) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CopyNumber(t("止损 Tick", "Stop ticks"), f.stop, Modifier.weight(1f), "$tag-sl") { change(f.copy(stop = it)) }
                CopyNumber(t("止盈 Tick（0 关闭）", "Target ticks (0 = off)"), f.target, Modifier.weight(1f), "$tag-tp") { change(f.copy(target = it)) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            val needsValue = f.size != CopySize.SAME && f.size != CopySize.CONTRACT
            AlertSelect(t("手数方式", "Sizing"), "$tag-size", f.size, CopySize.entries, t::size,
                Modifier.weight(if (needsValue) 1.5f else 1f)) { if (f.size != it) change(f.copy(size = it, value = "")) }
            if (needsValue) {
                val label = when (f.size) {
                    CopySize.FIXED -> t("手数", "Qty")
                    CopySize.RATIO -> t("倍数", "Multiple")
                    else -> t("风险 USD", "Risk USD")
                }
                CopyNumber(label, f.value, Modifier.weight(1f), "$tag-value", decimal = f.size != CopySize.FIXED) { change(f.copy(value = it)) }
            }
            CopyNumber(t("上限（张）", "Max qty"), f.max, Modifier.weight(1f), "$tag-max") { change(f.copy(max = it)) }
        }
        if (f.protection != CopyProtection.INDEPENDENT)
            Text(t("主账户需设止损，5 秒内未收到止损回报将暂停此账户跟单。",
                "A leader stop is required. Copying pauses for this follower if the stop is missing after 5 seconds."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
        val note = when (f.size) {
            CopySize.RISK -> t("按止损距离估算张数。滑点及手续费可能使实际亏损大于预算。",
                "Size uses stop distance. Slippage and fees may increase actual losses.")
            CopySize.RATIO -> t("按主账户净仓乘倍数，向零取整。", "Multiply the leader’s net position and round toward zero.")
            CopySize.CONTRACT -> t("按合约每 Tick 价值换算张数，向零取整。", "Convert by tick value and round toward zero.")
            CopySize.FIXED -> t("主账户有仓位时，目标为固定张数。", "Target a fixed position while the leader has exposure.")
            CopySize.SAME -> if (f.symbol == COPY_MICRO || f.symbol == COPY_STANDARD)
                t("转换合约后张数不变，合约价值可能不同。", "Quantity stays the same. Contract values may differ.") else null
        }
        if (note != null) Text(note, color = c.Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun CopyNumber(label: String, value: String, modifier: Modifier, tag: String,
                       decimal: Boolean = false, edit: (String) -> Unit) {
    AlertInput(label, tag, value, modifier, numeric = true) { s ->
        if (s.length <= 16 && s.all { it in '0'..'9' || (decimal && it == '.') } && s.count { it == '.' } <= 1) edit(s)
    }
}

@Composable
private fun CopyAccountField(tag: String, account: CopyAccount?, choices: List<CopyChoice>, follower: Boolean,
                             change: (CopyAccount) -> Unit) {
    val t = copyWords()
    val selected = choices.find { it.account == account }
    CopySearch("$tag-account", choices, t::account, Modifier.fillMaxWidth(),
        t("没有可用账户，请检查登录、组绑定及实盘权限。", "Check login, group membership and live permissions."),
        { if (it.account != account) change(it.account) },
        field = {
            if (account == null) Text(t("选择交易账户", "Choose account"), color = TradingColors.Muted)
            else CopyIdentity(account, selected, follower, showRole = false)
        },
        option = { CopyIdentity(it.account, it, follower, showRole = false) })
}

@Composable
private fun CopySymbolField(tag: String, selected: CopyChoice?, symbol: String, modifier: Modifier, change: (String) -> Unit) {
    val t = copyWords()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AlertLabel(t("到期合约", "Dated contract"))
        CopySearch("$tag-symbol", selected?.symbols.orEmpty(), { it }, Modifier.fillMaxWidth(),
            t("请先选择账户并加载到期合约。", "Choose an account and load a dated contract."), change,
            field = {
                Text(symbol.ifBlank { t("请选择", "Select") }, style = MaterialTheme.typography.bodyMedium,
                    color = if (symbol.isBlank()) TradingColors.Muted else TradingColors.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }, option = { Text(it, style = MaterialTheme.typography.bodyMedium) })
    }
}

/** Keep the search list anchored inside the desktop window, including fields close to the lower right edge. */
private object CopyMenuPosition : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                   popupContentSize: IntSize): IntOffset {
        val width = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val height = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val below = anchorBounds.bottom
        val above = anchorBounds.top - popupContentSize.height
        return IntOffset(anchorBounds.left.coerceIn(0, width), when {
            below <= height -> below
            above >= 0 -> above
            else -> below.coerceIn(0, height)
        })
    }
}

@Composable
private fun <T> CopySearch(tag: String, options: List<T>, name: (T) -> String, modifier: Modifier, empty: String,
                           choose: (T) -> Unit, field: @Composable () -> Unit, option: @Composable (T) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Surface(onClick = { open = true }, modifier = Modifier.fillMaxWidth().testTag(tag), shape = AlertShape,
            color = alertFill, contentColor = c.Ink, border = BorderStroke(1.dp, if (open) c.Accent else alertBorder)) {
            Row(Modifier.heightIn(min = 42.dp).padding(11.dp, 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { field() }
                Icon(AppIcons.ExpandMore, null, Modifier.size(18.dp), tint = c.Muted)
            }
        }
        if (open) Popup(CopyMenuPosition, { open = false }, PopupProperties(focusable = true)) {
            var query by remember { mutableStateOf("") }
            val matches = options.filter { name(it).contains(query.trim(), ignoreCase = true) }
            Surface(Modifier.padding(4.dp).width(354.dp).heightIn(max = 348.dp),
                shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, c.Border), color = c.Surface,
                contentColor = c.Ink, shadowElevation = 5.dp) {
                Column {
                    OutlinedTextField(query, { query = it.take(96) }, Modifier.fillMaxWidth().padding(10.dp).testTag("$tag-search"),
                        placeholder = { Text(t("搜索", "Search")) }, singleLine = true, leadingIcon = { Icon(AppIcons.Search, null) })
                    if (matches.isEmpty()) Text(if (options.isEmpty()) empty else t("没有匹配项", "No matches"),
                        Modifier.padding(16.dp), color = c.Muted)
                    key(query) {
                        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                            items(matches) { item ->
                                DividerLine()
                                Column(Modifier.fillMaxWidth()
                                    .clickable { open = false; choose(item) }.padding(14.dp, 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)) { option(item) }
                            }
                        }
                    }
                }
            }
        }
    }
}
