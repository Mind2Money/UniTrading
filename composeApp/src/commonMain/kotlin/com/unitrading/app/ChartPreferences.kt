package com.unitrading.app

import com.unitrading.broker.Timeframe
import com.unitrading.chart.DEFAULT_INDICATOR_GUIDE_COLOR
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.IndicatorLineStyle
import com.unitrading.chart.PriceAxisSettings
import com.unitrading.chart.ChartMargins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.datetime.TimeZone
import kotlinx.datetime.offsetAt
import kotlin.time.Instant

/**
 * Chart state saved per device: starred intervals shown inline on the chart toolbar, user-added custom intervals, and
 * whether the legend (with its indicator list) is folded. [legendCollapsed] stays null until the user first folds or
 * unfolds it, so each layout keeps its own default until then. [lastSymbols] (per broker) and the last interval record
 * what the chart showed last, so the next start opens it again.
 *
 * Intervals are saved in seconds. The three `Minutes` fields are what a file written before second intervals existed
 * holds; they are read until the matching `Seconds` field is first written and are never written again.
 */
/** A chart in a window of its own, beside the main chart: the symbol it shows at each broker, and its interval. */
@Serializable
data class SavedChart(val id: String, val symbols: Map<String, String> = emptyMap(), val timeframeSeconds: Int)

@Serializable
enum class ChartSession(val label: String) { ELECTRONIC("电子交易时间"), REGULAR("常规交易时间") }

@Serializable
data class ChartSyncSettings(
    val symbol: Boolean = false,
    val interval: Boolean = false,
    val crosshair: Boolean = true,
    val time: Boolean = false,
    val dateRange: Boolean = false,
)

@Serializable
data class TradingDayDividerSettings(
    val visible: Boolean = false,
    val color: String = DEFAULT_INDICATOR_GUIDE_COLOR,
    val line: IndicatorLineStyle = IndicatorLineStyle(pattern = IndicatorLinePattern.DASHED),
) {
    fun validate() {
        require(color.matches(Regex("#[0-9A-Fa-f]{6}(?:[0-9a-fA-F]{2})?"))) { "交易日分割线颜色无效" }
        line.validate()
    }
}

@Serializable
enum class ChartStyle(val label: String) {
    CANDLES("K线图"), BARS("美国线"), HOLLOW("空心K线图"), VOLUME_CANDLES("成交量蜡烛"),
    LINE("线形图"), MARKED_LINE("带标记线"), STEP("阶梯线"), AREA("面积图"),
    HLC_AREA("HLC区域"), BASELINE("基准线"), COLUMNS("柱状图"), HIGH_LOW("高-低"), HEIKIN_ASHI("平均K线图")
}

@Serializable
enum class ChartTimeZone(val region: String, val zoneId: String, val fixedOffsetHours: Int? = null, val fallbackOffsetHours: Int? = fixedOffsetHours) {
    UTC_MINUS_12("国际日期变更线西", "-12:00", -12),
    UTC_MINUS_11("帕果帕果", "-11:00", -11), UTC_MINUS_10("檀香山", "-10:00", -10),
    UTC_MINUS_9("甘比尔群岛", "-09:00", -9), UTC_MINUS_8("亚当斯敦", "-08:00", -8),
    UTC_MINUS_7("菲尼克斯", "-07:00", -7), UTC_MINUS_6("危地马拉城", "-06:00", -6),
    UTC_MINUS_5("利马", "-05:00", -5), UTC_MINUS_4("加拉加斯", "-04:00", -4),
    UTC_MINUS_3("布宜诺斯艾利斯", "-03:00", -3), UTC_MINUS_2("南乔治亚岛", "-02:00", -2),
    UTC_MINUS_1("普拉亚", "-01:00", -1), UTC("UTC / 雷克雅未克", "UTC", 0),
    UTC_PLUS_1("拉各斯", "+01:00", 1), UTC_PLUS_2("约翰内斯堡", "+02:00", 2),
    UTC_PLUS_3("莫斯科", "+03:00", 3), UTC_PLUS_4("迪拜", "+04:00", 4),
    UTC_PLUS_5("卡拉奇", "+05:00", 5), UTC_PLUS_6("达卡", "+06:00", 6),
    UTC_PLUS_7("曼谷", "+07:00", 7), UTC_PLUS_8("上海", "+08:00", 8), UTC_PLUS_9("东京", "+09:00", 9),
    UTC_PLUS_10("布里斯班", "+10:00", 10), UTC_PLUS_11("努美阿", "+11:00", 11),
    UTC_PLUS_12("塔拉瓦", "+12:00", 12), UTC_PLUS_13("阿皮亚", "+13:00", 13),
    UTC_PLUS_14("基里蒂马蒂", "+14:00", 14),
    /** Regional choices retain local historical and daylight-saving rules and legacy saved preferences. */
    NEW_YORK("纽约", "America/New_York"), CHICAGO("芝加哥", "America/Chicago"), LONDON("伦敦", "Europe/London"),
    SHANGHAI("上海", "Asia/Shanghai", fallbackOffsetHours = 8), TOKYO("东京", "Asia/Tokyo", fallbackOffsetHours = 9);

    val label: String get() = labelAt(null)

    /** The offset is derived from the broker's quote timestamp; never infer it from the local clock. */
    internal fun offsetHoursAt(networkTimeMs: Long?): Int? =
        fixedOffsetHours ?: if (networkTimeMs != null && networkTimeMs > 0)
            TimeZone.of(zoneId).offsetAt(Instant.fromEpochMilliseconds(networkTimeMs)).totalSeconds / 3600 else fallbackOffsetHours

    fun labelAt(networkTimeMs: Long?): String {
        val offset = offsetHoursAt(networkTimeMs) ?: return "$region（等待行情时间）"
        return "(${utcOffsetLabel(offset)}) $region"
    }
}

internal fun utcOffsetLabel(hours: Int): String = "UTC${if (hours >= 0) "+" else ""}$hours"

internal val candleParts = listOf(ThemeColor.UP, ThemeColor.DOWN, ThemeColor.UP_BORDER,
    ThemeColor.DOWN_BORDER, ThemeColor.UP_WICK, ThemeColor.DOWN_WICK)
internal val candleKeys = candleParts.map { it.name }.toSet()

internal fun chartWorkspaceId(id: String) = if (id == "main" || id.startsWith("split")) "main" else id.substringBefore("s")

@Serializable
data class LayoutDisplay(
    val showChartWatermark: Boolean = true,
    val chartTimeZone: ChartTimeZone = ChartTimeZone.SHANGHAI,
    val tradingDayDivider: TradingDayDividerSettings = TradingDayDividerSettings(),
    val axisColors: AxisColors = AxisColors(),
    val candleColors: Map<String, String> = emptyMap(),
) {
    fun validate() {
        tradingDayDivider.validate()
        require(candleColors.keys.all { it in candleKeys })
        if (candleColors.isNotEmpty()) ThemeSettings(colors = candleColors).validate()
        with(axisColors) {
            listOfNotNull(label, countdown, priceLine, askLine, reference).forEach {
                require(it.matches(Regex("#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?")))
            }
        }
    }
}

// One chart cell, including a cell parked when switching to a smaller grid.
@Serializable
data class ChartStudyPanes(
    val fractions: Map<String, Float> = emptyMap(),
    val folded: Set<String> = emptySet(),
)

@Serializable
data class ChartFlowView(val product: String, val settings: JsonObject)

@Serializable
data class ChartPreferences(
    val favoriteMinutes: List<Int> = Timeframe.defaultFavorites.map { it.seconds / Timeframe.MINUTE },
    val customMinutes: List<Int> = emptyList(),
    val legendCollapsed: Boolean? = null,
    val chartLegendCollapsed: Map<String, Boolean> = emptyMap(),
    val chartIndicatorListCollapsed: Map<String, Boolean> = emptyMap(),
    // Legacy shared sizes remain the fallback for charts without saved measurements.
    val indicatorPaneFractions: Map<String, Float> = emptyMap(),
    val chartStudyPanes: Map<String, ChartStudyPanes> = emptyMap(),
    val chartOrderFlows: Map<String, ChartFlowView> = emptyMap(),
    val lastSymbols: Map<String, String> = emptyMap(),
    val lastTimeframeMinutes: Int? = null,
    val favoriteSeconds: List<Int>? = null,
    val customSeconds: List<Int>? = null,
    val lastTimeframeSeconds: Int? = null,
    /** The chart windows open beside the main chart, in the order they were opened. */
    val extraCharts: List<SavedChart> = emptyList(),
    /** Desktop workspace tabs and their individual split-chart state. */
    val workspaceLayouts: Map<String, String> = emptyMap(),
    val workspaceRatios: Map<String, Map<String, Float>> = emptyMap(),
    val workspaceCells: List<SavedChart> = emptyList(),
    val workspaceSelections: Map<String, String> = emptyMap(),
    val detachedWorkspaces: Set<String> = emptySet(),
    val selectedWorkspace: String = "main",
    /** Visual order of all workspaces, including the main and temporarily detached tabs. */
    val workspaceOrder: List<String> = emptyList(),
    // Desktop workspaces created with order flow in their first cell.
    val orderFlowWorkspaces: Set<String> = emptySet(),
    /** Drawing generations distinguish a new workspace from a closed workspace whose visible id was reused. */
    val drawingLayoutEpochs: Map<String, Long> = emptyMap(),
    /** The desktop chart is locked: the mouse wheel moves it through time instead of zooming. */
    val chartLocked: Boolean = false,
    /** Whether historical fills and trade markers are shown on charts. */
    val showHistory: Boolean = false,
    val priceAxis: PriceAxisSettings = PriceAxisSettings(),
    val showChartWatermark: Boolean = true,
    val chartTimeZone: ChartTimeZone = ChartTimeZone.SHANGHAI,
    val chartSession: ChartSession = ChartSession.ELECTRONIC,
    /** Each chart cell has an independent session; the legacy value is its initial default. */
    val chartSessions: Map<String, ChartSession> = emptyMap(),
    /** Display style belongs to a chart cell, so switching tabs keeps their individual choices. */
    val chartStyles: Map<String, ChartStyle> = emptyMap(),
    /** Price increment count for each chart currently displaying a Range series. */
    val chartRangeTicks: Map<String, Int> = emptyMap(),
    /** Explicitly added intervals are local to this device, independent of the active workspace. */
    val customRangeTicks: List<Int> = emptyList(),
    val tradingDayDivider: TradingDayDividerSettings = TradingDayDividerSettings(),
    val axisColors: AxisColors = AxisColors(),
    val workspaceSync: Map<String, ChartSyncSettings> = emptyMap(),
    val replayTimeZone: ChartTimeZone? = null,
    // JSON omits default values, so turning both options off must be distinguishable from a fresh chart.
    val priceAxisConfigured: Boolean = false,
    val workspaceAxes: Map<String, PriceAxisSettings> = emptyMap(),
    val candleColors: Map<String, String> = emptyMap(),
    val workspaceDisplays: Map<String, LayoutDisplay> = emptyMap(),
    val defaultMargins: ChartMargins? = null,
    val chartMargins: Map<String, ChartMargins?> = emptyMap(),
) {
    fun marginsFor(chartId: String): ChartMargins? = if (chartId in chartMargins) chartMargins[chartId] else defaultMargins

    // Root fields are the main layout and remain readable by earlier clients.
    fun displayFor(id: String): LayoutDisplay = workspaceDisplays[id]
        ?: LayoutDisplay(showChartWatermark, chartTimeZone, tradingDayDivider, axisColors, candleColors)

    internal fun withDisplay(id: String, next: LayoutDisplay): ChartPreferences {
        if (id != "main") return copy(workspaceDisplays = workspaceDisplays + (id to next))
        // Freeze old tabs that previously inherited one global appearance.
        val previous = displayFor("main")
        val others = extraCharts.associate { it.id to previous } + workspaceDisplays
        return copy(showChartWatermark = next.showChartWatermark, chartTimeZone = next.chartTimeZone,
            tradingDayDivider = next.tradingDayDivider, axisColors = next.axisColors,
            candleColors = next.candleColors, workspaceDisplays = others - "main")
    }

    internal fun axisForScreen(phone: Boolean, selected: PriceAxisSettings = priceAxis): PriceAxisSettings =
        if (phone && !priceAxisConfigured && selected == PriceAxisSettings())
            selected.copy(fitAllBars = true, chartOnly = true)
        else selected

    // Old workspaces without an axis record may inherit scale preferences, but never
    // inherit changes to the price source or extreme markers from the main tab.
    internal fun axisForLayout(id: String, fallback: PriceAxisSettings = priceAxis): PriceAxisSettings {
        workspaceAxes[id]?.let { return it }
        if (id == "main") return fallback
        // Legacy cells without stored settings default to Last. New cells save an explicit axis.
        val inherited = workspaceAxes[chartWorkspaceId(id)] ?: fallback
        return if (inherited.bidAskLines || inherited.showExtremes)
            inherited.copy(bidAskLines = false, showExtremes = false) else inherited
    }

    internal fun withLayoutAxis(id: String, axis: PriceAxisSettings): ChartPreferences =
        if (id == "main" && id !in workspaceAxes) copy(priceAxis = axis, priceAxisConfigured = true)
        else copy(workspaceAxes = workspaceAxes + (id to axis))

    fun studyPanesFor(id: String) = chartStudyPanes[id] ?: ChartStudyPanes(indicatorPaneFractions)
    fun sessionForChart(chartId: String): ChartSession = chartSessions[chartId] ?: chartSession
    fun styleForChart(chartId: String): ChartStyle = chartStyles[chartId] ?: ChartStyle.CANDLES
    private val favoriteLengths: List<Int> get() = favoriteSeconds ?: favoriteMinutes.map(::minutes)
    private val customLengths: List<Int> get() = customSeconds ?: customMinutes.map(::minutes)
    private val lastLength: Int? get() = lastTimeframeSeconds ?: lastTimeframeMinutes?.let(::minutes)
    /** Out-of-range minutes become an out-of-range length instead of overflowing into a valid one. */
    private fun minutes(value: Int): Int = if (value in 1..Timeframe.MAX_SECONDS / Timeframe.MINUTE) value * Timeframe.MINUTE else -1

    fun validate() {
        displayFor("main").validate()
        require(workspaceDisplays.size <= MAX_EXTRA_CHARTS && workspaceDisplays.keys.all {
            it != "main" && it.isNotBlank() && it.length <= 16
        })
        workspaceDisplays.values.forEach { it.validate() }
        require(workspaceAxes.size <= (MAX_EXTRA_CHARTS + 1) * (MAX_WORKSPACE_PANES + 1) &&
            workspaceAxes.keys.all { it.isNotBlank() && it.length <= 64 })
        require(drawingLayoutEpochs.size <= MAX_EXTRA_CHARTS && drawingLayoutEpochs.all { (id, value) ->
            id.isNotBlank() && id.length <= 16 && value in 0 until Long.MAX_VALUE
        }) { "绘图布局标识无效" }
        val maxWorkspaceCharts = (MAX_EXTRA_CHARTS + 1) * MAX_WORKSPACE_PANES
        require(chartStudyPanes.size <= maxWorkspaceCharts && chartStudyPanes.all { (key, panes) ->
            key.isNotBlank() && key.length <= 64 && panes.folded.none(String::isBlank) &&
                panes.fractions.all { (id, value) -> id.isNotBlank() && value.isFinite() && value > 0f && value <= .75f }
        }) { "副图设置无效" }
        require(chartOrderFlows.size <= maxWorkspaceCharts && chartOrderFlows.all { (key, value) ->
            key.isNotBlank() && key.length <= 64 && value.product.isNotBlank() && value.product.length <= 128
        }) { "订单流分屏设置无效" }
        require(chartMargins.size <= maxWorkspaceCharts && chartMargins.keys.all { it.isNotBlank() && it.length <= 64 })
        require(chartSessions.size <= maxWorkspaceCharts && chartSessions.keys.all { it.isNotBlank() && it.length <= 64 }) { "图表时段设置无效" }
        require(chartStyles.size <= maxWorkspaceCharts && chartStyles.keys.all { it.isNotBlank() && it.length <= 64 }) { "图表类型设置无效" }
        require(chartRangeTicks.size <= maxWorkspaceCharts && chartRangeTicks.all { (key, ticks) ->
            key.isNotBlank() && key.length <= 64 && ticks in 1..com.unitrading.broker.MAX_RANGE_TICKS
        }) { "Range 设置无效" }
        require(customRangeTicks.size <= com.unitrading.broker.MAX_RANGE_TICKS &&
            customRangeTicks.distinct().size == customRangeTicks.size &&
            customRangeTicks.all { it in 1..com.unitrading.broker.MAX_RANGE_TICKS }) { "Range 设置无效" }
        require((favoriteLengths + customLengths + listOfNotNull(lastLength)).all { it in 1..Timeframe.MAX_SECONDS }) { "周期超出范围" }
        require(favoriteLengths.distinct() == favoriteLengths && customLengths.distinct() == customLengths) { "周期重复" }
        require(favoriteLengths.size <= MAX_FAVORITES) { "收藏周期最多 $MAX_FAVORITES 个" }
        require(indicatorPaneFractions.all { (id, fraction) -> id.isNotBlank() && fraction.isFinite() && fraction > 0f && fraction <= .75f }) { "指标窗口比例超出范围" }
        require(lastSymbols.all { (broker, symbol) -> broker.isNotBlank() && symbol.isNotBlank() && symbol.length <= 64 }) { "上次图表品种无效" }
        require(workspaceOrder.size <= MAX_EXTRA_CHARTS + 1 && workspaceOrder.distinct().size == workspaceOrder.size &&
            workspaceOrder.all { it.isNotBlank() && it.length <= 16 }) { "图表窗口顺序无效" }
        require(orderFlowWorkspaces.size <= MAX_EXTRA_CHARTS + 1 && orderFlowWorkspaces.all { it.isNotBlank() && it.length <= 16 }) {
            "订单流窗口设置无效"
        }
        require(workspaceSync.size <= MAX_EXTRA_CHARTS + 1 && workspaceSync.keys.all { it.isNotBlank() && it.length <= 16 }) {
            "图表同步设置无效"
        }
        require(workspaceRatios.size <= MAX_EXTRA_CHARTS + 1 && workspaceRatios.all { (id, ratios) ->
            id.isNotBlank() && id.length <= 192 && ratios.all { (key, value) ->
                key.isNotBlank() && key.length <= 64 && value.isFinite() && value >= 0.2f && value <= 0.8f
            }
        }) { "图表布局比例无效" }
        require(workspaceSelections.size <= MAX_EXTRA_CHARTS + 1 && workspaceSelections.all { (workspace, chart) ->
            workspace.isNotBlank() && workspace.length <= 16 && chart.isNotBlank() && chart.length <= 16
        }) { "图表选择无效" }
        require(workspaceLayouts.size <= MAX_EXTRA_CHARTS + 1 && workspaceLayouts.all { (id, layout) ->
            id.isNotBlank() && id.length <= 16 && layout.length <= 32
        } && workspaceCells.size <= (MAX_EXTRA_CHARTS + 1) * (MAX_WORKSPACE_PANES - 1) && workspaceCells.map { it.id }.distinct().size == workspaceCells.size &&
            workspaceCells.all { it.id.isNotBlank() && it.id.length <= 16 && it.timeframeSeconds in 1..Timeframe.MAX_SECONDS &&
                it.symbols.all { (broker, symbol) -> broker.isNotBlank() && symbol.isNotBlank() && symbol.length <= 64 } } &&
            detachedWorkspaces.size <= MAX_EXTRA_CHARTS && detachedWorkspaces.all { it.isNotBlank() && it.length <= 16 } &&
            selectedWorkspace.isNotBlank() && selectedWorkspace.length <= 16) { "图表布局设置无效" }
        require(extraCharts.size <= MAX_EXTRA_CHARTS && extraCharts.map { it.id }.distinct().size == extraCharts.size && extraCharts.all { chart ->
            chart.id.isNotBlank() && chart.id.length <= 16 && chart.timeframeSeconds in 1..Timeframe.MAX_SECONDS &&
                chart.symbols.all { (broker, symbol) -> broker.isNotBlank() && symbol.isNotBlank() && symbol.length <= 64 }
        }) { "图表窗口设置无效" }
    }
    /** The starred intervals, shortest first. Nothing else orders them: the file keeps the order they were starred in. */
    val favorites: List<Timeframe> get() = favoriteLengths.sorted().map(Timeframe::ofSeconds)
    val custom: List<Timeframe> get() = customLengths.map(Timeframe::ofSeconds)
    val lastTimeframe: Timeframe? get() = lastLength?.let(Timeframe::ofSeconds)

    fun withFavorites(value: List<Timeframe>) = copy(favoriteSeconds = value.map { it.seconds })
    /** Stars [value], or takes its star away; the other starred intervals keep their saved order. */
    fun withFavoriteToggled(value: Timeframe) = favoriteLengths.let { saved ->
        copy(favoriteSeconds = if (value.seconds in saved) saved - value.seconds else saved + value.seconds)
    }
    fun withCustom(value: List<Timeframe>) = copy(customSeconds = value.map { it.seconds })
    fun withLastTimeframe(value: Timeframe) = copy(lastTimeframeSeconds = value.seconds)

    companion object {
        const val MAX_FAVORITES = 12
        val RANGE_PRESETS = listOf(10, 50, 100, 200, 1000)
        /** Each chart holds a live subscription at the broker, and brokers cap those. */
        const val MAX_EXTRA_CHARTS = 8
        const val MAX_WORKSPACE_PANES = 8
    }
}

class ChartPreferencesController(private val store: SnapshotStore) {
    private val saveMutex = Mutex()
    val error = MutableStateFlow<String?>(null)
    val preferences = MutableStateFlow(try {
        store.read("chart-v1")?.let { Json { ignoreUnknownKeys = true }.decodeFromString<ChartPreferences>(it).also(ChartPreferences::validate) }
            ?: ChartPreferences()
    } catch (_: Exception) {
        error.value = "图表设置无法读取，已使用默认周期和图例。"
        ChartPreferences()
    })

    suspend fun apply(value: ChartPreferences): Boolean = saveMutex.withLock { persist(value) }
    internal suspend fun applyTemplate(file: ChartTemplateFile, chart: String): Boolean = saveMutex.withLock {
        persist(file.merge(preferences.value, chart))
    }

    /** Reserve a new drawing generation before reusing a closed workspace id. */
    suspend fun advanceDrawingLayoutEpoch(workspace: String): Boolean = saveMutex.withLock {
        val current = preferences.value
        val previous = current.drawingLayoutEpochs[workspace] ?: 0L
        if (previous >= Long.MAX_VALUE - 1) { error.value = "绘图布局标识已用尽"; return@withLock false }
        persist(current.copy(drawingLayoutEpochs = current.drawingLayoutEpochs + (workspace to previous + 1)))
    }

    private suspend fun persist(value: ChartPreferences): Boolean {
        value.validate()
        return withContext(NonCancellable) {
            try {
                withContext(Dispatchers.Default) { store.write("chart-v1", Json.encodeToString(value)) }
                preferences.value = value
                error.value = null
                true
            } catch (_: Exception) {
                error.value = "图表设置保存失败，请检查存储后重试。"
                false
            }
        }
    }

    /** Updated immediately, so a quick page switch cannot restore an older saved value. */
    val historyVisible = MutableStateFlow(preferences.value.showHistory)

    fun selectHistoryVisible(visible: Boolean) { historyVisible.value = visible }

    val priceAxis = MutableStateFlow(preferences.value.priceAxis)
    /** Commit the appearance form in one write. Other cells keep their own scale, order
     * overlays, sessions and studies. A null original means an explicit "apply to all". */
    internal suspend fun saveAppearance(
        layouts: Set<String>, charts: Set<String>, priceCharts: Set<String>,
        form: ChartAppearance, original: ChartAppearance?, history: Boolean?,
    ): Boolean = saveMutex.withLock {
        val current = preferences.value
        var next = current
        val before = original?.display
        val edited = form.display
        for (id in layouts) {
            val old = current.displayFor(id)
            val display = if (before == null) edited else old.copy(
                candleColors = if (edited.candleColors != before.candleColors) edited.candleColors else old.candleColors,
                showChartWatermark = if (edited.showChartWatermark != before.showChartWatermark) edited.showChartWatermark else old.showChartWatermark,
                chartTimeZone = if (edited.chartTimeZone != before.chartTimeZone) edited.chartTimeZone else old.chartTimeZone,
                tradingDayDivider = if (edited.tradingDayDivider != before.tradingDayDivider) edited.tradingDayDivider else old.tradingDayDivider,
                axisColors = if (edited.axisColors != before.axisColors) edited.axisColors else old.axisColors,
            )
            if (old != display) next = next.withDisplay(id, display)
        }
        for (id in priceCharts) {
            val axis = current.axisForLayout(id)
            val changed = axis.copy(
                bidAskLines = if (original?.bidAsk != form.bidAsk) form.bidAsk else axis.bidAskLines,
                showExtremes = if (original?.extremes != form.extremes) form.extremes else axis.showExtremes,
            )
            if (changed != axis) next = next.withLayoutAxis(id, changed)
        }
        if (original == null || original.margins != form.margins) {
            val margins = if (form.margins == current.defaultMargins) current.chartMargins - charts
                else current.chartMargins + charts.associateWith { form.margins }
            next = next.copy(chartMargins = margins)
        }
        if (history != null) next = next.copy(showHistory = history)
        if (next != current && !persist(next)) return@withLock false
        if (next.priceAxis != current.priceAxis) priceAxis.compareAndSet(current.priceAxis, next.priceAxis)
        if (history != null) historyVisible.value = history
        true
    }

    /** Only update the cells in the current split layouts. Preserve parked cells and legacy defaults. */
    internal suspend fun setChartMargins(chartIds: Set<String>, value: ChartMargins): Boolean = saveMutex.withLock {
        val current = preferences.value
        val next = if (value == current.defaultMargins) current.chartMargins - chartIds
            else current.chartMargins + chartIds.associateWith { value }
        next == current.chartMargins || persist(current.copy(chartMargins = next))
    }

    fun selectPriceAxis(value: PriceAxisSettings) { priceAxis.value = value }

    internal suspend fun setLayoutAxis(id: String, value: PriceAxisSettings): Boolean {
        if (id != "main" || id in preferences.value.workspaceAxes) return setWorkspaceAxis(id, value)
        selectPriceAxis(value)
        return savePriceAxis().also { saved ->
            if (!saved) priceAxis.compareAndSet(value, preferences.value.priceAxis)
        }
    }

    internal suspend fun applyPriceSourceToAll(source: String, open: Set<String>): Boolean =
        updateAxes(open) { saved, axis -> axis.copy(bidAskLines = saved.axisForLayout(source).bidAskLines) }

    internal suspend fun setVisibleExtremes(charts: Set<String>, enabled: Boolean, phone: Boolean = false): Boolean =
        updateAxes(charts, phone) { _, axis -> axis.copy(showExtremes = enabled) }

    /** Apply just the chosen field. Read all axes from the same snapshot, even if main is updated first. */
    private suspend fun updateAxes(charts: Set<String>, phone: Boolean = false,
        change: (ChartPreferences, PriceAxisSettings) -> PriceAxisSettings): Boolean = saveMutex.withLock {
        val current = preferences.value
        var next = current
        for (id in charts) {
            val axis = current.axisForLayout(id, current.axisForScreen(phone))
            val changed = change(current, axis)
            if (changed != axis) next = next.withLayoutAxis(id, changed)
        }
        if (next == current) return@withLock true
        if (!persist(next)) return@withLock false
        if (next.priceAxis != current.priceAxis) priceAxis.compareAndSet(current.priceAxis, next.priceAxis)
        true
    }

    suspend fun setWorkspaceAxis(id: String, value: PriceAxisSettings?): Boolean = saveMutex.withLock {
        val current = preferences.value
        val axes = if (value == null) current.workspaceAxes.filterKeys { it != id && chartWorkspaceId(it) != id }
            else current.workspaceAxes + (id to value)
        axes == current.workspaceAxes || persist(current.copy(workspaceAxes = axes))
    }
    suspend fun savePriceAxis(): Boolean = saveMutex.withLock {
        val value = priceAxis.value
        val current = preferences.value
        (current.priceAxisConfigured && current.priceAxis == value) ||
            persist(current.copy(priceAxis = value, priceAxisConfigured = true))
    }

    suspend fun saveHistoryVisibility(): Boolean = saveMutex.withLock {
        val visible = historyVisible.value
        preferences.value.showHistory == visible || persist(preferences.value.copy(showHistory = visible))
    }

    suspend fun toggleFavorite(timeframe: Timeframe): Boolean = saveMutex.withLock {
        val next = preferences.value.withFavoriteToggled(timeframe)
        if (next.favorites.size > ChartPreferences.MAX_FAVORITES) { error.value = "收藏周期最多 ${ChartPreferences.MAX_FAVORITES} 个"; return@withLock false }
        persist(next)
    }

    suspend fun addCustom(timeframe: Timeframe): Boolean = saveMutex.withLock {
        val current = preferences.value
        if (timeframe in current.custom || timeframe in Timeframe.presets) return@withLock true
        persist(current.withCustom(current.custom + timeframe))
    }

    suspend fun setLegendCollapsed(collapsed: Boolean): Boolean = saveMutex.withLock {
        preferences.value.legendCollapsed == collapsed || persist(preferences.value.copy(legendCollapsed = collapsed))
    }

    suspend fun setChartSession(session: ChartSession): Boolean = saveMutex.withLock {
        preferences.value.chartSession == session || persist(preferences.value.copy(chartSession = session))
    }

    suspend fun setChartSessionFor(chartId: String, session: ChartSession, enforceRange: Boolean = true): Boolean = saveMutex.withLock {
        require(chartId.isNotBlank() && chartId.length <= 64)
        val current = preferences.value
        if (enforceRange && session == ChartSession.REGULAR && chartId in current.chartRangeTicks) {
            error.value = "Range K 暂不支持 RTH，请先切换时间周期。"
            return@withLock false
        }
        current.chartSessions[chartId] == session || persist(current.copy(chartSessions = current.chartSessions + (chartId to session)))
    }

    internal suspend fun copyChartSession(source: String, chartIds: Set<String>, enforceRange: Boolean): Boolean = saveMutex.withLock {
        val current = preferences.value
        val session = if (enforceRange && source in current.chartRangeTicks) ChartSession.ELECTRONIC else current.sessionForChart(source)
        val next = current.chartSessions + chartIds.associateWith { id ->
            if (enforceRange && id in current.chartRangeTicks) ChartSession.ELECTRONIC else session
        }
        current.chartSessions == next || persist(current.copy(chartSessions = next))
    }

    /** Correct saved Range charts when an older layout or a different broker left an RTH selection. */
    suspend fun enforceRangeSessions(): Boolean = saveMutex.withLock {
        val current = preferences.value
        val changed = current.chartRangeTicks.keys.filter { current.sessionForChart(it) != ChartSession.ELECTRONIC }
        if (changed.isEmpty()) return@withLock true
        persist(current.copy(chartSessions = current.chartSessions + changed.associateWith { ChartSession.ELECTRONIC }))
    }

    suspend fun clearChartSessions(chartIds: Set<String>): Boolean = saveMutex.withLock {
        val current = preferences.value
        val remaining = current.chartSessions - chartIds
        val remainingStyles = current.chartStyles - chartIds
        val remainingRanges = current.chartRangeTicks - chartIds
        val remainingMargins = current.chartMargins - chartIds
        (remaining == current.chartSessions && remainingStyles == current.chartStyles && remainingRanges == current.chartRangeTicks &&
            remainingMargins == current.chartMargins) || persist(current.copy(chartSessions = remaining, chartStyles = remainingStyles,
            chartRangeTicks = remainingRanges, chartMargins = remainingMargins))
    }

    suspend fun setChartStyleFor(chartId: String, style: ChartStyle): Boolean = saveMutex.withLock {
        require(chartId.isNotBlank() && chartId.length <= 64)
        val current = preferences.value
        current.styleForChart(chartId) == style || persist(current.copy(chartStyles = current.chartStyles + (chartId to style)))
    }

    suspend fun setRangeTicksFor(chartId: String, ticks: Int?): Boolean = setRangeTicksFor(setOf(chartId), ticks)

    suspend fun forgetCustomRange(ticks: Int): Boolean = saveMutex.withLock {
        val current = preferences.value
        ticks !in current.customRangeTicks || persist(current.copy(customRangeTicks = current.customRangeTicks - ticks))
    }

    suspend fun setRangeTicksFor(chartIds: Set<String>, ticks: Int?, rememberChoice: Boolean = false): Boolean = saveMutex.withLock {
        require(chartIds.all { it.isNotBlank() && it.length <= 64 })
        require(ticks == null || ticks in 1..com.unitrading.broker.MAX_RANGE_TICKS)
        val current = preferences.value
        val next = if (ticks == null) current.chartRangeTicks - chartIds else current.chartRangeTicks + chartIds.associateWith { ticks }
        // Setting or leaving Range must not bring back an RTH value inherited from an older layout.
        val useElectronic = if (ticks != null) chartIds else chartIds.intersect(current.chartRangeTicks.keys)
        val sessions = current.chartSessions + useElectronic.associateWith { ChartSession.ELECTRONIC }
        val saved = current.customRangeTicks
        val choices = if (rememberChoice && ticks != null && ticks !in ChartPreferences.RANGE_PRESETS && ticks !in saved)
            (saved + ticks).sorted() else saved
        (next == current.chartRangeTicks && sessions == current.chartSessions && choices == saved) ||
            persist(current.copy(chartRangeTicks = next, chartSessions = sessions, customRangeTicks = choices))
    }

    suspend fun updateDisplay(id: String, change: (LayoutDisplay) -> LayoutDisplay): Boolean = updateDisplays(setOf(id), change)

    /** Transform each layout's own display from the same snapshot and commit the batch in one write. */
    internal suspend fun updateDisplays(ids: Set<String>, change: (LayoutDisplay) -> LayoutDisplay): Boolean = saveMutex.withLock {
        val current = preferences.value
        val changed = ids.fold(current) { next, id -> next.withDisplay(id, change(current.displayFor(id))) }
        current == changed || persist(changed)
    }

    internal suspend fun removeDisplay(id: String) = saveMutex.withLock {
        val current = preferences.value
        id !in current.workspaceDisplays || persist(current.copy(workspaceDisplays = current.workspaceDisplays - id))
    }

    // Capture all six resolved colours even when the optional global theme is excluded.
    internal suspend fun saveDisplayDefaults(defaults: Map<String,String>): Boolean = saveMutex.withLock {
        val current = preferences.value
        val main = current.displayFor("main")
        val pinned = current.withDisplay("main", main.copy(candleColors = defaults + main.candleColors))
        val next = pinned.copy(workspaceDisplays = pinned.workspaceDisplays.mapValues { (_, d) ->
            if (d.candleColors.size == candleKeys.size) d else d.copy(candleColors = defaults + d.candleColors)
        })
        current == next || persist(next)
    }

    suspend fun setChartTimeZone(zone: ChartTimeZone) = updateDisplay("main") { it.copy(chartTimeZone = zone) }

    suspend fun setReplayTimeZone(zone: ChartTimeZone): Boolean = saveMutex.withLock {
        preferences.value.replayTimeZone == zone || persist(preferences.value.copy(replayTimeZone = zone))
    }

    suspend fun setChartWatermark(visible: Boolean) = updateDisplay("main") { it.copy(showChartWatermark = visible) }
    suspend fun setAxisColors(value: AxisColors) = updateDisplay("main") { it.copy(axisColors = value) }
    suspend fun setTradingDayDivider(value: TradingDayDividerSettings) = updateDisplay("main") { it.copy(tradingDayDivider = value) }

    suspend fun setChartLegendCollapsed(chartId: String, collapsed: Boolean): Boolean = saveMutex.withLock {
        require(chartId.isNotBlank() && chartId.length <= 64)
        val current = preferences.value
        current.chartLegendCollapsed[chartId] == collapsed ||
            persist(current.copy(chartLegendCollapsed = current.chartLegendCollapsed + (chartId to collapsed)))
    }

    suspend fun setChartIndicatorListCollapsed(chartId: String, collapsed: Boolean): Boolean = saveMutex.withLock {
        require(chartId.isNotBlank() && chartId.length <= 64)
        val current = preferences.value
        current.chartIndicatorListCollapsed[chartId] == collapsed ||
            persist(current.copy(chartIndicatorListCollapsed = current.chartIndicatorListCollapsed + (chartId to collapsed)))
    }

    suspend fun setChartLocked(locked: Boolean): Boolean = saveMutex.withLock {
        preferences.value.chartLocked == locked || persist(preferences.value.copy(chartLocked = locked))
    }

    suspend fun setIndicatorPaneFractions(fractions: Map<String, Float>): Boolean = saveMutex.withLock {
        preferences.value.indicatorPaneFractions == fractions || persist(preferences.value.copy(indicatorPaneFractions = fractions))
    }

    // Only initialize new cells. Clear stale values left by a previously closed chart id.
    internal suspend fun copyCellDisplay(from: String, targets: List<String>): Boolean = saveMutex.withLock {
        val p = preferences.value
        fun <T> Map<String, T>.inherit() = (this - targets) + targets.mapNotNull { id -> this[from]?.let { id to it } }
        val next = p.copy(
            chartLegendCollapsed = p.chartLegendCollapsed.inherit(),
            chartIndicatorListCollapsed = p.chartIndicatorListCollapsed.inherit(),
            chartSessions = p.chartSessions + targets.associateWith { p.sessionForChart(from) },
            chartStyles = p.chartStyles + targets.associateWith { p.styleForChart(from) },
            chartMargins = p.chartMargins + targets.associateWith { p.marginsFor(from) },
            workspaceAxes = p.workspaceAxes + targets.associateWith { p.axisForLayout(from) },
        )
        next == p || persist(next)
    }

    /** Persists each tab's layout and subcharts without replacing unrelated preferences. */
    suspend fun setWorkspaces(broker: String, layouts: Map<String, String>, ratios: Map<String, Map<String, Float>>,
        cells: List<Triple<String, String, Timeframe>>, selections: Map<String, String>, detached: Set<String>, selected: String,
        order: List<String>, synchronization: Map<String, ChartSyncSettings>? = null,
        orderFlow: Set<String>? = null, studies: Map<String, ChartStudyPanes>? = null,
        flows: Map<String, ChartFlowView>? = null): Boolean = saveMutex.withLock {
        val current = preferences.value
        val known = current.workspaceCells.associateBy { it.id }
        val nextCells = cells.map { (id, symbol, frame) -> SavedChart(id, known[id]?.symbols.orEmpty() + (broker to symbol), frame.seconds) }
        val allocated = order.toSet() + nextCells.map { it.id }
        val next = current.copy(workspaceLayouts = layouts, workspaceRatios = ratios, workspaceCells = nextCells, workspaceSelections = selections,
            detachedWorkspaces = detached, selectedWorkspace = selected, workspaceOrder = order,
            chartStudyPanes = (studies ?: current.chartStudyPanes).filterKeys { it in allocated },
            chartOrderFlows = (flows ?: current.chartOrderFlows).filterKeys { it in allocated },
            orderFlowWorkspaces = (orderFlow ?: current.orderFlowWorkspaces).intersect(order.toSet()),
            workspaceSync = synchronization ?: current.workspaceSync)
        next == current || persist(next)
    }

    /**
     * Saves the chart windows open beside the main chart: each one's id, the symbol it shows at [broker] and its interval.
     * The symbols a chart showed at other brokers are kept.
     */
    suspend fun setExtraCharts(broker: String, charts: List<Triple<String, String, Timeframe>>): Boolean = saveMutex.withLock {
        val current = preferences.value
        val known = current.extraCharts.associateBy { it.id }
        val next = charts.map { (id, symbol, timeframe) -> SavedChart(id, known[id]?.symbols.orEmpty() + (broker to symbol), timeframe.seconds) }
        next == current.extraCharts || persist(current.copy(extraCharts = next))
    }

    /** Saves the shown chart; a null [symbol] keeps the saved one, e.g. while it is still being restored. */
    suspend fun setLastChart(broker: String, symbol: String?, timeframe: Timeframe): Boolean = saveMutex.withLock {
        val current = preferences.value
        val symbols = symbol?.let { current.lastSymbols + (broker to it) } ?: current.lastSymbols
        if (symbols == current.lastSymbols && current.lastTimeframe == timeframe) return@withLock true
        persist(current.copy(lastSymbols = symbols).withLastTimeframe(timeframe))
    }
}

/** Transient editor state. The stored chart-v1 format stays unchanged. */
internal data class ChartAppearance(
    val display: LayoutDisplay = LayoutDisplay(),
    val bidAsk: Boolean = false,
    val extremes: Boolean = false,
    val margins: ChartMargins? = null,
)
