package com.unitrading.chart.drawing

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import com.unitrading.app.SnapshotStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt
import kotlin.random.Random

@Serializable
internal data class DrawingToolPrefs(
    val favorites: List<DrawingTool> = emptyList(),
    /** Tool each flyout's button shows, by group name. */
    val recent: Map<String, DrawingTool> = emptyMap(),
    val magnet: MagnetMode = MagnetMode.OFF,
    val magnetIndicators: Boolean = false,
    val keepDrawing: Boolean = false,
    val cursor: ChartCursor = ChartCursor.CROSS,
    val valuesTooltip: Boolean = false,
    val removeLocked: Boolean = false,
    val favoritesBarVisible: Boolean = true,
    /** Positions are in dp so restoring on a device with a different density remains predictable. */
    val favoritesWorkspacePosition: DrawingToolbarPosition? = null,
    val favoritesChartOffset: DrawingToolbarPosition? = null,
    val editingBarPosition: DrawingToolbarPosition? = null,
    val newDrawingSyncScope: DrawingSyncScope = DrawingSyncScope.LOCAL,
    /** The look a tool starts with after "设为默认". */
    /** A tool's look as saved before [toolDefaults] existed; read for a tool without one, never written again. */
    val defaults: Map<DrawingTool, DrawingStyle> = emptyMap(),
    val toolDefaults: Map<DrawingTool, DrawingDefaults> = emptyMap(),
    val zones: List<ZonePreset> = zonePresets,
)

@Serializable
internal data class DrawingToolbarPosition(val x: Float, val y: Float)

/**
 * What a tool's settings dialog sets, saved as the tool's default so new drawings of the tool start with it: the look
 * (text formatting included), the levels, the settings kept as params, and the intervals the drawing shows on. A drawing's
 * own content stays its own: points, text, link, glyph, image, and params such as where a table sits.
 */
@Serializable
internal data class DrawingDefaults(
    val style: DrawingStyle,
    val levels: List<DrawingLevel> = emptyList(),
    val levels2: List<DrawingLevel> = emptyList(),
    val levels3: List<DrawingLevel> = emptyList(),
    val params: Map<String, Double> = emptyMap(),
    val hiddenIntervals: Set<IntervalBucket> = emptySet(),
    val visibility: com.unitrading.chart.IndicatorVisibility = com.unitrading.chart.IndicatorVisibility(),
    val position: PositionOptions = PositionOptions(),
) {
    fun applyTo(drawing: Drawing): Drawing = drawing.copy(style = style, levels = levels, levels2 = levels2, levels3 = levels3,
        params = (if (drawing.tool.lineCaption) drawing.params - CAPTION_GAP else drawing.params) +
            params.filterKeys { it in settingParams(drawing.tool) }, hiddenIntervals = hiddenIntervals,
        visibility = visibility, position = position, timeVisibility = DrawingTimeVisibility.ALL, visibilityReferenceSeconds = null)

    companion object {
        fun of(drawing: Drawing) = DrawingDefaults(drawing.style, drawing.levels, drawing.levels2, drawing.levels3,
            drawing.params.filterKeys { it in settingParams(drawing.tool) }, drawing.hiddenIntervals,
            if (drawing.timeVisibility == DrawingTimeVisibility.ALL) drawing.visibility else drawing.editableVisibility(), drawing.position)
    }
}

/** A pen stroke of the demonstration cursor; it fades and goes away by itself. */
internal class DemoStroke(val points: List<Offset>, val endedAtMs: Long?, val opacity: Float)

internal sealed interface DrawingHit {
    val drawing: Drawing
    data class Body(override val drawing: Drawing) : DrawingHit
    data class Grab(override val drawing: Drawing, val handle: Int) : DrawingHit
}

private const val STATE_KEY = "chart-drawings-v1"
private const val PREFS_KEY = "chart-drawing-tools-v1"
private const val IMAGE_KEY_PREFIX = "chart-drawing-image-"
internal const val MAX_DRAWINGS_PER_SYMBOL = 1000
private const val DOUBLE_CLICK_MS = 350L
private const val DEMO_FADE_MS = 1500L

private val json = Json { ignoreUnknownKeys = true }

/**
 * The drawings of every symbol and the toolbar's saved preferences, shared by every chart that is open. Writes go to the
 * snapshot store on their own coroutine, latest state wins.
 */
@Stable
class DrawingLibrary(internal val store: SnapshotStore, saveDispatcher: CoroutineDispatcher = Dispatchers.Default) {
    internal val scope = CoroutineScope(SupervisorJob() + saveDispatcher)
    private val saves = Channel<Unit>(Channel.CONFLATED)
    internal val templates by lazy { DrawingTemplates(store) }
    private val prefSaves = Channel<Unit>(Channel.CONFLATED)
    private val saveMutex = Mutex()
    internal val imageWrites = mutableListOf<Job>()
    /** One list per symbol. Each chart reads and replaces the list of the symbol it shows, so two charts of one symbol show the same drawings. */
    internal val lists = mutableStateMapOf<String, List<Drawing>>()
    internal var prefs by mutableStateOf(load<DrawingToolPrefs>(PREFS_KEY) ?: DrawingToolPrefs()); private set
    var notice by mutableStateOf<String?>(null); internal set
    internal val images = mutableStateMapOf<String, ImageBitmap>()
    private val histories = mutableMapOf<String, DrawingHistory>()
    /** The undo history of [symbol]'s drawings, kept while the app runs. */
    internal fun history(symbol: String) = histories.getOrPut(symbol) { DrawingHistory() }

    init {
        // A file that cannot be read is kept aside, so saving the empty state does not destroy it.
        try {
            store.read(STATE_KEY)?.let { lists.putAll(json.decodeFromString<Map<String, List<Drawing>>>(it)) }
        } catch (_: Exception) {
            store.read(STATE_KEY)?.let { runCatching { store.write("$STATE_KEY-unreadable", it) } }
            notice = "图表绘图无法读取，原文件已另存。"
        }
        scope.launch {
            for (ignored in saves) saveMutex.withLock {
                runCatching { store.write(STATE_KEY, json.encodeToString(lists.toMap().filterValues { it.isNotEmpty() })) }
                    .onFailure { notice = "绘图保存失败" }
            }
        }
        scope.launch { for (ignored in prefSaves) runCatching { saveMutex.withLock { store.write(PREFS_KEY, json.encodeToString(prefs)) } } }
    }

    /** Wait for image writes and serialize the latest drawing state before application exit. */
    suspend fun flush(): Boolean {
        imageWrites.toList().forEach { it.join() }
        val snapshot = lists.toMap().filterValues { it.isNotEmpty() }
        val preferences = prefs
        return try {
            saveMutex.withLock {
                withContext(Dispatchers.Default) {
                    snapshot.values.flatten().mapNotNull { it.imageId }.distinct().forEach { id ->
                        check(store.read(IMAGE_KEY_PREFIX + id) != null) { "图片绘图保存失败" }
                    }
                    store.write(STATE_KEY, json.encodeToString(snapshot))
                    store.write(PREFS_KEY, json.encodeToString(preferences))
                }
            }
            true
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
          catch (_: Exception) { notice = "绘图保存失败，请重试。"; false }
    }

    private inline fun <reified T> load(key: String): T? = runCatching { store.read(key)?.let { json.decodeFromString<T>(it) } }.getOrNull()
    internal fun save() { saves.trySend(Unit) }
    internal fun updatePrefs(change: (DrawingToolPrefs) -> DrawingToolPrefs) { prefs = change(prefs); prefSaves.trySend(Unit) }
}

/**
 * The steps taken on one symbol's drawings, newest last. Every chart of the symbol works on the one list, so they share
 * its history too: undoing in one chart takes back the last step on the symbol, whichever chart made it, and never the
 * drawings another chart added since.
 */
internal class DrawingHistory {
    private data class Change(val before: List<Drawing>, val after: List<Drawing>)
    private val undone = ArrayDeque<Change>()
    private val redone = ArrayDeque<Change>()
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set

    /** A step from [before] to a new list. */
    fun record(before: List<Drawing>, after: List<Drawing>) {
        undone.addLast(Change(before, after))
        if (undone.size > 100) undone.removeFirst()
        redone.clear()
        refresh()
    }
    /** The list before the last step, or null when there is none; [current] can be brought back with [redo]. */
    fun undo(current: List<Drawing>): List<Drawing>? {
        val change = undone.lastOrNull() ?: return null
        val result = apply(current, change.after, change.before) ?: return null
        undone.removeLast(); redone.addLast(change); refresh(); return result
    }
    fun redo(current: List<Drawing>): List<Drawing>? {
        val change = redone.lastOrNull() ?: return null
        val result = apply(current, change.before, change.after) ?: return null
        redone.removeLast(); undone.addLast(change); refresh(); return result
    }
    /** Preserve unrelated edits made in another chart; never overwrite a conflicting edit to the same drawing. */
    private fun apply(current: List<Drawing>, from: List<Drawing>, to: List<Drawing>): List<Drawing>? {
        if (current == from) return to
        val fromById = from.associateBy { it.id }; val toById = to.associateBy { it.id }
        val changed = (fromById.keys + toById.keys).filter { fromById[it] != toById[it] }.toSet()
        if (changed.isEmpty()) return null
        val currentById = current.associateBy { it.id }
        if (changed.any { currentById[it] != fromById[it] }) return null
        val result = current.mapNotNull { if (it.id in changed) toById[it.id] else it }.toMutableList()
        to.forEachIndexed { index, drawing ->
            if (drawing.id in changed && drawing.id !in currentById) result.add(index.coerceAtMost(result.size), drawing)
        }
        return result
    }
    private fun refresh() { canUndo = undone.isNotEmpty(); canRedo = redone.isNotEmpty() }
}

/** Overlays in eye-menu order. History follows the shared marker preference or the replay session. */
internal enum class OverlayLayer(val label: String, val tag: String) {
    DRAWINGS("隐藏绘图", "drawings"),
    INDICATORS("隐藏指标", "indicators"),
    TRADING("隐藏持仓", "trading"),
    HISTORY("隐藏交易记录", "history"),
    ALERTS("隐藏警报", "alerts"),
}

/**
 * One chart's drawings and its toolbar's state: the tool armed, the selection and the placement under way. A chart
 * [bind]s the symbol it shows; time anchors are absolute, so one list serves every interval. The lists and their undo
 * history live in the [DrawingLibrary], which every open chart shares.
 */
@Stable
class ChartDrawings internal constructor(
    private val library: DrawingLibrary,
    /** Defaults are global even when each pane keeps its own drawing library. */
    private val defaultsLibrary: DrawingLibrary = library,
    private val layoutLibrary: DrawingLibrary? = null,
    private val globalLibrary: DrawingLibrary? = null,
) {
    init {
        // Merge the old per-chart favorites once; subsequent edits use the common library only.
        if (library !== defaultsLibrary && library.prefs.favorites.isNotEmpty()) {
            val existing = library.prefs.favorites
            defaultsLibrary.updatePrefs { it.copy(favorites = (it.favorites + existing).distinct()) }
            library.updatePrefs { it.copy(favorites = emptyList()) }
        }
    }
    /** A chart with a library of its own, for an app that shows one chart. */
    constructor(store: SnapshotStore, saveDispatcher: CoroutineDispatcher = Dispatchers.Default) : this(DrawingLibrary(store, saveDispatcher))

    private val store get() = library.store
    private val prefs get() = library.prefs
    var notice: String?
        get() = library.notice
        private set(value) { library.notice = value }

    var symbol by mutableStateOf(""); private set
    private fun scopedLibraries(): List<DrawingLibrary> = listOfNotNull(library, layoutLibrary, globalLibrary).distinct()
    private fun libraryFor(scope: DrawingSyncScope): DrawingLibrary = when (scope) {
        DrawingSyncScope.LOCAL -> library
        DrawingSyncScope.LAYOUT -> layoutLibrary ?: library
        DrawingSyncScope.GLOBAL -> globalLibrary ?: library
    }
    private fun drawingsFor(target: String): List<Drawing> = scopedLibraries().flatMap { it.lists[target].orEmpty() }
    internal fun findDrawing(target: String, id: String): Drawing? = drawingsFor(target).firstOrNull { it.id == id }
    private fun setDrawingsFor(target: String, value: List<Drawing>) {
        scopedLibraries().forEach { layer ->
            val next = value.filter { libraryFor(it.syncScope) === layer }
            if (layer.lists[target].orEmpty() != next) layer.lists[target] = next
        }
    }
    var drawings: List<Drawing>
        get() = drawingsFor(symbol)
        private set(value) { setDrawingsFor(symbol, value) }

    // Toolbar state --------------------------------------------------------------------------------------------------
    var tool by mutableStateOf<DrawingTool?>(null); private set
    var cursor by mutableStateOf(prefs.cursor); private set
    var zooming by mutableStateOf(false); private set
    var iconGlyph by mutableStateOf("😀")
    var magnet: MagnetMode
        get() = prefs.magnet
        set(value) { updatePrefs { it.copy(magnet = value) } }
    var magnetIndicators: Boolean
        get() = prefs.magnetIndicators
        set(value) { updatePrefs { it.copy(magnetIndicators = value) } }
    // A single armed tool can travel between cells. Do not persist the originating
    // cell's repeat option to the drawing library of the destination.
    private var armedRepeat by mutableStateOf<Boolean?>(null)
    var keepDrawing: Boolean
        get() = armedRepeat ?: prefs.keepDrawing
        set(value) { armedRepeat = null; updatePrefs { it.copy(keepDrawing = value) } }
    var valuesTooltip: Boolean
        get() = prefs.valuesTooltip
        set(value) { updatePrefs { it.copy(valuesTooltip = value) } }
    var removeLockedToo: Boolean
        get() = prefs.removeLocked
        set(value) { updatePrefs { it.copy(removeLocked = value) } }
    var favoritesBarVisible: Boolean
        get() = defaultsLibrary.prefs.favoritesBarVisible
        set(value) { defaultsLibrary.updatePrefs { it.copy(favoritesBarVisible = value) } }
    internal val favoriteWorkspacePosition: DrawingToolbarPosition? get() = defaultsLibrary.prefs.favoritesWorkspacePosition
    internal val favoriteChartOffset: DrawingToolbarPosition? get() = defaultsLibrary.prefs.favoritesChartOffset
    internal val editingBarPosition: DrawingToolbarPosition? get() = defaultsLibrary.prefs.editingBarPosition
    internal fun setEditingBarPosition(x: Float, y: Float) {
        if (x.isFinite() && y.isFinite()) defaultsLibrary.updatePrefs { it.copy(editingBarPosition = DrawingToolbarPosition(x, y)) }
    }
    internal fun resetFavoritePosition() {
        defaultsLibrary.updatePrefs { it.copy(favoritesWorkspacePosition = null, favoritesChartOffset = null) }
    }
    internal fun setFavoriteWorkspacePosition(x: Float, y: Float) {
        if (x.isFinite() && y.isFinite()) defaultsLibrary.updatePrefs { it.copy(favoritesWorkspacePosition = DrawingToolbarPosition(x, y)) }
    }
    internal fun setFavoriteChartOffset(x: Float, y: Float) {
        if (x.isFinite() && y.isFinite()) defaultsLibrary.updatePrefs { it.copy(favoritesChartOffset = DrawingToolbarPosition(x, y)) }
    }
    val favorites: List<DrawingTool> get() = defaultsLibrary.prefs.favorites
    val supportsDrawingSync: Boolean get() = layoutLibrary != null && globalLibrary != null
    var newDrawingSyncScope: DrawingSyncScope
        get() = if (supportsDrawingSync) defaultsLibrary.prefs.newDrawingSyncScope else DrawingSyncScope.LOCAL
        set(value) { if (supportsDrawingSync) defaultsLibrary.updatePrefs { it.copy(newDrawingSyncScope = value) } }
    var lockDrawings by mutableStateOf(false)
    var lockIndicators by mutableStateOf(false)
    private var hiddenLayers by mutableStateOf(emptySet<OverlayLayer>())
    private var beforeHideAll = emptySet<OverlayLayer>()
    internal val allHidden get() = hiddenLayers.size == OverlayLayer.entries.size
    internal val anyHidden get() = hiddenLayers.isNotEmpty()
    internal fun hidden(layer: OverlayLayer) = layer in hiddenLayers

    internal fun setHidden(layer: OverlayLayer, hide: Boolean) {
        if (hidden(layer) == hide) return
        // A manual change ends a hide-all cycle. Never restore an older chart selection later.
        beforeHideAll = emptySet()
        hiddenLayers = if (hide) hiddenLayers + layer else hiddenLayers - layer
    }

    // Live charts and replay each supply one source of truth for history. Never keep a
    // second history mask on a bound chart, even when restoring a partial selection.
    internal fun menuLayers(historyVisible: Boolean?): Set<OverlayLayer> = when (historyVisible) {
        true -> hiddenLayers - OverlayLayer.HISTORY
        false -> hiddenLayers + OverlayLayer.HISTORY
        null -> hiddenLayers
    }

    internal fun toggleHideAll(historyVisible: Boolean? = null, setHistory: (Boolean) -> Unit = {}) {
        val current = menuLayers(historyVisible)
        val restore = current.size == OverlayLayer.entries.size
        val next = if (restore) beforeHideAll else OverlayLayer.entries.toSet()
        beforeHideAll = if (restore) emptySet() else current
        hiddenLayers = if (historyVisible == null) next else next - OverlayLayer.HISTORY
        val visible = OverlayLayer.HISTORY !in next
        if (historyVisible != null && historyVisible != visible) setHistory(visible)
    }

    internal fun toggleHistory(visible: Boolean, setHistory: (Boolean) -> Unit) {
        beforeHideAll = emptySet()
        setHistory(!visible)
    }

    var hideDrawings: Boolean
        get() = hidden(OverlayLayer.DRAWINGS)
        set(value) = setHidden(OverlayLayer.DRAWINGS, value)
    var hideIndicators: Boolean
        get() = hidden(OverlayLayer.INDICATORS)
        set(value) = setHidden(OverlayLayer.INDICATORS, value)
    var hideTrading: Boolean
        get() = hidden(OverlayLayer.TRADING)
        set(value) = setHidden(OverlayLayer.TRADING, value)
    internal var hideHistory: Boolean
        get() = hidden(OverlayLayer.HISTORY)
        set(value) = setHidden(OverlayLayer.HISTORY, value)
    internal val hideAlerts get() = hidden(OverlayLayer.ALERTS)

    /** Whether a phone shows the toolbar; wider layouts always do. */
    var toolbarOpen by mutableStateOf(false)

    private fun updatePrefs(change: (DrawingToolPrefs) -> DrawingToolPrefs) = library.updatePrefs(change)

    internal fun recentTool(group: ToolGroup): DrawingTool = prefs.recent[group.name]?.takeIf { it in group.tools } ?: group.sections.first().tools.first()
    fun toggleFavorite(value: DrawingTool) = defaultsLibrary.updatePrefs { p -> p.copy(favorites = if (value in p.favorites) p.favorites - value else p.favorites + value) }
    fun isFavorite(value: DrawingTool) = value in favorites

    fun chooseCursor(value: ChartCursor) {
        multiMode = false
        cancelPlacement()
        zooming = false
        cursor = value
        updatePrefs { it.copy(cursor = value) }
    }

    /** Arms [value]; choosing the armed tool again disarms it. */
    fun chooseTool(value: DrawingTool, glyph: String? = null) {
        val same = tool == value && (glyph == null || glyph == iconGlyph)
        val repeatOverride = armedRepeat
        cancelPlacement()
        zooming = false
        if (glyph != null) iconGlyph = glyph
        if (same) return
        // Switching the drawing tool keeps the mode brought from the previous cell.
        armedRepeat = repeatOverride
        multiMode = false; extraIds = emptySet(); overlapIds = emptyList()
        tool = value
        ToolGroup.entries.firstOrNull { value in it.tools }?.let { group -> updatePrefs { it.copy(recent = it.recent + (group.name to value)) } }
    }

    /** Move only an unstarted tool. A second anchor always belongs to the original chart. */
    internal val transferableTool: DrawingTool?
        get() = tool?.takeIf {
            draft == null && inlineText == null && pendingImage == null && dragOriginal == null && settingsId == null
        }

    internal fun acceptToolFrom(source: ChartDrawings) {
        if (source === this || placementActive || dragOriginal != null || inlineText != null ||
            zooming || settingsId != null || pendingImage != null) return
        val requested = source.transferableTool ?: return
        val repeat = source.keepDrawing
        cancelTool()
        extraIds = emptySet()
        overlapIds = emptyList()
        if (requested == DrawingTool.ICON) iconGlyph = source.iconGlyph
        armedRepeat = repeat.takeIf { it != prefs.keepDrawing }
        tool = requested
        source.cancelTool()
    }

    fun toggleZoom() { multiMode = false; cancelPlacement(); zooming = !zooming }
    fun cancelTool() { multiMode = false; cancelPlacement() }
    internal fun toggleMultiMode() {
        val enable = !multiMode
        cancelPointerGesture()
        if (enable && (cursor == ChartCursor.ERASER || cursor == ChartCursor.DEMONSTRATION)) chooseCursor(ChartCursor.CROSS)
        multiMode = enable
    }
    /** Selected drawing, if any. */
    val selected: Drawing? get() = drawings.firstOrNull { it.id == selectedId }

    // Placement and selection state ----------------------------------------------------------------------------------
    var selectedId by mutableStateOf<String?>(null); private set
    internal var hoveredId by mutableStateOf<String?>(null); private set
    internal var overCaption by mutableStateOf(false); private set
    internal var draft by mutableStateOf<Drawing?>(null); private set
    private var textSeed: Drawing? = null
    /** The result of the last measurement, shown until the next click. */
    internal var measured by mutableStateOf<Drawing?>(null); private set
    private var shiftMeasure = false
    internal var zoomBox by mutableStateOf<Rect?>(null); private set
    internal var demoStrokes by mutableStateOf<List<DemoStroke>>(emptyList()); private set
    var menuAt by mutableStateOf<Offset?>(null); private set
    // A separate session identity prevents a stale focus/disposal callback saving into the next field.
    internal class TextEdit(val source: Drawing, val isNew: Boolean, val cell: DrawingCell? = null) {
        val initialText: String = if (cell == null) source.text else source.table[cell.row][cell.column]
        // Keep an in-editor resize in the same transaction as the text, including Escape.
        var resizedWidth by mutableStateOf<Double?>(null)
        fun resized(d: Drawing) = resizedWidth?.let { d.withTextWidth(it) } ?: d
    }
    internal var inlineText by mutableStateOf<TextEdit?>(null); private set
    private class TextTap(val id: String, val start: Offset, val cell: DrawingCell?)
    private var textTap: TextTap? = null
    internal fun cancelTextTap() { textTap = null }
    var settingsId by mutableStateOf<String?>(null); private set
    // Keep an unconfirmed image out of the saved drawings and undo history.
    private var pendingImage by mutableStateOf<Drawing?>(null)
    val pendingImageId: String? get() = pendingImage?.id
    internal var tooltipAt by mutableStateOf<Offset?>(null); private set
    internal val images get() = scopedLibraries().fold(emptyMap<String, ImageBitmap>()) { result, layer -> result + layer.images }

    private var placed = 0
    private var scenes: List<DrawingScene> = emptyList()
    private var dragOriginal: Drawing? = null
    private var dragHandle: Int? = null
    private var dragBefore: List<Drawing>? = null
    private var dragStart = Offset.Zero
    private var dragMoved = false
    private var dragCloned = false
    private var linePointer: PointerInfo? = null
    private var lockedDirection: Offset? = null
    private var downAt = Offset.Zero
    private var freehand = false
    /** A touch on an unselected drawing: selects it if the finger lifts without moving, otherwise the chart pans. */
    private var touchCandidate: String? = null
    private var lastClickMs = 0L
    private var lastClickAt = Offset.Zero
    private var lastClickDrawing: String? = null
    private var demoPoints: MutableList<Offset>? = null
    private var clipboard by mutableStateOf<List<Drawing>>(emptyList())
    internal var pasting by mutableStateOf<List<Drawing>>(emptyList())
        private set
    private var pastePoint by mutableStateOf<Offset?>(null)
    private var dragSet = emptyList<Drawing>()
    private var dragSelection = emptySet<String>()
    internal var peek by mutableStateOf(false)
    internal var pointerShape by mutableStateOf<PointerShape?>(null)
        private set
    internal var snapHint by mutableStateOf<Pair<Offset, String>?>(null)
        private set
    internal var captionHint by mutableStateOf<String?>(null)
        private set
    internal var multiMode by mutableStateOf(false)
    private var extraIds by mutableStateOf<Set<String>>(emptySet())
    internal var overlapIds by mutableStateOf<List<String>>(emptyList())
        private set
    internal val selection: Set<String> get() {
        val id = selectedId ?: return emptySet()
        val all = drawings
        val ids = extraIds + id
        val primary = all.firstOrNull { it.id == id } ?: return emptySet()
        if (extraIds.isEmpty() && primary.groupId == null) return setOf(id)
        val groups = all.filter { it.id in ids }.mapNotNull { it.groupId }.toSet()
        return all.filter { it.id in ids || (it.groupId != null && it.groupId in groups) }.mapTo(mutableSetOf()) { it.id }
    }
    internal val presets get() = defaultsLibrary.prefs.zones
    internal fun setPreset(index: Int, value: ZonePreset) {
        if (value.name.isBlank() || index !in presets.indices) return
        defaultsLibrary.updatePrefs { it.copy(zones = it.zones.toMutableList().apply { this[index] = value }) }
    }

    internal fun applyPreset(preset: ZonePreset) {
        val ids = selection
        if (lockDrawings) return
        commit(drawings.map {
            if (it.id !in ids || it.locked || it.tool != DrawingTool.RECTANGLE) it
            else it.copy(text = preset.text, style = it.style.copy(color = preset.color, fill = preset.color,
                textColor = null, fillAlpha = preset.opacity.coerceIn(0, 100) / 100f))
        })
    }

    private fun memberIds(id: String): Set<String> {
        val group = drawings.firstOrNull { it.id == id }?.groupId ?: return setOf(id)
        return drawings.filter { it.groupId == group }.mapTo(mutableSetOf()) { it.id }
    }
    private fun idsFor(id: String): Set<String> = selection.takeIf { id in it } ?: memberIds(id)
    internal fun selectMany(ids: Set<String>) {
        val existing = drawings.map { it.id }.toSet()
        val valid = ids.filter { it in existing }
        selectedId = valid.firstOrNull()
        extraIds = valid.drop(1).toSet()
        menuAt = null
    }
    internal fun toggleSelection(id: String) {
        val ids = selection
        val members = memberIds(id)
        selectMany(if (id in ids) ids - members else ids + members)
    }
    internal fun groupSelection(join: Boolean) {
        val ids = selection
        if (lockDrawings || ids.isEmpty() || (join && ids.size < 2)) return
        if (drawings.any { it.id in ids && it.locked }) { notice = "请先解锁选中的绘图"; return }
        val group = if (join) newId() else null
        commit(drawings.map { if (it.id in ids) it.copy(groupId = group) else it })
        multiMode = false
        if (join) extraIds = emptySet() else select(selectedId)
    }
    internal fun assignFolder(ids: Set<String>, name: String) {
        if (lockDrawings) return
        commit(drawings.map { if (it.id in ids && !it.locked) it.copy(folder = name.trim().take(40)) else it })
    }
    internal fun cycleSelection() {
        val ids = overlapIds.filter { id -> drawings.any { it.id == id && !it.hidden } }
        if (ids.size < 2) return
        val index = (ids.indexOf(selectedId.orEmpty()) + 1) % ids.size
        select(ids[index])
        lastClickDrawing = null
    }
    internal val capturesEscape get() = inlineText != null || pasting.isNotEmpty() || dragOriginal != null ||
        draft != null || tool != null || zooming || multiMode
    val canPaste: Boolean get() = clipboard.isNotEmpty()
    private val history get() = library.history(symbol)
    val canUndo: Boolean get() = history.canUndo
    val canRedo: Boolean get() = history.canRedo
    internal var onRecorded: (() -> Unit)? = null
    // Replay split charts may share one controller. Detaching one chart must not disconnect the others.
    private val orderHandlers = linkedMapOf<Any, (String, Int) -> Unit>()
    internal fun attachOrderHandler(owner: Any, handler: (String, Int) -> Unit) { orderHandlers[owner] = handler }
    internal fun detachOrderHandler(owner: Any) { orderHandlers.remove(owner) }
    internal var onUndoRequested: (() -> Unit)? = null
    internal var onRedoRequested: (() -> Unit)? = null

    /** The toolbar and keyboard use the chart's combined drawing/indicator history when attached. */
    fun requestUndo() { onUndoRequested?.invoke() ?: undo() }
    fun requestRedo() { onRedoRequested?.invoke() ?: redo() }

    private fun cancelPlacement() {
        clearLineLock()
        pasting = emptyList(); pastePoint = null; snapHint = null; captionHint = null
        draft = null
        if (tool == DrawingTool.MEASURE) measured = null
        shiftMeasure = false
        pendingImage = null
        textSeed = null
        placed = 0
        freehand = false
        tool = null
        armedRepeat = null
        zoomBox = null
    }

    fun bind(value: String) {
        if (value == symbol) return
        cancelPointerGesture()
        extraIds = emptySet(); overlapIds = emptyList(); multiMode = false
        pointerShape = null; peek = false; settingsId = null
        inlineText = null
        cancelTextTap()
        scenes = emptyList()
        overCaption = false
        symbol = value
        selectedId = null
        hoveredId = null
        measured = null
        menuAt = null
        loadImages(drawings)
    }

    suspend fun flush(): Boolean = (scopedLibraries() + defaultsLibrary).distinct().all { it.flush() }

    /** Copy the selected symbol to a new chart without linking later edits between charts. */
    suspend fun copySymbolFrom(source: ChartDrawings, symbol: String) {
        val copy = source.library.lists[symbol].orEmpty().toList()
        // Image data lives in each chart's own store and must travel with its drawing.
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            copy.mapNotNull { it.imageId }.distinct().forEach { id ->
                val data = source.store.read(IMAGE_KEY_PREFIX + id)
                    ?: error("绘图图片尚未保存，请稍后重试")
                store.write(IMAGE_KEY_PREFIX + id, data)
            }
        }
        library.lists[symbol] = copy
        hideDrawings = source.hideDrawings
        hideIndicators = source.hideIndicators
        library.save()
        if (this.symbol == symbol) loadImages(copy)
    }

    /** Records [next] as the symbol's list; `before` goes on the undo stack. */
    private fun commit(next: List<Drawing>, before: List<Drawing> = drawings) {
        if (before == next) return
        history.record(before, next)
        drawings = next
        persist()
        onRecorded?.invoke()
    }

    private fun persist() { scopedLibraries().forEach { it.save() } }

    fun undo() { undoForSymbol(symbol) }

    fun redo() { redoForSymbol(symbol) }

    /** Restore the original instrument without changing the chart's currently selected symbol. */
    internal fun undoForSymbol(target: String): Boolean {
        val previous = library.history(target).undo(drawingsFor(target)) ?: return false
        setDrawingsFor(target, previous)
        if (target == symbol) {
            if (previous.none { it.id == selectedId }) select(null)
        } else notice = "已撤销 $target 的绘图更改"
        persist()
        return true
    }

    internal fun redoForSymbol(target: String): Boolean {
        val next = library.history(target).redo(drawingsFor(target)) ?: return false
        setDrawingsFor(target, next)
        if (target != symbol) notice = "已重做 $target 的绘图更改"
        else if (next.none { it.id == selectedId }) select(null)
        persist()
        return true
    }

    private fun newId() = Random.nextLong().toULong().toString(16)

    private fun replace(value: Drawing) { drawings = drawings.map { if (it.id == value.id) value else it } }

    // Edits from menus and panels -----------------------------------------------------------------------------------
    fun update(value: Drawing) {
        val prior = drawings.firstOrNull { it.id == value.id } ?: return
        if ((prior.locked || lockDrawings) && prior.copy(locked = value.locked, hidden = value.hidden) != value) return
        commit(drawings.map { if (it.id == value.id) value else it })
    }
    /** Move just this drawing to another local scope, keeping its image available for undo and restart. */
    suspend fun changeSyncScope(id: String, scope: DrawingSyncScope): Boolean {
        if (!supportsDrawingSync) return false
        val original = drawings.firstOrNull { it.id == id } ?: return false
        if (original.syncScope == scope) return true
        if (lockDrawings || original.locked) { notice = "请先解锁绘图"; return false }
        val source = libraryFor(original.syncScope)
        val target = libraryFor(scope)
        val imageId = original.imageId
        if (imageId != null && source !== target) {
            try {
                source.imageWrites.toList().forEach { it.join() }
                val bitmap = withContext(Dispatchers.Default) {
                    val data = source.store.read(IMAGE_KEY_PREFIX + imageId) ?: error("图片尚未保存")
                    target.store.write(IMAGE_KEY_PREFIX + imageId, data)
                    decodeStoredImage(data)
                }
                target.images[imageId] = source.images[imageId] ?: bitmap
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
              catch (_: Exception) { notice = "切换同步范围失败，图片未能保存。"; return false }
        }
        if (drawings.firstOrNull { it.id == id } != original) {
            notice = "绘图已发生变化，请重新切换同步范围。"
            return false
        }
        update(original.copy(syncScope = scope))
        return true
    }
    /** Shows [value] on the chart without recording it, while a settings dialog is open. */
    internal fun preview(value: Drawing) {
        if (!lockDrawings && drawings.any { it.id == value.id && !it.locked }) replace(value)
    }
    fun select(id: String?) { selectedId = id; extraIds = emptySet(); menuAt = null }
    fun remove(id: String) = removeIds(idsFor(id))
    internal fun removeGroup(id: String) = removeIds(memberIds(id))
    private fun removeIds(ids: Set<String>) {
        if (lockDrawings) return
        val kept = drawings.filterNot { it.id in ids && (!it.locked || removeLockedToo) }
        if (kept.size == drawings.size) return
        if (selectedId.orEmpty() in ids) select(null)
        if (hoveredId.orEmpty() in ids) hoveredId = null
        menuAt = null
        commit(kept)
    }
    fun removeSelected() { selectedId?.let(::remove) }

    private fun copies(items: List<Drawing>): List<Drawing> {
        val groups = mutableMapOf<String, String>()
        return items.map { d -> d.copy(id = newId(), hidden = false,
            groupId = d.groupId?.let { groups.getOrPut(it) { newId() } }) }
    }
    fun clone(id: String) {
        val ids = idsFor(id)
        val copy = copies(drawings.filter { it.id in ids })
        if (copy.isEmpty() || !roomFor(copy.size)) return
        commit(drawings + copy)
        selectMany(copy.map { it.id }.toSet())
    }
    fun copySelected() {
        val ids = selection
        clipboard = drawings.filter { it.id in ids }.sortedByDescending { it.id == selectedId }
    }
    private fun roomFor(count: Int): Boolean {
        if (drawings.size + count <= MAX_DRAWINGS_PER_SYMBOL) return true
        notice = "每个品种最多 $MAX_DRAWINGS_PER_SYMBOL 个绘图。"
        return false
    }
    fun paste() {
        if (!canPaste || inlineText != null || !roomFor(clipboard.size)) return
        cancelPointerGesture()
        multiMode = false
        select(null)
        hideDrawings = false
        pasting = copies(clipboard)
    }
    internal fun duplicateSelection() { copySelected(); paste() }
    private fun placedCopies(at: Offset, ctx: DrawingContext): List<Drawing> {
        val origin = pasting.firstOrNull()?.moveOrigin(ctx) ?: return emptyList()
        return pasting.map { it.shiftTo(at, origin, ctx) }
    }
    /**
     * Draws a horizontal line through [point] in one step, as the plot's context menu does, and selects it. Hidden drawings
     * come back, because the new line would not show among them.
     */
    fun addHorizontalLine(point: DrawingPoint) {
        menuAt = null
        if (drawings.size >= MAX_DRAWINGS_PER_SYMBOL) { notice = "每个品种最多 $MAX_DRAWINGS_PER_SYMBOL 个绘图。"; return }
        val line = defaultsFor(DrawingTool.HORIZONTAL_LINE, newDrawing(DrawingTool.HORIZONTAL_LINE, newId(), listOf(point))).copy(syncScope = newDrawingSyncScope)
        hideDrawings = false
        commit(drawings + line)
        select(line.id)
    }
    fun toggleLock(id: String) = lockIds(idsFor(id))
    internal fun toggleGroupLock(id: String) = lockIds(memberIds(id))
    private fun lockIds(ids: Set<String>) {
        if (lockDrawings) return
        val lock = drawings.any { it.id in ids && !it.locked }
        commit(drawings.map { if (it.id in ids) it.copy(locked = lock) else it })
        menuAt = null
    }
    internal fun setGroupHidden(id: String, hidden: Boolean) {
        val ids = memberIds(id)
        commit(drawings.map { if (it.id in ids) it.copy(hidden = hidden) else it })
        if (hidden && selectedId.orEmpty() in ids) select(null)
    }
    fun hide(id: String) {
        val ids = idsFor(id)
        commit(drawings.map { if (it.id in ids) it.copy(hidden = true) else it })
        if (selectedId.orEmpty() in ids) select(null)
        menuAt = null
    }
    /** Moves a drawing in the paint order; a positive [delta] brings it towards the front. */
    fun moveOrder(id: String, delta: Int) {
        orderHandlers.values.lastOrNull()?.let { move -> menuAt = null; move(id, delta); return }
        val index = drawings.indexOfFirst { it.id == id }
        if (index < 0) return
        val list = drawings.toMutableList()
        val item = list.removeAt(index)
        list.add((index.toLong() + delta.toLong()).coerceIn(0L, list.size.toLong()).toInt(), item)
        commit(list); menuAt = null
    }
    var openVisibility by mutableStateOf(false); private set
    fun openSettings(id: String, visibility: Boolean = false) { menuAt = null; openVisibility = visibility; settingsId = id }
    fun closeSettings() { settingsId = null }
    fun openText(id: String) {
        if (lockDrawings) return
        val source = drawings.firstOrNull { it.id == id && it.tool.hasText && !it.locked } ?: return
        startEditing(source, null)
    }

    private fun startEditing(source: Drawing, cell: DrawingCell?) {
        menuAt = null
        lastClickDrawing = null
        select(source.id)
        inlineText = TextEdit(source, isNew = false, cell = cell)
    }

    /** A new annotation is one history entry. Cancelling or abandoning its empty field records nothing. */
    internal fun finishText(edit: TextEdit, text: String?) {
        if (inlineText !== edit) return
        inlineText = null
        val source = edit.source
        if (text == null || (text.isBlank() && (edit.isNew || source.tool.isTextBlock))) return
        if (edit.isNew) {
            if (drawings.size >= MAX_DRAWINGS_PER_SYMBOL) { notice = "每个品种最多 $MAX_DRAWINGS_PER_SYMBOL 个绘图。"; return }
            commitPlacement(edit.resized(source).copy(text = text))
            return
        }
        if (lockDrawings || text == edit.initialText && edit.resizedWidth == null) return
        // Do not replace another chart's changes, or resurrect a removed drawing.
        val current = drawings.firstOrNull { it.id == source.id && it.tool == source.tool && !it.locked } ?: return
        val cell = edit.cell
        if (cell == null) {
            if (current.text == edit.initialText) {
                val target = if (current.textWidth == source.textWidth) edit.resized(current) else current
                update(target.copy(text = text))
            }
        } else {
            if (current.table.getOrNull(cell.row)?.getOrNull(cell.column) != edit.initialText) return
            val rows = current.table.toMutableList()
            rows[cell.row] = rows[cell.row].toMutableList().also { it[cell.column] = text }
            update(current.copy(table = rows))
        }
    }
    fun closeMenu() { menuAt = null }
    fun clearNotice() { notice = null }
    /** Saves everything [value]'s settings dialog sets as the default of its tool: new drawings of the tool start with it. */
    internal val templates get() = defaultsLibrary.templates

    fun setAsDefault(value: Drawing) = defaultsLibrary.updatePrefs { it.copy(toolDefaults = it.toolDefaults + (value.tool to DrawingDefaults.of(value)), defaults = it.defaults - value.tool) }
    /** Forgets the saved default of [tool]: new drawings of it start with the built-in settings again. */
    fun clearDefault(tool: DrawingTool) = defaultsLibrary.updatePrefs { it.copy(toolDefaults = it.toolDefaults - tool, defaults = it.defaults - tool) }
    fun hasDefault(tool: DrawingTool): Boolean = tool in defaultsLibrary.prefs.toolDefaults || tool in defaultsLibrary.prefs.defaults
    /** [value] with the built-in settings of its tool, its own content kept. */
    fun applyDefault(value: Drawing): Drawing = defaultsFor(value.tool,builtInSettings(value))
    fun builtInSettings(value: Drawing): Drawing =
        DrawingDefaults.of(newDrawing(value.tool, value.id, value.points, value.glyph)).applyTo(value)

    fun drawingCount(): Int = drawings.size
    /** Removes the symbol's drawings; locked ones only with the "always remove locked" option. */
    fun removeAllDrawings() {
        if (lockDrawings) return
        val kept = if (removeLockedToo) emptyList() else drawings.filter { it.locked }
        if (kept == drawings) return
        select(null)
        // Image bytes must remain available to the undo history.
        commit(kept)
    }

    val hiddenCount: Int get() = drawings.count { it.hidden }
    fun showHidden() { commit(drawings.map { it.copy(hidden = false) }) }

    /** Stores a picked picture for the IMAGE drawing waiting for one; [encoded] is the file's bytes. */
    fun finishImage(drawingId: String, encoded: ByteArray?) {
        val drawing = pendingImage?.takeIf { it.id == drawingId } ?: return
        pendingImage = null
        if (encoded == null || encoded.size !in 1..MAX_DRAWING_IMAGE_BYTES || !roomFor(1)) return
        val bitmap = runCatching { decodeDrawingImage(encoded) }.getOrNull() ?: return
        val owner = libraryFor(drawing.syncScope)
        val imageId = newId()
        owner.images[imageId] = bitmap
        val text = encodeDrawingImage(encoded)
        owner.imageWrites += owner.scope.launch { runCatching { owner.store.write(IMAGE_KEY_PREFIX + imageId, text) } }
        val width = 200.0
        val height = width * bitmap.height / bitmap.width.coerceAtLeast(1)
        commitPlacement(drawing.copy(imageId = imageId, params = drawing.params + ("width" to width) + ("height" to height)))
    }

    private fun loadImages(list: List<Drawing>) {
        list.filter { it.imageId != null }.forEach { drawing ->
            val id = drawing.imageId ?: return@forEach
            val owner = libraryFor(drawing.syncScope)
            if (id in owner.images) return@forEach
            owner.scope.launch {
                val bitmap = runCatching { owner.store.read(IMAGE_KEY_PREFIX + id)?.takeIf { it.isNotEmpty() }?.let(::decodeStoredImage) }.getOrNull()
                if (bitmap != null) kotlinx.coroutines.withContext(Dispatchers.Main) { owner.images[id] = bitmap }
            }
        }
    }

    // Frame ----------------------------------------------------------------------------------------------------------

    /** What the chart paints this frame; hit tests use the same scenes. */
    internal fun frame(ctx: DrawingContext, layer: (String) -> Long = { 0L }): DrawingFrame {
        val edit = inlineText
        if (peek) {
            scenes = emptyList()
            return DrawingFrame(emptyList(), null, null, emptyMap(), null, null, emptyList())
        }
        val list = if (hideDrawings) emptyList() else drawings.filter {
            it.visibleOn(ctx.timeframe, ctx.coords.isRange)
        }
        val built = list.sortedBy { layer(it.id) }.map {
            val active = edit?.takeIf { session -> session.source.id == it.id }
            buildScene(it, ctx, expanded = it.id == hoveredId || it.id == selectedId,
                editingText = active != null, editingCell = active?.cell)
        }
        scenes = built
        val pending = edit?.takeIf { it.isNew && !it.source.tool.isTextBlock }?.source
        val transient = draft ?: measured ?: pending
        val preview = pastePoint?.let { point -> placedCopies(point, ctx).map { buildScene(it, ctx) } }.orEmpty()
        return DrawingFrame(built, selectedId, hoveredId, images,
            transient?.let { buildScene(it, ctx, expanded = true, editingText = it == pending) }, zoomBox, demoStrokes, selection, preview,
            if (edit == null && (captionHint != null || snapHint != null)) ctx.drawingHint(built, captionHint, snapHint) else null)
    }

    internal fun hitAt(point: Offset, tolerance: Float, handleTolerance: Float): DrawingHit? {
        listOfNotNull(selectedId, hoveredId).distinct().forEach { id ->
            val scene = scenes.firstOrNull { it.drawing.id == id } ?: return@forEach
            // A text frame only advertises its width grip when selected.
            if (scene.drawing.tool.isTextBlock && (id != selectedId || scene.drawing.locked || lockDrawings)) return@forEach
            scene.handleAt(point, handleTolerance)?.let { return DrawingHit.Grab(scene.drawing, it.id) }
            if (scene.positionEntryAt(point, tolerance)) return DrawingHit.Grab(scene.drawing, POSITION_ENTRY_LINE)
        }
        return scenes.asReversed().firstOrNull { it.hits(point, tolerance) }?.let { DrawingHit.Body(it.drawing) }
    }

    private fun clearLineLock() {
        snapHint = null
        linePointer = null
        lockedDirection = null
    }

    /** Recompute the preview immediately when Shift changes, even if the mouse has not moved. */
    internal fun lineShiftChanged(shift: Boolean, ctx: DrawingContext, valuesAt: (Float) -> List<Double>) {
        val last = linePointer ?: return
        if (last.shift != shift) pointerMove(last.copy(shift = shift), ctx, valuesAt(last.position.x))
    }

    private fun anchorAt(
        point: Offset, ctx: DrawingContext, info: PointerInfo, indicatorValues: List<Double>,
        snapToBar: Boolean = true, drawing: Drawing? = null, handle: Int = 1,
    ): DrawingPoint {
        snapHint = null
        if (drawing != null && drawing.tool.supportsAngleLock && handle in 0..1 && !info.touch) {
            linePointer = info
            if (!info.shift) lockedDirection = null
            else {
                val fixed = drawing.points[1 - handle]
                val delta = point - ctx.coords.offset(fixed)
                val length = delta.getDistance()
                if (length.isFinite() && length > 0f) {
                    val direction = lockedDirection ?: nearestLineDirection(delta)
                    // Ignore initial click jitter if Shift was held before starting the line.
                    if (dragOriginal != null || distance(point, downAt) > 6f * ctx.density) lockedDirection = direction
                    return ctx.coords.lockedEndpoint(fixed, direction, length)
                }
            }
        }
        val raw = ctx.coords.pointAt(point, snapToBar)
        var mode = magnet
        if (info.ctrl) mode = if (mode == MagnetMode.OFF) MagnetMode.STRONG else MagnetMode.OFF
        val snapped = ctx.coords.magnetize(raw, mode, 16f * ctx.density, if (magnetIndicators) indicatorValues else emptyList())
        snapHint = if (snapped === raw) null else ctx.snapLabel(snapped)?.let { ctx.coords.offset(snapped) to it }
        return if (snapped === raw) raw.copy(price = ctx.snapToTick(raw.price)) else snapped
    }

    private fun defaultsFor(value: DrawingTool, base: Drawing): Drawing =
        defaultsLibrary.prefs.toolDefaults[value]?.applyTo(base) ?: defaultsLibrary.prefs.defaults[value]?.let { base.copy(style = it) } ?: base

    private fun startDraft(value: DrawingTool, first: DrawingPoint, ctx: DrawingContext) {
        val points = if (value.anchors == 1 || value.anchors == FREEHAND) listOf(first) else listOf(first, first)
        var fresh = defaultsFor(value, newDrawing(value, newId(), points, if (value == DrawingTool.ICON) iconGlyph else null)).copy(syncScope = newDrawingSyncScope)
        if (value == DrawingTool.TABLE) {
            val plot = ctx.coords.plot
            val x = ctx.coords.x(first)
            val y = ctx.coords.y(first.price)
            fresh = fresh.copy(params = fresh.params + ("screenX" to ((x - plot.left) / plot.width).toDouble()) + ("screenY" to ((y - plot.top) / plot.height).toDouble()))
        }
        if (value == DrawingTool.ANCHORED_TEXT) fresh = fresh.pinText(downAt, ctx.coords.plot)
        textSeed = fresh.takeIf { value.isTextBlock }
        draft = fresh
        placed = 1
    }

    private fun finishDraft(ctx: DrawingContext, trimRubberBand: Boolean) {
        var finished = draft ?: return
        clearLineLock()
        if (trimRubberBand) finished = finished.copy(points = finished.points.take(placed))
        finished = completeAnchors(finished, ctx)
        textSeed = null
        draft = null
        placed = 0
        freehand = false
        // The ruler button follows the repeat option. Shift on the chart stays one-shot.
        if (!keepDrawing || shiftMeasure) {
            tool = null
            armedRepeat = null
        }
        shiftMeasure = false
        when {
            finished.tool == DrawingTool.MEASURE -> measured = finished
            !roomFor(1) -> cancelPlacement()
            finished.tool.promptsForText -> inlineText = TextEdit(finished, isNew = true)
            finished.tool == DrawingTool.IMAGE -> pendingImage = finished
            else -> commitPlacement(finished)
        }
    }

    private fun commitPlacement(drawing: Drawing) {
        commit(drawings + drawing)
        // Don't put a new floating editor over the next stroke in every pane.
        select(if (tool != null && keepDrawing) null else drawing.id)
    }

    private fun updateRubberBand(point: DrawingPoint) {
        val current = draft ?: return
        if (placed < current.points.size) draft = current.copy(points = current.points.toMutableList().also { it[placed] = point })
    }

    // Caption-only regions never own a press. Leave it available to the chart until a stationary release.
    private fun freeTextTarget(point: Offset, density: Float): DrawingScene? = scenes.asReversed().firstOrNull {
        !it.drawing.locked && (it.captionAt(point, density) || it.cellAt(point) != null)
    }

    private fun pendingTap(info: PointerInfo, ctx: DrawingContext, hit: DrawingHit?): TextTap? {
        if (lockDrawings || info.ctrl || info.shift || hit?.drawing?.locked == true || hideDrawings || peek || cursor == ChartCursor.ERASER) return null
        val point = info.position
        val scene = if (hit == null) freeTextTarget(point, ctx.density) else scenes.firstOrNull { it.drawing.id == hit.drawing.id }
        if (scene == null) return null
        val drawing = scene.drawing
        val cell = scene.cellAt(point)
        if (cell != null) return TextTap(drawing.id, point, cell)
        if (!drawing.tool.hasText) return null
        if (drawing.tool.isTextBlock && (hit is DrawingHit.Grab || drawing.id != selectedId)) return null
        // Border and resize handles select the rectangle even where a long caption reaches the edge.
        if (drawing.tool.shapeCaption && hit != null) return null
        if (drawing.tool.lineCaption) {
            if (hit is DrawingHit.Grab && drawing.text.isBlank()) return null
            if (!scene.lineTextAt(point, ctx.density)) return null
        }
        return TextTap(drawing.id, point, null)
    }

    private fun finishTap(tap: TextTap?, info: PointerInfo, ctx: DrawingContext): Boolean {
        if (tap == null || lockDrawings || info.ctrl || info.shift || menuAt != null || settingsId != null ||
            distance(tap.start, info.position) >= (if (info.touch) 10f else 3f) * ctx.density) return false
        val source = drawings.firstOrNull { it.id == tap.id && !it.locked && !it.hidden } ?: return false
        val cell = tap.cell
        if (cell != null && source.table.getOrNull(cell.row)?.getOrNull(cell.column) == null) return false
        startEditing(source, cell)
        return true
    }

    /** Press on the chart. Returns whether the drawing layer took it, in which case the chart must not pan or select. */
    internal fun pointerDown(info: PointerInfo, ctx: DrawingContext, indicatorValues: List<Double>, orderLineAt: (Offset) -> Boolean): Boolean {
        cancelTextTap()
        touchCandidate = null
        val point = info.position
        if (!ctx.coords.plot.contains(point)) return false
        if (pendingImage != null) return true
        captionHint = null
        pointerShape = null
        if (pasting.isNotEmpty()) {
            if (orderLineAt(point)) return true
            val placed = placedCopies(point, ctx)
            if (roomFor(placed.size)) {
                commit(drawings + placed)
                selectMany(placed.map { it.id }.toSet())
                cancelPlacement()
            }
            return true
        }
        tooltipAt = null
        measured?.let { measured = null }
        if (zooming) { zoomBox = Rect(point, point); downAt = point; return true }
        val armed = tool
        if (armed != null) {
            val current = draft
            val anchor = if (armed.isTextBlock) ctx.coords.pointAt(point, snapToBar = false)
                else anchorAt(point, ctx, info, indicatorValues, snapToBar = armed.anchors != FREEHAND, drawing = current)
            downAt = point
            when {
                armed.anchors == FREEHAND -> { startDraft(armed, anchor, ctx); freehand = true }
                current == null -> {
                    startDraft(armed, anchor, ctx)
                    if (armed.anchors == 1 && !armed.isTextBlock) finishDraft(ctx, trimRubberBand = false)
                }
                armed.anchors == OPEN_ANCHORS -> {
                    val doubleClick = info.uptimeMs - lastClickMs < DOUBLE_CLICK_MS && distance(point, lastClickAt) < 8f * ctx.density
                    val onFirst = armed == DrawingTool.POLYLINE && placed >= 3 && distance(point, ctx.coords.offset(current.points.first())) < 10f * ctx.density
                    if (onFirst) { draft = current.copy(params = current.params + ("closed" to 1.0)); finishDraft(ctx, trimRubberBand = true) }
                    else if (doubleClick && placed >= 2) finishDraft(ctx, trimRubberBand = true)
                    else if (!doubleClick) {
                        draft = current.copy(points = current.points.take(placed) + anchor + anchor)
                        placed++
                    }
                }
                else -> {
                    draft = current.copy(points = current.points.take(placed) + anchor + anchor)
                    placed++
                    if (placed == armed.anchors) finishDraft(ctx, trimRubberBand = true)
                }
            }
            lastClickMs = info.uptimeMs
            lastClickAt = point
            return true
        }
        if (cursor == ChartCursor.DEMONSTRATION) { demoPoints = mutableListOf(point); return true }
        val tolerance = (if (info.touch) 14f else 6f) * ctx.density
        val top = hitAt(point, tolerance, (if (info.touch) 18f else 9f) * ctx.density)
        // The overlap selector may have deliberately selected an object behind the first hit.
        val preferred = selectedId?.takeIf { it in overlapIds && overlapIds.size > 1 }
        val hit = if (top is DrawingHit.Body && preferred != null)
            scenes.firstOrNull { it.drawing.id == preferred && it.hits(point, tolerance) }?.let { DrawingHit.Body(it.drawing) } ?: top
        else top
        overlapIds = if (hit == null) emptyList() else scenes.asReversed().filter { it.hits(point, tolerance) }.map { it.drawing.id }
        if (multiMode && cursor != ChartCursor.ERASER) {
            if (orderLineAt(point)) return false
            val id = hit?.drawing?.id ?: freeTextTarget(point, ctx.density)?.drawing?.id ?: return false
            toggleSelection(id)
            return true
        }
        if (cursor == ChartCursor.ERASER) {
            if (hit != null && !(hit.drawing.locked || lockDrawings)) remove(hit.drawing.id)
            return hit != null
        }
        val lineHandle = hit is DrawingHit.Grab && hit.drawing.tool.supportsAngleLock && !hit.drawing.locked && !lockDrawings
        if (info.shift && !info.touch && !lineHandle) {
            select(null)
            shiftMeasure = true
            tool = DrawingTool.MEASURE
            startDraft(DrawingTool.MEASURE, anchorAt(point, ctx, info, indicatorValues), ctx)
            downAt = point
            return true
        }
        // A chart drag, order line, or drawing handle must still be able to use this same press.
        if (hit == null) {
            select(null)
            lastClickDrawing = null
            textTap = pendingTap(info, ctx, null)?.takeUnless { orderLineAt(point) }
            return false
        }
        if (hit is DrawingHit.Body && orderLineAt(point)) return false
        textTap = pendingTap(info, ctx, hit)
        if (info.touch && hit is DrawingHit.Body && hit.drawing.id != selectedId) { touchCandidate = hit.drawing.id; downAt = point; return false }
        val positionHandle = hit is DrawingHit.Grab && hit.drawing.tool.isPosition
        val doubleClick = !positionHandle && !(hit is DrawingHit.Grab && hit.drawing.tool.isTextBlock) && info.uptimeMs - lastClickMs < DOUBLE_CLICK_MS && lastClickDrawing == hit.drawing.id
        lastClickMs = info.uptimeMs
        lastClickDrawing = hit.drawing.id.takeUnless { positionHandle }
        val currentSelection = selection
        if (hit.drawing.id !in currentSelection) select(hit.drawing.id)
        else if (hit.drawing.id != selectedId) selectMany(setOf(hit.drawing.id) + currentSelection)
        if (doubleClick && textTap == null) {
            openSettings(hit.drawing.id)
            return true
        }
        if (hit.drawing.locked || lockDrawings) return false
        var source = hit.drawing
        dragSelection = setOf(source.id) + selection
        val together = dragSelection.size > 1
        dragSet = drawings.filter { it.id in dragSelection }
        if (dragSet.any { it.locked }) return false
        if (info.ctrl && !roomFor(dragSet.size)) return true
        dragBefore = drawings
        dragCloned = info.ctrl
        if (info.ctrl) {
            val index = dragSet.indexOfFirst { it.id == source.id }
            dragSet = copies(dragSet)
            source = dragSet[index]
            drawings = drawings + dragSet
            selectMany(setOf(source.id) + dragSet.map { it.id })
        }
        dragOriginal = source
        dragHandle = if (together) null else (hit as? DrawingHit.Grab)?.handle
        dragStart = point
        dragMoved = false
        return true
    }

    /** Pointer movement with the button down or, for placement previews, up. Returns whether the chart must ignore it. */
    internal fun pointerMove(info: PointerInfo, ctx: DrawingContext, indicatorValues: List<Double>): Boolean {
        val point = info.position
        if (pasting.isNotEmpty()) {
            pastePoint = point.takeIf { ctx.coords.plot.contains(it) }
            return true
        }
        tooltipAt?.let { tooltipAt = null }
        textTap?.let {
            if (distance(it.start, point) >= (if (info.touch) 10f else 3f) * ctx.density) cancelTextTap()
        }
        if (zoomBox != null) { zoomBox = absoluteRect(downAt, point); return true }
        demoPoints?.let { it += point; demoStrokes = demoStrokes.filter { s -> s.endedAtMs != null } + DemoStroke(it.toList(), null, 1f); return true }
        val armed = tool
        val current = draft
        if (armed != null && current != null) {
            textSeed?.let { seed ->
                if (info.pressed) draft = seed.dragTextBox(downAt, point, ctx)
                return info.pressed
            }
            if (freehand) {
                val anchor = ctx.coords.pointAt(point, snapToBar = false)
                val last = ctx.coords.offset(current.points.last())
                if (distance(last, point) >= 2f * ctx.density) draft = current.copy(points = current.points + anchor)
                return true
            }
            updateRubberBand(anchorAt(point, ctx, info, indicatorValues, drawing = current))
            return info.pressed
        }
        if (armed != null && current == null && !info.pressed && !armed.isTextBlock && armed.anchors != FREEHAND && ctx.coords.plot.contains(point)) {
            anchorAt(point, ctx, info, indicatorValues)
        }
        val original = dragOriginal ?: return false
        if (!dragMoved && distance(point, dragStart) < 3f * ctx.density) return true
        dragMoved = true
        cancelTextTap()
        val handle = dragHandle
        if (original.tool.isTextBlock && handle == TEXT_RESIZE) {
            val start = original.textBounds(ctx, original.captionFor(ctx)).box
            replace(original.withTextWidth(textResizeWidth(start, point.x - dragStart.x, ctx)))
        } else if (handle != null) {
            val target = if (original.tool.isPosition && original.points.size >= 4 && (handle in 0..1 || handle == POSITION_ENTRY_LINE)) {
                val x = if (handle in 0..1) ctx.coords.x(original.points[handle]) + point.x - dragStart.x else point.x
                Offset(x, ctx.coords.y(original.points[0].price) + point.y - dragStart.y)
            } else point
            replace(moveHandle(original, handle, anchorAt(target, ctx, info, indicatorValues, drawing = original, handle = handle), ctx))
        } else {
            val shifted = dragSet.associate { it.id to it.shiftTo(point, dragStart, ctx) }
            drawings = drawings.map { shifted[it.id] ?: it }
        }
        return true
    }

    /** A multi-touch chart gesture takes over; roll back any uncommitted drawing drag. */
    internal fun cancelPointerGesture() {
        dragBefore?.let { drawings = it; selectMany(dragSelection) }
        dragSet = emptyList(); lastClickDrawing = null
        dragOriginal = null; dragBefore = null; dragHandle = null; dragMoved = false; dragCloned = false
        touchCandidate = null
        cancelTextTap()
        cancelPlacement()
        zooming = false
        hideTooltip()
        closeMenu()
    }

    /** Button released. Returns whether this ended something the layer had taken. */
    internal fun pointerUp(info: PointerInfo, ctx: DrawingContext, indicatorValues: List<Double>, onZoom: (Double, Double) -> Unit): Boolean {
        val point = info.position
        val tap = textTap
        cancelTextTap()
        touchCandidate?.let { id -> touchCandidate = null; if (distance(point, downAt) < 12f * ctx.density && id !in selection) select(id) }
        zoomBox?.let { box ->
            zoomBox = null
            zooming = false
            if (box.width > 4f * ctx.density) onZoom(ctx.coords.indexAt(box.left), ctx.coords.indexAt(box.right))
            return true
        }
        demoPoints?.let { list ->
            demoPoints = null
            demoStrokes = demoStrokes.filter { it.endedAtMs != null } + DemoStroke(list.toList(), info.uptimeMs, 1f)
            return true
        }
        val armed = tool
        val current = draft
        if (armed != null && current != null) {
            textSeed?.let { seed ->
                draft = seed.dragTextBox(downAt, point, ctx)
                finishDraft(ctx, trimRubberBand = false)
                return true
            }
            if (freehand) { finishDraft(ctx, trimRubberBand = false); return true }
            // Press, drag, release draws the first two anchors in one motion.
            if (placed == 1 && armed.anchors == 2 && distance(point, downAt) > 6f * ctx.density) {
                updateRubberBand(anchorAt(point, ctx, info, indicatorValues, drawing = current))
                placed = 2
                finishDraft(ctx, trimRubberBand = true)
            }
            return true
        }
        if (dragOriginal == null) return finishTap(tap, info, ctx)
        if (dragMoved && (linePointer != null || dragOriginal?.tool?.isTextBlock == true)) pointerMove(info, ctx, indicatorValues)
        clearLineLock()
        val before = dragBefore
        val moved = dragMoved
        dragSet = emptyList()
        dragOriginal = null
        dragHandle = null
        dragBefore = null
        if (before != null) {
            if (moved) commit(drawings, before)
            // Ctrl + click without a drag leaves no copy behind.
            else if (dragCloned) { drawings = before; selectMany(dragSelection) }
        }
        if (moved) lastClickDrawing = null else finishTap(tap, info, ctx)
        return true
    }

    /** Mouse over the chart with no button down: hover highlight and placement preview. */
    internal fun pointerHover(info: PointerInfo, ctx: DrawingContext, indicatorValues: List<Double>) {
        pointerMove(info, ctx, indicatorValues)
        captionHint = null
        pointerShape = null
        if (tool != null || zooming || pasting.isNotEmpty()) { hoveredId = null; overCaption = false; return }
        val inside = ctx.coords.plot.contains(info.position)
        val hit = if (inside) hitAt(info.position, 6f * ctx.density, 9f * ctx.density) else null
        hoveredId = hit?.drawing?.id
        val target = if (inside && !multiMode && inlineText == null) pendingTap(info, ctx, hit) else null
        overCaption = target != null
        if (target != null && hit == null) captionHint = target.id
        if (!lockDrawings && hit != null && !hit.drawing.locked && !multiMode) {
            val ids = selection
            pointerShape = if (ids.size > 1 && hit.drawing.id in ids) PointerShape.MOVE else hit.pointerShape(ctx)
        }
    }

    internal fun pointerExit() {
        hoveredId = null; overCaption = false; captionHint = null; pointerShape = null
        pastePoint = null; snapHint = null; cancelTextTap()
    }

    /** Right click or long press on a drawing opens its menu. */
    internal fun openMenuAt(point: Offset, ctx: DrawingContext, orderLineAt: (Offset) -> Boolean): Boolean {
        cancelTextTap()
        if (pasting.isNotEmpty()) { cancelPlacement(); return true }
        if (draft != null) {
            // A path ends at the last confirmed vertex, never at the moving preview or menu click.
            if (tool != DrawingTool.PATH || !finishOpen(ctx)) cancelPlacement()
            return true
        }
        if (!ctx.coords.plot.contains(point)) return false
        val hit = hitAt(point, 8f * ctx.density, 12f * ctx.density) ?: return false
        if (orderLineAt(point)) return false
        overlapIds = scenes.asReversed().filter { it.hits(point, 8f * ctx.density) }.map { it.drawing.id }
        if (hit.drawing.id !in selection && selectedId.orEmpty() !in overlapIds) select(hit.drawing.id)
        menuAt = point
        return true
    }

    internal fun showTooltip(point: Offset) { if (valuesTooltip && tool == null && !zooming) tooltipAt = point }
    internal fun hideTooltip() { tooltipAt = null }

    /** One animation frame of the demonstration pen's fade. */
    internal fun tickDemo(nowMs: Long) {
        val strokes = demoStrokes
        if (strokes.isEmpty()) return
        demoStrokes = strokes.mapNotNull { stroke ->
            val ended = stroke.endedAtMs ?: return@mapNotNull stroke
            val left = 1f - (nowMs - ended).toFloat() / DEMO_FADE_MS
            if (left <= 0f) null else DemoStroke(stroke.points, ended, left)
        }
    }

    /** Enter finishes an open-ended tool. */
    internal fun finishOpen(ctx: DrawingContext): Boolean {
        val armed = tool ?: return false
        if (armed.anchors != OPEN_ANCHORS || draft == null || placed < 2) return false
        finishDraft(ctx, trimRubberBand = true)
        return true
    }

    internal val placementActive: Boolean get() = draft != null || pasting.isNotEmpty()
    internal fun chooseMeasure() { chooseTool(DrawingTool.MEASURE) }
    /** Esc: the current placement first, then the selection. */
    internal fun escape(): Boolean {
        if (dragOriginal != null || pasting.isNotEmpty()) { cancelPointerGesture(); return true }
        if (multiMode) { multiMode = false; return true }
        if (zooming || zoomBox != null) { zooming = false; zoomBox = null; return true }
        if (tool != null || draft != null) { cancelPlacement(); return true }
        if (measured != null) { measured = null; return true }
        if (selectedId != null) { select(null); return true }
        return false
    }

}

/** Where and how the pointer is, in one value. */
internal data class PointerInfo(val position: Offset, val ctrl: Boolean, val shift: Boolean, val touch: Boolean, val pressed: Boolean, val uptimeMs: Long)
