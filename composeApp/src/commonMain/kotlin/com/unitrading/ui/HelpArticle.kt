package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap
import unitrading.composeapp.generated.resources.Res

@Composable
internal fun HelpArticle(
    topic: HelpTopic, tablet: Boolean, scroll: LazyListState, modifier: Modifier,
    book: HelpManual, follow: (String) -> Unit,
) {
    val chapter = topic.chapter
    var photo by remember(chapter.id) { mutableStateOf<Pair<ImageBitmap, String>?>(null) }
    // One lazy item per section keeps the table of contents and saved location stable
    // when screenshots load, the panel changes width or a gallery is expanded.
    BoxWithConstraints(modifier) {
        val finalHeight = (maxHeight - 30.dp).coerceAtLeast(0.dp)
        LazyColumn(Modifier.fillMaxSize().testTag("help-reader-${topic.id}"), state = scroll,
            contentPadding = PaddingValues(15.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            itemsIndexed(chapter.steps, key = { _, step -> chapter.id + "-" + step.num }) { index, step ->
                val id = chapter.id + "-" + step.num
                val section = checkNotNull(book.find(id))
                val end = index == chapter.steps.lastIndex
                Column(Modifier.fillMaxWidth().heightIn(min = if (end) finalHeight else 0.dp)
                    .testTag("help-section-$id"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (index == 0) {
                        HelpHeading(chapter.title, 23)
                        HelpParagraph(chapter.intro, false, follow)
                    }
                    if (step.group.isNotEmpty()) HelpHeading(step.group, 21)
                    HelpHeading(step.title, 18)
                    if (tablet && id == "04-06") {
                        ReviewNote("拖出标签仅适用于电脑。平板可以在应用内切换标签和分屏，不能拖出独立窗口。", TradingColors.Caution)
                    }
                    HelpSection(section, book, follow, { photo = it to step.title })
                }
            }
        }
    }
    photo?.let { (image, title) -> HelpPhotoDialog(image, title) { photo = null } }
}

@Composable
private fun HelpHeading(title: String, size: Int) {
    Text(title, Modifier.semantics { heading() }, color = TradingColors.Ink,
        fontSize = size.sp, lineHeight = (size + 9).sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun HelpSection(topic: HelpTopic, book: HelpManual, follow: (String) -> Unit, show: (ImageBitmap) -> Unit) {
    val step = topic.step
    val c = TradingColors
    val extra = remember(step) { step.blocks.filter { it.extra } }
    var expanded by rememberSaveable(topic.id) { mutableStateOf(false) }
    for (block in step.blocks) {
        when {
            block.extra -> Unit
            block.image != null -> HelpPicture(block, step.title, show)
            block.cells.isNotEmpty() -> Row(Modifier.fillMaxWidth()
                .background(if (block.note) c.Selection else c.Raised, RoundedCornerShape(7.dp)).padding(9.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                block.cells.forEach { cell ->
                    Text(cell, Modifier.weight(1f), color = c.Ink, fontSize = 13.sp, lineHeight = 20.sp,
                        fontWeight = if (block.note) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
            else -> HelpParagraph(block.text, block.note, follow)
        }
    }
    HelpExample(topic.id)
    if (extra.isNotEmpty()) {
        TextButton({ expanded = !expanded }, Modifier.testTag("help-extra-${topic.id}")) {
            Text(if (expanded) "收起操作截图" else "更多操作截图（${extra.size}）")
        }
        if (expanded) extra.forEach { HelpPicture(it, step.title, show) }
    }
    if (step.related.isNotEmpty()) {
        Text(if (topic.index == topic.chapter.steps.lastIndex) "另请阅读" else "相关操作",
            color = c.Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        for (id in step.related) {
            val target = checkNotNull(book.find(id))
            Text(target.step.title, Modifier.fillMaxWidth().testTag("help-related-${topic.id}-$id")
                .clickable { follow(id) }.padding(vertical = 5.dp),
                color = c.Accent, fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
    HorizontalDivider(color = c.Border)
}

@Composable
private fun HelpParagraph(text: String, note: Boolean, follow: (String) -> Unit) {
    val c = TradingColors
    val style = if (note) Modifier.fillMaxWidth().background(c.Accent.copy(alpha = .08f),
        RoundedCornerShape(9.dp)).padding(11.dp) else Modifier
    val accent = c.Accent
    val body = remember(text, accent, follow) {
        buildAnnotatedString {
            var start = 0
            for (match in helpMarkup.findAll(text)) {
                append(text.substring(start, match.range.first))
                val (bold, id, caption) = match.destructured
                if (id.isEmpty()) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(bold) }
                } else {
                    withLink(LinkAnnotation.Clickable(id) { follow(id) }) {
                        withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) { append(caption) }
                    }
                }
                start = match.range.last + 1
            }
            append(text.substring(start))
        }
    }
    Text(body, style, color = c.Ink, fontSize = 15.sp, lineHeight = 25.sp)
}

@Composable
private fun HelpPicture(block: HelpBlock, label: String, show: (ImageBitmap) -> Unit) {
    val number = block.image ?: return
    val c = TradingColors
    var missing by remember(number) { mutableStateOf(false) }
    val photo by produceState<ImageBitmap?>(null, number) {
        try {
            value = withContext(Dispatchers.Default) {
                Res.readBytes("$HELP_ROOT/$number.png").decodeToImageBitmap()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            missing = true
        }
    }
    val image = photo
    val shape = RoundedCornerShape(9.dp)
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp, max = 480.dp).clip(shape)
        .border(1.dp, c.Border, shape).background(c.Shell).testTag("help-picture-$number")
        .clickable(enabled = image != null, onClickLabel = "放大截图") { image?.let(show) },
        contentAlignment = Alignment.Center) {
        val area = Modifier.widthIn(max = block.width.dp).fillMaxWidth()
            .aspectRatio(block.width.toFloat() / block.height)
        if (image == null) {
            if (missing) Text("本地图片不可用", Modifier.padding(9.dp), color = c.Muted)
            else Spacer(area)
        } else {
            Image(image, label, area, contentScale = ContentScale.Fit)
            Icon(AppIcons.ZoomIn, null, Modifier.align(Alignment.BottomEnd).padding(5.dp)
                .background(c.Surface.copy(alpha = .92f), RoundedCornerShape(6.dp)).padding(4.dp).size(16.dp), tint = c.Ink)
        }
    }
}

@Composable
private fun HelpPhotoDialog(image: ImageBitmap, title: String, close: () -> Unit) {
    var zoom by remember(image) { mutableFloatStateOf(1f) }
    val c = TradingColors
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(c.Shell).safeDrawingPadding().testTag("help-photo")
            .onPreviewKeyEvent {
                if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) { close(); true } else false
            }) {
            Row(Modifier.fillMaxWidth().background(c.Surface).padding(start = 14.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = c.Ink, fontWeight = FontWeight.SemiBold)
                ActionIcon(AppIcons.ZoomOut, "缩小", "help-zoom-out", enabled = zoom > 1f) {
                    zoom = (zoom / 1.5f).coerceAtLeast(1f)
                }
                TextButton({ zoom = 1f }, Modifier.testTag("help-fit")) { Text("适应窗口") }
                ActionIcon(AppIcons.ZoomIn, "放大", "help-zoom-in", enabled = zoom < 6f) {
                    zoom = (zoom * 1.5f).coerceAtMost(6f)
                }
                ActionIcon(AppIcons.Close, "关闭图片", "help-photo-close", onClick = close)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                val ratio = image.width.toFloat() / image.height
                val width = minOf(maxWidth, maxHeight * ratio, with(LocalDensity.current) { image.width.toDp() }) * zoom
                val h = rememberScrollState()
                val v = rememberScrollState()
                Box(Modifier.fillMaxSize().horizontalScroll(h).verticalScroll(v), contentAlignment = Alignment.Center) {
                    Image(image, title, Modifier.size(width, width / ratio).clickable {
                        zoom = if (zoom == 1f) 2f else 1f
                    }, contentScale = ContentScale.Fit)
                }
            }
        }
    }
}
