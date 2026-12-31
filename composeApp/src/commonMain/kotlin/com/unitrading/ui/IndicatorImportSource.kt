package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.offersPineV5Import

@Composable
internal fun ImportPath(draft: ImportDraft, t: ImportLabels) {
    val p = LocalIndicatorPalette.current
    val shape = RoundedCornerShape(7.dp)
    var focused by remember { mutableStateOf(false) }
    Text(t("库路径", "Library path"), color = p.sub, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    BasicTextField(draft.path, { draft.path = it; draft.error = null },
        Modifier.fillMaxWidth().height(40.dp).testTag("pine-library-path").onFocusChanged { focused = it.isFocused }
            .background(p.input, shape).border(1.dp, if (focused) p.blue else p.line, shape).padding(horizontal = 12.dp),
        enabled = !draft.busy, singleLine = true, textStyle = TextStyle(color = p.ink, fontSize = 13.sp),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), cursorBrush = SolidColor(p.blue),
        decorationBox = { input ->
            Box(contentAlignment = Alignment.CenterStart) {
                if (draft.path.isEmpty()) Text(t("作者/库名/版本", "Author/Library/Version"), color = p.dim, fontSize = 13.sp)
                input()
            }
        })
    Spacer(Modifier.height(16.dp))
}

@Suppress("DEPRECATION")
@Composable
internal fun ImportEditor(draft: ImportDraft, t: ImportLabels, small: Boolean, example: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val shape = RoundedCornerShape(9.dp)
    val clipboard = LocalClipboardManager.current
    val focus = remember { FocusRequester() }
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    var focused by remember { mutableStateOf(false) }
    val text = draft.code.text
    val lines = remember(text) { text.count { it == '\n' } + 1 }
    val type = TextStyle(color = p.ink, fontSize = 13.sp, lineHeight = 23.sp, fontFamily = FontFamily.Monospace)
    val numbers = type.copy(color = p.dim)
    val measurer = rememberTextMeasurer(cacheSize = 18)
    LaunchedEffect(text) { draft.error = null }
    Column(Modifier.fillMaxWidth().clip(shape).background(p.input)
        .border(1.dp, if (focused) p.blue else p.line, shape).padding(1.dp)) {
        Row(Modifier.fillMaxWidth().height(41.dp).background(p.rail).padding(horizontal = if (small) 10.dp else 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.testTag("indicator-pine-paste").clickable(!draft.busy, role = Role.Button,
                onClickLabel = t("粘贴", "Paste")) {
                val source = runCatching { clipboard.getText()?.text }.getOrNull()
                if (source == null) draft.error = t("剪贴板中没有文本。", "The clipboard does not contain text.")
                else draft.edit(source)
            }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IndicatorGlyph("CodeXml", p.sub, 16.dp)
                Text("Pine Script", fontSize = 13.sp, color = p.sub, maxLines = 1)
            }
            Spacer(Modifier.weight(1f))
            Text(t("填入示例", "Use example"), Modifier.testTag("indicator-import-example")
                .clickable(!draft.busy, role = Role.Button, onClick = example).padding(vertical = 7.dp),
                color = p.blue, fontSize = 13.sp)
            VerticalDivider(Modifier.height(19.dp), color = p.line)
            Text(t("清空", "Clear"), Modifier.testTag("indicator-import-clear")
                .clickable(!draft.busy, role = Role.Button) { draft.edit("") }.padding(vertical = 7.dp),
                fontSize = 13.sp, color = p.sub)
        }
        HorizontalDivider(color = p.line)
        Row(Modifier.fillMaxWidth().height(if (small) 210.dp else 226.dp).padding(vertical = 13.dp)) {
            // Only paint the visible gutter. A long source must not create thousands of nodes.
            Spacer(Modifier.width(if (lines < 1000) 41.dp else 62.dp).fillMaxHeight().clipToBounds().drawBehind {
                val step = 23.sp.toPx()
                val start = (vertical.value / step).toInt()
                val end = minOf(lines, start + (size.height / step).toInt() + 2)
                for (i in start until end) {
                    val label = measurer.measure((i + 1).toString(), numbers)
                    drawText(label, topLeft = Offset(size.width - label.size.width - 12.dp.toPx(), i * step - vertical.value))
                }
            })
            VerticalDivider(color = p.line)
            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 12.dp)) {
                if (text.isEmpty()) Text(t("在这里粘贴完整的 Pine 源码 · Ctrl + V", "Paste the full Pine source here · Ctrl + V"),
                    fontSize = 13.sp, lineHeight = 23.sp, color = p.dim)
                LaunchedEffect(Unit) { focus.requestFocus() }
                val width = maxWidth
                Box(Modifier.fillMaxSize().horizontalScroll(horizontal)) {
                    BasicTextField(state = draft.code, modifier = Modifier.widthIn(min = width, max = 4096.dp).fillMaxHeight().focusRequester(focus)
                        .onFocusChanged { focused = it.isFocused }.testTag(if (draft.dependency) "pine-library-source" else "indicator-pine-add-source"),
                        enabled = !draft.busy, textStyle = type, cursorBrush = SolidColor(p.blue),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), scrollState = vertical,
                        inputTransformation = InputTransformation {
                            if (length > MAX_PINE_SOURCE_LENGTH) {
                                revertAllChanges()
                                draft.error = t("Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。",
                                    "Pine source is limited to $MAX_PINE_SOURCE_LENGTH characters.")
                            }
                        })
                }
            }
        }
    }
}

@Composable
internal fun ImportQueue(draft: ImportDraft, t: ImportLabels, checks: List<ImportCheck>?, small: Boolean,
                         choose: () -> Unit, changeType: (String?, ImportSource?) -> Unit, preview: (ImportSource) -> Unit) {
    val p = LocalIndicatorPalette.current
    Row(Modifier.fillMaxWidth().padding(bottom = 15.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(t("待导入", "Import queue") + "  " + draft.files.size,
            Modifier.weight(1f), color = p.ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Row(Modifier.testTag("indicator-pine-import").clickable(!draft.busy, role = Role.Button, onClick = choose),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            IndicatorGlyph(if (draft.dependency) "RotateCcw" else "Plus", p.blue, 16.dp)
            Text(if (draft.dependency) t("重新选择", "Choose again") else t("添加文件", "Add files"), color = p.blue, fontSize = 13.sp)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        draft.files.forEachIndexed { index, item ->
            Row(Modifier.fillMaxWidth().testTag("indicator-import-row-$index").border(1.dp, p.line, RoundedCornerShape(9.dp))
                .padding(start = if (small) 10.dp else 15.dp, end = 11.dp, top = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(if (small) 5.dp else 11.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!small) Box(Modifier.size(39.dp, 42.dp).background(p.selected, RoundedCornerShape(7.dp)),
                    contentAlignment = Alignment.Center) { IndicatorGlyph("FileCode2", p.blue, 23.dp) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(item.file.orEmpty(), color = p.ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ImportStatus(draft, t, index, checks?.getOrNull(index), changeType)
                }
                if (item.failure == null) ImportIcon("PencilLine", "indicator-import-preview-$index", t("查看文件内容", "View source"),
                    !draft.busy, true) { preview(item) }
                ImportIcon("X", "indicator-import-remove-$index", t("移除文件", "Remove file"), !draft.busy, true) {
                    draft.files = draft.files.filterIndexed { i, _ -> i != index }
                    draft.error = null
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImportStatus(draft: ImportDraft, t: ImportLabels, index: Int, check: ImportCheck?,
                          changeType: (String?, ImportSource?) -> Unit) {
    val p = LocalIndicatorPalette.current
    val row = draft.sources[index]
    val error = check?.error
    val size = if (draft.paste) 13.sp else 12.sp
    val tag = if (error != null) "indicator-picker-error" else "indicator-picker-status"
    val language = LocalLanguage.current
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            check == null -> Text(t("检查依赖并编译…", "Checking dependencies…"), color = p.sub, fontSize = size)
            error != null -> {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IndicatorGlyph("CircleAlert", p.coral, 15.dp)
                    Text(language.render(error), Modifier.testTag(tag), color = p.coral, fontSize = size, lineHeight = 19.sp)
                }
                if (check.missing != null && !draft.dependency) Text(t("导入依赖库", "Import library"),
                    Modifier.testTag("indicator-import-missing").clickable(!draft.busy) { changeType(check.missing, null) },
                    fontSize = size, color = p.blue)
                if (check.wrongType && draft.sources.size == 1) Text(
                    if (draft.dependency) t("导入指标", "Import indicator") else t("导入依赖库", "Import library"),
                    Modifier.testTag("indicator-import-switch-type").clickable(!draft.busy) { changeType(null, row) },
                    fontSize = size, color = p.blue)
            }
            else -> {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    IndicatorGlyph("CircleCheck", p.mint, 16.dp)
                    Text(check.title, Modifier.testTag(tag), color = p.text, fontSize = size,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Pine v${check.version}", Modifier.background(p.selected, RoundedCornerShape(5.dp)).padding(7.dp, 2.dp),
                        color = p.blue, fontSize = 12.sp, lineHeight = 18.sp)
                    val where = if (draft.dependency) t("函数库", "Library") else if (check.overlay) t("主图", "Overlay") else t("副图", "Pane")
                    Text(where, Modifier.background(p.hi, RoundedCornerShape(5.dp)).padding(7.dp, 2.dp),
                        color = p.text, fontSize = 12.sp, lineHeight = 18.sp)
                    if (check.duplicateTitle) Text(t("同名，另存副本", "Same name, saving a copy"), fontSize = 12.sp, color = p.blue)
                    if (!draft.dependency && offersPineV5Import(row.text)) Text(t("使用前需转换 v5", "Review v5 conversion"),
                        fontSize = 12.sp, color = p.gold)
                }
            }
        }
        if (row.original != null) {
            Text(row.conversion.orEmpty(), color = p.sub, fontSize = 12.sp, lineHeight = 18.sp)
            Text(t("恢复 v5 原稿", "Restore original v5"), Modifier.testTag("indicator-pine-undo-v5")
                .clickable(!draft.busy) { draft.change(index, row.copy(text = row.original, original = null, conversion = null)) },
                color = p.blue, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ImportPreview(text: String) {
    val p = LocalIndicatorPalette.current
    SelectionContainer {
        Text(text, Modifier.fillMaxWidth().heightIn(max = 420.dp).background(p.input, RoundedCornerShape(7.dp))
            .verticalScroll(rememberScrollState()).padding(15.dp), color = p.text,
            fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 21.sp)
    }
}
