package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.UiLanguage
import com.unitrading.chart.IndicatorKind

@Composable
internal fun IndicatorNavigation(
    selected: IndicatorTab?, counts: Map<IndicatorTab, Int>, compact: Boolean, horizontal: Boolean,
    short: Boolean, navigate: (IndicatorTab) -> Unit,
) {
    val p = LocalIndicatorPalette.current
    if (horizontal) {
        Column(Modifier.fillMaxWidth().background(p.rail)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(11.dp, 9.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (tab in IndicatorTab.entries)
                    NavigationTab(tab, selected == tab, null, true, true, short, navigate)
            }
            HorizontalDivider(color = p.line)
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(p.rail)) {
        val height = maxHeight
        val narrow = maxWidth <= 166.dp
        val slim = maxWidth <= 137.dp
        val pad = if (slim || LocalLanguage.current == UiLanguage.ENGLISH) 6.dp else 12.dp
        Column(Modifier.fillMaxSize().padding(end = 1.dp).verticalScroll(rememberScrollState())
            .heightIn(min = height).padding(start = pad, end = pad, bottom = 16.dp,
                top = when { slim -> 16.dp; short -> 12.dp; else -> 21.dp }),
            verticalArrangement = Arrangement.spacedBy(if (short) 2.dp else 4.dp)) {
            for (tab in IndicatorTab.entries) {
                if (tab == IndicatorTab.LIBS) Spacer(Modifier.weight(1f))
                if (tab == IndicatorTab.BUILTIN || tab == IndicatorTab.LIBS) {
                    HorizontalDivider(Modifier.padding(if (short) PaddingValues(8.dp, 10.dp)
                        else PaddingValues(10.dp, 14.dp, 10.dp, 17.dp)), color = p.line)
                }
                if (tab == IndicatorTab.MINE || tab == IndicatorTab.BUILTIN) {
                    Text(if (tab == IndicatorTab.MINE) reviewText("个人", "Personal") else reviewText("发现", "Discover"),
                        Modifier.padding(start = 13.dp, bottom = if (short) 4.dp else 7.dp),
                        color = p.dim, fontSize = 12.sp, letterSpacing = .5.sp, lineHeight = 17.4.sp)
                }
                val count = when (tab) {
                    IndicatorTab.RECENT, IndicatorTab.COMMUNITY, IndicatorTab.LIBS -> null
                    else -> if (compact) null else counts[tab]
                }
                NavigationTab(tab, selected == tab, count, false, narrow, short, navigate)
            }
        }
        VerticalDivider(Modifier.align(Alignment.CenterEnd), color = p.line)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NavigationTab(
    tab: IndicatorTab, active: Boolean, count: Int?, horizontal: Boolean, narrow: Boolean, short: Boolean,
    navigate: (IndicatorTab) -> Unit,
) {
    val p = LocalIndicatorPalette.current
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(active) { if (active) reveal.bringIntoView() }
    val color = when { active -> p.blue; hovered -> p.ink; else -> p.text }
    val small = horizontal || english
    val gap = when { horizontal -> 6.dp; small -> 7.dp; narrow -> 9.dp; else -> 11.dp }
    Row((if (horizontal) Modifier else Modifier.fillMaxWidth())
        .heightIn(min = when { horizontal -> 35.dp; short -> 38.dp; else -> 43.dp })
        .bringIntoViewRequester(reveal).clip(RoundedCornerShape(7.dp))
        .background(when { active -> p.selected; hovered -> p.hi; else -> Color.Transparent })
        .testTag("indicator-section-" + tab.tag).semantics { selected = active }
        .clickable(interaction, null, role = Role.Tab) { navigate(tab) }
        .padding(horizontal = when { horizontal -> 10.dp; english -> 7.dp; narrow -> 9.dp; else -> 12.dp }),
        horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
        IndicatorGlyph(tab.icon, color, if (horizontal) 16.dp else 18.dp)
        Text(tab.title(english), if (horizontal) Modifier else Modifier.weight(1f), color = color,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            fontSize = if (small) 13.sp else 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count != null) Text(count.toString(), color = if (active) p.blue else p.dim,
            fontSize = 12.sp, lineHeight = 17.4.sp, letterSpacing = 0.sp)
    }
}

@Composable
internal fun IndicatorListRow(
    item: IndicatorItem, mode: IndicatorTab?, selected: Boolean, added: Boolean, enabled: Boolean,
    height: Dp, compact: Boolean, pick: () -> Unit, favorite: () -> Unit, add: () -> Unit,
    saved: Boolean, saveEnabled: Boolean, save: (() -> Unit)?, menu: @Composable () -> Unit,
) {
    val p = LocalIndicatorPalette.current
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val library = item.type == IndicatorTab.LIBS
    val metadata = remember(item, mode, en, compact) { item.shelfMetadata(mode, en, compact) }
    val end = if (compact) 9.dp else 12.dp
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(9.dp))
        .hoverable(interaction).background(when { selected -> p.selected; hovered -> p.hi; else -> Color.Transparent })
        .drawBehind {
            if (!selected && !hovered) {
                val stroke = 1.dp.toPx()
                val y = size.height - stroke / 2
                drawLine(p.soft, Offset(46.dp.toPx(), y), Offset(size.width - end.toPx(), y), stroke)
            }
        }) {
        val viewport = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
        val available = with(LocalDensity.current) { constraints.maxWidth.toDp() }
        Row(Modifier.fillMaxSize().padding(start = if (compact) 3.dp else 6.dp, end = end),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
            if (library) Box(Modifier.size(33.dp, 36.dp), contentAlignment = Alignment.Center) {
                IndicatorGlyph("LibraryBig", p.icon)
            } else if (item.type == IndicatorTab.CHART) {
                Spacer(Modifier.size(33.dp, 36.dp))
            } else FavoriteButton(item, favorite)
            Box(Modifier.weight(1f).fillMaxHeight().testTag("indicator-pick-" + item.id)
                .semantics { this.selected = selected }.clickable(role = Role.Button, onClick = pick),
                contentAlignment = Alignment.CenterStart) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(item.title, Modifier.weight(1f, fill = false), color = p.ink, letterSpacing = .05.sp,
                            fontSize = if (viewport <= 722.dp) 14.sp else 14.5.sp, fontWeight = FontWeight(550),
                            lineHeight = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (item.pinned) IndicatorGlyph("Pin", p.blue, 13.dp)
                        if (item.listing?.access == "protected") IndicatorGlyph("LockKeyhole", p.sub, 13.dp)
                    }
                    if (metadata.isNotEmpty()) Text(metadata, color = p.sub, fontSize = if (viewport <= 610.dp) 11.5.sp else 12.sp,
                        lineHeight = 17.4.sp, letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (save != null) SaveIndicator(item, saved, saveEnabled, available, save)
            menu()
            ShelfAction(item, added, selected, enabled, add)
        }
    }
}

@Composable
private fun SaveIndicator(item: IndicatorItem, saved: Boolean, enabled: Boolean, width: Dp, click: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val saveLabel = reviewText("保存到我的指标", "Save to My indicators")
    val action = if (saved) reviewText("在我的指标中查看", "View in My indicators") else saveLabel
    val label = when {
        saved -> reviewText("已保存", "Saved")
        width < 555.dp -> reviewText("保存", "Save")
        else -> saveLabel
    }
    val color = if (saved) p.mint else p.blue
    DesktopHint(action) {
        Row(Modifier.height(30.dp).alpha(if (enabled) 1f else .46f).clip(RoundedCornerShape(7.dp))
            .background(color.copy(alpha = if (enabled && hovered) .15f else .075f))
            .testTag("indicator-save-" + item.id)
            .semantics { contentDescription = action + " · " + item.title; selected = saved }
            .clickable(interaction, null, enabled, role = Role.Button, onClick = click)
            .padding(horizontal = if (width < 396.dp) 7.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            IndicatorGlyph(if (saved) "Check" else "FolderInput", color, 16.dp)
            if (width >= 396.dp) Text(label, color = color, fontSize = 12.sp, lineHeight = 17.sp,
                letterSpacing = 0.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

private fun IndicatorItem.shelfMetadata(mode: IndicatorTab?, en: Boolean, compact: Boolean): String {
    val fields = when {
        mode == null || mode == IndicatorTab.FAV || mode == IndicatorTab.RECENT || mode == IndicatorTab.CHART ->
            listOf(type.title(en), where, when (type) {
                IndicatorTab.COMMUNITY -> author
                IndicatorTab.MINE -> origin
                else -> category
            })
        type == IndicatorTab.MINE -> listOf(origin, where, lastUsed)
        type == IndicatorTab.COMMUNITY -> listOf(author, badge, where)
        type == IndicatorTab.LIBS -> listOf(version.ifBlank { badge }, if (en) "Dependency library" else "依赖库")
        type == IndicatorTab.PINE -> listOf(author.ifBlank { license }, where)
        else -> listOf(pack?.title ?: if (native == IndicatorKind.VOLUME) "Volume" else category, where)
    }
    return fields.filter { it.isNotBlank() }.joinToString(if (compact) " · " else "  ·  ")
}

private fun IndicatorItem.actionId(add: Boolean) = when {
    chart != null -> id
    saved != null -> (if (add) "saved-pine-" else "pine-") + saved.id
    pack != null -> "bundled-pine-" + pack.id
    native == IndicatorKind.VOLUME -> "volume"
    else -> id
}

@Composable
private fun FavoriteButton(item: IndicatorItem, favorite: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val label = (if (item.favorite) reviewText("取消收藏", "Remove favorite") else reviewText("收藏", "Add favorite")) + " · " + item.title
    DesktopHint(label) {
        Box(Modifier.size(33.dp, 36.dp).testTag("favorite-" + item.actionId(false))
            .semantics { contentDescription = label; selected = item.favorite }
            .clickable(interaction, null, role = Role.Button, onClick = favorite), contentAlignment = Alignment.Center) {
            IndicatorGlyph("Star", if (hovered || item.favorite) p.gold else p.icon, filled = item.favorite)
        }
    }
}

@Composable
private fun ShelfAction(item: IndicatorItem, added: Boolean, selected: Boolean, enabled: Boolean, click: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val library = item.type == IndicatorTab.LIBS
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val label = when {
        library -> reviewText("查看依赖库", "View library")
        item.locked -> reviewText("查看授权要求", "View access requirements")
        added -> reviewText("从当前图表移除", "Remove from chart")
        else -> reviewText("添加到当前图表", "Add to chart")
    } + " · " + item.title
    val icon = when { library -> "ChevronRight"; item.locked -> "LockKeyhole"; added -> "Check"; else -> "Plus" }
    val checked = added && !library && !item.locked
    val background = when {
        checked -> p.mint.copy(alpha = .11f)
        hovered && enabled -> p.solid
        selected -> lerp(p.selected, p.blue, .17f)
        item.locked -> p.hi
        else -> lerp(p.bg, p.selected, .67f)
    }
    val color = when {
        checked -> p.mint.copy(alpha = if (hovered) .7f else 1f)
        hovered && enabled -> p.onSolid
        item.locked -> p.sub
        else -> p.blue
    }
    DesktopHint(label) {
        Box(Modifier.size(30.dp).alpha(if (enabled) 1f else .46f).clip(RoundedCornerShape(8.dp))
            .background(background).testTag("add-" + item.actionId(true))
            .semantics { contentDescription = label }
            .clickable(interaction, null, enabled, role = Role.Button, onClick = click),
            contentAlignment = Alignment.Center) {
            IndicatorGlyph(icon, color, if (item.locked) 15.dp else 18.dp)
        }
    }
}
