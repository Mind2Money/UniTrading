package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.unitrading.app.*
import kotlinx.coroutines.launch

@Composable
internal fun BoxScope.HelpSurface(
    state: WorkspaceHelpState, placement: HelpPlacement, rail: Float, tablet: Boolean,
) {
    if (!placement.docked) {
        Box(Modifier.fillMaxSize().padding(end = rail.dp)
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = .22f))
            .testTag("help-scrim").clickable(onClickLabel = reviewText("收起帮助", "Close help"), onClick = state::close))
    }
    Box(Modifier.align(Alignment.CenterEnd).padding(end = rail.dp).width(placement.width).fillMaxHeight()
        .testTag(if (placement.docked) "help-dock" else "help-overlay")
        .background(TradingColors.Surface).pointerInput(Unit) { /* Never forward a tap to the chart. */ }) {
        Row(Modifier.fillMaxSize()) {
            VerticalDivider(color = TradingColors.Border)
            HelpCenter(state, tablet, Modifier.weight(1f).fillMaxHeight().imePadding())
        }
    }
}

@Composable
internal fun HelpCenter(state: WorkspaceHelpState, tablet: Boolean, modifier: Modifier = Modifier) {
    val c = TradingColors
    val scope = rememberCoroutineScope()
    val readerFocus = remember { FocusRequester() }
    val focusSearch = remember { FocusRequester() }
    LaunchedEffect(state) { state.ensureBook() }
    // Keep keyboard events in the reader while it covers the chart.
    // Typing the first character clears the active topic. Keep focus in the text field.
    LaunchedEffect(state, state.expanded) {
        if (!state.focusSearch) readerFocus.requestFocus()
    }
    LaunchedEffect(state.focusSearch) {
        if (state.focusSearch) {
            focusSearch.requestFocus()
            state.focusSearch = false
        }
    }
    if (tablet) NavigationBackHandler(rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = true, onBackCompleted = state::back)
    val book = state.book
    val query = state.query
    val matches = remember(book, query) { book?.search(query).orEmpty() }
    val target = book?.find(state.current)
    val resultsScroll = remember(query.ifBlank { state.returnQuery }) { LazyListState() }
    val homeScroll = rememberLazyListState()
    fun select(id: String) {
        readerFocus.requestFocus()
        state.read(id)
    }
    val tapSize = if (tablet) 44.dp else 36.dp
    Column(modifier.background(c.Surface).testTag("help-center").focusRequester(readerFocus).focusable()) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(WorkspaceIcons.help, null, Modifier.size(21.dp), tint = c.Accent)
            Text(reviewText("帮助中心", "Help center"), Modifier.weight(1f).padding(start = 9.dp).semantics { heading() },
                fontSize = 16.sp, color = c.Ink, fontWeight = FontWeight.SemiBold)
            ActionIcon(if (state.expanded) AppIcons.FullscreenExit else AppIcons.Fullscreen,
                if (state.expanded) reviewText("恢复侧栏", "Restore sidebar") else reviewText("展开阅读", "Expand reader"),
                "help-expand", Modifier.size(tapSize), iconSize = 19.dp) { state.expanded = !state.expanded }
            ActionIcon(AppIcons.Close, reviewText("收起帮助", "Close help"), "help-close", Modifier.size(tapSize),
                iconSize = 19.dp, onClick = state::close)
        }
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
            .heightIn(min = if (tablet) 44.dp else 38.dp).clip(RoundedCornerShape(9.dp))
            .background(c.Shell).border(1.dp, c.Border, RoundedCornerShape(9.dp)).padding(start = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.Search, null, Modifier.size(18.dp), tint = c.Muted)
            BasicTextField(query, { state.search(it.take(120)) }, Modifier.weight(1f).focusRequester(focusSearch)
                .testTag("help-search").padding(horizontal = 8.dp, vertical = 9.dp),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink), singleLine = true,
                cursorBrush = SolidColor(c.Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { matches.firstOrNull()?.let { select(it.id) } }),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text(reviewText("搜索登录、休市、缓存、快捷键…", "Search Chinese guides…"),
                            color = c.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        inner()
                    }
                })
            if (query.isNotEmpty()) ActionIcon(AppIcons.Close, reviewText("清空搜索", "Clear search"),
                "help-clear", Modifier.size(tapSize), iconSize = 16.dp, onClick = state::home)
        }
        HorizontalDivider(color = c.Border)
        when {
            state.failed -> Column(Modifier.padding(18.dp)) {
                Text(reviewText("未能读取本地手册，请检查安装包是否完整。", "Local guides unavailable. Check the installation."), color = c.Ink)
                TextButton({ scope.launch { state.ensureBook() } }, Modifier.testTag("help-retry")) {
                    Text(reviewText("重试", "Retry"))
                }
            }
            book == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
            query.isNotBlank() -> {
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("help-results"), state = resultsScroll,
                    contentPadding = PaddingValues(12.dp)) {
                    item { GroupHeading("搜索结果", "${matches.size} 个小节") }
                    if (matches.isEmpty()) item {
                        Text("没有找到相关小节。试试「换月」「减仓」或「Pine」。",
                            Modifier.padding(10.dp), color = c.Muted, fontSize = 14.sp)
                    }
                    items(matches, key = { it.id }) { t ->
                        HelpRow(t.id, t.step.title, t.chapter.name + " · " + t.excerpt(query), "help-result-${t.id}") {
                            select(t.id)
                        }
                    }
                }
                TextButton(state::home, Modifier.testTag("help-search-back")) { Text("返回全部文章") }
            }
            target != null -> {
                val section = target.chapter
                val pageScroll = remember(section.id, state.navigation) { LazyListState(target.index) }
                val index by remember(pageScroll) { derivedStateOf { pageScroll.firstVisibleItemIndex } }
                val topic = checkNotNull(book.find(section.id + "-" + section.steps[index].num))
                LaunchedEffect(topic.id) { state.record(topic) }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (state.hasPreviousTopic) TextButton(state::back, Modifier.testTag("help-return-topic")) {
                        Icon(AppIcons.ArrowBack, null, Modifier.size(16.dp))
                        Text(reviewText(" 返回原文", " Back to article"))
                    }
                    if (state.returnQuery.isNotBlank()) TextButton({ state.search(state.returnQuery) },
                        Modifier.testTag("help-back-to-results")) {
                        if (!state.hasPreviousTopic) Icon(AppIcons.ArrowBack, null, Modifier.size(16.dp))
                        Text(reviewText(" 返回搜索结果", " Back to results"))
                    }
                    TextButton(state::home, Modifier.testTag("help-home")) {
                        if (!state.hasPreviousTopic && state.returnQuery.isBlank()) Icon(AppIcons.ArrowBack, null, Modifier.size(16.dp))
                        Text(" 全部文章")
                    }
                    Text(section.name, Modifier.padding(horizontal = 6.dp), color = c.Muted, fontSize = 12.sp)
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val wide = maxWidth >= 700.dp
                    if (!wide && state.contents) {
                        Column {
                            ArticleContents(topic, Modifier.weight(1f).fillMaxWidth(), ::select)
                            TextButton({ state.contents = false }, Modifier.testTag("help-return-reader")) { Text("继续阅读") }
                        }
                    } else {
                        Column {
                            Row(Modifier.weight(1f).fillMaxWidth()) {
                                if (wide) {
                                    ArticleContents(topic, Modifier.width(222.dp).fillMaxHeight(), ::select)
                                    VerticalDivider(color = c.Border)
                                }
                                HelpArticle(topic, tablet, pageScroll, Modifier.weight(1f).fillMaxHeight(), book, state::follow)
                            }
                            HorizontalDivider(color = c.Border)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (!wide) TextButton({ state.contents = true }, Modifier.testTag("help-toc")) { Text("在此页面") }
                                if (index > 0) TextButton({ select(section.id + "-" + section.steps[index - 1].num) },
                                    Modifier.testTag("help-prev")) { Text("上一节") }
                                val next = section.steps.getOrNull(index + 1)
                                val following = book.chapters.getOrNull(book.chapters.indexOf(section) + 1)
                                TextButton({
                                    when {
                                        next != null -> select(section.id + "-" + next.num)
                                        following != null -> select(following.id + "-" + following.steps.first().num)
                                        else -> state.home()
                                    }
                                }, Modifier.testTag("help-next")) {
                                    Text(if (next != null) "下一节" else if (following != null) "下一篇" else "全部文章")
                                }
                            }
                        }
                    }
                }
            }
            else -> HelpDirectory(book, book.find(state.last), homeScroll, ::select)
        }
    }
}

@Composable
private fun ArticleContents(topic: HelpTopic, modifier: Modifier, select: (String) -> Unit) {
    val c = TradingColors
    val scroll = remember(topic.chapter.id) { LazyListState(topic.index) }
    LaunchedEffect(topic.id) {
        if (scroll.layoutInfo.visibleItemsInfo.none { it.index == topic.index }) {
            scroll.scrollToItem(topic.index)
        }
    }
    Column(modifier) {
        Text("在此页面", Modifier.padding(horizontal = 15.dp, vertical = 9.dp), color = c.Ink,
            fontSize = 15.sp, fontWeight = FontWeight.Bold)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("help-toc-list"), state = scroll,
            contentPadding = PaddingValues(horizontal = 8.dp)) {
            itemsIndexed(topic.chapter.steps, key = { _, step -> step.num }) { i, step ->
                val id = topic.chapter.id + "-" + step.num
                if (step.group.isNotBlank()) GroupHeading(step.group, "")
                Text(step.title, Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp))
                    .then(if (topic.index == i) Modifier.background(c.Selection) else Modifier)
                    .testTag("help-step-$id").clickable { select(id) }.padding(10.dp),
                    color = if (topic.index == i) c.Accent else c.Ink, fontSize = 14.sp, lineHeight = 21.sp)
            }
        }
    }
}

@Composable
private fun ColumnScope.HelpDirectory(book: HelpManual, last: HelpTopic?, scroll: LazyListState, read: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("help-directory"), state = scroll,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
        if (last != null) item(key = "resume") {
            HelpRow(last.id, "继续阅读", last.step.title, "help-resume", highlight = true) { read(last.id) }
        }
        book.chapters.sortedBy { chapter ->
            when (chapter.id) {
                "00", "01", "02" -> 0
                "13", "14" -> 1
                "11", "12", "15" -> 2
                "07", "08", "09", "16" -> 4
                "10" -> 5
                else -> 3
            }
        }.forEach { chapter ->
            val group = when (chapter.id) {
                "00" -> "开始使用"
                "13" -> "行情与排查"
                "11" -> "设置与工具"
                "03" -> "看盘与图表"
                "07" -> "交易与风控"
                "10" -> "成交复盘"
                else -> null
            }
            if (group != null) item(key = "group-" + chapter.id) {
                GroupHeading(group, if (chapter.id == "00") "${book.chapters.size} 篇文章 · ${book.topics.size} 小节" else "")
            }
            item(key = chapter.id) {
                HelpRow(chapter.id, chapter.name, chapter.hint, "help-chapter-${chapter.id}",
                    highlight = last == null && chapter.id == "00") { read(chapter.id + "-" + chapter.steps.first().num) }
            }
        }
        item(key = "faq") { GroupHeading("常见问题", "") }
        listOf("01-05", "13-01", "13-07", "14-03", "14-06", "15-04",
            "11-03", "11-04", "07-14", "12-07", "03-08", "06-05", "09-13", "09-14", "16-06", "16-13").forEach { id ->
            book.find(id)?.let { t -> item(key = "faq-$id") {
                HelpRow(id, t.step.title, null, "help-faq-$id") { read(id) }
            } }
        }
    }
    HorizontalDivider(color = TradingColors.Border)
    Row(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text("UniTrading · V2.0.1 帮助手册", color = TradingColors.Muted, fontSize = 12.sp)
        Text("离线可读", color = TradingColors.Accent, fontSize = 12.sp)
    }
}

@Composable
private fun GroupHeading(name: String, total: String) {
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 11.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f).semantics { heading() }, color = TradingColors.Muted,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        if (total.isNotEmpty()) Text(total, color = TradingColors.Muted, fontSize = 12.sp)
    }
}

@Composable
internal fun HelpRow(number: String, name: String, hint: String?, tag: String, highlight: Boolean = false, read: () -> Unit) {
    val c = TradingColors
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
        .background(if (highlight) c.Selection else c.Surface).testTag(tag).clickable(onClick = read)
        .padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(number, Modifier.clip(RoundedCornerShape(7.dp)).background(c.Accent.copy(alpha = .1f))
            .padding(horizontal = 9.dp, vertical = 6.dp), color = c.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
            Text(name, color = c.Ink, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
            if (!hint.isNullOrEmpty()) Text(hint, Modifier.padding(top = 3.dp), color = c.Muted, fontSize = 12.sp, lineHeight = 18.sp)
        }
        Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.Muted)
    }
}
