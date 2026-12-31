package com.unitrading.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.app.IndicatorController
import com.unitrading.broker.BrokerPlugin
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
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
    plugin: BrokerPlugin, subscriptions: FlowPineSubscriptions?,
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
        // Keep the independent tape worker. Only other symbols/sessions use shared chart subscriptions.
        val catalog by plugin.catalog.collectAsState()
        val cross = rememberFlowCrossFeeds(plugin, subscriptions, data)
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
            crossInstruments = catalog.instruments, crossFeeds = cross.bars,
            onCrossRequests = cross.onRequests, crossUnavailable = cross.errors,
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
    if (configs.isEmpty()) return
    val touch = LocalChartPlatform.current != ChartPlatform.DESKTOP
    val height = if (touch) 40.dp else 28.dp
    val c = TradingColors
    BoxWithConstraints(Modifier.widthIn(max = 368.dp).testTag("flow-indicator-legend")) {
        // A split chart can have less room than the action icons alone. Anchor a menu there.
        val compact = maxWidth < 88.dp + height * (if (configs.size > 1) 4 else 3)
        var collapsed by remember(menu, compact) { mutableStateOf(compact) }
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (configs.size > 1 || compact) {
                val label = LocalLanguage.current.render(if (collapsed) "展开指标列表" else "收起指标列表")
                val shape = RoundedCornerShape(6.dp)
                Row(Modifier.height(height).clip(shape).background(c.Chart.copy(alpha = .9f)).border(1.dp, c.Border, shape)
                    .testTag("flow-indicator-list-toggle").semantics { contentDescription = label }
                    .clickable { collapsed = !collapsed }.padding(horizontal = if (touch) 9.dp else 5.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    LocalizedIcon(if (collapsed) AppIcons.ExpandMore else AppIcons.ExpandLess, null, Modifier.size(18.dp), c.Muted)
                    if (collapsed || compact) {
                        val caption = remember(configs) {
                            configs.singleOrNull()?.let { if (it.kind == IndicatorKind.PINE) it.indicatorTitle() else it.label }
                        }
                        FlowText(caption ?: configs.size.toString(), Modifier.padding(start = 3.dp), c.Ink, strong = true)
                    }
                }
            }
            if (compact) {
                FlowDropdown(!collapsed && menu.editor == null, { collapsed = true }, Modifier.widthIn(max = 320.dp)) {
                    FlowIndicatorRows(menu, configs, computed, delta, true, height)
                }
            } else if (!collapsed || configs.size == 1) {
                // Keep the toggle outside the scrolling region.
                Column(Modifier.heightIn(max = height * (if (touch) 2 else 3))
                    .then(if (configs.size > 1) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
                    FlowIndicatorRows(menu, configs, computed, delta, touch, height)
                }
            }
        }
    }
}

@Composable
private fun FlowIndicatorRows(
    menu: FlowIndicatorMenu, configs: List<IndicatorConfig>, computed: FlowIndicators?, delta: Boolean,
    alwaysShowActions: Boolean, height: Dp,
) {
    val items = remember(computed) { computed?.items.orEmpty().groupBy { it.config.id } }
    val c = TradingColors
    for (config in configs) key(config.id) {
        val outputs = items[config.id].orEmpty()
        val run = computed?.runs?.get(config.id)
        val title = if (config.kind == IndicatorKind.PINE)
            outputs.firstOrNull()?.title ?: run?.title ?: remember(config) { config.indicatorTitle() }
        else config.label
        val priceOnly = delta && outputs.isNotEmpty() && outputs.all { it.overlay }
        val note = run?.error ?: run?.pending ?: if (priceOnly) "仅价格图" else null
        val color = if (!config.visible || priceOnly) c.Muted else outputs.firstNotNullOfOrNull {
            it.legendColor(computed?.candles?.lastIndex ?: -1)
        } ?: c.Accent
        FlowIndicatorRow(menu, config, title, note, run?.error != null, color, alwaysShowActions, height)
    }
}

private fun ComputedIndicator.legendColor(lastBar: Int): Color? {
    val panel = pine ?: return parseHexColor(series.firstOrNull { !it.line.histogram }?.color)
    val plot = panel.result.plots.firstOrNull { it.displayed } ?: return null
    return plot.colorAt(lastBar - panel.offset - plot.offset)?.takeIf { it ushr 24 != 0 }?.let { Color(it) }
}

@Composable
private fun FlowIndicatorRow(
    menu: FlowIndicatorMenu, config: IndicatorConfig, title: String, note: String?, error: Boolean,
    color: Color, alwaysShowActions: Boolean, height: Dp,
) {
    val controller = menu.controller
    val scope = rememberCoroutineScope()
    val c = TradingColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val showActions = alwaysShowActions || hovered || focused
    val shape = RoundedCornerShape(7.dp)
    val button = Modifier.size(height)
    val glyph = if (alwaysShowActions) 18.dp else 16.dp
    Row(Modifier.testTag("flow-indicator-${config.id}").height(height).clip(shape)
        .hoverable(interaction).onFocusChanged { focused = it.hasFocus }.focusGroup()
        .background(if (showActions) c.Surface else c.Chart.copy(alpha = .87f))
        .then(if (hovered || focused) Modifier.border(1.dp, c.Border, shape) else Modifier),
        verticalAlignment = Alignment.CenterVertically) {
        ActionIcon(if (config.visible) AppIcons.Visibility else AppIcons.VisibilityOff,
            if (config.visible) "隐藏 $title" else "显示 $title", "flow-visibility-${config.id}", button, iconSize = glyph) {
            scope.launch {
                controller.update { list -> list.map { if (it.id == config.id) it.copy(visible = !it.visible) else it } }
            }
        }
        // A long Pine diagnostic can scroll independently of the three fixed actions.
        val details = if (note == null) Modifier else Modifier.horizontalScroll(rememberScrollState())
        Row(Modifier.weight(1f, fill = false).fillMaxHeight().then(details).clickable { menu.editor = config }.padding(end = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Spacer(Modifier.size(18.dp, 2.dp).background(if (error) c.Caution else color, RoundedCornerShape(1.dp)))
            FlowText(title, Modifier.widthIn(max = if (note == null) 200.dp else 114.dp),
                if (config.visible) c.Ink else c.Muted, 13)
            if (note != null) FlowText(note, color = if (error) c.Caution else c.Muted, size = 11)
        }
        Row(Modifier.alpha(if (showActions) 1f else 0f)) {
            ActionIcon(AppIcons.Settings, "设置", "flow-edit-${config.id}", button, iconSize = glyph) {
                menu.editor = config
            }
            ActionIcon(AppIcons.Close, "移除", "flow-remove-${config.id}", button, iconSize = glyph) {
                scope.launch { controller.update { list -> list.filterNot { it.id == config.id } } }
            }
        }
    }
}
