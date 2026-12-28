package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*

internal fun CopyAccountSelection?.matches(key: CopyAccount) =
    this != null && brokerId == key.broker && accountId == key.account

/** A switch must still address the same login, subaccount and role at click time. */
private fun CopyView.permitsSwitch(group: CopyGroup, key: CopyAccount, runningOnly: Boolean): Boolean {
    val now = groups.singleOrNull { it.id == group.id } ?: return false
    if (runningOnly && now.id !in active || now.master != group.master) return false
    if (key != now.master && now.followers.none { it.account == key }) return false
    return accounts.singleOrNull { it.account == key }?.ready == true
}

@Composable
internal fun CopySwitchAction(
    group: CopyGroup, key: CopyAccount, tag: String, view: CopyView, latestView: () -> CopyView, modifier: Modifier,
) {
    val picker = LocalCopyAccountSelection.current ?: return
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography.labelMedium
    val leader = key == group.master
    if (picker.matches(key)) {
        Row(modifier.height(30.dp).testTag("copy-current-$tag"), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)) {
            Icon(AppIcons.Check, null, Modifier.size(15.dp), tint = c.Accent)
            Text(t("当前账户", "Current"), style = type, color = c.Accent, maxLines = 1)
        }
    } else {
        val available = view.permitsSwitch(group, key, false)
        OutlinedButton(onClick = {
            if (picker.enabled && latestView().permitsSwitch(group, key, false)) picker.select(key.broker, key.account)
        }, enabled = picker.enabled && available, modifier = modifier.height(30.dp).testTag("copy-switch-$tag"),
            shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(horizontal = 3.dp),
            border = BorderStroke(1.dp, if (available) c.Accent.copy(alpha = .32f) else c.Border),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = c.Accent, disabledContentColor = c.Muted)) {
            Text(when {
                !available -> t("暂不可切换", "Unavailable")
                leader -> t("切换到主账户", "Use leader")
                else -> t("切换到跟随账户", "Use follower")
            }, style = type, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun CopyLeaderChooser(
    groups: List<CopyGroup>, view: CopyView, latestView: () -> CopyView, close: () -> Unit, choose: (String) -> Unit,
) {
    val picker = LocalCopyAccountSelection.current ?: return
    val t = copyWords()
    val c = TradingColors
    val type = MaterialTheme.typography
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = 452.dp).heightIn(max = 540.dp).fillMaxWidth()
            .testTag("copy-leader-chooser"), shape = RoundedCornerShape(14.dp), color = c.Surface, contentColor = c.Ink) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(34.dp).background(c.Selection, RoundedCornerShape(9.dp)),
                        contentAlignment = Alignment.Center) {
                        Icon(AppIcons.CopyTrading, null, Modifier.size(21.dp), tint = c.Accent)
                    }
                    Text(t("切换到主账户", "Switch to leader"), Modifier.weight(1f).padding(start = 10.dp),
                        style = type.titleMedium, fontWeight = FontWeight.SemiBold)
                    ActionIcon(AppIcons.Close, t("关闭", "Close"), "copy-leaders-close", Modifier.size(32.dp), onClick = close)
                }
                Text(t("${groups.size} 个跟单组正在运行，请选择要使用的主账户。",
                    "Running groups: ${groups.size}. Choose a leader account."), Modifier.padding(vertical = 12.dp),
                    style = type.bodyMedium, color = c.Muted)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    for (g in groups) key(g.id, g.master) {
                        val target = g.master
                        val a = view.accounts.singleOrNull { it.account == target }
                        val current = picker.matches(target)
                        val available = picker.enabled && view.permitsSwitch(g, target, true)
                        val login = a?.login?.takeIf { it.isNotBlank() } ?: target.broker
                        val name = a?.alias?.takeUnless { it.isBlank() || it == target.account }
                        Row(Modifier.fillMaxWidth().testTag("copy-pick-${g.id}")
                            .border(1.dp, if (current) c.Accent else c.Border, MaterialTheme.shapes.medium)
                            .clickable(enabled = available || current) {
                                val latest = latestView()
                                if (current) {
                                    if (g.id in latest.active && latest.groups.any { it.id == g.id && it.master == target }) choose(g.id)
                                } else if (picker.enabled && latest.permitsSwitch(g, target, true)) {
                                    choose(g.id)
                                    picker.select(target.broker, target.account)
                                }
                            }.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(36.dp).background(c.Selection, RoundedCornerShape(8.dp)),
                                contentAlignment = Alignment.Center) {
                                Text(login.take(1).uppercase(), color = c.Accent, style = type.titleMedium)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(g.name, style = type.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(name, login, target.account,
                                    if (a?.live == true) t("实盘", "LIVE") else null).joinToString(" · "),
                                    style = type.bodySmall, color = if (a?.live == true) c.Loss else c.Muted)
                            }
                            Text(when {
                                current -> t("当前账户", "Current")
                                a?.ready != true -> t("未就绪", "Unavailable")
                                !picker.enabled -> t("处理中", "Busy")
                                else -> t("切换", "Switch")
                            }, style = type.labelLarge, color = if (available || current) c.Accent else c.Muted)
                            if (available && !current) Icon(AppIcons.ChevronRight, null, Modifier.size(17.dp), c.Accent)
                        }
                    }
                }
                TextButton(close, Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp).testTag("copy-view-only")) {
                    Text(t("仅查看跟单，不切换账户", "View without switching"), color = c.Muted)
                }
            }
        }
    }
}
