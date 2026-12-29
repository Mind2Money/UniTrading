package com.unitrading.app

import com.unitrading.broker.Timeframe
import com.unitrading.chart.IndicatorKind
import com.unitrading.chart.pine.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val TEMPLATE_FILE_LIMIT = 32 * 1024 * 1024
private const val FORMAT = "UniTrading.chart"
private const val VERSION = 1

/** An allowlist deliberately excludes connected accounts, orders, credentials and native window geometry. */
@Serializable
internal data class ChartTemplateFile(
    val format: String, val version: Int, val template: ChartTemplate, val theme: ThemeSettings,
    val style: ChartStyle, val zone: ChartTimeZone, val session: ChartSession, val seconds: Int,
    val favorites: List<Int>, val custom: List<Int>, val watermark: Boolean,
    val divider: TradingDayDividerSettings, val axisColors: AxisColors,
    val paneHeights: Map<String, Float> = emptyMap(), val legendCollapsed: Boolean? = null,
    val indicatorsCollapsed: Boolean? = null, val showHistory: Boolean = false,
    val rangeTicks: Int? = null, val libraries: Map<String, String> = emptyMap(),
) {
    fun validate() {
        require(format == FORMAT && version == VERSION) { "不支持此模板格式或版本" }
        template.validate()
        theme.validate()
        require(seconds in 1..Timeframe.MAX_SECONDS)
        require(rangeTicks == null || session == ChartSession.ELECTRONIC)
        require(custom.size <= 1024 && template.indicators.all { it.id.length <= 128 })
        require(paneHeights.keys.all { key -> template.indicators.any { it.id == key } })
        require(libraries.values.sumOf { it.length } <= MAX_LOCAL_LIBRARY_SOURCE)
        require(libraries.all { (key, source) -> pineLibraryPath(key) == key && key !in pineBundledLibraries &&
            source.isNotBlank() && source.length <= MAX_PINE_SOURCE_LENGTH })
        with(axisColors) {
            require(listOfNotNull(label, countdown, priceLine, askLine, reference).all {
                it.matches(Regex("#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?"))
            })
        }
        merge(ChartPreferences(), "main").validate()
    }

    fun merge(current: ChartPreferences, chart: String) = current.withLayoutAxis(chart, template.axis).copy(
        showHistory = showHistory, lastTimeframeSeconds = if (chart == "main") seconds else current.lastTimeframeSeconds,
        chartLegendCollapsed = legendCollapsed?.let { current.chartLegendCollapsed + (chart to it) } ?: current.chartLegendCollapsed,
        legendCollapsed = legendCollapsed ?: current.legendCollapsed,
        chartIndicatorListCollapsed = indicatorsCollapsed?.let { current.chartIndicatorListCollapsed + (chart to it) }
            ?: current.chartIndicatorListCollapsed - chart,
        indicatorPaneFractions = (current.indicatorPaneFractions - template.indicators.map { it.id }.toSet()) + paneHeights,
        customSeconds = custom, favoriteSeconds = favorites,
        chartStyles = current.chartStyles + (chart to style), chartSessions = current.chartSessions + (chart to session),
        chartRangeTicks = if (rangeTicks == null) current.chartRangeTicks - chart else current.chartRangeTicks + (chart to rangeTicks),
    ).withDisplay(chartWorkspaceId(chart), LayoutDisplay(watermark, zone, divider, axisColors,
        theme.withIndependentCandleParts().colors.filterKeys { it in candleKeys }))

    fun encode(): ByteArray {
        validate()
        return Json.encodeToString(this).encodeToByteArray().also { require(it.size <= TEMPLATE_FILE_LIMIT) }
    }

    companion object {
        fun decode(bytes: ByteArray): ChartTemplateFile {
            require(bytes.size in 1..TEMPLATE_FILE_LIMIT)
            val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            return Json.decodeFromString<ChartTemplateFile>(text).also { it.validate() }
        }
    }
}

// Resolve only the transitive imports referenced by these scripts. Never copy the user's entire library.
private suspend fun ChartTemplate.dependencies(available: Map<String, String>): Map<String, String> {
    val packed = PineLibraryPack()
    val used = mutableMapOf<String, String>()
    for (indicator in indicators) {
        if (indicator.kind != IndicatorKind.PINE) continue
        val source = indicator.pineSource ?: DEFAULT_PINE_SOURCE
        used += stagePineLibraries(source, used) { path -> available[path] ?: packed.source(path) }
    }
    return used
}

class ChartTransfer internal constructor(
    private val runtime: TradingRuntime, private val chart: String, private val timeframe: Timeframe,
    private val rangeAvailable: Boolean, private val activate: () -> Boolean,
    private val setPeriod: (Timeframe, Int?) -> Unit,
) {
    internal suspend fun export(template: ChartTemplate): ByteArray = withContext(Dispatchers.Default) {
        val p = runtime.chartPreferences.preferences.value
        val display = p.displayFor(chartWorkspaceId(chart))
        val ticks = p.chartRangeTicks[chart].takeIf { rangeAvailable }
        val theme = runtime.theme.settings.value
        ChartTemplateFile(FORMAT, VERSION, template, theme.copy(colors = theme.colors + display.candleColors), p.styleForChart(chart),
            display.chartTimeZone, if (ticks == null) p.sessionForChart(chart) else ChartSession.ELECTRONIC, timeframe.seconds,
            p.favorites.map { it.seconds }, p.custom.map { it.seconds }, display.showChartWatermark,
            display.tradingDayDivider, display.axisColors,
            paneHeights = p.indicatorPaneFractions.filterKeys { key -> template.indicators.any { it.id == key } },
            legendCollapsed = p.chartLegendCollapsed[chart] ?: p.legendCollapsed,
            indicatorsCollapsed = p.chartIndicatorListCollapsed[chart], showHistory = runtime.chartPreferences.historyVisible.value,
            rangeTicks = ticks, libraries = template.dependencies(runtime.indicatorLibrary.settings.value.pineLibraries)).encode()
    }

    internal suspend fun apply(file: ChartTemplateFile) {
        file.validate()
        require(file.rangeTicks == null || rangeAvailable) { "当前行情源不支持此模板的 Range 周期" }
        val installed = runtime.indicatorLibrary.settings.value.pineLibraries
        require(file.libraries.none { (path, source) -> installed[path]?.let { it != source } == true }) {
            "同版本 Pine 库内容冲突，未覆盖本机源码"
        }
        val configs = file.template.indicators
        withContext(Dispatchers.Default) {
            val used = file.template.dependencies(file.libraries)
            require(used.keys.containsAll(file.libraries.keys))
            for (config in configs.filter { it.kind == IndicatorKind.PINE }) {
                val script = pineCompileCache.compile(config.pineSource ?: DEFAULT_PINE_SOURCE, used)
                pineInputError(script, config.pineInputs)?.let { throw IllegalArgumentException(it) }
            }
        }
        check(activate()) { "请先完成当前交易操作" }
        val controller = runtime.indicatorsForChart(chart)
        val prefs = runtime.chartPreferences
        val previous = prefs.preferences.value
        val oldTheme = runtime.theme.settings.value
        val merged = file.merge(previous, chart)
        merged.validate()
        withContext(NonCancellable) {
            check(runtime.theme.apply(file.theme)) { "主题保存失败" }
            var savedChart = false
            try {
                check(prefs.applyTemplate(file, chart)) { "图表设置保存失败" }
                savedChart = true
                check(controller.update(installed = file.libraries) { configs }) { controller.error.value ?: "指标保存失败" }
            } catch (failure: Exception) {
                val restoredChart = !savedChart || prefs.apply(previous)
                val restoredTheme = runtime.theme.apply(oldTheme)
                check(restoredChart && restoredTheme) { "恢复原设置失败，请检查存储" }
                throw failure
            }
            if (chart == "main" && "main" !in previous.workspaceAxes) prefs.selectPriceAxis(file.template.axis)
            prefs.selectHistoryVisible(file.showHistory)
            setPeriod(Timeframe.ofSeconds(file.seconds), file.rangeTicks)
        }
    }
}
