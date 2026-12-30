package com.unitrading.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.chart.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The title and quotes use the selected instrument. The readout and indicators always
 * use one index into this panel's tape, including when the cursor comes from another pane. */
@Composable
internal fun FlowPriceLegend(
    plugin: BrokerPlugin, selected: Instrument, spec: Instrument, data: FlowView, index: Int,
    menu: FlowIndicatorMenu?, configs: List<IndicatorConfig>, plotted: FlowIndicators?, titleWidth: Dp, table: Boolean,
) {
    val actions = LocalFlowChart.current
    val zone = LocalOrderFlowTimeZone.current.zoneId
    val instrument = if (selected.executionSymbol == spec.executionSymbol) selected else spec
    val matched = actions?.takeIf { it.symbol != null && it.symbol == spec.executionSymbol }
    val market by plugin.market.collectAsState()
    val status = market.quotes[instrument.priceSymbol]
    val quote = matched?.quote ?: status
    val connected = market.connected
    val environment = plugin.descriptor.environment
    val remote = environment != BrokerEnvironment.LOCAL_DEMO
    val clock = LocalChartSessionClock.current
    val since = remember(plugin, instrument.symbol, connected) { clock() }
    var now by remember(since) { mutableLongStateOf(since) }
    LaunchedEffect(connected, remote, clock) {
        while (connected && remote) { now = clock(); delay(1_000) }
    }
    val state = marketSessionState(instrument, status ?: quote, connected,
        if (remote) now else quote?.timeMs ?: 0L, since, market.sessionCalendar)
    val chrome = actions?.legend
    val period = data.query.period
    val sizing = if (table) Modifier.fillMaxWidth() else Modifier.widthIn(max = 568.dp)
    BoxWithConstraints(sizing.reportTicketBounds().testTag("flow-price-legend")) {
        val short = maxHeight < 146.dp || maxWidth < 220.dp
        var collapsed by remember(chrome?.legendCollapsed, short) { mutableStateOf(chrome?.legendCollapsed == true || short) }
        var folds by remember(chrome?.indicatorListCollapsed, short) {
            mutableStateOf(chrome?.indicatorListCollapsed == true || short)
        }
        val height = maxHeight
        val width = maxWidth
        @Composable fun prices() {
            ChartLegend(instrument, period, data.candles.getOrNull(index), data.candles.getOrNull(index - 1),
                quote, connected, collapsed, {
                    collapsed = !collapsed
                    chrome?.onLegendCollapsed?.invoke(collapsed)
                }, matched?.pickSide, compact = width < 235.dp || height < 124.dp,
                marketState = state, zoneId = zone, titleWidth = titleWidth,
                calendarContext = if (remote) CalendarContext(now, environment, market.sessionCalendar) else null)
        }
        @Composable fun studies() {
            if (menu != null && configs.isNotEmpty() && actions?.drawings?.hideIndicators != true) {
                val scope = rememberCoroutineScope()
                val controls = remember(menu, configs) { ChartChrome(
                    onIndicatorVisibility = { id ->
                        scope.launch { menu.controller.update { rows ->
                            rows.map { if (it.id == id) it.copy(visible = !it.visible) else it }
                        } }
                    },
                    onEditIndicator = { id, _ -> menu.editor = configs.firstOrNull { it.id == id } },
                    onDeleteIndicator = { id ->
                        scope.launch { menu.controller.update { rows -> rows.filterNot { it.id == id } } }
                    }
                ) }
                val pine = remember(configs) { configs.filter { it.kind == IndicatorKind.PINE } }
                var performance by remember(menu) { mutableStateOf(false) }
                if (performance && pine.isNotEmpty()) {
                    PinePerformanceDialog(pine, pine.filter { it.visible && it.visibility.includes(period, false) }
                        .mapTo(mutableSetOf()) { it.id }, plotted?.runs.orEmpty(), controls.onEditIndicator) { performance = false }
                }
                ChartIndicatorControls(configs, plotted?.items.orEmpty(), index, instrument, controls,
                    actions?.tablet == true, period, folds, (height * .36f).coerceIn(42.dp, 220.dp),
                    modifier = Modifier.testTag("flow-indicator-legend"),
                    onPinePerformance = if (pine.isEmpty()) null else ({ performance = true }),
                    onToggle = { folds = !folds; chrome?.onIndicatorListCollapsed?.invoke(folds) })
                if (!folds) plotted?.runs?.values?.firstNotNullOfOrNull { it.error ?: it.pending }?.let {
                    FlowText(it, Modifier.padding(start = 8.dp), TradingColors.Caution, 11)
                }
            }
        }
        val scroll = if (table) Modifier.verticalScroll(rememberScrollState()) else Modifier
        if (table && width >= 820.dp) {
            Row(scroll) {
                Box(Modifier.width(540.dp)) { prices() }
                Box(Modifier.weight(1f)) { studies() }
            }
        } else {
            Column(scroll, verticalArrangement = Arrangement.spacedBy(4.dp)) { prices(); studies() }
        }
    }
}
