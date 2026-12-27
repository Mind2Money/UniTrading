package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.compose.ui.text.buildAnnotatedString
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
    val c = TradingColors
    val step = topic.step
    var photo by remember(topic.id) { mutableStateOf<ImageBitmap?>(null) }
    LazyColumn(modifier.testTag("help-reader-${topic.id}"), state = scroll, contentPadding = PaddingValues(15.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)) {
        item(key = "title-${topic.id}") {
            Text("第 ${topic.chapter.id} 章    ·    步骤 ${step.num} / ${topic.chapter.steps.size}",
                color = c.Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(step.title, Modifier.padding(top = 5.dp).semantics { heading() }, color = c.Ink,
                fontSize = 19.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold)
            if (topic.index == 0) Text(topic.chapter.intro, Modifier.padding(top = 9.dp), color = c.Muted,
                fontSize = 14.sp, lineHeight = 22.sp)
        }
        if (tablet && topic.id == "04-06") item {
            ReviewNote("拖出标签仅适用于电脑。平板可以在应用内切换标签和分屏，不能拖出独立窗口。", c.Caution)
        }
        itemsIndexed(step.blocks, key = { i, _ -> "${topic.id}-$i" }) { _, block ->
            when {
                block.image != null -> HelpPicture(block, step.title) { photo = it }
                block.cells.isNotEmpty() -> Row(Modifier.fillMaxWidth().background(if (block.note) c.Selection else c.Raised,
                    RoundedCornerShape(7.dp)).padding(9.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    block.cells.forEach { cell ->
                        Text(cell, Modifier.weight(1f), color = c.Ink, fontSize = 13.sp, lineHeight = 20.sp,
                            fontWeight = if (block.note) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
                else -> {
                    val text = block.text
                    val split = text.indexOf('　')
                    val style = if (block.note) Modifier.fillMaxWidth().background(c.Accent.copy(alpha = .08f),
                        RoundedCornerShape(9.dp)).padding(11.dp) else Modifier
                    Text(buildAnnotatedString {
                        if (split in 1..21) {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = c.Accent)) {
                                append(text.take(split))
                            }
                            append(text.drop(split))
                        } else append(text)
                    }, style, color = c.Ink, fontSize = 14.sp, lineHeight = 23.sp)
                }
            }
        }
        if (step.related.isNotEmpty()) {
            item(key = "more-${topic.id}") {
                HorizontalDivider(color = c.Border)
                Text("相关操作", Modifier.padding(top = 12.dp), color = c.Muted, fontSize = 13.sp)
            }
            items(step.related, key = { "related-$it" }) { id ->
                book.find(id)?.let { target ->
                    HelpRow(id, target.step.title, null, "help-related-$id") { follow(id) }
                }
            }
        }
    }
    photo?.let { HelpPhotoDialog(it, step.title) { photo = null } }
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
