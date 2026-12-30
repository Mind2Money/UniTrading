package com.unitrading.chart.drawing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.app.UiLanguage
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartColorButton
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.LineSample
import com.unitrading.ui.LocalCommunity
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.SettingsBlock
import com.unitrading.ui.StyleChoices
import com.unitrading.ui.TradingColors
import com.unitrading.ui.TradingFormDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ParagraphControls(current: DrawingParagraph, tag: String, change: (DrawingParagraph) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun name(font: DrawingFont) = when (font) {
        DrawingFont.DEFAULT -> if (en) "Default" else "默认"
        DrawingFont.SERIF -> if (en) "Serif" else "衬线"
        DrawingFont.MONO -> if (en) "Mono" else "等宽"
    }
    fun align(position: ParagraphAlign) = when (position) {
        ParagraphAlign.LEFT -> if (en) "Left" else "左对齐"
        ParagraphAlign.CENTER -> if (en) "Center" else "居中"
        ParagraphAlign.RIGHT -> if (en) "Right" else "右对齐"
    }
    StyleChoices(if (en) "Font" else "字体", DrawingFont.entries, current.font, true, "$tag-face",
        { name(it) }, { change(current.copy(font = it)) }) { font, color ->
        Text(name(font), color = color, maxLines = 1, style = MaterialTheme.typography.labelMedium)
    }
    StyleChoices(if (en) "Alignment" else "段落对齐", ParagraphAlign.entries, current.align, true, "$tag-paragraph",
        { align(it) }, { change(current.copy(align = it)) }) { position, color ->
        Text(align(position), color = color, maxLines = 1, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun CaptionTextField(text: String, tag: String, enabled: Boolean, onText: (String) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    var field by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    fun edit(next: TextFieldValue) {
        field = next
        if (text != next.text) onText(next.text)
    }
    OutlinedTextField(value, ::edit, Modifier.fillMaxWidth().testTag(tag), readOnly = !enabled,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = TradingColors.Ink),
        shape = MaterialTheme.shapes.small, label = { Text(if (en) "Text" else "文字") }, minLines = 2, maxLines = 6)
    if (!enabled) return
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        Text(if (en) "Insert" else "插入", color = TradingColors.Muted, style = MaterialTheme.typography.labelMedium)
        listOf("price" to "价格", "date" to "日期", "symbol" to "品种", "timeframe" to "周期").forEach { (key, name) ->
            ToolChip(if (en) key else name, "$tag-insert-$key") {
                val start = value.selection.min
                val token = "{{$key}}"
                edit(TextFieldValue(text.replaceRange(start, value.selection.max, token), TextRange(start + token.length)))
            }
        }
    }
    if ("{{" in text) Text(if (en) "Price and date use the first anchor. Symbol and interval follow this chart."
        else "价格、日期取第一个锚点，品种和周期跟随当前图表。",
        style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
}

@Composable
internal fun CaptionTools(library: CaptionLibrary, d: Drawing, tag: String, apply: (Drawing) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    val community = LocalCommunity.current
    val api = community?.drawingTemplates
    val epoch = api?.session?.invoke()
    val local = library.local
    val remote = library.cloud(api, epoch)
    var open by remember(d.id, library, api, epoch) { mutableStateOf(false) }
    LaunchedEffect(library) {
        if (library.local == null) try { library.load() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The manager offers a retry without replacing unreadable data. */ }
    }
    LaunchedEffect(library, api, epoch) {
        if (api != null && epoch != null) library.restorePins(api, epoch)
    }
    fun use(item: CaptionTemplate, cloud: Boolean) {
        if (cloud && (epoch == null || api.session() != epoch)) return
        apply(item.applyTo(d, library.local?.mode ?: CaptionMode.FULL))
        open = false
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(start = 3.dp, end = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ToolChip(if (en) "Text templates" else "文字模板", tag) { open = true }
        @Composable fun shortcuts(book: CaptionBook?, cloud: Boolean) {
            book?.items?.forEachIndexed { index, item ->
                if (item.favorite) ToolChip((if (cloud) "☁ " else "") + item.name, "$tag-$cloud-$index",
                    active = item.text == d.text, dot = colorOf(item.color)) { use(item, cloud) }
            }
        }
        shortcuts(local?.book, false)
        shortcuts(remote?.book, true)
    }
    if (open) key(library, d.id, api, epoch) {
        CaptionManager(library, d, api, epoch, community?.account, { open = false }, ::use)
    }
}

private data class CaptionEdit(val index: Int?, val book: CaptionBook, val value: CaptionTemplate)
private data class CaptionDeletion(val index: Int, val book: CaptionBook)

@Composable
private fun CaptionManager(
    library: CaptionLibrary, drawing: Drawing, api: AccountDrawingTemplates?, epoch: Long?,
    signIn: (() -> Unit)?, dismiss: () -> Unit, use: (CaptionTemplate, Boolean) -> Unit,
) {
    val english = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, en: String) = if (english) en else zh
    val scope = rememberCoroutineScope()
    var cloud by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<CaptionEdit?>(null) }
    var deleting by remember { mutableStateOf<CaptionDeletion?>(null) }
    val local = library.local
    val account = library.cloud(api, epoch)
    val book = if (cloud) account?.book else local?.book

    fun submit(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message = when ((e as? TemplateFailure)?.status) {
                    401, 403 -> t("请重新登录社区。", "Sign in again.")
                    409 -> t("模板已更改，请刷新后重试。", "Templates changed. Refresh and try again.")
                    413, 422 -> t("已达到容量上限，请缩短文字或删除部分模板。", "Storage full. Shorten text or remove a template.")
                    429 -> t("请求频繁，请稍后刷新。", "Too many requests. Try again shortly.")
                    else -> t("读写失败，请刷新后核对。", "Could not access templates. Refresh to verify.")
                }
            } finally { busy = false }
        }
    }
    fun refresh() = submit {
        if (cloud) library.sync(checkNotNull(api), checkNotNull(epoch)) else library.load()
    }
    fun store(next: CaptionBook) = submit {
        if (cloud) library.sync(checkNotNull(api), checkNotNull(epoch), checkNotNull(account), next)
        else library.save(checkNotNull(local), local.copy(book = next))
        editing = null
        deleting = null
    }
    fun copyToOther(item: CaptionTemplate) = submit {
        if (!cloud) library.sync(checkNotNull(api), checkNotNull(epoch))
        val remote = library.cloud(api, epoch)
        val target = if (cloud) local?.book else remote?.book
        checkNotNull(target)
        if (target.items.any { it.name.equals(item.name, true) }) {
            message = t("目标已有同名模板，请先修改名称。", "Name already in use at the destination. Rename first.")
        } else if (target.items.size >= 100) {
            message = t("目标已满，最多 100 项。", "Destination is full (100).")
        } else {
            val next = target.put(null, item)
            if (cloud) library.save(checkNotNull(local), local.copy(book = next))
            else library.sync(checkNotNull(api), checkNotNull(epoch), checkNotNull(remote), next)
            message = if (cloud) t("已复制到本机", "Copied to this device") else t("已保存到云端", "Saved to your account")
        }
    }
    fun close() {
        if (busy) return
        if (editing != null || deleting != null) {
            editing = null
            deleting = null
            message = ""
        } else dismiss()
    }
    val edit = editing
    val pending = deleting
    val duplicate = edit != null && edit.book.items.withIndex().any {
        it.index != edit.index && it.value.name.equals(edit.value.name.trim(), ignoreCase = true)
    }
    val draft = edit?.value?.let { it.copy(name = it.name.trim()) }
    val inList = edit == null && pending == null
    TradingFormDialog(onDismissRequest = ::close, modifier = Modifier.testTag("caption-manager"),
        title = {
            Text(when {
                pending != null -> t("删除文字模板", "Delete text template")
                edit == null -> t("文字模板", "Text templates")
                edit.index == null -> t("新建文字模板", "New text template")
                else -> t("编辑文字模板", "Edit text template")
            })
        },
        dismissButton = { DialogCancelButton(::close, Modifier.testTag("caption-close"), enabled = !busy) {
            Text(if (inList) t("关闭", "Close") else t("取消", "Cancel"))
        } },
        confirmButton = {
            when {
                edit != null && draft != null -> DialogActionButton({
                    if (book != edit.book) message = t("模板已更新，请返回后重试。", "Templates changed. Go back and try again.")
                    else store(edit.book.put(edit.index, draft))
                }, Modifier.testTag("caption-save"), enabled = !busy && draft.valid() && !duplicate) {
                    Text(if (cloud) t("保存到云端", "Save to account") else t("保存到本机", "Save locally"))
                }
                pending != null -> DialogActionButton({
                    if (book != pending.book) message = t("模板已更新，请返回后重试。", "Templates changed. Go back and try again.")
                    else store(pending.book.remove(pending.index))
                },
                    Modifier.testTag("caption-confirm-delete"), enabled = !busy) { Text(t("删除", "Delete")) }
                else -> DialogActionButton({
                    editing = CaptionEdit(null, checkNotNull(book), CaptionTemplate.from(drawing))
                    message = ""
                }, Modifier.testTag("caption-new"), enabled = !busy && book != null && book.items.size < 100) {
                    Text(t("从当前绘图新建", "New from drawing"))
                }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message, Modifier.testTag("caption-message"), color = TradingColors.Accent,
                    style = MaterialTheme.typography.bodySmall)
                when {
                    edit != null -> CaptionForm(edit.value, duplicate) { editing = edit.copy(value = it) }
                    pending != null -> Text(t("确认删除「${pending.book.items[pending.index].name}」？",
                        "Delete “${pending.book.items[pending.index].name}”?"))
                    else -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!cloud, { cloud = false; message = "" }, enabled = !busy,
                                label = { Text(t("本机", "Device")) }, modifier = Modifier.testTag("caption-device"))
                            FilterChip(cloud, {
                                if (epoch == null) { dismiss(); signIn?.invoke() }
                                else { cloud = true; refresh() }
                            }, enabled = !busy && (epoch != null || signIn != null),
                                label = { Text(if (epoch != null) t("云端", "Account") else t("登录社区", "Sign in")) },
                                modifier = Modifier.testTag("caption-cloud"))
                            Spacer(Modifier.weight(1f))
                            ActionIcon(AppIcons.Sync, t("刷新", "Refresh"), "caption-refresh", enabled = !busy, onClick = ::refresh)
                        }
                        if (local != null) {
                            fun label(mode: CaptionMode) = when (mode) {
                                CaptionMode.CONTENT -> t("仅内容", "Text only")
                                CaptionMode.FORMATTED -> t("含文字格式", "Formatted")
                                CaptionMode.FULL -> t("含线条样式", "With line")
                            }
                            StyleChoices(t("应用", "Apply"), CaptionMode.entries, local.mode, !busy, "caption-mode",
                                { label(it) }, { mode -> submit { library.save(local, local.copy(mode = mode)) } }) { mode, color ->
                                Text(label(mode), style = MaterialTheme.typography.labelMedium, color = color, maxLines = 1)
                            }
                        }
                        Text(t("点击名称应用，星标模板可在绘图工具条直接使用。", "Select a name to apply. Stars pin templates to the drawing bar."),
                            style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                            if (!busy && book?.items?.isEmpty() == true) Text(t("暂无文字模板", "No templates yet"))
                            book?.items?.forEachIndexed { index, item ->
                                CaptionRow(item, index, book.items.lastIndex, !busy, cloud, epoch != null,
                                    onSelect = { use(item, cloud) },
                                    onStar = { store(book.put(index, item.copy(favorite = !item.favorite))) },
                                    onMove = { store(book.move(index, it)) },
                                    onEdit = { editing = CaptionEdit(index, book, item); message = "" },
                                    onDelete = { deleting = CaptionDeletion(index, book); message = "" },
                                    onCopy = { copyToOther(item) })
                            }
                        }
                    }
                }
            }
        })
}

@Composable
private fun CaptionRow(
    item: CaptionTemplate, index: Int, last: Int, enabled: Boolean, cloud: Boolean, signedIn: Boolean,
    onSelect: () -> Unit, onStar: () -> Unit, onMove: (Int) -> Unit, onEdit: () -> Unit,
    onDelete: () -> Unit, onCopy: () -> Unit,
) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    val button = Modifier.size(32.dp)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        ActionIcon(if (item.favorite) AppIcons.Star else AppIcons.StarBorder, if (en) "Favorite" else "收藏",
            "caption-star-$index", button, enabled, if (item.favorite) TradingColors.Accent else TradingColors.Muted, 18.dp, onStar)
        Row(Modifier.weight(1f).clickable(enabled, onClick = onSelect).testTag("caption-use-$index")
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(9.dp).background(colorOf(item.color), CircleShape))
            Column {
                Text(item.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                if (item.text != item.name) Text(item.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        ActionIcon(AppIcons.ExpandLess, if (en) "Move up" else "上移", "caption-up-$index", button,
            enabled && index > 0, iconSize = 19.dp) { onMove(index - 1) }
        ActionIcon(AppIcons.ExpandMore, if (en) "Move down" else "下移", "caption-down-$index", button,
            enabled && index < last, iconSize = 19.dp) { onMove(index + 1) }
        if (signedIn) TextButton(onClick = onCopy, enabled = enabled, contentPadding = PaddingValues(3.dp),
            modifier = Modifier.testTag("caption-copy-$index")) {
            Text(if (cloud) (if (en) "Get" else "下载") else (if (en) "Upload" else "上传"),
                style = MaterialTheme.typography.labelMedium)
        }
        ActionIcon(AppIcons.Edit, if (en) "Edit" else "编辑", "caption-edit-$index", button,
            enabled, iconSize = 17.dp, onClick = onEdit)
        ActionIcon(AppIcons.Delete, if (en) "Delete" else "删除", "caption-delete-$index", button,
            enabled, iconSize = 17.dp, onClick = onDelete)
    }
    HorizontalDivider(color = TradingColors.Border)
}

@Composable
private fun CaptionForm(value: CaptionTemplate, duplicate: Boolean, change: (CaptionTemplate) -> Unit) {
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(value.name, { change(value.copy(name = it)) }, Modifier.fillMaxWidth().testTag("caption-name"),
            singleLine = true, label = { Text(if (en) "Template name" else "模板名称") },
            isError = duplicate || value.name.length > 48)
        if (duplicate || value.name.length > 48 || value.text.length > 1024) {
            Text(if (duplicate) (if (en) "Name already in use." else "已存在同名模板。")
                else if (en) "Up to 48 characters for the name and 1024 for the text." else "名称最多 48 字，文字最多 1024 字。",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        CaptionTextField(value.text, "caption-body", true) { change(value.copy(text = it)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (en) "Text" else "文字", style = MaterialTheme.typography.bodySmall)
            ChartColorButton("文字颜色", value.color, "caption-color") { change(value.copy(color = it)) }
            ToolChip(if (en) "Bold" else "粗体", "caption-bold", value.bold) { change(value.copy(bold = !value.bold)) }
            ToolChip(if (en) "Italic" else "斜体", "caption-italic", value.italic) { change(value.copy(italic = !value.italic)) }
            Spacer(Modifier.weight(1f))
            ToolChip(if (en) "Favorite" else "收藏", "caption-favorite", value.favorite) {
                change(value.copy(favorite = !value.favorite))
            }
        }
        ParagraphControls(value.paragraph, "caption") { change(value.copy(paragraph = it)) }
        StyleChoices("字号", listOf(10, 12, 14, 16, 20, 24, 28), value.size, true, "caption-size",
            { it.toString() }, { change(value.copy(size = it)) }) { size, color -> Text(size.toString(), color = color) }
        SettingsBlock("文字位置") {
            CaptionPositionGrid(value.slot, true, value.gap ?: 2, "caption-slot",
                { change(value.copy(slot = it)) }, { change(value.copy(gap = it)) })
        }
        SettingsBlock(if (en) "Line style" else "线条样式") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChartColorButton("线条颜色", value.lineColor, "caption-line-color") { change(value.copy(lineColor = it)) }
                StyleChoices(if (en) "Width" else "线宽", (1..5).toList(), value.width.toInt(), true, "caption-width",
                    { "$it px" }, { change(value.copy(width = it.toFloat())) }) { size, color ->
                    Text(size.toString(), color = color)
                }
            }
            StyleChoices(if (en) "Pattern" else "线型", DrawingDash.entries, value.dash, true, "caption-dash",
                { if (en) it.name else it.label }, { change(value.copy(dash = it)) }) { dash, color ->
                LineSample(Modifier.width(44.dp), IndicatorLinePattern.valueOf(dash.name), color, value.width.toInt())
            }
        }
    }
}
