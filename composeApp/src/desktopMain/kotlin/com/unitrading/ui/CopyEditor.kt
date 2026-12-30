package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.unit.*
import androidx.compose.ui.text.font.FontWeight
import com.unitrading.app.*
import com.unitrading.broker.Instrument
import kotlinx.coroutines.launch
import java.util.UUID

/** Keep partial edits as text. A blank or malformed number must never silently restore an old quantity. */
internal data class CopyLegDraft(
    val account: CopyAccount? = null,
    val size: CopySize = CopySize.SAME,
    val value: String = "",
    // Only older groups have a second, per-follower ceiling. Preserve it until explicitly removed.
    val max: String? = null,
    val key: String = UUID.randomUUID().toString(),
) {
    constructor(f: CopyFollower) : this(f.account, f.size,
        if (f.size.supported) f.value.toBigDecimal().stripTrailingZeros().toPlainString() else "",
        f.maxContracts.takeIf { it < COPY_QTY_CEILING }?.toString())

    fun follower(t: CopyWords, paused: Boolean): CopyFollower {
        val amount = when (size) {
            CopySize.SAME -> 1.0
            CopySize.RATIO -> requireNotNull(value.toBigDecimalOrNull()?.takeIf {
                it >= java.math.BigDecimal.ONE && it <= java.math.BigDecimal("1000000")
            }?.toDouble()) { t("复制倍数须为 1 至 1000000", "Enter a multiple from 1 to 1000000") }
            else -> throw IllegalArgumentException(t("请重新选择手数方式", "Choose a new sizing method"))
        }
        return CopyFollower(requireNotNull(account) { t("请选择跟随账户", "Choose a follower") }, COPY_AUTO, size,
            amount ?: 0.0, if (max == null) COPY_QTY_CEILING else max.toIntOrNull() ?: 0, paused = paused)
    }
}

internal data class CopyDraft(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val master: CopyAccount? = null,
    val legs: List<CopyLegDraft> = listOf(CopyLegDraft()),
    val needsReview: Boolean = false,
    val confirmed: Boolean = false,
    val paused: Set<CopyAccount> = emptySet(),
    val requireStop: Boolean = false,
    val maxDelayMs: String = "2000",
    val maxDriftTicks: String = "4",
) {
    constructor(g: CopyGroup) : this(g.id, g.name, g.master, g.followers.map(::CopyLegDraft), g.needsReview,
        paused = g.followers.filter { it.paused }.mapTo(mutableSetOf()) { it.account }, requireStop = g.requireStop,
        maxDelayMs = g.maxDelayMs.toString(), maxDriftTicks = g.maxDriftTicks.toString())

    fun group(view: CopyView, t: CopyWords): CopyGroup {
        require(!needsReview || confirmed) { t("请确认新的复制规则", "Confirm the new copy rules") }
        val leader = requireNotNull(master) { t("请选择主账户", "Choose a leader") }
        val delay = requireNotNull(maxDelayMs.toIntOrNull()?.takeIf { it in COPY_DELAY_RANGE }) {
            t("延迟上限为 100 至 10000 毫秒", "Enter a delay from 100 to 10,000 ms")
        }
        val drift = requireNotNull(maxDriftTicks.toIntOrNull()?.takeIf { it in COPY_DRIFT_RANGE }) {
            t("报价偏离上限为 0 至 100 跳", "Enter a drift limit from 0 to 100 ticks")
        }
        val group = CopyGroup(id, name.trim(), leader, COPY_AUTO, legs.map { it.follower(t, it.account in paused) },
            requireStop = requireStop, maxDelayMs = delay, maxDriftTicks = drift)
        group.validate(view.groups)
        require(id !in view.active) { t("请先暂停此组", "Pause the group first") }
        fun ready(key: CopyAccount): CopyChoice {
            val account = requireNotNull(view.accounts.find { it.account == key && it.ready }) {
                t("请检查账户连接", "Check account connections")
            }
            require(!account.blocked) { t("账户已冻结或暂不可用，请检查交易风控。", "Check the account freeze and risk settings.") }
            return account
        }
        val source = ready(leader)
        for (leg in group.followers) {
            // Offline, already-paused members can stay in their old group. They cannot be added offline.
            if (leg.paused && view.accounts.none { it.account == leg.account } &&
                view.groups.find { it.id == id }?.followers?.any { it.account == leg.account && it.paused } == true) continue
            val dest = ready(leg.account)
            require(!dest.conflict) { t("跟随账户已开启交易风控，请移除该账户或先关闭风控。",
                "Remove this follower or turn off its trading risk rules first.") }
            require(source.live || !dest.live) { t("实盘账户不能复制模拟账户的交易", "A simulated account cannot lead a live account") }
        }
        return group
    }
}

@Composable
internal fun ColumnScope.CopyEditor(draft: CopyDraft, view: CopyView, update: (CopyDraft) -> Unit,
                                    cancel: () -> Unit, save: (CopyGroup) -> Unit, wide: Boolean = false) {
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
    @Composable fun groupName() {
        AlertInput(if (wide) t("复制组名称", "Group name") else t("组名", "Group name"), "copy-name", draft.name, Modifier.fillMaxWidth(), labelAction = {
            Text(t("成交复制", "On fill"), Modifier.testTag("copy-fill-only"),
                style = MaterialTheme.typography.labelLarge, color = c.Accent)
        }) {
            if (it.length <= 48) update(draft.copy(name = it))
        }
    }
    @Composable fun masterAccount() {
        CopyAccountField("copy-master", draft.master, choices.filter { it.account == draft.master || it.account !in used },
            follower = false) { update(draft.copy(master = it)) }
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("copy-editor"), state = list,
        contentPadding = PaddingValues(if (wide) 22.dp else 14.dp, 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            if (draft.needsReview) {
                AlertNote(t("旧规则已停用。启动时选定合约，仅跟随所选合约及同月配对合约的成交。止盈止损跟随主账户价格，请核对手数和止损要求。",
                    "Previous rules are disabled. Choose the contract at startup. Only fills in this contract and its same-month counterpart are copied. Stops and targets use the leader’s prices. Check sizing and the stop requirement."),
                    icon = AppIcons.ErrorOutline, tint = c.Caution)
                AlertCheck(t("已确认新规则", "I confirm the new rules"), "copy-accept-rules", draft.confirmed) {
                    update(draft.copy(confirmed = it))
                }
                Spacer(Modifier.height(8.dp))
            }
            if (wide) {
                CopySettingPair({ groupName() }, {
                    Text(t("主账户", "Leader"), color = c.Muted, fontSize = 12.sp, lineHeight = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    masterAccount()
                })
                Spacer(Modifier.height(13.dp))
                CopySettingScope(view.trialSetups[draft.id], true)
            } else groupName()
            Spacer(Modifier.height(6.dp))
            Text(t("主账户的入场挂单不会同步。成交后才按净仓跟随，成交价可能不同。",
                "Working entry orders are not copied. Followers track the leader’s net position after fills. Fill prices may differ."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
        }
        item {
            if (!wide) {
                DividerLine()
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(t("主账户", "Leader"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(t("仅跟随同品种、同到期月", "Same product and expiry only"), color = c.Muted,
                        style = MaterialTheme.typography.bodySmall)
                }
                masterAccount()
            }
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("止盈止损", "Targets and stops"), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium, color = c.Ink)
                Text(t("跟随价格", "Same price"), Modifier.testTag("copy-price-protection"),
                    style = MaterialTheme.typography.labelLarge, color = c.Accent)
            }
            AlertCheck(t("必须设置止损才复制", "Require a stop to copy entries"), "copy-require-stop", draft.requireStop) {
                update(draft.copy(requireStop = it))
            }
            Text(t.stopRule(draft.requireStop), Modifier.testTag("copy-stop-note"),
                color = if (draft.requireStop) c.Muted else c.Caution, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AlertInput(t("延迟上限（毫秒）", "Max delay (ms)"), "copy-delay-ms", draft.maxDelayMs, Modifier.weight(1f), numeric = true) {
                    if (it.length <= 5 && it.all(Char::isDigit)) update(draft.copy(maxDelayMs = it))
                }
                AlertInput(t("偏离上限（跳）", "Max drift (ticks)"), "copy-drift-ticks", draft.maxDriftTicks, Modifier.weight(1f), numeric = true) {
                    if (it.length <= 3 && it.all(Char::isDigit)) update(draft.copy(maxDriftTicks = it))
                }
            }
            Text(t("仅限制开仓和加仓。按主账户本次成交均价和最后成交价核对，超限不追单。",
                "Entry and add-on orders are skipped if late or too far from the latest fill or weighted average."),
                Modifier.padding(top = 4.dp), color = c.Muted, style = MaterialTheme.typography.bodySmall)
        }
        items(draft.legs, key = { it.key }) { leg ->
            val i = draft.legs.indexOf(leg)
            val eligible = choices.filter { (leader?.live != false || !it.live) && (it.account !in used || it.account == leg.account) }
            val nextLeader = eligible.find { it.account == leg.account }
            val canSwap = leader != null && !leader.blocked && !leader.conflict &&
                nextLeader != null && !nextLeader.blocked && (nextLeader.live || !leader.live) &&
                leg.account !in draft.paused && leg.size.supported
            CopyLegEditor(leg, i, eligible, leg.account in draft.paused, draft.legs.size > 1, wide,
                swap = if (!canSwap) null else ({
                    // Roles change only in the draft. Never transfer an account's ratio/ceiling to its replacement.
                    update(draft.copy(master = leg.account, legs = draft.legs.map {
                        if (it.key == leg.key) CopyLegDraft(account = draft.master, key = leg.key) else it
                    }))
                }), remove = { update(draft.copy(legs = draft.legs - leg)) }) { replacement ->
                update(draft.copy(legs = draft.legs.map { if (it.key == leg.key) replacement else it }))
            }
        }
        item {
            OutlinedButton({
                update(draft.copy(legs = draft.legs + CopyLegDraft()))
                scope.launch { list.animateScrollToItem(2 + draft.legs.size) }
            }, Modifier.fillMaxWidth().testTag("copy-add-follower"), shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, c.Border)) {
                Icon(AppIcons.Add, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(t("添加跟随账户", "Add follower"))
            }
            Spacer(Modifier.height(8.dp))
            AlertNote(t("启动或恢复时，主账户须空仓，可保留复制范围内且未超额度的入场挂单。参与复制的跟随账户须空仓且无挂单。",
                "To start or resume, the leader must be flat but may keep in-scope entry orders within the group limit. Participating followers must be flat with no working orders."))
            Spacer(Modifier.height(8.dp))
            AlertNote(t("每个账户仅可加入一组。冻结期间不能加入。跟随账户须先关闭交易风控，移出组前不能开启风控或手动开仓、加仓和反手。",
                "One group per account. Frozen accounts cannot join. Disable trading risk rules before joining as a follower. Until removed, followers cannot enable those rules or manually open, add or reverse."))
        }
    }
    DividerLine()
    Column(Modifier.fillMaxWidth().padding(14.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(validated.exceptionOrNull()?.message ?: t("保存后需手动启动。", "Start manually after saving."),
            Modifier.fillMaxWidth().testTag("copy-validation"), style = MaterialTheme.typography.bodySmall,
            color = if (validated.isSuccess) c.Muted else c.Loss)
        DialogActions {
            DialogCancelButton(cancel, Modifier.testTag("copy-cancel")) { Text(t("取消", "Cancel")) }
            DialogActionButton({ validated.getOrNull()?.let(save) }, Modifier.testTag("copy-save"),
                enabled = validated.isSuccess) { Text(t("保存", "Save")) }
        }
    }
}

@Composable
private fun CopyLegEditor(f: CopyLegDraft, i: Int, choices: List<CopyChoice>, paused: Boolean, removable: Boolean, wide: Boolean,
                          swap: (() -> Unit)?, remove: () -> Unit, change: (CopyLegDraft) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-follower-$i"
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DividerLine()
        Row(Modifier.heightIn(min = 26.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(t("跟随账户 ${i + 1}", "Follower ${i + 1}"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold)
            if (paused) StatusBadge(t("已暂停", "Paused"), c.Caution)
            if (swap != null) TextButton(swap, Modifier.testTag("$tag-swap").height(28.dp),
                contentPadding = PaddingValues(horizontal = 6.dp)) { Text(t("设为主账户", "Make leader"), color = c.Accent) }
            if (removable) TextButton(remove, Modifier.testTag("$tag-remove").height(28.dp),
                contentPadding = PaddingValues(horizontal = 8.dp)) { Text(t("移除", "Remove"), color = c.Loss) }
        }
        @Composable fun account() {
            CopyAccountField(tag, f.account, choices, follower = true) { change(f.copy(account = it, max = null)) }
        }
        @Composable fun sizing() {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CopySelect(t("手数方式", "Sizing"), "$tag-size", f.size, CopySize.entries.filter { it.supported }, t::size,
                    Modifier.weight(1f)) { if (f.size != it) change(f.copy(size = it, value = "")) }
                if (f.size == CopySize.RATIO) CopyNumber(t("倍数", "Multiple"), f.value,
                    Modifier.weight(1f), "$tag-value") { change(f.copy(value = it)) }
            }
        }
        if (wide) CopySettingPair({
            Text(t("交易账户", "Trading account"), color = c.Muted, fontSize = 12.sp, lineHeight = 19.sp)
            Spacer(Modifier.height(6.dp))
            account()
        }, { sizing() }) else {
            account()
            sizing()
        }
        if (f.size == CopySize.RATIO) Text(t("倍数至少为 1。按主账户净仓乘倍数，向零取整。",
            "Minimum 1×. Multiply the leader’s net position and round toward zero."), color = c.Muted, style = MaterialTheme.typography.bodySmall)
        if (f.max != null) {
            AlertInput(t("原复制上限（张）", "Previous follower cap"), "$tag-max", f.max, numeric = true,
                labelAction = {
                    TextButton({ change(f.copy(max = null)) }, Modifier.testTag("$tag-auto").height(28.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)) { Text(t("改用账户额度", "Use account limit")) }
                }) { if (it.length <= 5 && it.all { ch -> ch in '0'..'9' }) change(f.copy(max = it)) }
        }
    }
}

@Composable
private fun CopyNumber(label: String, value: String, modifier: Modifier, tag: String, edit: (String) -> Unit) {
    AlertInput(label, tag, value, modifier, numeric = true) { s ->
        if (s.length <= 16 && s.all { it in '0'..'9' || it == '.' } && s.count { it == '.' } <= 1) edit(s)
    }
}

@Composable
private fun CopyAccountField(tag: String, account: CopyAccount?, choices: List<CopyChoice>, follower: Boolean,
                             change: (CopyAccount) -> Unit) {
    val t = copyWords()
    val selected = choices.find { it.account == account }
    val fieldTag = "$tag-account"
    CopyFieldMenu(fieldTag, t("选择交易账户", "Choose account"), field = {
        if (account == null) Text(t("选择交易账户", "Choose account"), color = TradingColors.Muted,
            style = MaterialTheme.typography.bodyMedium)
        else CopyIdentity(account, selected, follower, showRole = false)
    }) { close ->
        var query by remember { mutableStateOf("") }
        val c = TradingColors
        val matches = choices.filter { t.account(it).contains(query.trim(), ignoreCase = true) }
        CopyMenuSearch(fieldTag, query, t("搜索别名或账号", "Search by alias or ID")) { query = it }
        if (matches.isEmpty()) Text(if (choices.isEmpty())
            t("没有可用账户，请检查登录、组绑定及实盘权限。", "Check login, group membership and live permissions.")
            else t("没有匹配项", "No matches"), Modifier.padding(12.dp), color = c.Muted, style = MaterialTheme.typography.bodyMedium)
        key(query) {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                items(matches) { item ->
                    CopyOption(item.account == account, Modifier.testTag("$fieldTag-${item.account.broker}-${item.account.account}"), {
                        close()
                        if (item.account != account) change(item.account)
                    }, enabled = !item.blocked && (!follower || !item.conflict)) {
                        CopyIdentity(item.account, item, follower, showRole = false)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CopyMenuSearch(tag: String, query: String, hint: String, change: (String) -> Unit) {
    val c = TradingColors
    Row(Modifier.fillMaxWidth().padding(4.dp).background(alertFill, MaterialTheme.shapes.small)
        .heightIn(min = 36.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(AppIcons.Search, null, Modifier.size(17.dp), c.Muted)
        BasicTextField(query, { change(it.take(96)) }, Modifier.weight(1f).testTag("$tag-search"),
            singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink),
            cursorBrush = SolidColor(c.Accent), decorationBox = { input ->
                Box {
                    if (query.isEmpty()) Text(hint, color = c.Muted, style = MaterialTheme.typography.bodyMedium)
                    input()
                }
            })
    }
}

internal fun String.copyRatio() = toIntOrNull()?.takeIf { it in 1..100 }

@Composable
internal fun CopyRatioField(account: CopyAccount, value: String, applyAll: (() -> Unit)? = null,
                            change: (String) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val valid = value.copyRatio() != null
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("1 Mini =", color = c.Ink, style = MaterialTheme.typography.bodyMedium)
            BasicTextField(value, { if (it.length <= 3 && it.all { ch -> ch in '0'..'9' }) change(it) },
                Modifier.testTag("copy-trial-ratio-${account.broker}-${account.account}")
                    .semantics { contentDescription = "${account.account} Mini / Micro" }
                    .width(72.dp).clip(AlertShape).background(alertFill)
                    .border(1.dp, if (value.isNotEmpty() && !valid) c.Loss else alertBorder, AlertShape).padding(8.dp),
                singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink, textAlign = TextAlign.Center),
                cursorBrush = SolidColor(c.Accent), decorationBox = { field ->
                    Box(contentAlignment = Alignment.Center) {
                        if (value.isEmpty()) Text("1–100", color = c.Muted, style = MaterialTheme.typography.bodySmall)
                        field()
                    }
                })
            Text("Micro", color = c.Ink, style = MaterialTheme.typography.bodyMedium)
            if (applyAll != null) {
                Spacer(Modifier.weight(1f))
                TextButton(applyAll, Modifier.testTag("copy-trial-apply-all"), enabled = valid,
                    contentPadding = PaddingValues(4.dp)) { Text(t("应用到全部账户", "Apply to all")) }
            }
        }
        if (value.isNotEmpty() && !valid) Text(t("请输入 1 至 100 的整数", "Enter a whole number from 1 to 100"),
            color = c.Loss, style = MaterialTheme.typography.bodySmall)
    }
}

/** Dated contracts and confirmed continuous aliases from the reviewed leader. Search is local. */
@Composable
internal fun CopyTrialContractField(contracts: List<Instrument>, selected: List<Instrument>,
                                    clear: () -> Unit, choose: (Instrument) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-trial-contract"
    val title = t("复制及试算合约 · 可多选", "Copy and trial contracts · Select one or more")
    val count = t("已选 ${selected.size} 项", "${selected.size} selected")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AlertLabel(title)
        CopyFieldMenu(tag, title, multiple = true, field = {
            when (selected.size) {
                0 -> Text(t("选择连续合约或到期合约", "Choose a continuous or dated contract"),
                    color = c.Muted, style = MaterialTheme.typography.bodyMedium)
                1 -> TrialContractName(selected.first())
                else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusBadge(count, c.Accent)
                    Text(selected.joinToString("  ·  ") { if (it.isContinuous) "${it.symbol} → ${it.executionSymbol}" else it.symbol },
                        Modifier.weight(1f), color = c.Ink, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }) { close ->
            var query by remember { mutableStateOf("") }
            val matches = remember(contracts, query) { marketSearchResults(contracts, query) }
            CopyMenuSearch(tag, query, t("搜索合约代码或名称", "Search symbol or name")) { query = it }
            if (matches.isEmpty()) Text(t("没有匹配的合约。连续合约需先绑定可交易月份。",
                "No matches. A continuous symbol needs a confirmed trading month."),
                Modifier.padding(12.dp), color = c.Muted, style = MaterialTheme.typography.bodyMedium)
            key(query) {
                LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                    items(matches, key = { it.symbol }) { spec ->
                        val checked = spec in selected
                        Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).clip(MaterialTheme.shapes.small)
                            .menuFeedback(active = checked)
                            .testTag("$tag-${spec.symbol}").toggleable(checked, role = Role.Checkbox) { choose(spec) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Checkbox(checked, onCheckedChange = null, modifier = Modifier.size(18.dp),
                                colors = CheckboxDefaults.colors(checkedColor = c.Accent, uncheckedColor = c.Muted))
                            TrialContractName(spec)
                        }
                    }
                }
            }
            DividerLine()
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(count, Modifier.weight(1f), color = c.Muted, style = MaterialTheme.typography.bodySmall)
                TextButton(clear, Modifier.testTag("$tag-clear"), enabled = selected.isNotEmpty(),
                    shape = dialogButtonShape, colors = ButtonDefaults.textButtonColors(contentColor = c.Loss)) {
                    Text(t("清空", "Clear"))
                }
                DialogActionButton(close, Modifier.testTag("$tag-done")) { Text(t("完成", "Done")) }
            }
        }
        if (contracts.isEmpty()) Text(t("请先在主账户加载到期合约或确认连续合约绑定。",
            "Load a dated contract or confirm a continuous binding on the leader first."), color = c.Caution, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TrialContractName(spec: Instrument) {
    val c = TradingColors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(spec.symbol, style = MaterialTheme.typography.bodyMedium, color = c.Ink, fontWeight = FontWeight.SemiBold)
        if (spec.isContinuous) {
            StatusBadge(copyWords()("连续", "Continuous"), c.Accent)
            Spacer(Modifier.weight(1f))
            Text("→  ${spec.executionSymbol}", style = MaterialTheme.typography.bodyMedium,
                color = c.Accent, fontWeight = FontWeight.SemiBold)
        } else if (spec.name != spec.symbol) Text(spec.name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = c.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!spec.isContinuous) spec.futures?.expirationDate?.let { Text(it.toString(), color = c.Muted, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
internal fun <T> CopySelect(title: String, tag: String, selected: T, items: List<T>, label: (T) -> String,
                            modifier: Modifier, choose: (T) -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AlertLabel(title)
        CopyFieldMenu(tag, title, field = {
            Text(label(selected), style = MaterialTheme.typography.bodyMedium,
                color = if (selected in items) TradingColors.Ink else TradingColors.Loss, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }) { close ->
            LazyColumn(Modifier.fillMaxWidth()) {
                items(items) { item ->
                    CopyOption(selected == item, Modifier.testTag("$tag-$item"), { close(); choose(item) }) {
                        Text(label(item), style = MaterialTheme.typography.bodyMedium,
                            color = if (selected == item) TradingColors.Accent else TradingColors.Ink)
                    }
                }
            }
        }
    }
}

@Composable
private fun CopyOption(selected: Boolean, modifier: Modifier, select: () -> Unit, enabled: Boolean = true,
                       content: @Composable () -> Unit) {
    val c = TradingColors
    Row(modifier.fillMaxWidth().heightIn(min = 36.dp).clip(MaterialTheme.shapes.small)
        .menuFeedback(active = selected, enabled = enabled)
        .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = select).padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { content() }
        if (selected) Icon(AppIcons.Check, null, Modifier.size(16.dp), c.Accent)
    }
}

/** The visible menu follows the field width as the user resizes the dock. Leave room for the shadow on both sides. */
@Composable
private fun CopyFieldMenu(tag: String, title: String, multiple: Boolean = false, field: @Composable () -> Unit,
                          menu: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }) {
        Row(Modifier.fillMaxWidth().heightIn(min = 42.dp).clip(AlertShape).background(alertFill)
            .border(1.dp, if (open) c.Accent else alertBorder, AlertShape).testTag(tag)
            .semantics { contentDescription = title }.clickable(role = Role.Button) { open = true }
            .padding(11.dp, 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { field() }
            Icon(if (open) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(18.dp),
                tint = if (open) c.Accent else c.Muted)
        }
        if (open && width > 0) {
            val fieldWidth = with(LocalDensity.current) { width.toDp() }
            Popup(CopyMenuPosition, { open = false }, PopupProperties(focusable = true)) {
                Surface(Modifier.padding(4.dp).width(fieldWidth).heightIn(max = 348.dp).testTag("$tag-menu"),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, c.Border), color = c.Surface,
                    contentColor = c.Ink, shadowElevation = 8.dp) {
                    Column(Modifier.fillMaxWidth().padding(4.dp)
                        .then(if (multiple) Modifier else Modifier.selectableGroup())) { menu { open = false } }
                }
            }
        }
    }
}

private object CopyMenuPosition : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                   popupContentSize: IntSize): IntOffset {
        val width = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val height = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val left = anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2
        val below = anchorBounds.bottom
        val above = anchorBounds.top - popupContentSize.height
        return IntOffset(left.coerceIn(0, width), when {
            below <= height -> below
            above >= 0 -> above
            else -> below.coerceIn(0, height)
        })
    }
}
