package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.UiLanguage

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IndicatorPreview(
    item: IndicatorItem, added: Boolean, enabled: Boolean, back: (() -> Unit)?, add: () -> Unit,
    save: (() -> Unit)?, source: (() -> Unit)?, saved: Boolean = false, secondaryEnabled: Boolean = enabled,
    menu: @Composable () -> Unit,
) {
    val p = LocalIndicatorPalette.current
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    val library = item.type == IndicatorTab.LIBS
    val single = back != null
    var zoom by remember(item.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxSize().background(p.tray).testTag("indicator-preview")) {
        if (!single) VerticalDivider(Modifier.fillMaxHeight(), 1.dp, p.line)
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
            val narrow = if (single) maxWidth < 420.dp else maxWidth < 295.dp
            val tight = !single && maxWidth < 365.dp
            val short = maxHeight < 615.dp
            val tiny = maxHeight < 560.dp
            val pad = when { narrow -> 15; tight -> 19; else -> 23 }.dp
            val top = when { narrow -> 15; tiny -> 16; short -> 19; tight || single -> 20; else -> 21 }.dp
            val bottom = when { tiny -> 14; narrow -> 16; short -> 18; tight || single -> 20; else -> 21 }.dp
            val scroller = key(item.id) { rememberScrollState() }
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroller)
                    .padding(start = pad, end = pad, top = top, bottom = 10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (back != null) PreviewIcon("ChevronLeft", reviewText("返回列表", "Back to list"),
                            "indicator-preview-back", 28.dp, back)
                        Text(item.title, Modifier.weight(1f).testTag("indicator-preview-title"), color = p.ink,
                            fontSize = if (narrow || single) 17.sp else 19.sp,
                            lineHeight = if (narrow || single) 25.sp else 27.55.sp, letterSpacing = (-.1).sp,
                            fontWeight = FontWeight.SemiBold)
                        menu()
                    }
                    FlowRow(Modifier.fillMaxWidth().padding(top = 9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PreviewBadge(item.badge.ifBlank { item.type.title(english) }, p.blue, p.selected)
                        if (item.where.isNotBlank()) PreviewBadge(item.where, p.text, lerp(p.tray, p.sub, .11f))
                    }
                    if (library) Spacer(Modifier.height(21.dp)) else {
                        Spacer(Modifier.height(if (short) 15.dp else 16.dp))
                        PreviewCard(item.kind, when { single -> 240.dp; tiny -> 159.dp; else -> Dp.Infinity }) { zoom = true }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (item.description.isNotBlank()) Text(item.description, color = p.text, fontSize = 13.sp,
                        lineHeight = 23.4.sp, letterSpacing = 0.sp)
                    val attributes = remember(item, english) { item.previewAttributes(english) }
                    if (attributes.isNotEmpty()) {
                        Spacer(Modifier.height(if (short) 14.dp else 18.dp))
                        HorizontalDivider(color = p.line)
                        Column(Modifier.fillMaxWidth().padding(top = if (short) 13.dp else 17.dp),
                            verticalArrangement = Arrangement.spacedBy(if (tight || short) 9.dp else 12.dp)) {
                            for ((label, value) in attributes) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(label, color = p.sub, fontSize = 13.sp, lineHeight = 19.5.sp)
                                    Text(value, Modifier.weight(1f), textAlign = TextAlign.End, color = p.text,
                                        fontSize = 13.sp, lineHeight = 19.5.sp, letterSpacing = 0.sp)
                                }
                            }
                        }
                    }
                }
                val sideBySide = single && this@BoxWithConstraints.maxWidth >= (if (english) 432.dp else 318.dp) && (save == null || source == null)
                val footer = Modifier.fillMaxWidth().padding(start = pad, end = pad,
                    top = if (short || narrow) 10.dp else 15.dp, bottom = bottom)
                @Composable fun primary(modifier: Modifier) {
                    val title = when {
                        library -> reviewText("导入依赖库", "Import library")
                        item.locked -> reviewText("查看授权方式", "View access options")
                        added -> reviewText("已添加到图表", "Added to chart")
                        else -> reviewText("添加到图表", "Add to chart")
                    }
                    val glyph = when { item.locked -> "KeyRound"; added && !library -> "Check"; else -> "Plus" }
                    val remove = added && !library && !item.locked
                    PreviewButton(title, glyph, "indicator-preview-add", modifier, enabled, primary = !item.locked,
                        onChart = remove, compact = narrow, action = add,
                        actionLabel = if (remove) reviewText("从当前图表移除", "Remove from chart") else title)
                }
                @Composable fun secondary(modifier: Modifier) {
                    if (save != null) PreviewButton(
                        if (saved) reviewText("在我的指标中查看", "View in My indicators")
                        else reviewText("保存到我的指标", "Save to My indicators"),
                        "FolderInput", "indicator-preview-save", modifier, secondaryEnabled, compact = narrow, action = save)
                    if (source != null) PreviewButton(reviewText("查看源码", "View source"),
                        "CodeXml", "indicator-preview-source", modifier, secondaryEnabled, compact = narrow, action = source)
                }
                if (sideBySide) Row(footer, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    secondary(Modifier.weight(1f))
                    primary(Modifier.weight(1f))
                } else Column(footer, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    secondary(Modifier.fillMaxWidth())
                    primary(Modifier.fillMaxWidth())
                }
            }
        }
    }
    if (zoom && !library) PreviewDialog(item) { zoom = false }
}

private fun IndicatorItem.previewAttributes(english: Boolean): List<Pair<String, String>> {
    fun title(zh: String, en: String) = if (english) en else zh
    val by = title("作者", "Author") to author
    val versionRow = title("版本", "Version") to version
    val from = title("来源", "Source") to origin
    return when (type) {
        IndicatorTab.LIBS -> listOf(by, title("路径", "Path") to this.title)
        IndicatorTab.COMMUNITY -> listOf(by, title("使用权限", "Access") to badge, versionRow)
        IndicatorTab.MINE -> listOf(if (origin.isBlank()) by else from, versionRow,
            title("最近使用", "Last used") to lastUsed.ifBlank { title("尚未使用", "Not used yet") })
        IndicatorTab.BUILTIN, IndicatorTab.PINE -> listOf(by, title("分类", "Category") to category,
            title("许可", "License") to license)
        else -> listOf(from, by, versionRow, title("最近使用", "Last used") to lastUsed)
    }.filter { it.second.isNotBlank() }
}

@Composable
private fun PreviewBadge(label: String, color: Color, fill: Color) {
    Text(label, Modifier.background(fill, RoundedCornerShape(5.dp)).padding(8.dp, 2.dp),
        color = color, fontSize = 12.sp, lineHeight = 19.sp, letterSpacing = 0.sp)
}

@Composable
private fun PreviewIcon(name: String, label: String, tag: String, size: Dp, click: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(Modifier.size(size).testTag(tag).clip(RoundedCornerShape(7.dp))
        .background(if (hovered) p.hi else Color.Transparent).hoverable(interaction)
        .clickable(role = Role.Button, onClickLabel = label, onClick = click), contentAlignment = Alignment.Center) {
        IndicatorGlyph(name, if (hovered) p.ink else p.sub, 19.dp)
    }
}

@Composable
private fun PreviewButton(
    title: String, icon: String?, tag: String, modifier: Modifier, enabled: Boolean,
    primary: Boolean = false, onChart: Boolean = false, compact: Boolean = false,
    action: () -> Unit, actionLabel: String = title,
) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(7.dp)
    val fill = when {
        onChart -> p.mint.copy(alpha = if (hover) .15f else .09f)
        primary -> if (hover) lerp(p.solid, p.onSolid, .07f) else p.solid
        hover -> p.hi
        else -> p.bg
    }
    val edge = when { onChart -> p.mint.copy(alpha = .2f); primary -> Color.Transparent; else -> p.line }
    val ink = when { onChart -> p.mint; primary -> p.onSolid; hover -> p.ink; else -> p.text }
    Row(modifier.heightIn(min = if (icon == null) 38.dp else 41.dp).testTag(tag)
        .alpha(if (enabled) 1f else .46f).clip(shape).background(fill).border(1.dp, edge, shape)
        .hoverable(interaction, enabled).clickable(enabled = enabled, role = Role.Button, onClickLabel = actionLabel, onClick = action)
        .padding(horizontal = if (compact) 7.dp else 15.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) IndicatorGlyph(icon, ink, when { icon == "FolderInput" -> 16.dp; primary -> 18.dp; else -> 17.dp })
        Text(title, color = ink, fontSize = if (compact) 13.sp else 14.sp, lineHeight = 19.sp,
            fontWeight = if (primary && !onChart) FontWeight.Medium else FontWeight.Normal, textAlign = TextAlign.Center,
            letterSpacing = 0.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun PreviewCard(kind: String, limit: Dp, zoom: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(9.dp)
    Column(Modifier.widthIn(max = 470.dp).fillMaxWidth().clip(shape).background(p.screen)
        .border(1.dp, if (hovered) p.edge else p.line, shape).hoverable(interaction)
        .testTag("indicator-preview-zoom").clickable(role = Role.Button, onClickLabel = reviewText("放大预览", "Enlarge preview"), onClick = zoom)
        .padding(start = 1.dp, end = 1.dp, top = 13.dp, bottom = 1.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 13.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("NQH7 · 5m", color = p.sub, fontSize = 12.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
            Text(reviewText("模拟预览", "Sample preview"), Modifier.weight(1f), color = p.dim,
                fontSize = 12.sp, lineHeight = 18.sp, letterSpacing = 0.sp)
            IndicatorGlyph("Maximize2", p.sub, 14.dp)
        }
        Spacer(Modifier.height(3.dp))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            IndicatorPreviewChart(kind, Modifier.fillMaxWidth().height(minOf(limit, maxWidth * (197f / 330f))))
        }
    }
}

@Composable
private fun PreviewDialog(item: IndicatorItem, close: () -> Unit) {
    val p = LocalIndicatorPalette.current
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(15.dp), contentAlignment = Alignment.Center) {
            val compact = maxWidth < 420.dp
            val shape = RoundedCornerShape(16.dp)
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("indicator-preview-dialog")
                .clip(shape).background(p.bg).border(1.dp, p.line, shape)
                .verticalScroll(rememberScrollState()).padding(if (compact) 15.dp else 23.dp, if (compact) 15.dp else 21.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.title, Modifier.weight(1f), color = p.ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    PreviewIcon("X", reviewText("关闭", "Close"), "indicator-preview-close", 33.dp, close)
                }
                Spacer(Modifier.height(19.dp))
                IndicatorPreviewChart(item.kind, Modifier.fillMaxWidth().aspectRatio(330f / 197f)
                    .clip(RoundedCornerShape(9.dp)).background(p.screen))
                Spacer(Modifier.height(23.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("NQH7 · 5m　" + reviewText("模拟预览", "Sample preview"), Modifier.weight(1f),
                        color = p.sub, fontSize = 13.sp, lineHeight = 19.5.sp)
                    PreviewButton(reviewText("完成", "Done"), null, "indicator-preview-done", Modifier, true, action = close)
                }
            }
        }
    }
}
