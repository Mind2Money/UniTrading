package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.lazy.itemsIndexed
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
    val reserved = view.groups.filter { it.id != draft.id }.flatMap { it.members() }.toSet()
    val used = draft.legs.mapNotNull { it.account }.toSet() + listOfNotNull(draft.master)
    val choices = view.accounts.filter { it.ready && it.account !in reserved }
    val leader = choices.find { it.account == draft.master }
    val validated = runCatching { draft.group(view, t) }
    var batch by remember(draft.id) { mutableStateOf(false) }
    val gutter = if (wide) 22.dp else 14.dp
    if (batch) BatchFollowers(draft, view, { batch = false }) { added ->
        // A blank slot in a new group is a placeholder, not an extra follower.
        if (added.isNotEmpty()) {
            val kept = draft.legs.filter { it.account != null }
            update(draft.copy(legs = kept + added))
            scope.launch { list.scrollToItem(3 + kept.size) }
        }
        batch = false
    }
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("copy-editor"), state = list,
        contentPadding = PaddingValues(horizontal = gutter, vertical = 14.dp)) {
        item("leader") {
            if (draft.needsReview) {
                AlertNote(t("旧规则已停用。启动时选定合约，仅跟随所选合约及同月配对合约的成交。止盈止损跟随主账户价格，请核对手数和止损要求。",
                    "Review the new sizing and stop rules. Only fills in the selected contract and its same-month counterpart are copied."),
                    icon = AppIcons.ErrorOutline, tint = c.Caution)
                AlertCheck(t("已确认新规则", "I confirm the new rules"), "copy-accept-rules", draft.confirmed) {
                    update(draft.copy(confirmed = it))
                }
            }
            GroupSection(t("基本信息", "Group")) {
                Text(t.mode(), Modifier.testTag("copy-fill-only").background(c.copyTint, MaterialTheme.shapes.small)
                    .padding(8.dp, 3.dp), color = c.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
            EditorColumns(wide, {
                GroupInput(t("复制组名称", "Group name"), "copy-name", draft.name) {
                    if (it.length <= 48) update(draft.copy(name = it))
                }
                if (wide) GroupHint(t("仅跟随成交，入场挂单不会同步。", "Only fills are copied, not working entries."))
            }, {
                EditorLabel(t("主账户", "Leader"))
                CopyAccountField("copy-master", draft.master, choices.filter { it.account == draft.master || it.account !in used },
                    follower = false) { update(draft.copy(master = it)) }
            })
            if (!wide) GroupHint(t("仅跟随成交，入场挂单不会同步。", "Only fills are copied, not working entries."))
        }
        item("rules") {
            SectionRule()
            GroupSection(t("复制规则", "Copy rules")) {
                Text(t("止盈止损", "Exits"), color = c.Muted, fontSize = 12.sp)
                Text(t("跟随价格", "Same price"), Modifier.testTag("copy-price-protection").padding(start = 7.dp),
                    color = c.Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            EditorColumns(true, {
                GroupInput(t("延迟上限", "Maximum delay"), "copy-delay-ms", draft.maxDelayMs, t("毫秒", "ms")) {
                    if (it.length <= 5 && it.all(Char::isDigit)) update(draft.copy(maxDelayMs = it))
                }
            }, {
                GroupInput(t("偏离上限", "Maximum drift"), "copy-drift-ticks", draft.maxDriftTicks, t("跳", "ticks")) {
                    if (it.length <= 3 && it.all(Char::isDigit)) update(draft.copy(maxDriftTicks = it))
                }
            })
            GroupHint(t("仅限制开仓和加仓。按主账户成交均价和最后成交价核对，超限不追单。",
                "Delay and drift apply to entries and increases only. Fills beyond either limit are skipped."))
            Spacer(Modifier.height(5.dp))
            AlertCheck(t("必须设置止损才复制", "Require a stop to copy entries"), "copy-require-stop", draft.requireStop) {
                update(draft.copy(requireStop = it))
            }
            Row(Modifier.fillMaxWidth().testTag("copy-stop-note"), verticalAlignment = Alignment.CenterVertically) {
                val tint = if (draft.requireStop) c.Muted else c.Caution
                Icon(AppIcons.ErrorOutline, null, Modifier.size(15.dp), tint)
                Spacer(Modifier.width(7.dp))
                Text(t.stopRule(draft.requireStop), Modifier.weight(1f), color = tint, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
        item("followers") {
            SectionRule()
            GroupSection(t("跟随账户", "Followers"), draft.legs.count { it.account != null }) {
                GroupLink(t("批量添加", "Batch add"), "copy-batch") { batch = true }
                GroupLink(t("添加账户", "Add"), "copy-add-follower", add = true) {
                    update(draft.copy(legs = draft.legs + CopyLegDraft()))
                    scope.launch { list.scrollToItem(3 + draft.legs.size) }
                }
            }
        }
        itemsIndexed(draft.legs, key = { _, leg -> leg.key }) { i, leg ->
            val eligible = choices.filter { (leader?.live != false || !it.live) && (it.account !in used || it.account == leg.account) }
            val nextLeader = eligible.find { it.account == leg.account }
            val canSwap = leader != null && !leader.blocked && !leader.conflict &&
                nextLeader != null && !nextLeader.blocked && (nextLeader.live || !leader.live) &&
                leg.account !in draft.paused && leg.size.supported
            CopyLegEditor(leg, i, eligible, leg.account in draft.paused, draft.legs.size > 1, wide,
                swap = if (!canSwap) null else ({
                    update(draft.copy(master = leg.account, legs = draft.legs.map {
                        if (it.key == leg.key) CopyLegDraft(account = draft.master, key = leg.key) else it
                    }))
                }), remove = { update(draft.copy(legs = draft.legs - leg)) }) { replacement ->
                update(draft.copy(legs = draft.legs.map { if (it.key == leg.key) replacement else it }))
            }
        }
        item("conditions") {
            var expanded by remember(draft.id) { mutableStateOf(false) }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).clickable { expanded = !expanded }
                .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.ErrorOutline, null, Modifier.size(15.dp), c.Muted)
                Spacer(Modifier.width(6.dp))
                Text(t("启动条件与账户限制", "Start requirements and account restrictions"), Modifier.weight(1f),
                    color = c.Muted, fontSize = 12.sp)
                Icon(if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null, Modifier.size(17.dp), c.Muted)
            }
            if (expanded) {
                GroupHint(t("主账户须空仓，可保留范围内且未超额度的入场挂单。跟随账户须空仓且无挂单。成交后按净仓复制，成交价可能不同。",
                    "The leader must be flat but may keep eligible entry orders. Followers must be flat without orders. Fill prices may differ."))
                GroupHint(t("每个账户仅可加入一组。冻结期间不能加入。跟随账户须关闭交易风控，移出组前不能开启风控或手动开仓、加仓和反手。",
                    "One group per account. Frozen accounts cannot join. Follower risk rules and manual entries, increases and reversals are unavailable until removal."))
            }
        }
    }
    DividerLine()
    Column(Modifier.fillMaxWidth().padding(horizontal = gutter, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        validated.getOrNull()?.let { GroupCapacityStrip(view, it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(validated.exceptionOrNull()?.message ?: t("保存后需手动启动。", "Start manually after saving."),
                Modifier.weight(1f).testTag("copy-validation"), fontSize = 12.sp, lineHeight = 16.sp,
                color = if (validated.isSuccess) c.Muted else c.Loss)
            DialogCancelButton(cancel, Modifier.testTag("copy-cancel")) { Text(t("取消", "Cancel")) }
            DialogActionButton({ validated.getOrNull()?.let(save) }, Modifier.testTag("copy-save"),
                enabled = validated.isSuccess) { Text(t("保存", "Save")) }
        }
    }
}

@Composable
private fun GroupSection(title: String, count: Int? = null, actions: @Composable RowScope.() -> Unit) {
    val c = TradingColors
    Row(Modifier.fillMaxWidth().heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = c.Ink)
        if (count != null) {
            Spacer(Modifier.width(7.dp))
            CopyBadge(count.toString(), count = true)
        }
        Spacer(Modifier.weight(1f))
        actions()
    }
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun SectionRule() {
    Spacer(Modifier.height(16.dp))
    DividerLine()
    Spacer(Modifier.height(11.dp))
}

@Composable
private fun EditorLabel(title: String) {
    Text(title, Modifier.padding(bottom = 5.dp), color = TradingColors.Muted, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
private fun GroupHint(text: String) {
    Text(text, Modifier.padding(top = 5.dp), fontSize = 12.sp, lineHeight = 17.sp, color = TradingColors.Muted)
}

@Composable
private fun EditorColumns(wide: Boolean, left: @Composable ColumnScope.() -> Unit, right: @Composable ColumnScope.() -> Unit) {
    if (wide) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Column(Modifier.weight(1f), content = left)
        Column(Modifier.weight(1f), content = right)
    } else Column(Modifier.fillMaxWidth()) {
        left()
        Spacer(Modifier.height(9.dp))
        right()
    }
}

@Composable
private fun GroupLink(text: String, tag: String, add: Boolean = false, remove: Boolean = false, action: () -> Unit) {
    val c = TradingColors
    val tone = if (remove) c.Loss else c.Accent
    Row(Modifier.clip(MaterialTheme.shapes.small).then(if (add) Modifier.background(c.copyTint) else Modifier)
        .testTag(tag).clickable(role = Role.Button, onClick = action).padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (add) Icon(AppIcons.Add, null, Modifier.size(16.dp).padding(end = 2.dp), tone)
        Text(text, color = tone, fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun GroupInput(title: String, tag: String, value: String, suffix: String? = null, edit: (String) -> Unit) {
    val c = TradingColors
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    EditorLabel(title)
    BasicTextField(value, edit, Modifier.fillMaxWidth().testTag(tag).semantics { contentDescription = title },
        singleLine = true, interactionSource = interaction, cursorBrush = SolidColor(c.Accent),
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, color = c.Ink, fontFeatureSettings = "tnum"),
        decorationBox = { field ->
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).background(alertFill, AlertShape)
                .border(1.dp, if (focused) c.Accent else alertBorder, AlertShape)
                .padding(horizontal = 11.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { field() }
                if (suffix != null) Text(suffix, color = c.Muted, fontSize = 12.sp)
            }
        })
}

@Composable
private fun CopyLegEditor(f: CopyLegDraft, i: Int, choices: List<CopyChoice>, paused: Boolean, removable: Boolean, wide: Boolean,
                          swap: (() -> Unit)?, remove: () -> Unit, change: (CopyLegDraft) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-follower-$i"
    Column(Modifier.fillMaxWidth().testTag(tag)) {
        if (i > 0) SectionRule()
        EditorColumns(wide, {
            EditorLabel(if (i == 0 && !removable) t("交易账户", "Trading account")
                else t("跟随账户 ${i + 1}", "Follower ${i + 1}"))
            CopyAccountField(tag, f.account, choices, follower = true) { change(f.copy(account = it, max = null)) }
        }, {
            val ratio = f.size == CopySize.RATIO
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(if (ratio) 1.4f else 1f)) {
                    EditorLabel(t("手数方式", "Sizing"))
                    CopyFieldMenu("$tag-size", t("手数方式", "Sizing"), field = {
                        Text(t.size(f.size), color = if (f.size.supported) c.Ink else c.Loss, fontSize = 14.sp,
                            lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }) { close ->
                        for (size in CopySize.entries.filter { it.supported }) {
                            CopyOption(size == f.size, Modifier.testTag("$tag-size-$size"), {
                                close()
                                if (size != f.size) change(f.copy(size = size, value = ""))
                            }) { Text(t.size(size), fontSize = 13.sp, color = if (size == f.size) c.Accent else c.Ink) }
                        }
                    }
                }
                if (ratio) Column(Modifier.weight(1f)) {
                    GroupInput(t("倍数", "Ratio"), "$tag-value", f.value, "×") { s ->
                        if (s.length <= 16 && s.all { it in '0'..'9' || it == '.' } && s.count { it == '.' } <= 1) change(f.copy(value = s))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
                if (paused) CopyBadge(t("已暂停", "Paused"), c.Caution)
                Spacer(Modifier.weight(1f))
                if (swap != null) GroupLink(t("设为主账户", "Make leader"), "$tag-swap", action = swap)
                if (removable) GroupLink(t("移除", "Remove"), "$tag-remove", remove = true, action = remove)
            }
        })
        if (f.size == CopySize.RATIO) GroupHint(t("倍数至少为 1。按主账户净仓乘倍数，向零取整。",
            "Minimum 1×. Multiply the leader’s net position and round toward zero."))
        if (f.max != null) {
            AlertInput(t("原复制上限（张）", "Previous follower cap"), "$tag-max", f.max, numeric = true,
                labelAction = {
                    GroupLink(t("改用账户额度", "Use account limit"), "$tag-auto") { change(f.copy(max = null)) }
                }) { if (it.length <= 5 && it.all { ch -> ch in '0'..'9' }) change(f.copy(max = it)) }
        }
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
        else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            val c = TradingColors
            val mode = when {
                selected == null -> t("离线", "Offline")
                selected.live -> t("实盘", "Live")
                else -> t("模拟", "Sim")
            }
            CopyBadge(mode, if (selected?.live == false) c.Accent else c.Loss)
            Text(selected?.alias?.takeIf { it.isNotBlank() } ?: account.account, Modifier.weight(1f),
                color = c.Ink, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(copyBalance(selected?.balanceMicros), Modifier.semantics { contentDescription = t("余额", "Balance") }, color = c.Ink, fontSize = 13.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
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
    if (selected != null) {
        val denied = selected.blocked || (follower && selected.conflict)
        val risk = if (selected.blocked) t("冻结或受限", "Frozen or restricted") else
            t("风控 ", "Risk ") + selected.risk
        Text("${selected.login.ifBlank { selected.account.broker }} · ${selected.account.account}    $risk",
            Modifier.padding(top = 5.dp), color = if (denied) TradingColors.Loss else TradingColors.Muted,
            fontSize = 12.sp, lineHeight = 17.sp, maxLines = if (denied) 3 else 2, overflow = TextOverflow.Ellipsis)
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
internal fun CopyRatioField(account: CopyAccount, value: String, change: (String) -> Unit) {
    val c = TradingColors
    val valid = value.isBlank() || value.copyRatio() != null
    BasicTextField(value, { if (it.length <= 3 && it.all { ch -> ch in '0'..'9' }) change(it) },
        Modifier.testTag("copy-trial-ratio-${account.broker}-${account.account}")
            .semantics { contentDescription = "${account.account} Mini / Micro" }
            .width(76.dp).clip(AlertShape).background(alertFill)
            .border(1.dp, if (!valid) c.Loss else alertBorder, AlertShape).padding(8.dp),
        singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink, textAlign = TextAlign.Center),
        cursorBrush = SolidColor(c.Accent), decorationBox = { field ->
            Box(contentAlignment = Alignment.Center) {
                if (value.isEmpty()) Text("1–100", color = c.Muted, style = MaterialTheme.typography.bodySmall)
                field()
            }
        })
}

/** Dated contracts and confirmed continuous aliases from the reviewed leader. Search is local. */
@Composable
internal fun CopyTrialContractField(contracts: List<Instrument>, selected: List<Instrument>,
                                    clear: () -> Unit, choose: (Instrument) -> Unit) {
    val t = copyWords()
    val c = TradingColors
    val tag = "copy-trial-contract"
    val title = t("复制合约 · 可多选", "Contracts · Multiple selection")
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
        val editing = tag == "copy-master-account" || tag.startsWith("copy-follower-")
        Row(Modifier.fillMaxWidth().heightIn(min = if (editing) 40.dp else 42.dp).clip(AlertShape).background(alertFill)
            .border(1.dp, if (open) c.Accent else alertBorder, AlertShape).testTag(tag)
            .semantics { contentDescription = title }.clickable(role = Role.Button) { open = true }
            .padding(11.dp, if (editing) 6.dp else 8.dp), verticalAlignment = Alignment.CenterVertically,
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

@Composable
internal fun BatchFollowers(draft: CopyDraft, view: CopyView, dismiss: () -> Unit, apply: (List<CopyLegDraft>) -> Unit) {
    val c = TradingColors
    val t = copyWords()
    var query by remember { mutableStateOf("") }
    var ratio by remember { mutableStateOf("1") }
    var selected by remember(draft.id) { mutableStateOf(mapOf<CopyAccount, String>()) }
    val leader = view.accounts.find { it.account == draft.master }
    val others = view.groups.filter { it.id != draft.id }.flatMap { it.members() }.toSet()
    val used = draft.legs.mapNotNull { it.account }.toSet() + listOfNotNull(draft.master)
    fun reason(row: CopyChoice) = when {
        row.account in used -> t("已在本组", "Already in group")
        row.account in others -> t("已加入其他组", "In another group")
        !row.ready -> t("未连接", "Not connected")
        row.blocked || row.conflict -> t("冻结或受限", "Frozen or restricted")
        row.live && leader?.live == false -> t("不能跟随模拟账户", "Cannot follow a demo")
        else -> null
    }
    fun allowed(s: String) = s.toBigDecimalOrNull()?.let { it >= java.math.BigDecimal.ONE && it <= java.math.BigDecimal("1000000") } == true
    val valid = selected.isNotEmpty() && selected.all { (key, value) ->
        allowed(value) && view.accounts.any { it.account == key && reason(it) == null }
    }
    val shown = view.accounts.filter { "${it.alias} ${it.label} ${it.login} ${it.account.broker} ${it.account.account}".contains(query.trim(), true) }
    TradingFormDialog(onDismissRequest = dismiss, modifier = Modifier.testTag("copy-batch-dialog"),
        title = { Text(t("批量添加跟随账户", "Add followers")) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CopyMenuSearch("copy-batch", query, t("别名、通道或账号", "Alias, broker or account")) { query = it }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(ratio, { ratio = it.take(12) }, Modifier.weight(1f).testTag("copy-batch-ratio"),
                        label = { Text(t("复制倍数", "Multiplier")) }, singleLine = true, isError = !allowed(ratio))
                    TextButton({ selected = selected.mapValues { ratio } }, enabled = allowed(ratio) && selected.isNotEmpty()) {
                        Text(t("应用到已选", "Apply to selected"))
                    }
                    TextButton({ selected = emptyMap() }) { Text(t("清空", "Clear")) }
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 310.dp)) {
                    if (shown.isEmpty()) item { GroupHint(t("未找到匹配账户", "No matching accounts")) }
                    items(shown.size, key = { shown[it].account }) { i ->
                        val row = shown[i]
                        val key = row.account
                        val why = reason(row)
                        val value = selected[key]
                        fun pick() {
                            selected = if (value != null) selected - key else selected + (key to ratio)
                        }
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).toggleable(value != null, enabled = why == null || value != null,
                                role = Role.Checkbox) { pick() }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(value != null, null, Modifier.padding(10.dp), enabled = why == null || value != null)
                                Column {
                                    Text(view.label(key) + if (row.live) t(" · 实盘", " · LIVE") else t(" · 模拟", " · Demo"),
                                        color = c.Ink, fontWeight = FontWeight.Medium)
                                    GroupHint("${row.channel(key)} · ${key.account}  ${copyBalance(row.balanceMicros)}")
                                    if (why != null) Text(why, fontSize = 12.sp, color = c.Caution)
                                }
                            }
                            if (value != null) OutlinedTextField(value, { selected = selected + (key to it.take(12)) },
                                Modifier.width(88.dp), singleLine = true, isError = !allowed(value))
                        }
                        DividerLine()
                    }
                }
            }
        }, confirmButton = {
            DialogActionButton({ if (valid) apply(selected.map { (key, amount) ->
                if (amount.toDouble() == 1.0) CopyLegDraft(key) else CopyLegDraft(key, CopySize.RATIO, amount)
            }) }, Modifier.testTag("copy-batch-apply"), enabled = valid) { Text(t("添加", "Add") + " (${selected.size})") }
        }, dismissButton = { DialogCancelButton(dismiss) { Text(t("取消", "Cancel")) } })
}
