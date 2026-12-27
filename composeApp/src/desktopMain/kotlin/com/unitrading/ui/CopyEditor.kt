package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    val size: CopySize = CopySize.SAME,
    val value: String = "",
    val max: String = "10",
    val protection: CopyProtection = CopyProtection.DISTANCE,
    val stop: String = "",
    val target: String = "0",
    val key: String = UUID.randomUUID().toString(),
) {
    constructor(f: CopyFollower) : this(f.account, f.size,
        if (f.size.supported) f.value.toBigDecimal().stripTrailingZeros().toPlainString() else "", f.maxContracts.toString(),
        f.protection, f.stopTicks.toString(), f.targetTicks.toString())

    fun follower(t: CopyWords): CopyFollower {
        val independent = protection == CopyProtection.INDEPENDENT
        val amount = when (size) {
            CopySize.SAME -> 1.0
            CopySize.FIXED -> value.toIntOrNull()?.toDouble()
            CopySize.RATIO -> value.toBigDecimalOrNull()?.toDouble()
            else -> throw IllegalArgumentException(t("请重新选择手数方式", "Choose a new sizing method"))
        }
        return CopyFollower(requireNotNull(account) { t("请选择跟随账户", "Choose a follower") }, COPY_AUTO, size,
            amount ?: 0.0, max.toIntOrNull() ?: 0, protection, if (independent) stop.toIntOrNull() ?: -1 else 0,
            if (independent) target.toIntOrNull() ?: -1 else 0)
    }
}

internal data class CopyDraft(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val master: CopyAccount? = null,
    val mode: CopyMode = CopyMode.FILL,
    val legs: List<CopyLegDraft> = listOf(CopyLegDraft()),
    val needsReview: Boolean = false,
    val confirmed: Boolean = false,
) {
    constructor(g: CopyGroup) : this(g.id, g.name, g.master, g.mode, g.followers.map(::CopyLegDraft), g.needsReview)

    fun group(view: CopyView, t: CopyWords): CopyGroup {
        require(!needsReview || confirmed) { t("请确认新的跟单规则", "Confirm the new copy rules") }
        val leader = requireNotNull(master) { t("请选择主账户", "Choose a leader") }
        val group = CopyGroup(id, name.trim(), leader, COPY_AUTO, legs.map { it.follower(t) }, mode)
        group.validate(view.groups)
        require(id !in view.active) { t("请先暂停此组", "Pause the group first") }
        fun ready(key: CopyAccount) = requireNotNull(view.accounts.find { it.account == key && it.ready }) {
            t("请检查账户连接", "Check account connections")
        }
        val source = ready(leader)
        for (leg in group.followers) {
            val dest = ready(leg.account)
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
            if (draft.needsReview) {
                AlertNote(t("旧规则已停用。保存后将跟随主账户交易的所有受支持到期合约，仅匹配同品种、同到期月。请核对每个账户的手数。",
                    "Previous rules are disabled. Saving enables matching all supported leader trades by product and expiry. Check each follower’s quantity."),
                    icon = AppIcons.ErrorOutline, tint = c.Caution)
                AlertCheck(t("已确认新规则", "I confirm the new rules"), "copy-accept-rules", draft.confirmed) {
                    update(draft.copy(confirmed = it))
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AlertInput(t("组名", "Group name"), "copy-name", draft.name, Modifier.weight(1f)) {
                    if (it.length <= 48) update(draft.copy(name = it))
                }
                Column(Modifier.weight(1.52f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AlertLabel(t("跟单方式", "Copy mode"))
                    Row(Modifier.fillMaxWidth().height(42.dp).selectableGroup().background(alertFill, AlertShape).padding(3.dp)) {
                        for (mode in CopyMode.entries) {
                            val selected = draft.mode == mode
                            val shape = MaterialTheme.shapes.small
                            Box(Modifier.weight(1f).fillMaxHeight().then(if (selected) Modifier.shadow(2.dp, shape)
                                .background(c.Surface) else Modifier.clip(shape)).testTag("copy-mode-${mode.name}")
                                .selectable(selected, role = Role.Tab) { update(draft.copy(mode = mode)) },
                                contentAlignment = Alignment.Center) {
                                Text(t.mode(mode), color = if (selected) c.Accent else c.Muted,
                                    style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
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
                Text(t("仅跟随同品种、同到期月", "Same product and expiry only"), color = c.Muted,
                    style = MaterialTheme.typography.bodySmall)
            }
            CopyAccountField("copy-master", draft.master, choices.filter { it.account == draft.master || it.account !in used },
                follower = false) { update(draft.copy(master = it)) }
        }
        items(draft.legs, key = { it.key }) { leg ->
            val i = draft.legs.indexOf(leg)
            val eligible = choices.filter { (leader?.live != false || !it.live) && (it.account !in used || it.account == leg.account) }
            CopyLegEditor(leg, i, eligible, draft.legs.size > 1, remove = { update(draft.copy(legs = draft.legs - leg)) }) { replacement ->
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
private fun CopyLegEditor(f: CopyLegDraft, i: Int, choices: List<CopyChoice>, removable: Boolean,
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
        CopyAccountField(tag, f.account, choices, follower = true) { change(f.copy(account = it)) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CopySelect(t("手数方式", "Sizing"), "$tag-size", f.size, CopySize.entries.filter { it.supported }, t::size,
                Modifier.weight(1f)) { if (f.size != it) change(f.copy(size = it, value = "")) }
            CopySelect(t("止损止盈", "Protection"), "$tag-protection", f.protection, CopyProtection.entries, t::protection,
                Modifier.weight(1f)) { change(f.copy(protection = it)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (f.size == CopySize.FIXED || f.size == CopySize.RATIO) {
                val ratio = f.size == CopySize.RATIO
                CopyNumber(if (ratio) t("倍数", "Multiple") else t("手数", "Qty"), f.value,
                    Modifier.weight(1f), "$tag-value", decimal = ratio) { change(f.copy(value = it)) }
            }
            CopyNumber(t("上限（张）", "Max qty"), f.max, Modifier.weight(1f), "$tag-max") { change(f.copy(max = it)) }
        }
        if (f.protection == CopyProtection.INDEPENDENT) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CopyNumber(t("止损 Tick", "Stop ticks"), f.stop, Modifier.weight(1f), "$tag-sl") { change(f.copy(stop = it)) }
                CopyNumber(t("止盈 Tick（0 关闭）", "Target ticks (0 = off)"), f.target, Modifier.weight(1f), "$tag-tp") { change(f.copy(target = it)) }
            }
        }
        if (f.protection != CopyProtection.INDEPENDENT)
            Text(t("主账户需设止损，5 秒内未收到止损回报将暂停此账户跟单。",
                "A leader stop is required. Copying pauses for this follower if the stop is missing after 5 seconds."),
                color = c.Muted, style = MaterialTheme.typography.bodySmall)
        val note = when (f.size) {
            CopySize.RATIO -> t("按主账户净仓乘倍数，向零取整。", "Multiply the leader’s net position and round toward zero.")
            CopySize.FIXED -> t("主账户有仓位时，目标为固定张数。", "Target a fixed position while the leader has exposure.")
            else -> null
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
    val fieldTag = "$tag-account"
    CopyFieldMenu(fieldTag, t("选择交易账户", "Choose account"), field = {
        if (account == null) Text(t("选择交易账户", "Choose account"), color = TradingColors.Muted,
            style = MaterialTheme.typography.bodyMedium)
        else CopyIdentity(account, selected, follower, showRole = false)
    }) { close ->
        var query by remember { mutableStateOf("") }
        val c = TradingColors
        val matches = choices.filter { t.account(it).contains(query.trim(), ignoreCase = true) }
        Row(Modifier.fillMaxWidth().padding(4.dp).background(alertFill, MaterialTheme.shapes.small)
            .heightIn(min = 36.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(AppIcons.Search, null, Modifier.size(17.dp), c.Muted)
            BasicTextField(query, { query = it.take(96) }, Modifier.weight(1f).testTag("$fieldTag-search"),
                singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink),
                cursorBrush = SolidColor(c.Accent), decorationBox = { input ->
                    Box {
                        if (query.isEmpty()) Text(t("搜索别名或账号", "Search by alias or ID"), color = c.Muted,
                            style = MaterialTheme.typography.bodyMedium)
                        input()
                    }
                })
        }
        if (matches.isEmpty()) Text(if (choices.isEmpty())
            t("没有可用账户，请检查登录、组绑定及实盘权限。", "Check login, group membership and live permissions.")
            else t("没有匹配项", "No matches"), Modifier.padding(12.dp), color = c.Muted, style = MaterialTheme.typography.bodyMedium)
        key(query) {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                items(matches) { item ->
                    CopyOption(item.account == account, Modifier, {
                        close()
                        if (item.account != account) change(item.account)
                    }) { CopyIdentity(item.account, item, follower, showRole = false) }
                }
            }
        }
    }
}

@Composable
private fun <T> CopySelect(title: String, tag: String, selected: T, items: List<T>, label: (T) -> String,
                            modifier: Modifier, choose: (T) -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AlertLabel(title)
        CopyFieldMenu(tag, title, field = {
            Text(label(selected), style = MaterialTheme.typography.bodyMedium,
                color = if (selected in items) TradingColors.Ink else TradingColors.Loss, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }) { close ->
            items.forEach { item ->
                CopyOption(selected == item, Modifier.testTag("$tag-$item"), { close(); choose(item) }) {
                    Text(label(item), style = MaterialTheme.typography.bodyMedium,
                        color = if (selected == item) TradingColors.Accent else TradingColors.Ink)
                }
            }
        }
    }
}

@Composable
private fun CopyOption(selected: Boolean, modifier: Modifier, select: () -> Unit, content: @Composable () -> Unit) {
    val c = TradingColors
    Row(modifier.fillMaxWidth().heightIn(min = 36.dp).clip(MaterialTheme.shapes.small)
        .then(if (selected) Modifier.background(c.Selection) else Modifier)
        .selectable(selected, role = Role.RadioButton, onClick = select).padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) { content() }
        if (selected) Icon(AppIcons.Check, null, Modifier.size(16.dp), c.Accent)
    }
}

/** The visible menu follows the field width as the user resizes the dock. Leave room for the shadow on both sides. */
@Composable
private fun CopyFieldMenu(tag: String, title: String, field: @Composable () -> Unit,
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
                    shape = AlertShape, border = BorderStroke(1.dp, alertBorder), color = c.Surface,
                    contentColor = c.Ink, shadowElevation = 3.dp) {
                    Column(Modifier.fillMaxWidth().padding(4.dp).selectableGroup()) { menu { open = false } }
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
