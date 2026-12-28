package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.unitrading.app.IndicatorController
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.broker.marketdata.TapeStatus
import com.unitrading.chart.*
import com.unitrading.chart.pine.PineInputAnchor
import com.unitrading.chart.pine.PineChartContext
import com.unitrading.chart.pine.PineChartType
import kotlinx.coroutines.launch

internal class FlowIndicators(
    val candles: List<Candle>, val items: List<ComputedIndicator>, val instrument: Instrument, val period: Long,
    val runs: Map<String, ChartPineRun>,
    private val viewport: MutableState<PineChartContext?>,
) {
    val overlays = items.filter { it.overlay }
    val panes = items.filterNot { it.overlay }

    @Composable
    fun visible(first: Long, last: Long) {
        SideEffect { viewport.value = PineChartContext(PineChartType.STANDARD, first, last) }
    }
}

/** The indicator library is shared. The saved stack, dialogs, worker and session are panel-local. */
internal class FlowIndicatorMenu(val controller: IndicatorController) {
    var picker by mutableStateOf(false)
    var editor by mutableStateOf<IndicatorConfig?>(null)
    var request by mutableStateOf(FlowPineRequest())
}

@Composable
internal fun FlowIndicatorDialogs(menu: FlowIndicatorMenu) {
    val controller = menu.controller
    var anchors by remember(controller) { mutableStateOf(emptyList<PineInputAnchor>()) }
    LaunchedEffect(controller) { controller.restorePine() }
    if (menu.picker) {
        IndicatorPickerDialog(controller, controller.pineLibrary, onConfirmPine = { config, initial ->
            anchors = initial
            menu.picker = false
            menu.editor = config
        }) { menu.picker = false }
    }
    menu.editor?.let { config ->
        val library by controller.pineLibrary.settings.collectAsState()
        IndicatorSettingsDialog(controller, config.id, config.indicatorTitle(), library.pineLibraries,
            initialAnchors = anchors) {
            menu.editor = null
            anchors = emptyList()
        }
    }
}

@Composable
internal fun rememberFlowIndicators(
    menu: FlowIndicatorMenu, configs: List<IndicatorConfig>, data: FlowView, spec: Instrument,
): FlowIndicators {
    val period = data.query.period
    val bars = data.candles
    val colors = TradingColors
    val active = remember(configs, period) { configs.filter { it.visible && it.visibility.includes(period, false) } }
    val builtin = remember(active, bars, period) { computeIndicators(active, bars, period) }
    val pine = remember(active) { active.filter { it.kind == IndicatorKind.PINE } }
    val viewport = remember { mutableStateOf<PineChartContext?>(null) }
    val runs = if (pine.isEmpty()) {
        SideEffect { menu.request = FlowPineRequest() }
        emptyMap()
    } else {
        val library by menu.controller.pineLibrary.settings.collectAsState()
        val live = data.frame.status == TapeStatus.LIVE
        var missing by remember(pine) { mutableStateOf(emptySet<Pair<String, Timeframe>>()) }
        // This panel must never join the main chart's worker, open a quote subscription or fetch prior days.
        rememberChartPine(
            marketDataSource = menu, instrument = spec, timeframe = period,
            settings = pine, activeIds = pine.mapTo(mutableSetOf()) { it.id }, candles = bars,
            chartForeground = colors.Ink.toArgb(), chartBackground = colors.Chart.toArgb(),
            lastBarConfirmed = pineLastBarConfirmed(bars.lastOrNull(), period, data.clock, live),
            realtime = live, sessionKey = null, asOf = data.clock?.let { if (it == Long.MAX_VALUE) it else it + 1 },
            securityFeeds = data.feeds, chartContext = viewport.value ?: PineChartContext.wholeFeed(bars),
            libraries = library.pineLibraries, footprintTape = data.pineTape,
            onRequests = { menu.request = menu.request.copy(frames = it) },
            onFootprintRequest = { menu.request = menu.request.copy(footprint = it) },
            onCrossRequests = { missing = it },
            crossUnavailable = missing.associateWith { "订单流仅提供当前合约的本交易日数据" },
        )
    }
    return remember(bars, active, builtin, runs, spec, period) {
        FlowIndicators(bars, mergeChartIndicators(active, builtin, runs, bars), spec, period.millis, runs, viewport)
    }
}

@Composable
internal fun FlowIndicatorStrip(
    menu: FlowIndicatorMenu, configs: List<IndicatorConfig>, computed: FlowIndicators?, delta: Boolean,
) {
    val controller = menu.controller
    val scope = rememberCoroutineScope()
    val c = TradingColors
    Row(Modifier.fillMaxWidth().height(34.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        configs.forEach { config ->
            val run = computed?.runs?.get(config.id)
            val item = computed?.items?.firstOrNull { it.config.id == config.id }
            val title = item?.title ?: run?.title ?: config.indicatorTitle()
            val priceOnly = delta && item?.overlay == true && computed.panes.none { it.config.id == config.id }
            val note = run?.error ?: run?.pending ?: if (priceOnly) "仅价格图" else null
            Row(Modifier.testTag("flow-indicator-${config.id}"), verticalAlignment = Alignment.CenterVertically) {
                ActionIcon(if (config.visible) AppIcons.Visibility else AppIcons.VisibilityOff, title,
                    "flow-visibility-${config.id}", Modifier.size(30.dp), iconSize = 16.dp) {
                    scope.launch {
                        controller.update { list -> list.map { if (it.id == config.id) it.copy(visible = !it.visible) else it } }
                    }
                }
                FlowText(title, Modifier.widthIn(max = 186.dp).clickable { menu.editor = config },
                    if (config.visible) c.Ink else c.Muted, strong = true)
                if (note != null) FlowText(note, Modifier.padding(start = 5.dp), if (run?.error != null) c.Caution else c.Muted, 11)
                ActionIcon(AppIcons.Settings, "设置", "flow-edit-${config.id}", Modifier.size(30.dp), iconSize = 16.dp) {
                    menu.editor = config
                }
                ActionIcon(AppIcons.Close, "移除", "flow-remove-${config.id}", Modifier.size(30.dp), iconSize = 16.dp) {
                    scope.launch { controller.update { list -> list.filterNot { it.id == config.id } } }
                }
            }
        }
    }
    DividerLine()
}
