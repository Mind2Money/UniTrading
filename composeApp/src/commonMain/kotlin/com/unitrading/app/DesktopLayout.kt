package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The panels the desktop workspace can fold away. */
enum class DesktopPanel { MARKET, ORDER, TERMINAL, FUNDS }

/** Every part of the desktop workspace; each can leave the main window for a window of its own. */
@Serializable
enum class WorkspacePanel(val title: String) {
    CHART("图表"), MARKET("行情"), ORDER("下单"), TERMINAL("交易"), ORDER_FLOW("订单流")
}

/** Where a window of the app sits on the desktop and how large it is, in dp. */
@Serializable
data class WindowBounds(val x: Float, val y: Float, val width: Float, val height: Float) {
    val valid: Boolean get() = listOf(x, y, width, height).all { it.isFinite() } && x in -20_000f..20_000f && y in -20_000f..20_000f &&
        width in 120f..10_000f && height in 120f..10_000f
}

/** Preferred panel dimensions in dp, and which panels are open. Window constraints affect display, never overwrite these preferences. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class DesktopLayoutPreferences(
    // Explicit values distinguish a new or reset workspace from a v1 save with omitted defaults.
    @EncodeDefault val sidebarWidth: Float = 284f,
    @EncodeDefault val orderWidth: Float = 336f,
    @EncodeDefault val terminalHeight: Float = 186f,
    val marketOpen: Boolean = true,
    val orderOpen: Boolean = true,
    val terminalOpen: Boolean = true,
    val orderFlowFraction: Float = .5f,
    /** Panels shown in a window of their own instead of in the main window. */
    val detached: Set<WorkspacePanel> = emptySet(),
    /** Last bounds of each window other than the main one, by its key: a panel's name, or a chart window's id. */
    val windows: Map<String, WindowBounds> = emptyMap(),
    val analyticsWidth: Float = 600f,
    /** Tablet widths are independent, so resizing one device does not change desktop defaults. */
    val tabletSidebarWidth: Float = 280f,
    val tabletOrderWidth: Float = 272f,
    val tabletAnalyticsWidth: Float = 460f,
    /** The bottom account strip is independent of the positions list. */
    val fundsOpen: Boolean = true,
    /** Null uses a height relative to the tablet's current viewport. */
    val tabletTerminalHeight: Float? = null,
    /** Desktop tools share a slot, not their preferred sizes. */
    val alertsWidth: Float = 380f,
    val copyWidth: Float = 408f,
) {
    fun validate() {
        require(listOf(sidebarWidth, orderWidth, terminalHeight, analyticsWidth, alertsWidth, copyWidth,
            tabletSidebarWidth, tabletOrderWidth, tabletAnalyticsWidth).all { it.isFinite() && it in 1f..4000f }) {
            "面板尺寸超出范围"
        }
        require(tabletTerminalHeight == null || tabletTerminalHeight.isFinite() && tabletTerminalHeight in 1f..4000f)
        require(orderFlowFraction.isFinite() && orderFlowFraction > 0f && orderFlowFraction < 1f) {
            "订单流面板比例超出范围"
        }
        require(windows.size <= MAX_WINDOWS && windows.all { (key, bounds) -> key.isNotBlank() && key.length <= 64 && bounds.valid }) { "窗口位置超出范围" }
    }
    fun withOpen(panel: DesktopPanel, open: Boolean) = when (panel) {
        DesktopPanel.MARKET -> copy(marketOpen = open)
        DesktopPanel.ORDER -> copy(orderOpen = open)
        DesktopPanel.TERMINAL -> copy(terminalOpen = open)
        DesktopPanel.FUNDS -> copy(fundsOpen = open)
    }

    companion object { const val MAX_WINDOWS = 64 }
}

/**
 * Reads a saved layout. Fields and panels the app no longer has are dropped rather than failing the whole layout:
 * layouts saved before 2026-11-11 hold the removed accounts panel's height and may list it among the detached panels.
 */
internal fun decodeDesktopLayout(text: String): DesktopLayoutPreferences {
    val json = Json { ignoreUnknownKeys = true }
    val saved = json.parseToJsonElement(text).jsonObject.toMutableMap()
    // Earlier builds did not encode dimensions at their defaults. Keep those workspaces intact.
    if ("sidebarWidth" !in saved) saved["sidebarWidth"] = JsonPrimitive(320f)
    if ("orderWidth" !in saved) saved["orderWidth"] = JsonPrimitive(296f)
    if ("terminalHeight" !in saved) saved["terminalHeight"] = JsonPrimitive(396f)
    saved["windows"]?.jsonObject?.let { saved["windows"] = JsonObject(it - "DOM") }
    val panels = WorkspacePanel.entries.map { it.name }.toSet()
    val detached = saved["detached"]?.jsonArray?.filter { it.jsonPrimitive.content in panels }
    return json.decodeFromJsonElement(DesktopLayoutPreferences.serializer(),
        if (detached == null) JsonObject(saved) else JsonObject(saved + ("detached" to JsonArray(detached))))
}

class DesktopLayoutController(private val store: SnapshotStore) {
    private val saveMutex = Mutex()
    val error = MutableStateFlow<String?>(null)
    private val state = MutableStateFlow(try {
        store.read("desktop-layout-v1")?.let { decodeDesktopLayout(it).also(DesktopLayoutPreferences::validate) }
            ?: DesktopLayoutPreferences()
    } catch (_: Exception) {
        error.value = "桌面布局无法读取，已使用默认尺寸。"
        DesktopLayoutPreferences()
    })
    val preferences = state.asStateFlow()

    fun update(value: DesktopLayoutPreferences) { value.validate(); state.value = value }
    fun reset() = update(DesktopLayoutPreferences())
    fun setOpen(panel: DesktopPanel, open: Boolean) = update(state.value.withOpen(panel, open))
    /** Moves [panel] into a window of its own, or back into the main window. */
    fun setDetached(panel: WorkspacePanel, detached: Boolean) =
        update(state.value.let { it.copy(detached = if (detached) it.detached + panel else it.detached - panel) })
    /** Remembers where the window [key] sits; null forgets it, as when a chart window is closed for good. */
    fun setWindowBounds(key: String, bounds: WindowBounds?) {
        val current = state.value
        if (bounds == null) { if (key in current.windows) update(current.copy(windows = current.windows - key)); return }
        if (!bounds.valid || current.windows[key] == bounds || key !in current.windows && current.windows.size >= DesktopLayoutPreferences.MAX_WINDOWS) return
        update(current.copy(windows = current.windows + (key to bounds)))
    }

    /** Called after dragging finishes. Serialize writes, read the latest state, and never roll back newer UI changes. */
    suspend fun save(): Boolean = saveMutex.withLock {
        val value = state.value
        try {
            withContext(Dispatchers.Default) { store.write("desktop-layout-v1", Json.encodeToString(value)) }
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "桌面布局保存失败，当前尺寸仍有效。"; false }
    }
}
