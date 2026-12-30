package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unitrading.app.DesktopAppearance
import com.unitrading.app.UiLanguage

internal enum class RailItem(val zh: String, val en: String, val optional: Boolean = false) {
    MARKET("行情", "Watchlist"), ORDER("下单", "Order"), POSITIONS("持仓", "Positions"),
    ANALYSIS("分析", "Analysis", true), ALERTS("警报", "Alerts"),
    COMMUNITY("社区", "Community", true), COPY("复制", "Copy"), SETTINGS("设置", "Settings"),
    FLOW("订单流", "Order flow", true)
}

internal val touchRailOrder = listOf(RailItem.MARKET, RailItem.ORDER, RailItem.POSITIONS, RailItem.ANALYSIS,
    RailItem.ALERTS, RailItem.SETTINGS, RailItem.COMMUNITY, RailItem.FLOW)

internal fun desktopRailOrder(stored: List<String>): List<RailItem> {
    val items = RailItem.entries.associateBy { it.name }
    return (stored.mapNotNull(items::get) + RailItem.entries).distinct()
}

@Composable
internal fun RailPreferences(ui: DesktopAppearance, enabled: Boolean, save: (List<String>, Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    SettingsRow(reviewText("自定义右侧导航", "Customize sidebar"),
        reviewText("拖动排序，隐藏不常用的辅助面板。", "Reorder panels or hide optional items."),
        AppIcons.DragIndicator, "settings-rail-items", { open = true }, enabled = enabled, navigates = true)
    if (!open) return
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    fun label(item: RailItem) = if (english) item.en else item.zh
    var order by remember(ui) { mutableStateOf(desktopRailOrder(ui.railOrder)) }
    var hidden by remember(ui) { mutableStateOf(ui.hiddenRail) }
    TradingFormDialog(onDismissRequest = { open = false }, confirmButton = {
        DialogActionButton({
            save(order.map { it.name }, order.filter { it.optional && it.name in hidden }.map { it.name }.toSet())
            open = false
        }, Modifier.testTag("rail-apply"), enabled = enabled) { Text(reviewText("保存", "Save")) }
    }, dismissButton = { DialogCancelButton({ open = false }) { Text(reviewText("取消", "Cancel")) } },
        title = { Text(reviewText("自定义右侧导航", "Customize sidebar")) }, text = {
            val viewport = rememberReorderViewport()
            Column {
                Text(reviewText("拖动左侧手柄排序。交易、警报与设置入口始终保留。",
                    "Drag to reorder. Trading, alerts and settings stay available."), color = TradingColors.Muted,
                    style = MaterialTheme.typography.bodySmall)
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).then(viewport.scrolling)) {
                    ReorderableColumn(viewport, order, { it.name }, ::label, { order = it }) { item ->
                        val entry = item.value
                        val shown = entry.name !in hidden
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(item.grip) { ReorderGrip("rail-grip-${entry.name}") }
                            Row(Modifier.weight(1f).heightIn(min = 44.dp).then(
                                if (entry.optional) Modifier.testTag("rail-visible-${entry.name}")
                                    .toggleable(shown, role = Role.Switch) { checked ->
                                        hidden = if (checked) hidden - entry.name else hidden + entry.name
                                    } else Modifier), verticalAlignment = Alignment.CenterVertically) {
                                Text(label(entry), Modifier.weight(1f))
                                if (entry.optional) CompactSwitch(shown, null)
                            }
                        }
                    }
                }
                TextButton({ order = RailItem.entries.toList(); hidden = emptySet() }, Modifier.testTag("rail-defaults")) {
                    Text(reviewText("恢复默认顺序和显示", "Restore default sidebar"))
                }
            }
        })
}
