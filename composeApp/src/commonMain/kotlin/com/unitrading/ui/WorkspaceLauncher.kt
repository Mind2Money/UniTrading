package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import com.unitrading.app.ChartTemplate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import com.unitrading.chart.TabletMenuSurface
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpOffset
import com.unitrading.app.UiLanguage
import kotlinx.coroutines.CancellationException

private const val DIRECT_LAYOUT_LIMIT = 5

internal data class LayoutEntry(val title: String, val revision: String, val favorite: Boolean, val session: Long)
internal class LayoutCatalog(
    val list: suspend () -> List<LayoutEntry>?,
    val prepare: suspend (String, String, LayoutEntry) -> (() -> Unit),
    val close: (String) -> Unit,
    val copied: (String,String) -> Unit,
    val template: (String,String) -> Unit,
)
internal class WorkspaceLauncher(
    val community: CommunityActions,
    val blank: () -> Unit,
    val copy: () -> Unit,
    val open: (LayoutEntry) -> Unit,
    val local: () -> List<ChartTemplate>,
    val applyLocal: (ChartTemplate) -> Unit,
    val canCreate: () -> Boolean,
    val current: () -> String? = { null },
    val openOrderFlow: (() -> Unit)? = null,
)

@Composable
internal fun WorkspaceAddButton(modifier: Modifier, enabled: Boolean, launcher: WorkspaceLauncher?, add: () -> Unit) {
    var expanded by remember(launcher) { mutableStateOf(false) }
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    Box {
        IconButton({ if (launcher == null) add() else expanded = true }, modifier, enabled = enabled) {
            LocalizedIcon(AppIcons.Add, "新建标签", Modifier.size(20.dp))
        }
        if (launcher != null && expanded && enabled) {
            val tablet = LocalTabletWorkspace.current
            if (tablet) {
                TabletMenuSurface(Modifier.testTag("workspace-new-menu"), { expanded = false },
                    rememberScrollState(), compact = true, menuDesignWidth = 304.dp) {
                    Text(if (english) "New tab" else "新建标签页",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink)
                    HorizontalDivider(color = TradingColors.Border)
                    WorkspaceChoices(launcher, english) { expanded = false }
                }
            } else DropdownMenu(true, { expanded = false }, Modifier.width(300.dp)
                .heightIn(max = 540.dp).testTag("workspace-new-menu"),
                shape = RoundedCornerShape(12.dp), containerColor = TradingColors.Surface,
                border = BorderStroke(1.dp, TradingColors.Border), tonalElevation = 0.dp, shadowElevation = 8.dp) {
                WorkspaceChoices(launcher, english) { expanded = false }
            }
        }
    }
}

@Composable
internal fun WorkspaceChoices(action: WorkspaceLauncher, english: Boolean, dismiss: () -> Unit) {
    val tablet = LocalTabletWorkspace.current
    val catalog = action.community.catalog
    val local = action.local().asReversed()
    val canCreate = action.canCreate()
    var items by remember { mutableStateOf<List<LayoutEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(catalog, refresh) {
        loading = true
        failed = false
        try { items = catalog?.list?.invoke() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    fun t(cn: String, en: String) = if (english) en else cn
    @Composable fun choice(label: String, icon: ImageVector, tag: String, tint: Color = TradingColors.Muted,
        end: ImageVector? = null, openedElsewhere: Boolean = false, enabled: Boolean = true, select: () -> Unit) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = if (tablet) 41.dp else 38.dp)
            .clip(RoundedCornerShape(7.dp)).menuFeedback(enabled = enabled).clickable(enabled = enabled, onClick = select).testTag(tag).padding(horizontal = 10.dp, vertical = if (tablet) 4.dp else 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(icon, null, Modifier.size(17.dp), tint = tint)
            Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (enabled) TradingColors.Ink else TradingColors.Muted, style = MaterialTheme.typography.bodyMedium)
            if (openedElsewhere) Text(t("已打开", "Open"), style = MaterialTheme.typography.labelSmall, color = TradingColors.Muted)
            if (end != null) Icon(end, null, Modifier.size(16.dp), tint = TradingColors.Muted)
        }
    }
    @Composable fun caption(label: String) {
        Text(label, Modifier.padding(horizontal = 17.dp, vertical = 7.dp),
            color = TradingColors.Muted, style = MaterialTheme.typography.labelMedium)
    }
    val desktop = LocalChartPlatform.current == ChartPlatform.DESKTOP
    @Composable fun group(count: Int, heading: String, title: String, icon: ImageVector,
        tag: String, list: @Composable () -> Unit) {
        if ((!desktop && !tablet) || count <= DIRECT_LAYOUT_LIMIT) {
            caption("$heading  ·  $count")
            list()
            return
        }
        var expanded by remember(action) { mutableStateOf(false) }
        if (tablet) {
            // Expand in place, so a long list also fits next to the right edge in portrait.
            choice("$title  ·  $count", icon, tag, end = if (expanded) AppIcons.ExpandLess else AppIcons.ChevronRight) {
                expanded = !expanded
            }
            if (expanded) Column(Modifier.testTag("$tag-menu").padding(horizontal = 8.dp)
                .background(TradingColors.Shell, RoundedCornerShape(8.dp)).padding(start = 8.dp, top = 4.dp, bottom = 4.dp)) {
                list()
            }
            return
        }
        Box {
            choice("$title  ·  $count", icon, tag, end = AppIcons.ChevronRight) { expanded = true }
            DropdownMenu(expanded, { expanded = false },
                Modifier.width(300.dp).heightIn(max = 490.dp).testTag("$tag-menu"),
                offset = DpOffset(300.dp, (-38).dp), shape = RoundedCornerShape(12.dp),
                containerColor = TradingColors.Surface, border = BorderStroke(1.dp, TradingColors.Border),
                tonalElevation = 0.dp, shadowElevation = 8.dp) {
                caption(title)
                HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), color = TradingColors.Border)
                list()
            }
        }
    }
    choice(t("空白布局", "Blank layout"), AppIcons.Add, "workspace-blank", TradingColors.Ink, enabled = canCreate) {
        dismiss(); action.blank()
    }
    choice(t("复制此布局", "Duplicate this layout"), WorkspaceIcons.copy, "workspace-copy", enabled = canCreate) {
        dismiss(); action.copy()
    }
    action.openOrderFlow?.let { open ->
        choice(if (tablet) t("打开订单流", "Open order flow") else t("新建订单流", "New order flow"),
            WorkspaceIcons.orderFlow, "workspace-order-flow", TradingColors.Accent, enabled = tablet || canCreate) {
            dismiss()
            open()
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), color = TradingColors.Border)
    if (!canCreate) caption(t("标签已满，可切换已打开的云布局","Tab limit reached. Switch to an open layout."))
    val entries = items
    when {
        tablet && catalog == null -> Unit
        loading -> caption(t("正在读取云布局…", "Loading layouts…"))
        failed -> choice(t("读取失败，点击重试","Could not load. Retry"), AppIcons.Sync,"workspace-retry") { refresh++ }
        entries == null -> choice(t("登录社区查看云布局","Sign in to view layouts"),AppIcons.AccountCircle,"workspace-login") {
            dismiss(); action.community.account()
        }
        entries.isEmpty() -> caption(t("在「布局设置」中保存第一份布局","Save a layout in Layout settings"))
        else -> {
            group(entries.size, t("从云布局开始", "Start from a cloud layout"),
                t("全部云布局", "All cloud layouts"), AppIcons.Folder, "workspace-all") {
                entries.sortedByDescending { it.favorite }.forEachIndexed { index, entry ->
                    val opened = entry.title in action.community.names.values
                    val active = (!desktop && !tablet) || action.current()?.let { action.community.names[it] } == entry.title
                    choice(entry.title, if (entry.favorite) AppIcons.Star else AppIcons.ViewQuilt, "workspace-template-$index",
                        if (entry.favorite) Color(0xffdf9b21) else TradingColors.Accent,
                        end = if (opened && active) AppIcons.Check else null, openedElsewhere = opened && !active, enabled = canCreate || opened) {
                        dismiss(); action.open(entry)
                    }
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 5.dp), color = TradingColors.Border)
    group(local.size, t("从本地模板开始", "Start from a local template"),
        t("全部本地模板", "All local templates"), SettingsGlyph.template, "workspace-all-local") {
        if (local.isEmpty()) caption(t("尚未保存本地模板","No local templates yet"))
        local.forEachIndexed { index, item ->
            choice(item.name, SettingsGlyph.template, "workspace-local-$index", enabled = canCreate) {
                dismiss(); action.applyLocal(item)
            }
        }
    }
}
