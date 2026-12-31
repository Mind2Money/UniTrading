package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.UiLanguage
import com.unitrading.app.IndicatorController
import com.unitrading.app.IndicatorLibrary
import com.unitrading.app.IndicatorSettings
import com.unitrading.app.PineIndicatorPack
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.app.newIndicatorId
import com.unitrading.chart.indicatorTitle
import com.unitrading.chart.pine.MAX_PINE_SOURCE_LENGTH
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PineInputKind
import com.unitrading.chart.pine.PineInputSpec
import com.unitrading.chart.pine.pineInputAnchors
import com.unitrading.chart.pine.offersPineV5Import
import com.unitrading.chart.pine.preparePineV5Import
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

private enum class IndicatorSection(val label: String, val tag: String) {
    FAVORITES("收藏指标", "favorites"), BUILT_IN("内置指标", "built-in"), PINE("Pine 指标", "pine"), PINE_LIBRARY("Pine 库", "pine-library"), COMMUNITY("社区指标", "community")
}

private data class IndicatorFeedback(val text: String, val isError: Boolean)
internal data class PineInputConfirmation(
    val title: String, val inputs: List<PineInputSpec>, val apply: (Map<String, String>) -> Unit,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IndicatorPickerDialog(controller: IndicatorController, library: IndicatorLibrary,
    onConfirmPine: ((IndicatorConfig, List<PineInputAnchor>) -> Unit)? = null, initialCommunity: String? = null, onDismiss: () -> Unit) {
    val community = LocalCommunity.current
    val pine = community?.pine
    val sections = IndicatorSection.entries.filter { it != IndicatorSection.COMMUNITY || pine != null }
    val phone = LocalPhonePanel.current
    val tablet = LocalTabletWorkspace.current && !phone
    val shelf by library.settings.collectAsState()
    val chart by controller.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val colors = MaterialTheme.colorScheme
    var section by remember { mutableStateOf(if (initialCommunity!=null && pine!=null) IndicatorSection.COMMUNITY else IndicatorSection.FAVORITES) }
    var query by remember { mutableStateOf(initialCommunity.orEmpty()) }
    var source by remember { mutableStateOf("") }
    var originalV5 by remember { mutableStateOf<String?>(null) }
    val needsV5Check = remember(source) { offersPineV5Import(source) }
    var librarySource by remember { mutableStateOf("") }
    var libraryPath by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<IndicatorFeedback?>(null) }
    var confirmation by remember { mutableStateOf<PineInputConfirmation?>(null) }
    val bundledCatalog by produceState<Result<List<PineIndicatorPack.Entry>>?>(null, library) {
        value = try {
            Result.success(library.bundledPineIndicators())
        } catch (error: PineException) {
            Result.failure(error)
        }
    }
    val chartFull = chart.indicators.size >= IndicatorSettings.MAX_INDICATORS
    val editingLibrary = section == IndicatorSection.PINE_LIBRARY
    val editingSource = editingLibrary || section == IndicatorSection.PINE
    var editorExpanded by remember(section) { mutableStateOf(true) }

    fun changeSource(value: String) {
        if (value.length > MAX_PINE_SOURCE_LENGTH) {
            feedback = IndicatorFeedback("Pine 源码最多 $MAX_PINE_SOURCE_LENGTH 个字符。", true)
        } else {
            if (editingLibrary) librarySource = value.removePrefix("\uFEFF")
            else {
                source = value.removePrefix("\uFEFF")
                originalV5 = null
            }
            feedback = null
        }
    }
    val importFile = rememberPineFilePicker { result ->
        if (!working) result.fold(::changeSource) {
            feedback = IndicatorFeedback((it as? IllegalArgumentException)?.message ?: "无法读取该文件。", true)
        }
    }
    fun perform(success: String? = null, action: suspend () -> String?) {
        if (working) return
        working = true
        feedback = null
        scope.launch {
            try {
                val error = action()
                if (error != null) feedback = IndicatorFeedback(error, true)
                else if (success != null) feedback = IndicatorFeedback(success, false)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (failure: PineHttpError) {
                feedback = IndicatorFeedback(when (failure.status) {
                    401 -> "请登录社区后重试。"
                    403 -> "当前账号没有此指标的使用权限。"
                    else -> "社区指标暂不可用，请重试。"
                }, true)
            } catch (failure: PineException) {
                feedback = IndicatorFeedback(failure.message ?: "Pine 编译失败。", true)
            } catch (_: Exception) {
                feedback = IndicatorFeedback("操作失败，请检查连接后重试。", true)
            } finally {
                working = false
            }
        }
    }
    fun convertV5() = perform {
        val original = source
        try {
            val draft = withContext(Dispatchers.Default) { preparePineV5Import(original) }
            library.compileDraft(draft.source, library.settings.value.pineLibraries)
            if (source == original) {
                originalV5 = original
                source = draft.source
                val message = if (draft.nativeV6) "已转换为 Pine v6 并通过编译。请检查后添加到图表。"
                    else "已按 Pine v5 兼容模式编译。请复核以下差异后添加到图表。\n" + draft.notes.joinToString("\n")
                feedback = IndicatorFeedback(message, false)
            }
            null
        } catch (failure: PineException) {
            failure.message ?: "Pine v5 转换失败，已保留原稿。"
        }
    }
    fun addPine(success: String, source: suspend () -> String,
        action: suspend (String, Map<String, String>) -> String?) = perform {
        val text: String
        val compiled = try {
            text = source()
            library.compileDraft(text, library.settings.value.pineLibraries)
        } catch (error: PineException) {
            return@perform error.message ?: "Pine 编译失败。"
        }
        suspend fun save(inputs: Map<String, String>): String? {
            val before = controller.settings.value.indicators.mapTo(mutableSetOf()) { it.id }
            val failure = action(text, inputs)
            if (failure != null) return failure
            val added = controller.settings.value.indicators.firstOrNull { it.id !in before && it.pineSource == text }
            if (added != null && onConfirmPine != null) {
                val anchors = pineInputAnchors(compiled.inputs).filter { it.confirm && it.enabled(added.pineInputs) }
                if (anchors.isNotEmpty()) onConfirmPine(added, anchors)
            }
            feedback = IndicatorFeedback(success, false)
            return null
        }
        val fields = compiled.inputs.filter { it.confirm && it.kind !in setOf(PineInputKind.TIME, PineInputKind.PRICE) }
        if (fields.none { it.enabled(emptyMap()) }) return@perform save(emptyMap())
        confirmation = PineInputConfirmation(compiled.title, fields) { values ->
            confirmation = null
            perform { save(values) }
        }
        null
    }

    val desktop = desktopReview && !phone && !tablet
    if (desktop) {
        DesktopIndicatorShelf(controller, library, onConfirmPine, initialCommunity, onDismiss,
            bundledCatalog, working, feedback?.text, feedback?.isError == true, { feedback = null }, ::perform, ::addPine)
    }
    confirmation?.let { pending ->
        PineInputConfirmationDialog(pending.title, pending.inputs, onCancel = { confirmation = null }, onApply = pending.apply)
    }

    if (desktop) return
    TabletPanelDialog({ if (!working) onDismiss() }, DialogProperties(usePlatformDefaultWidth = false), tablet, width = 752.dp, height = 736.dp) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(8.dp).imePadding(), contentAlignment = Alignment.Center) {
            val focus = LocalFocusManager.current
            val narrow = phone || maxWidth < 540.dp
            // Use the full working width for the editor on smaller tablets. Keyboard height
            // must never change the category layout and recreate the focused text field.
            val topSections = phone || (tablet && maxWidth < 700.dp)
            val search = !editingLibrary && section != IndicatorSection.COMMUNITY
            val sourceLines = when {
                phone -> 5
                tablet && maxHeight < 380.dp -> 4
                tablet && maxHeight < 560.dp -> 7
                narrow -> 7
                else -> 11
            }
            val bounds = if (phone) {
                // Do not resize the keyboard's target with each search keystroke.
                val emptyShelf = section == IndicatorSection.FAVORITES && shelf.favorites.isEmpty() &&
                    shelf.bundledPineFavorites.isEmpty() && shelf.scripts.none { it.favorite }
                val height = if (emptyShelf) 224.dp else if (section == IndicatorSection.COMMUNITY) maxHeight * .94f else (maxHeight * .66f).coerceIn(324.dp, 540.dp)
                Modifier.widthIn(max = 434.dp).fillMaxWidth(.94f).height(minOf(height, maxHeight))
            } else if (tablet) {
                Modifier.widthIn(max = 736.dp).fillMaxWidth().height(minOf(maxHeight, 720.dp))
            } else {
                Modifier.widthIn(max = 920.dp).fillMaxWidth().height(minOf(maxHeight * if (narrow) .98f else .88f, 660.dp))
            }
            fun selectSection(item: IndicatorSection) {
                if (tablet) focus.clearFocus()
                section = item
                query = ""
                feedback = null
            }
            Surface(bounds.testTag("indicator-picker"),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp), color = TradingColors.Surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, TradingColors.Border), shadowElevation = 8.dp) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().height(if (phone) 46.dp else if (tablet) 54.dp else 58.dp)
                        .padding(start = if (phone) 14.dp else 20.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        ChartPanelIcon(WorkspaceIcons.indicators)
                        Spacer(Modifier.width(10.dp))
                        Text("指标", Modifier.weight(1f).semantics { heading() },
                            style = if (phone || tablet) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (tablet && search) {
                            Box(Modifier.weight(2.4f).padding(horizontal = 8.dp)) {
                                PanelSearch(query, "搜索指标", "indicator-search") { query = it }
                            }
                        }
                        if (!phone) ModalHelpButton("06-03", "help-indicators", "指标与 Pine 帮助")
                        if (chart.indicators.size > 1) ActionIcon(AppIcons.DragIndicator, "调整指标顺序", "indicator-sort",
                            enabled = !working, onClick = { sorting = true })
                        ActionIcon(AppIcons.Close, "关闭指标", "close-indicator-picker", enabled = !working, onClick = onDismiss)
                    }
                    HorizontalDivider(color = TradingColors.Border)
                    if (topSections) {
                        val zh = LocalLanguage.current == UiLanguage.CHINESE
                        SegmentedChoice(sections, section, { item ->
                            when (item) {
                                IndicatorSection.FAVORITES -> if (zh) "收藏" else "Favorites"
                                IndicatorSection.BUILT_IN -> if (zh) "内置" else "Built-in"
                                IndicatorSection.PINE -> "Pine"
                                IndicatorSection.PINE_LIBRARY -> if (zh) "Pine 库" else "Libs"
                                IndicatorSection.COMMUNITY -> if (zh) "社区" else "Public"
                            }
                        }, { "indicator-section-${it.tag}" }, ::selectSection,
                            Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(top = if (tablet) 6.dp else 0.dp),
                            enabled = !working, height = if (tablet) 50.dp else 38.dp)
                    }
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        if (!topSections) {
                            Column(Modifier.width(if (narrow) 78.dp else 166.dp).fillMaxHeight()
                                .background(colors.surfaceContainerLow).verticalScroll(rememberScrollState())
                                .padding(horizontal = if (narrow) 5.dp else 10.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (item in sections) {
                                    IndicatorSectionButton(item, selected = section == item, compact = narrow, enabled = !working) {
                                        selectSection(item)
                                    }
                                }
                            }
                            VerticalDivider()
                        }
                        Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = if (narrow) 10.dp else 20.dp)) {
                            if (!tablet && search) {
                                Spacer(Modifier.height(if (phone) 6.dp else 12.dp))
                                PanelSearch(query, "搜索指标", "indicator-search") { query = it }
                            }
                            val currentFeedback = feedback ?: if (chartFull && !editingLibrary) IndicatorFeedback(
                                "当前图表已添加 ${IndicatorSettings.MAX_INDICATORS} 个指标。", false) else null
                            currentFeedback?.let {
                                val feedbackArea = Modifier.heightIn(max = if (phone || tablet) 56.dp else 114.dp).verticalScroll(rememberScrollState())
                                Text(it.text, feedbackArea.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp)
                                    .testTag(if (it.isError) "indicator-picker-error" else "indicator-picker-status")
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                    color = if (it.isError) colors.error else colors.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            if (section == IndicatorSection.COMMUNITY && pine != null) {
                                CommunityPinePanel(pine, shelf.scripts, query, source, chartFull, !working,
                                    login = { onDismiss(); community.account() }, onQuery = { query = it }) { verified ->
                                    addPine(if (verified.startsWith(com.unitrading.chart.pine.LICENSED_PINE)) "已添加授权指标。" else "已添加到图表并保存源码。", { verified }) { text, values ->
                                        library.addPine(controller,text,values)
                                    }
                                }
                            } else key(section) {
                                val search = query.trim()
                                val volumeFavorite = IndicatorKind.VOLUME in shelf.favorites
                                val showVolume = (section == IndicatorSection.BUILT_IN ||
                                    section == IndicatorSection.FAVORITES && volumeFavorite) &&
                                    listOf("成交量", "Volume", "VOL").any { it.contains(search, ignoreCase = true) }
                                val scripts = shelf.scripts.filter {
                                    (section == IndicatorSection.PINE || section == IndicatorSection.FAVORITES && it.favorite) &&
                                        it.title.contains(search, ignoreCase = true)
                                }
                                val bundled = bundledCatalog?.getOrNull().orEmpty().filter { entry ->
                                    entry.matches(search) && when (section) {
                                        IndicatorSection.BUILT_IN -> entry.isBuiltIn
                                        IndicatorSection.PINE -> !entry.isBuiltIn
                                        IndicatorSection.FAVORITES -> entry.id in shelf.bundledPineFavorites
                                        IndicatorSection.PINE_LIBRARY, IndicatorSection.COMMUNITY -> false
                                    }
                                }
                                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("indicator-catalog-results"),
                                    contentPadding = PaddingValues(vertical = if (phone) 6.dp else 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (editingSource && search.isEmpty()) item {
                                        Row(Modifier.fillMaxWidth().testTag("pine-editor-toggle").clickable { editorExpanded = !editorExpanded }
                                            .heightIn(min = if (tablet) 48.dp else 42.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Icon(if (editingLibrary) SettingsGlyph.shelf else SettingsGlyph.pine, null,
                                                Modifier.size(18.dp), tint = TradingColors.Accent)
                                            Text(if (editingLibrary) "Pine 库源码" else "Pine 源码", Modifier.weight(1f).padding(start = 9.dp))
                                            Icon(if (editorExpanded) AppIcons.ExpandLess else AppIcons.ExpandMore, null)
                                        }
                                    }
                                    if (editingSource && editorExpanded && search.isEmpty()) item {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (editingLibrary) {
                                                OutlinedTextField(libraryPath, { libraryPath = it; feedback = null },
                                                    Modifier.fillMaxWidth().testTag("pine-library-path"), enabled = !working,
                                                    label = { Text("作者/库名/版本") }, placeholder = { Text("MyName/Signals/1") },
                                                    singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                                            }
                                            val scriptText = if (editingLibrary) librarySource else source
                                            OutlinedTextField(scriptText, ::changeSource,
                                                Modifier.fillMaxWidth().testTag(if (editingLibrary) "pine-library-source" else "indicator-pine-add-source"),
                                                label = { Text(if (editingLibrary) "Pine 库源码" else "Pine 源码") },
                                                placeholder = { Text(if (editingLibrary) "粘贴带 library() 的源码" else "粘贴 Pine Script 源码") },
                                                enabled = !working, minLines = if (tablet) 2 else if (phone) 3 else 4, maxLines = sourceLines,
                                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                                                textStyle = (if (tablet) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall)
                                                    .copy(fontFamily = FontFamily.Monospace))
                                            val actionPadding = if (phone) PaddingValues(horizontal = 12.dp) else ButtonDefaults.ContentPadding
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(if (phone) 6.dp else 8.dp)) {
                                                OutlinedButton({
                                                    clipboard.getText()?.text?.let(::changeSource)
                                                        ?: run { feedback = IndicatorFeedback("剪贴板中没有文本。", true) }
                                                }, Modifier.testTag("indicator-pine-paste"), enabled = !working, contentPadding = actionPadding) { Text("粘贴") }
                                                OutlinedButton(importFile, Modifier.testTag("indicator-pine-import"), enabled = !working, contentPadding = actionPadding) {
                                                    Text(if (!phone) "导入 .pine / .txt" else if (LocalLanguage.current == UiLanguage.CHINESE) "导入" else "Import")
                                                }
                                                if (editingLibrary) {
                                                    Button({
                                                        val path = libraryPath
                                                        val input = librarySource
                                                        perform("Pine 库已编译并保存。") {
                                                            library.installPineLibrary(path, input).also { if (it == null) librarySource = "" }
                                                        }
                                                    }, Modifier.testTag("install-pine-library"), contentPadding = actionPadding,
                                                        enabled = !working && libraryPath.isNotBlank() && librarySource.isNotBlank()) {
                                                        Text(if (working) "编译中…" else "编译并保存")
                                                    }
                                                } else if (needsV5Check) {
                                                    Button(::convertV5, Modifier.testTag("indicator-pine-convert-v5"),
                                                        enabled = !working, contentPadding = actionPadding) {
                                                        Text(if (working) "检查依赖并编译…" else "检查并转换 v5")
                                                    }
                                                } else {
                                                    originalV5?.let { original ->
                                                        OutlinedButton({ changeSource(original) }, Modifier.testTag("indicator-pine-undo-v5"),
                                                            enabled = !working, contentPadding = actionPadding) { Text("恢复 v5 原稿") }
                                                    }
                                                    Button({
                                                        val input = source
                                                        addPine("已添加到图表并保存源码。", { input }) { text, values ->
                                                            library.addPine(controller, text, values).also { if (it == null) { source = ""; originalV5 = null } }
                                                        }
                                                    }, Modifier.testTag("indicator-pine-add"), shape = MaterialTheme.shapes.small, contentPadding = actionPadding, enabled = !working && !chartFull && source.isNotBlank()) {
                                                        Text(if (working) "检查依赖并编译…" else "添加到图表")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (editingLibrary) {
                                        items(shelf.pineLibraries.keys.sorted(), key = { it }) { path ->
                                            Text(path, Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("saved-pine-library"),
                                                style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                    if (showVolume) item(key = "native-volume") {
                                        IndicatorPickerRow("成交量", volumeFavorite, "favorite-volume", "add-volume",
                                            canAdd = !working && !chartFull, canFavorite = !working,
                                            onFavorite = { perform { if (library.toggleVolumeFavorite()) null else "收藏保存失败，请重试。" } },
                                            onAdd = { perform("已添加成交量。") {
                                                if (controller.update { it + IndicatorConfig(newIndicatorId(), IndicatorKind.VOLUME, volumeOnPrice = true) })
                                                    null else controller.error.value ?: "添加指标失败。"
                                            } })
                                    }
                                    if (!editingLibrary) {
                                        val catalog = bundledCatalog
                                        val failure = catalog?.exceptionOrNull()
                                        val emptyMessage = when {
                                            failure != null -> failure.message
                                            catalog == null -> "正在加载指标…"
                                            showVolume || scripts.isNotEmpty() || bundled.isNotEmpty() -> null
                                            search.isNotEmpty() -> "没有匹配的指标"
                                            section == IndicatorSection.FAVORITES -> "尚未收藏指标"
                                            section == IndicatorSection.BUILT_IN -> "暂无内置指标"
                                            else -> null
                                        }
                                        if (emptyMessage != null) item {
                                            Text(emptyMessage, Modifier.padding(top = 12.dp),
                                                color = if (failure == null) colors.onSurfaceVariant else colors.error,
                                                style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                    if (section == IndicatorSection.PINE && scripts.isNotEmpty()) item {
                                        IndicatorCatalogHeading("已保存的 Pine 指标")
                                    }
                                    items(scripts, key = { it.id }) { script ->
                                        val title = script.title
                                        IndicatorPickerRow(title, script.favorite, "favorite-pine-${script.id}", "add-saved-pine-${script.id}",
                                            canAdd = !working && !chartFull, canFavorite = !working,
                                            onFavorite = { perform { if (library.toggleFavorite(script.id)) null else "收藏保存失败，请重试。" } },
                                            onAdd = { addPine("已添加 $title。", { script.source }) { text, values -> library.addPine(controller, text, values) } },
                                            deleteTag = "delete-saved-pine-${script.id}",
                                            onDelete = {
                                                perform("已删除保存的 $title。") {
                                                    if (library.deleteSavedPine(script.id)) null else "删除指标失败，请重试。"
                                                }
                                            })
                                    }
                                    if (section == IndicatorSection.PINE && bundled.isNotEmpty()) item {
                                        IndicatorCatalogHeading("随附指标")
                                    }
                                    items(bundled, key = { "bundled-${it.id}" }) { entry ->
                                        val title = entry.title
                                        IndicatorPickerRow(title, entry.id in shelf.bundledPineFavorites, "favorite-bundled-pine-${entry.id}",
                                            "add-bundled-pine-${entry.id}", canAdd = !working && !chartFull, canFavorite = !working,
                                            onFavorite = { perform { if (library.toggleBundledPineFavorite(entry.id)) null else "收藏保存失败，请重试。" } },
                                            onAdd = { addPine("已添加 $title。", { library.bundledPineSource(entry) }) { _, values ->
                                                library.addBundledPine(controller, entry, values)
                                            } })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (sorting) IndicatorOrderDialog(controller) { sorting = false }
}

@Composable
private fun IndicatorSectionButton(item: IndicatorSection, selected: Boolean, compact: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val icon: ImageVector = when (item) {
        IndicatorSection.COMMUNITY -> SettingsGlyph.group
        IndicatorSection.FAVORITES -> AppIcons.StarBorder
        IndicatorSection.BUILT_IN -> WorkspaceIcons.indicators
        IndicatorSection.PINE -> SettingsGlyph.pine
        IndicatorSection.PINE_LIBRARY -> SettingsGlyph.shelf
    }
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().testTag("indicator-section-${item.tag}").semantics { this.selected = selected },
        enabled = enabled, shape = MaterialTheme.shapes.medium,
        color = if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow,
        contentColor = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant) {
        if (compact) {
            Column(Modifier.padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(icon, contentDescription = null, Modifier.size(19.dp))
                Text(item.label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        } else {
            Row(Modifier.heightIn(min = 46.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, contentDescription = null, Modifier.size(19.dp))
                Text(item.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}

@Composable
private fun IndicatorCatalogHeading(title: String) {
    HorizontalDivider(Modifier.padding(top = 6.dp))
    Text(title, Modifier.padding(top = 6.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun IndicatorPickerRow(title: String, favorite: Boolean, favoriteTag: String, addTag: String,
    canAdd: Boolean, canFavorite: Boolean, onFavorite: () -> Unit, onAdd: () -> Unit,
    deleteTag: String? = null, onDelete: (() -> Unit)? = null) {
    val language = LocalLanguage.current
    val scheme = MaterialTheme.colorScheme
    val touch = if (LocalTabletWorkspace.current) 48.dp else 42.dp
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        ActionIcon(if (favorite) AppIcons.Star else AppIcons.StarBorder, if (favorite) "取消收藏 $title" else "收藏 $title",
            favoriteTag, Modifier.size(touch), canFavorite, if (favorite) scheme.primary else scheme.onSurfaceVariant, 19.dp, onFavorite)
        Row(Modifier.weight(1f).clip(MaterialTheme.shapes.medium).testTag(addTag)
            .clickable(enabled = canAdd, onClickLabel = language.render("添加 $title"), role = Role.Button, onClick = onAdd)
            .heightIn(min = 46.dp).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Icon(AppIcons.Add, contentDescription = null, Modifier.background(TradingColors.Selection, MaterialTheme.shapes.small).padding(6.dp).size(18.dp),
                tint = if (canAdd) scheme.primary else scheme.onSurfaceVariant)
        }
        if (onDelete != null) {
            ActionIcon(AppIcons.Delete, "删除 $title", deleteTag, Modifier.size(touch), canFavorite,
                scheme.onSurfaceVariant, 18.dp, onDelete)
        }
    }
}

@Composable
internal fun IndicatorOrderDialog(controller: IndicatorController, onDismiss: () -> Unit) {
    val initial = remember { controller.settings.value.indicators }
    var items by remember { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val viewport = rememberReorderViewport()
    val error by controller.error.collectAsState()
    FormDialog("指标顺序", "保存", !saving && items != initial, {
        saving = true
        val ids = items.map { it.id }
        scope.launch {
            try {
                if (controller.update { current ->
                    val byId = current.associateBy { it.id }
                    ids.mapNotNull(byId::get) + current.filterNot { it.id in ids }
                }) onDismiss()
            } finally {
                saving = false
            }
        }
    }, onDismiss, "indicator-order", "indicator-order-cancel", "indicator-order-save", dismissEnabled = !saving) {
        Column(Modifier.weight(1f).then(viewport.scrolling).padding(12.dp)) {
            ReorderableColumn(viewport, items, { it.id }, { it.indicatorTitle() }, { if (!saving) items = it },
                spacing = 4.dp, heldShape = MaterialTheme.shapes.medium) { row ->
                Surface(Modifier.fillMaxWidth().testTag("indicator-order-row-${row.index}"), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                    Row(Modifier.fillMaxWidth().then(row.grip), verticalAlignment = Alignment.CenterVertically) {
                        ReorderGrip("indicator-drag-${row.index}")
                        Text(row.value.indicatorTitle(), Modifier.padding(end = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
