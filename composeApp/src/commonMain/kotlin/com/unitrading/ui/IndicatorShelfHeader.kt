package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.UiLanguage

@Composable
internal fun IndicatorShelfHeader(
    rail: Dp, compact: Boolean, tiny: Boolean, query: String, search: FocusRequester,
    change: (String) -> Unit, importScript: () -> Unit, close: () -> Unit,
) {
    val p = LocalIndicatorPalette.current
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    val toggle = workspaceThemeSwitch()
    BoxWithConstraints(Modifier.fillMaxWidth().background(p.bg)) {
        val slim = maxWidth < 710.dp
        val mobile = maxWidth <= 360.dp
        val narrow = rail <= 166.dp
        val height = when {
            tiny -> 108.dp
            windowHeight <= 700.dp -> 61.dp
            windowHeight <= 800.dp -> 68.dp
            else -> 74.dp
        }
        val hint = !tiny && maxWidth > 842.dp
        val fieldMargin = when { slim -> 9; compact -> 14; narrow -> 19; else -> 24 }.dp
        val end = when { tiny -> 12; compact -> 11; else -> 20 }.dp
        Column(Modifier.fillMaxWidth().height(height)) {
            Row(Modifier.fillMaxWidth().weight(1f).padding(start = if (tiny) 12.dp else 0.dp, end = end),
                verticalAlignment = Alignment.CenterVertically) {
                Row((if (tiny) Modifier.weight(1f) else if (slim && !en) Modifier.width(124.dp) else Modifier.width(rail))
                    .padding(start = when { tiny -> 3.dp; slim || en -> 13.dp; narrow -> 20.dp; else -> 24.dp }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (slim || en) 7.dp else 10.dp)) {
                    if (!mobile || !en) IndicatorMark(tiny)
                    Text(reviewText("指标库", "Indicators"), Modifier.semantics { heading() }, color = p.ink,
                        fontSize = when { mobile && en -> 15.sp; slim || en -> 18.sp; else -> 21.sp },
                        fontWeight = FontWeight.SemiBold, letterSpacing = .1.sp, maxLines = 1)
                }
                if (!tiny) Box(Modifier.weight(1f).padding(start = if (slim) 4.dp else fieldMargin, end = fieldMargin)) {
                    ShelfSearch(query, search, change, hint, slim, false)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(when { mobile || slim && !tiny -> 2.dp; tiny -> 4.dp; else -> 8.dp }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.padding(end = if (mobile) 0.dp else 7.dp)
                        .height(if (tiny) 34.dp else 39.dp).clip(RoundedCornerShape(7.dp)).background(p.solid)
                        .testTag("indicator-import-open").clickable(role = Role.Button, onClick = importScript)
                        .padding(horizontal = when { mobile -> 8.dp; slim -> 11.dp; else -> 17.dp }),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        if (!mobile) IndicatorGlyph("Upload", p.onSolid)
                        Text(reviewText("导入指标", if (compact) "Import" else "Import indicator"),
                            color = p.onSolid, fontSize = if (slim) 13.sp else 14.sp, letterSpacing = 0.sp,
                            fontWeight = FontWeight(550), maxLines = 1)
                    }
                    if (toggle != null) {
                        val dark = p.bg.luminance() < .4f
                        HeaderIcon(if (dark) "Sun" else "Moon", 19.dp, "indicator-theme", mobile,
                            if (dark) reviewText("切换到浅色", "Light theme") else reviewText("切换到深色", "Dark theme"), toggle)
                    }
                    if (!compact) VerticalDivider(Modifier.padding(horizontal = 2.dp).height(19.dp), color = p.line)
                    HeaderIcon("X", 21.dp, "close-indicator-picker", mobile, reviewText("关闭指标库", "Close indicator library"), close)
                }
            }
            if (tiny) Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                ShelfSearch(query, search, change, false, true, true)
            }
            HorizontalDivider(color = p.line)
        }
    }
}

@Composable
private fun IndicatorMark(tiny: Boolean) {
    val p = LocalIndicatorPalette.current
    val progress = LocalManualProgress.current
    val help = remember(progress) { progress?.let { WorkspaceHelpState(it) } }
    val description = reviewText("指标与 Pine 帮助", "Indicators and Pine help")
    val mark = Modifier.size(if (tiny) 30.dp else 34.dp).clip(RoundedCornerShape(10.dp)).background(p.selected)
    @Composable fun icon(modifier: Modifier) {
        Box(modifier.padding(end = 3.dp, bottom = 3.dp), contentAlignment = Alignment.Center) {
            Text("ƒx", color = p.blue, fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic,
                fontWeight = FontWeight.SemiBold, letterSpacing = (-1.6).sp,
                fontSize = if (tiny) 19.sp else 21.sp, lineHeight = 24.sp)
        }
    }
    if (help == null) return icon(mark)
    DesktopHint(description) {
        icon(mark.testTag("help-indicators").semantics { contentDescription = description }
            .clickable(role = Role.Button) { help.read("06-03", linked = true) })
    }
    if (help.visible) Dialog(help::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(12.dp).widthIn(max = if (help.expanded) 820.dp else 480.dp)
            .heightIn(max = 780.dp).fillMaxSize().testTag("modal-help-center"),
            shape = RoundedCornerShape(14.dp), color = p.bg) {
            HelpCenter(help, LocalTabletWorkspace.current, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun HeaderIcon(icon: String, size: Dp, tag: String, mobile: Boolean, label: String, click: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    DesktopHint(label) {
        Box(Modifier.size(if (mobile) 28.dp else 33.dp).clip(RoundedCornerShape(7.dp))
            .background(if (hovered) p.hi else Color.Transparent).testTag(tag).semantics { contentDescription = label }
            .clickable(interaction, null, role = Role.Button, onClick = click), contentAlignment = Alignment.Center) {
            IndicatorGlyph(icon, if (hovered) p.ink else p.sub, size)
        }
    }
}

@Composable
private fun ShelfSearch(
    query: String, search: FocusRequester, change: (String) -> Unit, hint: Boolean, slim: Boolean, tiny: Boolean,
) {
    val p = LocalIndicatorPalette.current
    val placeholder = reviewText("搜索所有指标、简称或作者", "Search indicators, symbols or authors")
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    val font = if (slim && !tiny) 13.sp else 14.sp
    BasicTextField(query, change, Modifier.widthIn(max = 524.dp).fillMaxWidth()
        .height(if (tiny) 39.dp else 40.dp).focusRequester(search).onFocusChanged { focused = it.isFocused }
        .testTag("indicator-search").semantics { contentDescription = placeholder }
        .drawBehind {
            if (focused) {
                val outset = 3.dp.toPx()
                drawRoundRect(p.blue.copy(alpha = .09f), Offset(-outset, -outset),
                    Size(size.width + 2 * outset, size.height + 2 * outset), CornerRadius(11.dp.toPx()))
            }
        }
        .background(p.input, shape).border(1.dp, if (focused) p.blue else p.line, shape),
        singleLine = true, textStyle = TextStyle(color = p.ink, fontSize = font, lineHeight = 21.sp),
        cursorBrush = SolidColor(p.blue), decorationBox = { input ->
            Row(Modifier.fillMaxSize().padding(start = if (slim) 9.dp else 15.dp, end = if (slim) 9.dp else 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                IndicatorGlyph("Search", p.sub, 18.dp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) Text(placeholder, Modifier.clearAndSetSemantics {}, color = p.dim, fontSize = font, lineHeight = 21.sp,
                        letterSpacing = 0.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    input()
                }
                if (query.isNotEmpty()) {
                    HeaderIcon("X", 15.dp, "indicator-search-clear", false, reviewText("清空搜索", "Clear search")) {
                        change("")
                        search.requestFocus()
                    }
                } else if (hint) {
                    Text("Ctrl K", Modifier.clearAndSetSemantics {}.background(p.bg, RoundedCornerShape(4.dp))
                        .border(1.dp, p.line, RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 1.dp),
                        color = p.sub, fontSize = 11.sp, lineHeight = 19.sp, letterSpacing = 0.sp)
                }
            }
        })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IndicatorShelfFilters(
    options: List<String>, filter: String, order: Int, compact: Boolean,
    select: (String) -> Unit, sort: (Int) -> Unit,
) {
    val p = LocalIndicatorPalette.current
    val size = LocalWindowInfo.current.containerSize
    val windowWidth = with(LocalDensity.current) { size.width.toDp() }
    val windowHeight = with(LocalDensity.current) { size.height.toDp() }
    val tiny = windowWidth <= 610.dp
    val narrow = windowWidth <= 1194.dp
    val height = when { tiny -> 48.dp; windowHeight <= 800.dp -> 54.dp; else -> 60.dp }
    val gap = when {
        windowWidth <= 360.dp -> 11.dp
        windowWidth <= 420.dp -> 13.dp
        tiny -> 17.dp
        windowWidth <= 722.dp -> 15.dp
        windowWidth <= 860.dp -> 19.dp
        compact -> 13.dp
        narrow -> 16.dp
        else -> 22.dp
    }
    val font = when { windowWidth <= 360.dp -> 12.sp; gap <= 17.dp && compact -> 13.sp; else -> 14.sp }
    val showSort = !narrow && !compact || windowWidth > 722.dp && windowWidth <= 860.dp
    Box(Modifier.fillMaxWidth().height(height).padding(horizontal = when { tiny -> 15.dp; compact -> 13.dp; else -> 21.dp })) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = p.line)
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(gap)) {
                for (name in listOf("") + options) key(name) {
                    val active = filter == name
                    val interaction = remember { MutableInteractionSource() }
                    val hovered by interaction.collectIsHoveredAsState()
                    val reveal = remember { BringIntoViewRequester() }
                    LaunchedEffect(active) { if (active) reveal.bringIntoView() }
                    Box(Modifier.fillMaxHeight().bringIntoViewRequester(reveal)
                        .testTag("indicator-filter-" + name.ifBlank { "all" }).semantics { selected = active }
                        .drawBehind {
                            if (active) {
                                val line = 2.dp.toPx()
                                drawRoundRect(p.blue, Offset(0f, this.size.height - line),
                                    Size(this.size.width, line), CornerRadius(line / 2))
                            }
                        }
                        .clickable(interaction, null, role = Role.Tab) { select(name) }, contentAlignment = Alignment.Center) {
                        Text(if (name.isEmpty()) reviewText("全部", "All") else name,
                            color = when { active -> p.blue; hovered -> p.ink; else -> p.sub },
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = font, letterSpacing = 0.sp, maxLines = 1)
                    }
                }
            }
            FilterOrder(order, showSort, !compact, sort)
        }
    }
}

@Composable
private fun FilterOrder(order: Int, label: Boolean, chevron: Boolean, sort: (Int) -> Unit) {
    val p = LocalIndicatorPalette.current
    val labels = listOf(reviewText("默认排序", "Default"), reviewText("最近使用", "Recent"),
        reviewText("名称排序", "Name"), reviewText("收藏优先", "Favorites first"))
    val current = labels.getOrElse(order) { labels.first() }
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val color = if (hovered || open) p.ink else p.sub
    Box {
        DesktopHint(current) {
            Row(Modifier.testTag("indicator-shelf-sort").semantics { contentDescription = current }
                .clickable(interaction, null, role = Role.Button) { open = true }
                .padding(start = 6.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                IndicatorGlyph("ArrowDownWideNarrow", color, 16.dp)
                if (label) Text(current, color = color, fontSize = 12.sp, letterSpacing = 0.sp, maxLines = 1)
                if (chevron) IndicatorGlyph("ChevronDown", color, 13.dp)
            }
        }
        DropdownMenu(open, { open = false }, Modifier.widthIn(min = 164.dp),
            shape = RoundedCornerShape(10.dp), containerColor = p.bg, border = BorderStroke(1.dp, p.line)) {
            labels.forEachIndexed { index, title ->
                val active = index == order
                val row = remember { MutableInteractionSource() }
                val over by row.collectIsHoveredAsState()
                val tint = if (active) p.blue else if (over) p.ink else p.text
                Row(Modifier.padding(horizontal = 5.dp).height(36.dp).fillMaxWidth().clip(RoundedCornerShape(6.dp))
                    .background(if (over) p.hi else Color.Transparent).testTag("indicator-shelf-sort-$index")
                    .semantics { selected = active }.clickable(row, null, role = Role.Button) { open = false; sort(index) }
                    .padding(horizontal = 11.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IndicatorGlyph(if (active) "Check" else "ArrowUpDown", tint, 16.dp)
                    Text(title, color = tint, fontSize = 13.sp, letterSpacing = 0.sp, maxLines = 1)
                }
            }
        }
    }
}
