package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.unit.sp
import com.unitrading.app.*

/** A read-only draft. No trial, order or save request can originate from this view. */
@Composable
internal fun GroupCapacityStrip(view: CopyView, group: CopyGroup) {
    val c = TradingColors
    val t = copyWords()
    val setup = view.trialSetups[group.id]
    val old = view.groups.firstOrNull { it.id == group.id }
    if (old == null || setup == null) {
        GroupHintText(t("启动时选择合约并确认整组上限。", "Choose contracts and confirm the group limit at start."))
        return
    }
    var details by remember(group.id) { mutableStateOf(false) }
    val cache = view.cachedFor(group, setup)
    val next = group.limit(cache, setup, null, CopyReservations())
    val previous = view.limits[group.id] ?: old.limit(view.cachedFor(old, setup), setup, null, CopyReservations())
    val limiting = next?.limiting.orEmpty()
    val ratio = setup.ratios.values.distinct().singleOrNull()
    val conversion = when {
        setup.scope.size < 2 -> t("单一合约", "Single contract")
        ratio == null -> t("按账户换算", "Per account")
        else -> "1 Mini = $ratio Micro"
    }
    val shape = RoundedCornerShape(9.dp)
    val isChange = previous != null && previous.max != next?.max
    BoxWithConstraints(Modifier.fillMaxWidth().clip(shape).background(c.copyTint)
        .border(1.dp, c.Accent.copy(alpha = .18f), shape).testTag("copy-cap-preview")
        .clickable(role = Role.Button) { details = true }.padding(14.dp, 11.dp)) {
        val compact = maxWidth < 420.dp
        val limitWidth = maxWidth * .54f
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t("整组上限", "Group limit"), color = c.Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(8.dp))
                Text(setup.symbol, color = c.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                if (!compact) {
                    Text(t("额度明细", "Details"), color = c.Accent, fontSize = 12.sp)
                    Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), c.Accent)
                }
            }
            Spacer(Modifier.height(4.dp))
            @Composable fun amount() {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (isChange) {
                        Text(previous.max.toString(), fontSize = 17.sp, color = c.Muted)
                        Text("→", fontSize = 17.sp, color = c.Muted)
                    }
                    if (next == null) {
                        Text(t("待试算", "Pending"), Modifier.testTag("copy-cap-value"), fontSize = 18.sp,
                            color = c.Caution, fontWeight = FontWeight.SemiBold)
                    } else {
                        Text(next.max.toString(), Modifier.testTag("copy-cap-value"), color = c.Accent,
                            fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
                        Text(t("张", "lots"), fontSize = 13.sp, color = c.Ink)
                    }
                }
            }
            @Composable fun limiter(modifier: Modifier) {
                Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (next == null) t("启动时核对", "Check on start") else t("限制账户", "Limited by"),
                        fontSize = 12.sp, color = c.Muted)
                    Text(limiting.joinToString("、") { view.label(it) }, Modifier.weight(1f, fill = false).testTag("copy-limiter"),
                        fontSize = 14.sp, color = c.Ink, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            if (compact) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    amount()
                    Spacer(Modifier.weight(1f))
                    Text(t("明细", "Details"), fontSize = 12.sp, color = c.Accent)
                    Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), c.Accent)
                }
                limiter(Modifier.fillMaxWidth())
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { amount() }
                limiter(Modifier.widthIn(max = limitWidth))
            }
        }
    }
    if (details) {
        val before = old.quotas(view.cachedFor(old, setup), setup)
        val after = group.quotas(cache, setup)
        val keys = (group.members() + old.members()).distinct()
        TradingFormDialog(onDismissRequest = { details = false }, modifier = Modifier.testTag("copy-cap-details"),
            title = { Text(t("整组额度明细", "Group limit details")) },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(setup.scope.joinToString(" / ") + "   ·   " + conversion, color = c.Ink, fontSize = 13.sp)
                    GroupHintText(t("按上次试算的 ${setup.symbol} 额度预览，实际以启动核对结果为准。",
                        "Cached ${setup.symbol} limits. Verified when starting."))
                    @Composable fun line(name: String, first: String, second: String, state: String, key: CopyAccount? = null) {
                        val tint = if (key == null) c.Muted else c.Ink
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1.55f)) {
                                Text(name, fontSize = 13.sp, color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (key != null && key.account != name) Text(key.account, fontSize = 11.sp, color = c.Muted,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(first, Modifier.weight(.8f), color = c.Muted, textAlign = TextAlign.End, fontSize = 13.sp)
                            Text(second, Modifier.weight(.85f), color = if (key in limiting) c.Accent else tint,
                                fontWeight = if (key != null) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.End, fontSize = 13.sp)
                            Text(state, Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 12.sp,
                                color = if (key in limiting) c.Accent else c.Muted)
                        }
                    }
                    line(t("账户", "Account"), t("原上限", "Before"), t("调整后", "After"), t("状态", "State"))
                    DividerLine()
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 290.dp)) {
                        items(keys, key = { it }) { key ->
                            val a = before?.get(key)?.remaining(setup.symbol, 0)?.contracts() ?: "—"
                            val b = after?.get(key)?.remaining(setup.symbol, 0)?.contracts() ?: "—"
                            val state = when {
                                key !in group.members() -> t("已移除", "Removed")
                                key in limiting -> t("限制账户", "Limiting")
                                key !in cache -> t("待试算", "Pending")
                                key !in old.members() -> t("新增", "Added")
                                else -> t("正常", "Ready")
                            }
                            line(view.label(key), a, b, state, key)
                        }
                    }
                }
            }, confirmButton = {
                DialogActionButton({ details = false }, Modifier.testTag("copy-cap-close")) { Text(t("完成", "Done")) }
            })
    }
}

@Composable
private fun GroupHintText(text: String) {
    Text(text, fontSize = 12.sp, lineHeight = 17.sp, color = TradingColors.Muted)
}

internal fun CopyView.cachedFor(group: CopyGroup, setup: CopyTrialSetup): Map<CopyAccount, CopyCapacity> {
    val previous = trialSetups[group.id]
    val stored = previewLimits.groupBy { it.key }
    return group.members().mapNotNull { key ->
        val ratio = setup.ratios[key] ?: return@mapNotNull null
        val current = capacities[key]?.takeIf { previous?.selections == setup.selections && previous.ratios[key] == ratio }
        val contracts = stored[key].orEmpty().associateBy { it.contract }
        val rows = setup.selections.mapNotNull { item ->
            contracts[item.contract]?.forDisplay(item.symbol, ratio)?.let { item.contract to it }
        }.toMap()
        (current ?: setup.sharedCapacity(key, rows))?.takeIf { it.valid }?.let { key to it }
    }.toMap()
}
