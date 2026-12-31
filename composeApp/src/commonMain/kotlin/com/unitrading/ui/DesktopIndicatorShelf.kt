package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.*
import com.unitrading.chart.IndicatorConfig
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.LICENSED_PINE
import com.unitrading.chart.pine.PineInputAnchor
import kotlinx.coroutines.*

private data class ImportOptions(val dependency: Boolean, val path: String = "")
private data class ShelfEdit(val item: IndicatorItem, val rename: Boolean)

@Composable
internal fun DesktopIndicatorShelf(
    controller: IndicatorController, library: IndicatorLibrary,
    onConfirmPine: ((IndicatorConfig, List<PineInputAnchor>) -> Unit)?, initialCommunity: String?, dismiss: () -> Unit,
    bundled: Result<List<PineIndicatorPack.Entry>>?, working: Boolean, feedback: String?, failed: Boolean, clear: () -> Unit,
    perform: (String?, suspend () -> String?) -> Unit,
    addPine: (String, suspend () -> String, suspend (String, Map<String, String>) -> String?) -> Unit,
) {
    val colors = TradingColors
    val p = remember(colors) { IndicatorPalette(colors) }
    val en = LocalLanguage.current == UiLanguage.ENGLISH
    fun t(zh: String, english: String) = if (en) english else zh
    val community = LocalCommunity.current
    val api = community?.pine
    val epoch = api?.session()
    val settings by library.settings.collectAsState()
    val state by library.shelf.state.collectAsState()
    val chart by controller.settings.collectAsState()
    val full = chart.indicators.size >= IndicatorSettings.MAX_INDICATORS
    var tab by remember { mutableStateOf(if (initialCommunity != null) IndicatorTab.COMMUNITY else IndicatorTab.MINE) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var order by remember { mutableIntStateOf(0) }
    var selection by remember { mutableStateOf<String?>(null) }
    var reveal by remember { mutableStateOf<String?>(null) }
    val matchedScripts = remember { mutableStateMapOf<String, String>() }
    var importing by remember { mutableStateOf<ImportOptions?>(null) }
    var editing by remember { mutableStateOf<ShelfEdit?>(null) }
    var viewer by remember { mutableStateOf<Pair<String, String>?>(null) }
    var sorting by remember { mutableStateOf(false) }
    var managing by remember { mutableStateOf(initialCommunity != null && api != null) }
    var publish by remember { mutableStateOf(false) }
    var deepLink by remember { mutableStateOf(initialCommunity.orEmpty()) }
    var pages by remember(api, epoch) { mutableStateOf(emptyList<Listing>()) }
    var references by remember(api, epoch) { mutableStateOf(emptyList<Listing>()) }
    var more by remember(api, epoch) { mutableStateOf(false) }
    var page by remember(api, epoch) { mutableLongStateOf(0L) }
    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var offline by remember { mutableStateOf(false) }
    val search = remember { FocusRequester() }
    val mode = tab.takeIf { query.isBlank() }
    val browseCommunity = !managing && (mode == IndicatorTab.COMMUNITY || mode == null)
    LaunchedEffect(api, epoch, browseCommunity, page, reload) {
        if (!browseCommunity || api == null || epoch == null) return@LaunchedEffect
        if (page == 0L && pages.isNotEmpty() && !offline) return@LaunchedEffect
        if (page > 0 && pages.lastOrNull()?.id != page) return@LaunchedEffect
        offline = false
        loading = true
        try {
            val result = api.list(epoch, page)
            pages = (if (page == 0L) result.items else pages + result.items).distinctBy { it.id }
            more = result.more && result.items.isNotEmpty()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { offline = true }
        finally { loading = false }
    }
    // Resolve only saved IDs for the current session. A reference never grants access to a script.
    LaunchedEffect(api, epoch, state.savedReferences, state.favoriteReferences, reload) {
        if (api == null || epoch == null) return@LaunchedEffect
        val ids = state.savedReferences + state.favoriteReferences + state.recent.keys.mapNotNull {
            if (it.startsWith("community-")) it.removePrefix("community-").toLongOrNull() else null
        }
        references = references.filter { it.id in ids }
        try {
            for (id in ids) {
                if ((pages + references).any { it.id == id }) continue
                api.list(epoch, exact = id).items.firstOrNull { it.id == id }?.let { references = references + it }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { offline = true }
    }
    val hashes by produceState<Map<String, String>>(emptyMap(), chart.indicators) {
        value = withContext(Dispatchers.Default) {
            chart.indicators.mapNotNull { instance ->
                val source = instance.pineSource?.takeUnless { it.startsWith(LICENSED_PINE) } ?: return@mapNotNull null
                instance.id to Sha256.digest(source.encodeToByteArray()).toHexString()
            }.toMap()
        }
    }
    val catalog = remember(settings, state, bundled, pages, references, chart, hashes, en) {
        IndicatorCatalog(settings, state, bundled?.getOrNull().orEmpty(), (pages + references).distinctBy { it.id },
            chart.indicators, hashes, en)
    }
    val (options, results) = remember(catalog, tab, query, filter, order) { catalog.browse(tab, query, filter, order) }
    LaunchedEffect(feedback, failed) { if (feedback != null && !failed) { delay(2800); clear() } }

    fun change(searchFor: String) {
        query = searchFor
        reveal = null
        selection = null
        filter = ""
        order = 0
        clear()
    }
    fun navigate(target: IndicatorTab) {
        tab = target
        change("")
    }
    fun manage(link: String = "", upload: Boolean = false) {
        deepLink = link
        publish = upload
        managing = true
    }
    fun leaveCommunity() {
        managing = false
        pages = emptyList()
        more = false
        references = emptyList()
        page = 0
        reload++
    }
    fun close() {
        if (working) return
        when {
            managing -> leaveCommunity()
            query.isNotEmpty() -> change("")
            else -> dismiss()
        }
    }
    fun persist(action: suspend () -> Boolean) = perform(null) {
        if (action()) null else t("无法保存，请重试。", "Could not save. Please retry.")
    }
    fun favorite(item: IndicatorItem) = persist {
        when {
            item.saved != null -> library.toggleFavorite(item.saved.id)
            item.pack != null -> library.toggleBundledPineFavorite(item.pack.id)
            item.native == IndicatorKind.VOLUME -> library.toggleVolumeFavorite()
            item.listing != null -> library.shelf.favoriteReference(item.listing.id)
            else -> false
        }
    }
    suspend fun source(item: IndicatorItem): String = when {
        item.pack != null -> library.bundledPineSource(item.pack)
        item.saved != null -> item.saved.source
        item.lib != null -> settings.pineLibraries.getValue(item.lib)
        item.listing != null && api != null && epoch != null ->
            if (item.listing.access == "open") api.source(epoch, item.listing) else api.reference(epoch, item.listing)
        else -> requireNotNull(item.chart?.pineSource)
    }
    fun read(item: IndicatorItem) = perform(null) {
        val text = source(item)
        if (text.startsWith(LICENSED_PINE)) return@perform t("该指标的源码受保护。", "Protected source.")
        viewer = item.title to text
        null
    }
    suspend fun record(item: IndicatorItem, text: String): String {
        if (item.listing?.access != "open") return item.key
        val local = library.settings.value.scripts.firstOrNull { it.source == text } ?: return item.key
        if (settings.scripts.none { it.id == local.id }) library.describeScript(local.id, item.key)
        return "mine-${local.id}"
    }
    fun save(item: IndicatorItem) = perform(t("已保存到我的指标。", "Saved to My indicators.")) {
        val listing = item.listing
        if (listing == null || listing.access == "open") {
            val text = source(item)
            val error = library.savePine(text)
            if (error == null) {
                val local = library.settings.value.scripts.firstOrNull { it.source == text }
                if (local != null && local.id !in state.origins && !library.describeScript(local.id, item.key))
                    return@perform t("来源保存失败。", "Failed to save source label.")
                // The same source may already have been imported from a file. Keep its original attribution.
                if (local != null) matchedScripts[item.key] = local.id
            }
            error
        } else if (library.shelf.saveReference(listing.id, true)) null else t("保存失败。", "Save failed.")
    }
    fun modify(target: IndicatorConfig, remove: Boolean) = perform(null) {
        val changed = controller.update { before ->
            if (remove) before.filterNot { it.id == target.id }
            else before.map { if (it.id == target.id) it.copy(visible = !it.visible) else it }
        }
        if (changed) null else controller.error.value ?: t("更新失败。", "Update failed.")
    }
    val addedMessage = t("已添加到当前图表。", "Added to chart.")
    fun add(item: IndicatorItem, again: Boolean = false) {
        val active = catalog.active(item)
        when {
            item.lib != null -> read(item)
            item.locked -> manage("UT:s${item.listing?.id}")
            active != null && !again -> modify(active, true)
            full -> perform(null) { t("当前图表指标已达上限。", "Indicator limit reached.") }
            item.native == IndicatorKind.VOLUME -> perform(addedMessage) {
                if (controller.update { it + IndicatorConfig(newIndicatorId(), IndicatorKind.VOLUME, volumeOnPrice = true) }) {
                    library.shelf.used(item.key)
                    null
                } else controller.error.value ?: t("添加失败。", "Could not add indicator.")
            }
            item.chart != null && item.chart.pineSource == null -> perform(addedMessage) {
                if (controller.update { it + item.chart.copy(id = newIndicatorId()) }) null else controller.error.value
            }
            else -> addPine(addedMessage, { source(item) }) { text, inputs ->
                val error = if (item.pack != null) library.addBundledPine(controller, item.pack, inputs)
                    else library.addPine(controller, text, inputs)
                if (error == null) library.shelf.used(record(item, text))
                error
            }
        }
    }
    fun enabled(item: IndicatorItem) = !working && (!full || catalog.active(item) != null || item.locked || item.lib != null)
    fun canRead(item: IndicatorItem) = item.pack != null || item.saved != null || item.lib != null ||
        item.listing?.access == "open" || item.chart?.pineSource?.startsWith(LICENSED_PINE) == false
    fun login() { dismiss(); community?.account?.invoke() }
    fun retry() { pages = emptyList(); references = emptyList(); more = false; page = 0; reload++ }


    CompositionLocalProvider(LocalIndicatorPalette provides p) {
        if (importing == null) Dialog(::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && (event.isCtrlPressed || event.isMetaPressed) &&
                    event.key == Key.K && !managing) {
                    search.requestFocus()
                    true
                } else false
            }, contentAlignment = Alignment.Center) {
                // A monitor change may alter density while keeping the same pixel bounds.
                val dpi = androidx.compose.ui.platform.LocalDensity.current
                val maxWidth = with(dpi) { constraints.maxWidth.toDp() }
                val maxHeight = with(dpi) { constraints.maxHeight.toDp() }
                val compact = maxWidth <= 960.dp
                val tiny = maxWidth <= 610.dp
                val short = maxHeight <= 700.dp
                val width = when {
                    tiny -> maxWidth
                    managing -> minOf(maxWidth - 16.dp, 1128.dp)
                    else -> minOf(maxWidth - if (compact) 16.dp else 32.dp, 912.dp)
                }
                val height = when {
                    tiny -> maxHeight
                    short -> maxHeight - 16.dp
                    maxHeight <= 800.dp || maxWidth <= 1194.dp -> minOf(maxHeight - 48.dp, 676.dp)
                    else -> minOf(maxHeight - 90.dp, 696.dp)
                }
                val rail = when {
                    maxWidth <= 722.dp -> 137.dp
                    compact -> 154.dp
                    maxWidth <= 1194.dp -> 166.dp
                    else -> 184.dp
                }
                val row = when {
                    tiny -> 63.dp
                    compact -> 64.dp
                    short -> 60.dp
                    maxHeight <= 810.dp || maxWidth <= 1194.dp -> 65.dp
                    else -> 68.dp
                }
                Surface(Modifier.size(width, height).testTag("indicator-picker"), color = p.bg, contentColor = p.ink,
                    shape = RoundedCornerShape(if (tiny) 0.dp else 16.dp), border = BorderStroke(1.dp, p.line)) {
                    Column {
                        if (managing && api != null) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(::leaveCommunity, enabled = !working) {
                                    IndicatorGlyph("ChevronLeft", p.blue)
                                    Text(t("返回指标库", "Back to library"), color = p.blue)
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton({ if (!working) dismiss() }) { IndicatorGlyph("X", p.sub) }
                            }
                            HorizontalDivider(color = p.line)
                            Box(Modifier.weight(1f).padding(14.dp)) {
                                CommunityPinePanel(api, settings.scripts, deepLink, "", full, !working, ::login,
                                    { deepLink = it }, publish) { verified ->
                                    addPine(addedMessage, { verified }) { text, inputs ->
                                        val error = library.addPine(controller, text, inputs)
                                        if (error == null) {
                                            val script = library.settings.value.scripts.firstOrNull { it.source == text }
                                            if (script != null) {
                                                if (settings.scripts.none { it.id == script.id }) library.describeScript(script.id, "community-open")
                                                library.shelf.used("mine-${script.id}")
                                            } else if (text.startsWith(LICENSED_PINE)) library.shelf.used("community-" + text.removePrefix(LICENSED_PINE))
                                        }
                                        error
                                    }
                                }
                            }
                        } else {
                            IndicatorShelfHeader(rail, compact, tiny, query, search, ::change,
                                { if (!working) importing = ImportOptions(false) }, { if (!working) dismiss() })
                            if (tiny) IndicatorNavigation(mode, catalog.counts, true, true, short, ::navigate)
                            Row(Modifier.weight(1f).fillMaxWidth()) {
                                if (!tiny) Box(Modifier.width(rail).fillMaxHeight()) {
                                    IndicatorNavigation(mode, catalog.counts, compact, false, short, ::navigate)
                                }
                                Column(Modifier.weight(1f).fillMaxHeight()) {
                                    if (mode != IndicatorTab.LIBS)
                                        IndicatorShelfFilters(options, filter, order, compact,
                                            { filter = it; selection = null }, { order = it })
                                    if (mode == IndicatorTab.LIBS || mode == IndicatorTab.COMMUNITY ||
                                        mode == IndicatorTab.CHART && chart.indicators.size > 1) {
                                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            when (mode) {
                                                IndicatorTab.LIBS -> {
                                                    Text(IndicatorTab.LIBS.title(en), color = p.ink, fontSize = 15.sp)
                                                    Spacer(Modifier.width(12.dp))
                                                    TextButton({ importing = ImportOptions(true) }, Modifier.testTag("indicator-import-library")) {
                                                        Text(t("导入依赖库", "Import library"), color = p.blue)
                                                    }
                                                }
                                                IndicatorTab.CHART -> TextButton({ sorting = true }, Modifier.testTag("indicator-sort")) {
                                                    Text(t("调整指标顺序", "Reorder indicators"), color = p.blue)
                                                }
                                                else -> if (epoch != null) {
                                                    TextButton({ manage(upload = true) }, Modifier.testTag("pine-upload")) {
                                                        Text(t("发布指标", "Publish"), color = p.blue)
                                                    }
                                                    TextButton({ manage() }) { Text(t("管理与授权", "Manage access"), color = p.blue) }
                                                    TextButton(::retry) { Text(t("刷新", "Refresh"), color = p.blue) }
                                                }
                                            }
                                        }
                                    }
                                    if (loading || bundled == null && mode in setOf(IndicatorTab.BUILTIN, IndicatorTab.PINE))
                                        LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = p.blue, trackColor = p.soft)
                                    val issue = if (mode == IndicatorTab.BUILTIN || mode == IndicatorTab.PINE)
                                        bundled?.exceptionOrNull()?.message else null
                                    if (issue != null) Text(issue, color = p.coral, modifier = Modifier.padding(14.dp))
                                    if (results.isEmpty()) {
                                        val empty = when {
                                            loading && browseCommunity -> t("正在读取社区指标…", "Loading community…")
                                            mode == null -> t("没有找到匹配的指标", "No matching indicators")
                                            filter.isNotEmpty() -> t("这个分类还没有指标", "No indicators in this category")
                                            mode == IndicatorTab.COMMUNITY && epoch == null -> t("登录社区后查看指标", "Sign in to view community indicators")
                                            offline && mode == IndicatorTab.COMMUNITY -> t("暂时无法获取社区指标", "Community unavailable")
                                            mode == IndicatorTab.FAV -> t("还没有收藏", "No favorites yet")
                                            mode == IndicatorTab.CHART -> t("当前图表还没有指标", "No indicators on this chart")
                                            mode == IndicatorTab.LIBS -> t("还没有依赖库", "No libraries yet")
                                            mode == IndicatorTab.RECENT -> t("还没有使用记录", "No recent indicators")
                                            mode == IndicatorTab.MINE -> t("还没有自己的指标", "No personal indicators yet")
                                            else -> t("暂无指标", "No indicators")
                                        }
                                        Column(Modifier.weight(1f).fillMaxWidth().padding(18.dp).verticalScroll(rememberScrollState()),
                                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                            IndicatorGlyph(mode?.icon ?: "ScanSearch", p.icon, 36.dp)
                                            Spacer(Modifier.height(12.dp))
                                            Text(empty, color = p.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                            if (mode == IndicatorTab.MINE && filter.isBlank())
                                                Text(t("导入 Pine 文件或直接粘贴源码", "Import a Pine file or paste source code"),
                                                    color = p.sub, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                                            if (!loading && more && pages.isNotEmpty() && browseCommunity)
                                                TextButton({ page = pages.last().id }) {
                                                    Text(t("加载更多社区指标", "More community indicators"))
                                                }
                                            if (!loading) when {
                                                mode == null -> TextButton({ change("") }) { Text(t("清空搜索", "Clear search")) }
                                                filter.isNotEmpty() -> TextButton({ filter = "" }) { Text(t("显示全部", "Show all")) }
                                                mode == IndicatorTab.COMMUNITY && epoch == null ->
                                                    TextButton(::login, Modifier.testTag("pine-login"), enabled = community != null) {
                                                        Text(t("登录社区", "Sign in")) }
                                                mode == IndicatorTab.COMMUNITY -> TextButton(::retry) { Text(t("重新加载", "Reload")) }
                                                mode == IndicatorTab.MINE -> TextButton({ importing = ImportOptions(false) }) {
                                                    Text(t("导入指标", "Import indicator")) }
                                                mode != IndicatorTab.LIBS -> TextButton({ navigate(IndicatorTab.BUILTIN) }) {
                                                    Text(t("查看内置指标", "Browse built-ins")) }
                                            }
                                        }
                                    } else key(mode, query, filter, order) {
                                        val list = rememberLazyListState()
                                        LaunchedEffect(reveal, results) {
                                            val target = reveal ?: return@LaunchedEffect
                                            val index = results.indexOfFirst { it.id == target }
                                            if (index >= 0) list.scrollToItem(index)
                                            reveal = null
                                        }
                                        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("indicator-catalog-results"), state = list,
                                            contentPadding = PaddingValues(if (compact) 6.dp else 10.dp, 6.dp)) {
                                            items(results, key = { it.id }) { item ->
                                                val active = catalog.active(item)
                                                val canSave = !item.locked && (item.type == IndicatorTab.PINE ||
                                                    item.type == IndicatorTab.COMMUNITY)
                                                val savedId = if (!canSave) null else catalog.savedId(item)
                                                    ?: matchedScripts[item.key]?.takeIf { id -> settings.scripts.any { it.id == id } }
                                                        ?.let { "mine-$it" }
                                                IndicatorListRow(
                                                    item = item, mode = mode, selected = selection == item.id,
                                                    added = active != null, enabled = enabled(item), height = row, compact = compact,
                                                    pick = { selection = item.id }, favorite = { favorite(item) },
                                                    add = { selection = item.id; add(item) },
                                                    saved = savedId != null, saveEnabled = !working,
                                                    save = if (!canSave) null else ({
                                                        if (savedId == null) save(item) else {
                                                            navigate(IndicatorTab.MINE)
                                                            selection = savedId
                                                            reveal = savedId
                                                        }
                                                    }),
                                                ) {
                                                    ShelfMenu(item, active, !working, !full, { add(item, true) },
                                                        { persist { library.shelf.pin(item.key) } }, { editing = ShelfEdit(item, it) },
                                                        if (canRead(item)) ({ read(item) }) else null,
                                                        { active?.let { modify(it, false) } }, { favorite(item) },
                                                        if (item.listing != null) ({ manage("UT:s${item.listing.id}") }) else null)
                                                }
                                            }
                                            if (more && pages.isNotEmpty() && browseCommunity) item {
                                                TextButton({ page = pages.last().id }, Modifier.fillMaxWidth(), !loading) {
                                                    Text(t("加载更多社区指标", "More community indicators"))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (feedback != null) Row(Modifier.fillMaxWidth().background(if (failed) p.coral.copy(.10f) else p.hi)
                            .clickable { clear() }.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(feedback, Modifier.weight(1f).testTag(if (failed) "indicator-picker-error" else "indicator-picker-feedback"),
                                color = if (failed) p.coral else p.text, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                            IndicatorGlyph("X", p.sub, 14.dp)
                        }
                    }
                }
            }
        }
        if (sorting) IndicatorOrderDialog(controller) { sorting = false }
        importing?.let { options ->
            Dialog({}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    IndicatorImportPanel(controller, library, options.dependency, options.path, onConfirmPine,
                        { importing = null }) { id ->
                        importing = null
                        val isLibrary = id?.contains('/') ?: options.dependency
                        navigate(if (isLibrary) IndicatorTab.LIBS else IndicatorTab.MINE)
                        selection = id?.let { (if (isLibrary) "lib-" else "mine-") + it }
                    }
                }
            }
        }
        editing?.let { edit ->
            ShelfEditDialog(edit, { editing = null }) { name ->
                val item = edit.item
                editing = null
                if (!edit.rename && selection == item.id) selection = null
                when {
                    item.lib != null -> perform(null) { library.removePineLibrary(item.lib, controller.settings.value.indicators) }
                    item.saved != null -> persist {
                        val id = item.saved.id
                        if (edit.rename) library.describeScript(id, state.origins[id] ?: "file", name)
                        else library.deleteSavedPine(id) && library.shelf.forget(id)
                    }
                    item.listing != null -> persist { library.shelf.saveReference(item.listing.id, false) }
                }
            }
        }
        viewer?.let { (title, text) ->
            Dialog({ viewer = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                Surface(Modifier.padding(20.dp).size(860.dp, 640.dp), color = p.bg, shape = RoundedCornerShape(14.dp)) {
                    Column(Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(title, Modifier.weight(1f), fontSize = 17.sp, color = p.ink, fontWeight = FontWeight.SemiBold)
                            IconButton({ viewer = null }) { IndicatorGlyph("X", p.sub) }
                        }
                        SelectionContainer(Modifier.fillMaxSize().background(p.input).verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState()).padding(12.dp)) {
                            Text(text, color = p.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShelfMenu(
    item: IndicatorItem, active: IndicatorConfig?, enabled: Boolean, canAdd: Boolean,
    again: () -> Unit, pin: () -> Unit, edit: (Boolean) -> Unit,
    read: (() -> Unit)?, visibility: () -> Unit, favorite: () -> Unit, manage: (() -> Unit)?,
) {
    val p = LocalIndicatorPalette.current
    var open by remember(item.id) { mutableStateOf(false) }
    Box {
        val label = reviewText("更多操作", "More actions") + " · " + item.title
        DesktopHint(label) {
            Box(Modifier.size(30.dp).clip(RoundedCornerShape(7.dp))
                .background(if (open) p.hi else Color.Transparent)
                .testTag("indicator-item-more-" + item.id)
                .clickable(enabled = enabled, role = Role.Button, onClickLabel = label) { open = true },
                contentAlignment = Alignment.Center) {
                IndicatorGlyph("Ellipsis", if (open) p.blue else p.sub, 18.dp)
            }
        }
        DropdownMenu(open, { open = false }, shape = RoundedCornerShape(10.dp), containerColor = p.bg,
            border = BorderStroke(1.dp, p.line), tonalElevation = 0.dp, shadowElevation = 5.dp) {
            @Composable fun option(label: String, tag: String, action: () -> Unit) {
                DropdownMenuItem({ Text(label, color = if (tag.startsWith("delete-")) p.coral else p.ink, fontSize = 13.sp) },
                    { open = false; action() }, Modifier.height(36.dp).testTag(tag))
            }
            if (item.type !in setOf(IndicatorTab.LIBS, IndicatorTab.CHART))
                option(if (item.favorite) reviewText("取消收藏", "Unfavorite") else reviewText("收藏", "Favorite"),
                    "indicator-menu-favorite", favorite)
            if (active != null && canAdd && !item.locked)
                option(reviewText("再添加一个", "Add another"), "indicator-add-again", again)
            if (active != null)
                option(if (active.visible) reviewText("在图表上隐藏", "Hide on chart") else reviewText("在图表上显示", "Show on chart"),
                    "indicator-toggle-visible", visibility)
            if (item.type == IndicatorTab.MINE)
                option(if (item.pinned) reviewText("取消置顶", "Unpin") else reviewText("置顶", "Pin"), "indicator-pin", pin)
            if (item.saved != null) option(reviewText("重命名", "Rename"), "indicator-rename") { edit(true) }
            if (read != null) option(reviewText("查看源码", "View source"), "indicator-view-source", read)
            if (manage != null) option(reviewText("社区详情", "Community details"), "indicator-manage", manage)
            if (item.type == IndicatorTab.MINE || item.lib != null)
                option(if (item.lib == null) reviewText("从我的指标移除", "Remove from my indicators")
                    else reviewText("移除依赖库", "Remove library"), "delete-saved-pine-${item.saved?.id ?: item.id}") { edit(false) }
        }
    }
}

@Composable
private fun ShelfEditDialog(edit: ShelfEdit, cancel: () -> Unit, apply: (String) -> Unit) {
    val p = LocalIndicatorPalette.current
    var value by remember(edit) { mutableStateOf(edit.item.title) }
    AlertDialog(onDismissRequest = cancel, containerColor = p.bg, titleContentColor = p.ink,
        title = { Text(if (edit.rename) reviewText("重命名指标", "Rename indicator")
            else if (edit.item.lib != null) reviewText("移除依赖库", "Remove library")
            else reviewText("从我的指标移除", "Remove from my indicators")) },
        text = {
            if (edit.rename) OutlinedTextField(value, { if (it.length <= 192) value = it },
                Modifier.fillMaxWidth().testTag("indicator-rename-field"), singleLine = true)
            else Text("「$value」\n" + if (edit.item.lib == null)
                reviewText("已添加到图表的实例会保留。", "Instances already on charts will remain.")
                else reviewText("仍被脚本引用的依赖库无法移除。", "Libraries referenced by scripts cannot be removed."),
                color = p.text)
        }, confirmButton = {
            TextButton({ apply(value.trim()) }, Modifier.testTag(if (edit.rename) "indicator-rename-confirm" else "indicator-delete-confirm"),
                enabled = !edit.rename || value.isNotBlank()) {
                Text(if (edit.rename) reviewText("保存", "Save") else reviewText("移除", "Remove"),
                    color = if (edit.rename) p.blue else p.coral)
            }
        }, dismissButton = { TextButton(cancel) { Text(reviewText("取消", "Cancel")) } })
}
