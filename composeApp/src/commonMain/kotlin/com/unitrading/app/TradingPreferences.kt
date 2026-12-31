package com.unitrading.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The pair of keys that buys and sells at the market on the chart; [buy] and [sell] are how the interface writes them. */
@Serializable
enum class TradingKeys(val buy: String, val sell: String) { LETTERS("W", "S"), ARROWS("↑", "↓") }

@Serializable
enum class UiLanguage { CHINESE, ENGLISH }

/** Text only. Preserve the OS scale and keep controls and chart geometry in dp. */
enum class UiFontSize(val percent: Int) { SMALL(95), STANDARD(100), LARGE(105), EXTRA_LARGE(110) }

@Serializable
enum class SpreadDisplay { BOTH, TICKS, PRICE, OFF }

@Serializable
enum class FloatingUnit { MONEY, TICKS }

@Serializable
enum class InterfaceGuide { WORKSPACE, SETTINGS, REPLAY_SETUP, REPLAY_CONTROLS }

/** Remember intent separately from whether the selected P&L snapshot can be ranked right now. */
@Serializable
data class CommunityShareOptions(val public: Boolean = true, val rank: Boolean = true)

internal fun communityShareKey(owner: String): String? = owner.trim().lowercase().takeIf { it.isNotEmpty() }?.let {
    Sha256.digest("community-share-v1/$it".encodeToByteArray()).toHexString()
}

/**
 * The order page of phones and compact windows; [summary] is the line the settings show under [label]. [SHEET] slides
 * up over the chart, [DOCKED] takes its own space below the chart, or beside it in landscape, and [POPUP] is a dialog
 * over the chart.
 */
@Serializable
enum class OrderPanelLayout(val label: String, val summary: String) {
    SHEET("上滑面板", "从底部上滑，可拖动收起"),
    DOCKED("停靠下单栏", "停在图表下方或右侧，不遮挡 K 线"),
    POPUP("独立弹窗", "在对话框中下单");

    internal fun availableOn(phone: Boolean): Boolean = !phone || this != POPUP

    /** Saved popup preferences still work in desktop windows. Phones open the sheet in their place. */
    internal fun forScreen(phone: Boolean): OrderPanelLayout = if (availableOn(phone)) this else SHEET
}

/**
 * [keyboardTrading] enables shortcuts on a focused chart. Old profiles retain their [tradingKeys] pair. [tradeSounds] opts in to fill notifications.
 * [orderPanelLayout] starts as the sheet, the order page from before there was a choice.
 * [orderMoreSettings] is whether the docked order bar shows its "更多设置" part, kept from one order to the next.
 */
@Serializable
data class TradingPreferences(
    val skipConfirmation: Boolean = false,
    val keyboardTrading: Boolean = false,
    val tradingKeys: TradingKeys = TradingKeys.LETTERS,
    val tradeSounds: Boolean = false,
    val orderPanelLayout: OrderPanelLayout = OrderPanelLayout.SHEET,
    val orderMoreSettings: Boolean = false,
    val saveWorkspaceOnExit: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val language: UiLanguage = UiLanguage.CHINESE,
    val floatingUnit: FloatingUnit = FloatingUnit.MONEY,
    val viewedGuides: Set<InterfaceGuide> = emptySet(),
    val shortcuts: TradingShortcuts? = null,
    val fontPercent: Int = 100,
    val spreadDisplay: SpreadDisplay = SpreadDisplay.BOTH,
    val fillAudio: FillAudio = FillAudio(),
    val landscapeLeft: Boolean = false,
    val communityShares: Map<String, CommunityShareOptions> = emptyMap(),
) {
    init { require(shortcuts?.valid != false) }
    val fontSize get() = UiFontSize.entries.firstOrNull { it.percent == fontPercent } ?: UiFontSize.STANDARD
    val effectiveShortcuts get() = shortcuts ?: TradingShortcuts.from(tradingKeys)
}

enum class DesktopOrderMode { FLOATING, RIGHT }

/** Device-wide trading interaction preferences, independent of account snapshots. */
class TradingPreferencesController(private val store: SnapshotStore) {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    val error = MutableStateFlow<String?>(null)
    val saving = MutableStateFlow(false)
    private val current = MutableStateFlow(try {
        store.read(KEY)?.let { json.decodeFromString<TradingPreferences>(it) } ?: TradingPreferences()
    } catch (_: Exception) {
        error.value = "交易设置无法读取，已恢复交易确认、关闭键盘下单和成交音效。"
        TradingPreferences()
    })
    val preferences = current.asStateFlow()
    private val appearanceKey = "device-desktop-appearance-v1"
    private val appearance by lazy {
        MutableStateFlow(runCatching {
            store.read(appearanceKey)?.let { json.decodeFromString<DesktopAppearance>(it) }
        }.getOrNull() ?: DesktopAppearance())
    }
    internal val desktopAppearance by lazy { appearance.asStateFlow() }

    internal suspend fun changeAppearance(change: (DesktopAppearance) -> DesktopAppearance): Boolean = mutex.withLock {
        val next = change(appearance.value)
        if (next == appearance.value) return@withLock true
        saving.value = true
        try {
            withContext(Dispatchers.Default) { store.write(appearanceKey, json.encodeToString(DesktopAppearance.serializer(), next)) }
            appearance.value = next
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "界面设置保存失败，已保留原设置。"; false }
        finally { saving.value = false }
    }

    private val panelKey = "device-order-panel-v1"
    private val mode = MutableStateFlow(runCatching {
        DesktopOrderMode.valueOf(store.read(panelKey).orEmpty())
    }.getOrDefault(DesktopOrderMode.RIGHT))
    val desktopOrderMode = mode.asStateFlow()

    suspend fun setDesktopOrderMode(value: DesktopOrderMode): Boolean = mutex.withLock {
        saving.value = true
        try {
            withContext(Dispatchers.Default) { store.write(panelKey, value.name) }
            mode.value = value
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "交易设置保存失败，设置未变更。"; false }
        finally { saving.value = false }
    }

    suspend fun setFontSize(size: UiFontSize): Boolean = update { it.copy(fontPercent = size.percent) }
    suspend fun setLanguage(language: UiLanguage): Boolean = update { it.copy(language = language) }
    suspend fun setFloatingUnit(unit: FloatingUnit): Boolean = update { it.copy(floatingUnit = unit) }
    suspend fun toggleFloatingUnit(): Boolean = update {
        it.copy(floatingUnit = if (it.floatingUnit == FloatingUnit.MONEY) FloatingUnit.TICKS else FloatingUnit.MONEY)
    }
    suspend fun setSkipConfirmation(enabled: Boolean): Boolean = update { it.copy(skipConfirmation = enabled) }
    suspend fun setKeyboardTrading(enabled: Boolean): Boolean = update { it.copy(keyboardTrading = enabled) }
    suspend fun setOrderPanelLayout(layout: OrderPanelLayout): Boolean = update { it.copy(orderPanelLayout = layout) }
    suspend fun setLandscapeLeft(left: Boolean) = update { it.copy(landscapeLeft = left) }
    suspend fun setOrderMoreSettings(open: Boolean): Boolean = update { it.copy(orderMoreSettings = open) }
    suspend fun setTradingKeys(keys: TradingKeys): Boolean = update { it.copy(tradingKeys = keys, shortcuts = null) }
    suspend fun setShortcuts(value: TradingShortcuts): Boolean {
        val saved = value.copy(bindings = value.bindings.toMap(), quantities = value.quantities.toList())
        if (!saved.valid) return false
        return update { previous ->
            // Compare under the write lock. A stale editor must not restore a removed chord.
            if (saved.hasCombinationsMissingFrom(previous.effectiveShortcuts)) {
                error.value = SINGLE_KEY_REQUIRED
                return@update null
            }
            previous.copy(shortcuts = saved.takeUnless { it == TradingShortcuts.from(previous.tradingKeys) })
        }
    }
    internal val audioFiles = FillAudioFiles(store)
    suspend fun setSpreadDisplay(mode: SpreadDisplay) = update { it.copy(spreadDisplay = mode) }
    suspend fun setFillAudio(value: FillAudio, enabled: Boolean? = null) = update {
        it.copy(fillAudio = value, tradeSounds = enabled ?: it.tradeSounds)
    }
    suspend fun setTradeSounds(enabled: Boolean): Boolean = update { it.copy(tradeSounds = enabled) }
    suspend fun setSaveWorkspaceOnExit(enabled: Boolean): Boolean = update { it.copy(saveWorkspaceOnExit = enabled) }
    suspend fun setAutoCheckUpdates(enabled: Boolean): Boolean = update { it.copy(autoCheckUpdates = enabled) }
    internal suspend fun setCommunityShare(key: String, value: CommunityShareOptions): Boolean =
        update { it.copy(communityShares = it.communityShares + (key to value)) }
    suspend fun finishGuide(guide: InterfaceGuide): Boolean =
        guide in current.value.viewedGuides || update { it.copy(viewedGuides = it.viewedGuides + guide) }

    /** Saves the changed preferences first; a failed save leaves them as they were. */
    private suspend fun update(change: (TradingPreferences) -> TradingPreferences?): Boolean = mutex.withLock {
        saving.value = true
        try {
            val next = change(current.value) ?: return@withLock false
            withContext(Dispatchers.Default) { store.write(KEY, json.encodeToString(next)) }
            current.value = next
            error.value = null
            true
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error.value = "交易设置保存失败，设置未变更。"; false }
        finally { saving.value = false }
    }

    companion object { const val KEY = "trading-preferences-v1" }
}
