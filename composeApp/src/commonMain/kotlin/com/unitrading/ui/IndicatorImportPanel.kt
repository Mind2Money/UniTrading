package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.unitrading.app.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.pine.*
import kotlinx.coroutines.*

internal class ImportLabels(val en: Boolean) {
    operator fun invoke(zh: String, english: String) = if (en) english else zh
}

@Composable
internal fun IndicatorImportPanel(
    controller: IndicatorController, library: IndicatorLibrary, dependency: Boolean, initialPath: String,
    onConfirmPine: ((IndicatorConfig, List<PineInputAnchor>) -> Unit)?, close: () -> Unit,
    pasteFirst: Boolean = false, saved: (String?) -> Unit,
) {
    val root = remember(dependency, initialPath, pasteFirst) { ImportDraft(dependency, initialPath, pasteFirst) }
    var draft by remember(root) { mutableStateOf(root) }
    var parent by remember(root) { mutableStateOf<ImportDraft?>(null) }
    key(draft) {
        ImportSheet(draft, library, controller, onConfirmPine, {
            if (!draft.busy) {
                val previous = parent
                if (previous == null) close() else { draft = previous; parent = null }
            }
        }, { path, source ->
            if (path != null) {
                parent = draft
                draft = ImportDraft(true, path)
            } else if (source != null) {
                draft = ImportDraft(!draft.dependency, pasteFirst = true).also { it.editor = source }
            }
        }) { id ->
            val previous = parent
            if (previous == null) saved(id) else {
                previous.error = null
                draft = previous
                parent = null
            }
        }
    }
}

@Composable
private fun ImportSheet(draft: ImportDraft, library: IndicatorLibrary, controller: IndicatorController,
                        onConfirmPine: ((IndicatorConfig, List<PineInputAnchor>) -> Unit)?,
                        back: () -> Unit, changeType: (String?, ImportSource?) -> Unit, saved: (String?) -> Unit) {
    val p = LocalIndicatorPalette.current
    val language = LocalLanguage.current
    val t = remember(language) { ImportLabels(language == UiLanguage.ENGLISH) }
    val scope = rememberCoroutineScope()
    val settings by library.settings.collectAsState()
    val items = draft.sources
    val dependency = draft.dependency
    var drag by remember { mutableStateOf(false) }
    var replace by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<ImportSource?>(null) }
    val files = rememberPineImportFiles(!dependency, !draft.busy && !replace && preview == null, { drag = it }, draft::receive)
    var checks by remember(items, draft.path, settings.pineLibraries, language) { mutableStateOf<List<ImportCheck>?>(null) }
    LaunchedEffect(items, draft.path, settings.pineLibraries, language) {
        if (draft.paste && draft.editor.text.isBlank()) return@LaunchedEffect
        if (draft.paste || dependency) delay(220)
        val scripts = settings.scripts
        val names = scripts.mapTo(mutableSetOf()) { it.title.trim().lowercase() }
        checks = items.map { item ->
            val result = inspectImport(item, library, dependency, draft.path, language)
            if (dependency || result.error != null || scripts.any { it.source == item.text }) result
            else result.copy(duplicateTitle = !names.add(result.title.trim().lowercase()))
        }
    }
    fun run(action: suspend () -> Unit) {
        if (draft.busy) return
        draft.busy = true
        draft.error = null
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (e: PineException) { draft.error = e.message ?: e.detail }
            catch (_: Exception) { draft.error = t("无法完成导入，请重试。", "Import failed. Please try again.") }
            finally { draft.busy = false }
        }
    }
    val example = if (dependency) LIBRARY_EXAMPLE else SCRIPT_EXAMPLE
    fun fillExample() {
        draft.paste = true
        draft.edit(example)
        if (dependency) draft.path = "Demo/SwingTools/1"
        replace = false
    }
    fun example() {
        if (draft.editor.text.isNotBlank() && draft.editor.text != example) replace = true else fillExample()
    }
    val v5 = remember(items, dependency) { if (dependency) -1 else items.indexOfFirst { offersPineV5Import(it.text) } }
    val enabled = !draft.busy && items.isNotEmpty() && items.all { it.failure == null && it.text.isNotBlank() } &&
        (!dependency || draft.path.isNotBlank()) && checks?.none { it.error != null } != false
    fun submit() {
        if (!enabled) return
        run {
            if (v5 >= 0) draft.convert(v5, library, language)
            else draft.submit(controller, library, language, onConfirmPine, saved)
        }
    }
    val outline = RoundedCornerShape(16.dp)
    BoxWithConstraints(Modifier.widthIn(max = 708.dp).fillMaxWidth().shadow(18.dp, outline)
        .clip(outline).background(p.bg).border(1.dp, p.line, outline).padding(1.dp)
        .then(files.drop).testTag("indicator-import-panel").onPreviewKeyEvent {
            if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when {
                it.key == Key.Enter && (it.isCtrlPressed || it.isMetaPressed) -> { submit(); true }
                it.key == Key.Escape -> { back(); true }
                else -> false
            }
        }) {
        val dpi = androidx.compose.ui.platform.LocalDensity.current
        val small = with(dpi) { constraints.maxWidth.toDp() < 590.dp }
        val short = with(dpi) { constraints.maxHeight.toDp() < 480.dp }
        val pad = if (small) 14.dp else 30.dp
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = if (small) 10.dp else 19.dp, top = if (small) 14.dp else 20.dp,
                bottom = if (small) 14.dp else 16.dp, end = if (small) 14.dp else 24.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                ImportIcon("ArrowLeft", "indicator-import-back", t("返回", "Back"), !draft.busy, click = back)
                Text(if (dependency) t("导入 Pine 依赖库", "Import Pine library") else t("导入指标", "Import indicators"),
                    Modifier.weight(1f), color = p.ink, fontWeight = FontWeight.SemiBold, fontSize = if (small) 18.sp else 20.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                ImportIcon("X", "indicator-import-close", t("关闭导入", "Close import"), !draft.busy, click = back)
            }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(horizontal = pad).padding(bottom = if (small) 16.dp else 24.dp)) {
                Row(Modifier.fillMaxWidth().background(p.input, RoundedCornerShape(10.dp)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (paste in listOf(false, true)) {
                        val active = draft.paste == paste
                        val color = if (active) p.blue else p.sub
                        val shape = RoundedCornerShape(7.dp)
                        val fill = if (p.bg.luminance() > .4f) p.bg else p.hi
                        Row(Modifier.weight(1f).height(39.dp).clip(shape)
                            .then(if (active) Modifier.background(fill).border(1.dp, p.line, shape) else Modifier)
                            .testTag(if (paste) "indicator-import-paste-tab" else "indicator-import-file-tab")
                            .semantics { selected = active }.clickable(!draft.busy, role = Role.Tab) {
                                draft.paste = paste
                                draft.error = null
                            }, verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)) {
                            IndicatorGlyph(if (paste) "ClipboardPaste" else "FileUp", color)
                            val count = if (draft.files.isEmpty()) "" else " (${draft.files.size})"
                            Text(if (paste) t("粘贴源码", "Paste source") else t("本地文件", "Local files") + count,
                                fontSize = if (small) 13.sp else 14.sp, color = color, maxLines = 1,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
                Spacer(Modifier.height(if (small) 15.dp else 22.dp))
                if (dependency) ImportPath(draft, t)
                when {
                    draft.paste -> {
                        ImportEditor(draft, t, small, ::example)
                        Spacer(Modifier.height(14.dp))
                        if (draft.editor.text.isBlank()) Text(t("粘贴后自动识别名称、版本和显示位置",
                            "Paste to detect the title, version and pane."), fontSize = 13.sp, lineHeight = 20.sp, color = p.sub)
                        else ImportStatus(draft, t, 0, checks?.firstOrNull(), changeType)
                    }
                    items.isEmpty() -> ImportDropZone(t, dependency, drag, small, short, files.choose)
                    else -> ImportQueue(draft, t, checks, small, files.choose, changeType) { preview = it }
                }
                draft.error?.takeUnless { message -> checks?.any { it.error == message } == true }?.let {
                    Text(language.render(it), Modifier.padding(top = 10.dp).testTag("indicator-picker-error")
                        .semantics { liveRegion = LiveRegionMode.Polite }, color = p.coral, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
            HorizontalDivider(color = p.line)
            ImportFooter(draft, t, enabled, small, v5 >= 0, back, ::example, ::submit)
        }
        if (drag) Box(Modifier.matchParentSize().padding(10.dp).background(p.selected.copy(alpha = .96f), outline)
            .border(2.dp, p.blue, outline), contentAlignment = Alignment.Center) {
            Text(t("松开以导入文件", "Drop files to import"), fontSize = 20.sp, color = p.blue, fontWeight = FontWeight.SemiBold)
        }
    }
    draft.prompt?.let { pending ->
        key(pending) {
            PineInputConfirmationDialog(pending.title, pending.fields,
                onCancel = { pending.answer.complete(null) }, onApply = { pending.answer.complete(it) })
        }
    }
    if (replace) TradingFormDialog({ replace = false }, title = { Text(t("替换编辑框内容？", "Replace the source?")) },
        text = { Text(t("当前源码将被示例替换。", "This replaces the current source with the example.")) },
        dismissButton = { DialogCancelButton({ replace = false }) { Text(t("取消", "Cancel")) } },
        confirmButton = { DialogActionButton(::fillExample) { Text(t("填入示例", "Use example")) } })
    preview?.let { row ->
        TradingFormDialog({ preview = null }, title = { Text(row.file.orEmpty()) },
            text = { ImportPreview(row.text) },
            confirmButton = { DialogActionButton({ preview = null }) { Text(t("完成", "Done")) } })
    }
}

@Composable
internal fun ImportIcon(name: String, tag: String, label: String, enabled: Boolean, compact: Boolean = false, click: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Box(Modifier.size(if (compact) 28.dp else 33.dp).testTag(tag).clip(RoundedCornerShape(7.dp))
        .background(if (hovered) p.hi else Color.Transparent).hoverable(source)
        .semantics { contentDescription = label }.clickable(enabled, role = Role.Button, onClick = click),
        contentAlignment = Alignment.Center) {
        IndicatorGlyph(name, p.text, if (compact) 16.dp else 20.dp)
    }
}

@Composable
private fun ImportDropZone(t: ImportLabels, dependency: Boolean, dragging: Boolean, small: Boolean, short: Boolean, choose: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val accent = hovered || dragging
    val rounded = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().heightIn(min = when { short -> 142.dp; small -> 244.dp; else -> 306.dp }).clip(rounded)
        .background(lerp(p.bg, p.selected, if (accent) .48f else .27f))
        .drawBehind {
            drawRect(Brush.radialGradient(listOf(p.blue.copy(alpha = .08f), Color.Transparent),
                center = Offset(size.width / 2, size.height / 4), radius = size.width * .49f))
            drawRoundRect(if (accent) p.blue else p.edge, cornerRadius = CornerRadius(12.dp.toPx()),
                style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))))
        }.testTag("indicator-pine-import").hoverable(source).clickable(role = Role.Button, onClick = choose),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        val sheet = RoundedCornerShape(10.dp)
        if (!short) Box(Modifier.padding(top = 4.dp).size(120.dp, 84.dp)) {
            for (right in listOf(false, true)) {
                Box(Modifier.offset(if (right) 51.dp else 14.dp, 17.dp).size(57.dp, 68.dp).rotate(if (right) 19f else -19f)
                    .shadow(7.dp, sheet).background(lerp(p.bg, p.selected, .24f), sheet).border(1.dp, p.edge, sheet))
            }
            Box(Modifier.offset(30.dp).size(60.dp, 75.dp).shadow(10.dp, sheet)
                .background(Brush.linearGradient(listOf(lerp(p.solid, Color.White, .43f), p.solid, lerp(p.solid, Color.Black, .12f))), sheet)
                .border(1.dp, p.onSolid.copy(alpha = .35f), sheet), contentAlignment = Alignment.Center) {
                Box(Modifier.offset(y = (-5).dp)) { IndicatorGlyph("CodeXml", p.onSolid, 32.dp) }
                Box(Modifier.offset(y = 22.dp).size(23.dp, 2.dp).background(p.onSolid.copy(alpha = .5f), sheet))
            }
        }
        Text(if (dependency) t("拖放依赖库文件到这里", "Drop a library file here") else t("拖放指标文件到这里", "Drop indicator files here"),
            Modifier.padding(top = if (short) 0.dp else 17.dp), color = p.ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, lineHeight = 26.sp)
        Text(if (dependency) t("支持 .pine 和 .txt", "Supports .pine and .txt")
            else t("支持 .pine 和 .txt，可批量导入", "Select one or more .pine or .txt files"),
            Modifier.padding(top = 7.dp, bottom = if (short) 12.dp else 23.dp), color = p.sub, fontSize = 13.sp, lineHeight = 19.sp)
        Row(Modifier.height(39.dp).background(p.solid, RoundedCornerShape(8.dp)).padding(horizontal = 21.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IndicatorGlyph("FolderOpen", p.onSolid)
            Text(t("选择文件", "Choose files"), fontSize = 14.sp, color = p.onSolid)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ImportFooter(draft: ImportDraft, t: ImportLabels, enabled: Boolean, small: Boolean, v5: Boolean, back: () -> Unit,
                         example: () -> Unit, submit: () -> Unit) {
    val p = LocalIndicatorPalette.current
    val items = draft.sources
    val space = if (small) 14.dp else 30.dp
    if (!draft.paste && items.isEmpty()) {
        Row(Modifier.fillMaxWidth().background(p.rail).heightIn(min = 64.dp).padding(horizontal = space),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IndicatorGlyph("ShieldCheck", p.sub, 16.dp)
            Text(t("仅在本页预览，文件不会上传", "Files are checked locally."), Modifier.weight(1f), fontSize = 13.sp, color = p.sub)
            Row(Modifier.testTag("indicator-import-example").clickable(role = Role.Button, onClick = example)
                .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(t("试用示例", "Try example"), fontSize = 13.sp, color = p.blue)
                IndicatorGlyph("ArrowUpRight", p.blue, 15.dp)
            }
        }
        return
    }
    FlowRow(Modifier.fillMaxWidth().background(p.rail).padding(horizontal = space, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.height(38.dp).then(if (draft.dependency) Modifier else
            Modifier.testTag("indicator-import-apply").toggleable(draft.apply, enabled = !draft.busy && !v5, role = Role.Checkbox) {
                draft.apply = it
                draft.error = null
            }), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (draft.dependency) IndicatorGlyph("LibraryBig", p.sub, 16.dp) else {
                val checked = draft.apply
                val shape = RoundedCornerShape(3.dp)
                Box(Modifier.size(16.dp).background(if (checked) p.solid.copy(alpha = if (v5) .5f else 1f) else p.bg, shape)
                    .border(1.dp, if (checked) p.solid else p.dim, shape), contentAlignment = Alignment.Center) {
                    if (checked) IndicatorGlyph("Check", p.onSolid, 15.dp)
                }
            }
            Text(if (draft.dependency) t("Pine 依赖库", "Pine library") else t("同时添加到当前图表", "Also add to current chart"),
                color = if (v5) p.dim else p.text, fontSize = 13.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(t("取消", "Cancel"), Modifier.testTag("indicator-import-cancel").clickable(!draft.busy, role = Role.Button,
                onClick = back).padding(horizontal = 15.dp, vertical = 9.dp), color = p.text, fontSize = 13.sp)
            val tag = when { draft.dependency -> "install-pine-library"; v5 -> "indicator-pine-convert-v5"; else -> "indicator-pine-add" }
            val label = when {
                draft.busy -> t("检查依赖并编译…", "Compiling…")
                v5 -> t("检查并转换 v5", "Convert v5")
                draft.dependency -> t("导入依赖库", "Import library")
                items.size > 1 -> t("导入 ${items.size} 个指标", "Import ${items.size} indicators")
                else -> t("导入到我的指标", "Import to my indicators")
            }
            Box(Modifier.height(38.dp).clip(RoundedCornerShape(7.dp)).background(p.solid.copy(alpha = if (enabled) 1f else .46f))
                .testTag(tag).clickable(enabled, role = Role.Button, onClick = submit).padding(horizontal = 15.dp),
                contentAlignment = Alignment.Center) {
                Text(label, color = p.onSolid.copy(alpha = if (enabled) 1f else .5f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

private const val SCRIPT_EXAMPLE = """//@version=6
indicator("开盘均线 EMA", overlay = true)

length = input.int(20, "周期", minval = 1)
ema = ta.ema(close, length)
plot(ema, color = color.orange, linewidth = 2)"""

private const val LIBRARY_EXAMPLE = """//@version=6
library("SwingTools")

export mid(float a, float b) =>
    (a + b) / 2"""
