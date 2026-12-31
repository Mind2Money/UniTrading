package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.ChartTimeZone
import com.unitrading.app.IndicatorController
import com.unitrading.app.utcOffsetLabel
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import kotlinx.coroutines.flow.onStart
import com.unitrading.broker.orderflow.*
import com.unitrading.chart.chartDateTime
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

/** Lives as long as the virtual tab, including when the main chart is in front. */
internal fun flowToolsId(chart: String, id: String) =
    if (id == FLOW_TAB) "orderflow-$chart" else "orderflow-$chart-$id"

internal class OrderFlowWorkspace(val chart: String, initial: Instrument, period: Timeframe, indicators: IndicatorController,
    style: MutableState<BubbleStyle> = mutableStateOf(BubbleStyle()),
    val id: String = FLOW_TAB,
    val preferences: FlowViewStore? = null,
) {
    val toolsId = flowToolsId(chart, id)
    private var selected by mutableStateOf(initial)
    var instrument: Instrument
        get() = selected
        set(value) {
            if (selected.symbol != value.symbol) controls.frozen = null
            preferences?.switch(controls, value.flowProduct())
            selected = value
        }
    var lineGesture: FlowLineGesture? = null
    var detached by mutableStateOf(false)
    var focused by mutableStateOf(false)
    var marketOpen by mutableStateOf(false)
    var orderOpen by mutableStateOf(false)
    var terminalOpen by mutableStateOf(false)
    val menu = FlowIndicatorMenu(indicators)
    val controls = FlowControls(style).apply {
        tab = FlowTool.BUBBLES
        this.period = period
        details = false
        preferences?.restore(this, initial.flowProduct())
    }
    fun toggleFocus() { focused = !focused }
}


// Display preference only. The tape, bar boundaries and selection keys stay in epoch milliseconds.
internal val LocalOrderFlowTimeZone = compositionLocalOf { ChartTimeZone.SHANGHAI }

internal fun ChartTimeZone.flowClock(ms: Long, seconds: Boolean = true) =
    chartDateTime(ms, seconds, zoneId).substringAfter(' ')

internal fun ChartTimeZone.printTime(ms: Long) =
    flowClock(ms) + "." + ms.mod(1000L).toString().padStart(3, '0')

internal fun ChartTimeZone.flowOffset(ms: Long) = offsetHoursAt(ms)?.let(::utcOffsetLabel) ?: region

internal enum class FlowTool(val title: String, val glyph: ImageVector) {
    FOOTPRINT("足迹", WorkspaceIcons.orderFlow),
    PROFILE("分布", outline("volumeProfile", "M4 3V21M5 5H13M5 9H19M5 13H16M5 17H10", 2f)),
    DELTA("Delta", outline("delta", "M3 4V21H21M6 15L11 9L14 12L21 4")),
    TAPE("逐笔", WorkspaceIcons.feed),
    BUBBLES("气泡", outline("bubbles", "M4 14a5 5 0 1 0 10 0a5 5 0 1 0 -10 0M13 6a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0 -7 0M17 17a2 2 0 1 0 4 0a2 2 0 1 0 -4 0")),
}

internal enum class FlowMetric(val label: String) { PAIR("Bid × Ask"), NET("Delta"), TOTAL("成交量") }

internal data class FootprintStyle(
    val candle: Boolean = true, val poc: Boolean = true, val profile: Boolean = true,
    val cvd: Boolean = true, val heat: Float = 1f,
    val comparison: ImbalanceSettings = ImbalanceSettings(), val showImbalance: Boolean = true,
    val volumeBars: Boolean = true, val deltaPercent: Boolean = true, val patterns: Boolean = true,
) {
    val imbalance: ImbalanceSettings? get() = comparison.takeIf { showImbalance }
}

internal data class BubbleStyle(
    val candle: Boolean = true, val labels: Boolean = true, val scale: Float = 1f,
    val profile: Boolean = true, val delta: Boolean = true,
    val profileWidth: Int = 15, val profileTransparency: Int = 83,
    val transparency: Int = 50, val hideOverlaps: Boolean = false,
    val deltaFraction: Float = .27f, val cvdCandles: Boolean = false,
) {
    val opacity: Float get() = (100 - transparency.coerceIn(0, 100)) / 100f
}

// The fitted preset uses the final print to classify the wick independently
// of the midpoint used to draw a cross-price sweep.
private fun fittedZones() = BubbleZones(
    upper = ZoneRule(BubbleShape.CIRCLE),
    lower = ZoneRule(BubbleShape.CIRCLE),
    body = ZoneRule(BubbleShape.UP),
)

internal class FlowControls(style: MutableState<BubbleStyle> = mutableStateOf(BubbleStyle())) {
    var tab by mutableStateOf(FlowTool.FOOTPRINT)
    private val studySets = FlowTool.entries.associateWith { FlowStudies() }
    fun studiesFor(tool: FlowTool) = studySets.getValue(tool)
    val studies get() = studiesFor(tab)
    private var series: String? = null
    private var view = FlowNavigation()
    fun navigation(key: String): FlowNavigation {
        if (key != series) { series = key; view = FlowNavigation() }
        return view
    }
    var period by mutableStateOf<Timeframe?>(null)
    var ticks by mutableLongStateOf(1L)
    var metric by mutableStateOf(FlowMetric.PAIR)
    var net by mutableStateOf(false)
    var threshold by mutableStateOf("1")
    var tapeSide by mutableStateOf(FlowSide.ALL)
    var frozen by mutableStateOf<List<TapePrint>?>(null)
    var grid by mutableStateOf(false)
    var merge by mutableStateOf(true)
    var sweep by mutableStateOf(true)
    var placement by mutableStateOf(SweepPrice.MID)
    var zones by mutableStateOf(fittedZones())
    var window by mutableStateOf(BubbleWindow.MS_5)
    var adjacentMs by mutableStateOf<Long?>(5L)
    var sliding by mutableStateOf(true)
    var minimum by mutableLongStateOf(30L)
    var bubbleSide by mutableStateOf(FlowSide.ALL)
    var details by mutableStateOf(true)
    var bySize by mutableStateOf(false)
    var footprint by mutableStateOf(FootprintStyle())
    var bubble by style

    fun query(frame: Timeframe) = FlowQuery(period ?: frame, ticks,
        if (tab == FlowTool.BUBBLES) BubbleSettings(minimum, if (merge) window else BubbleWindow.SINGLE, sliding = merge && sliding) else null,
        when (tab) {
            FlowTool.BUBBLES -> bubbleSide
            FlowTool.TAPE -> tapeSide
            else -> FlowSide.ALL
        }, threshold.toLongOrNull()?.coerceAtLeast(1L) ?: 1L, bySize,
        sweep = tab == FlowTool.BUBBLES && merge && sweep,
        placement = if (tab == FlowTool.BUBBLES && merge && sweep) placement else SweepPrice.LAST,
        zones = if (tab == FlowTool.BUBBLES) zones.filters() else BubbleZones(),
        adjacentMs = if (tab == FlowTool.BUBBLES && merge && sweep && window == BubbleWindow.MS_5) adjacentMs else 5L,
    )
}

internal fun signedFlow(value: Long) = if (value > 0) "+$value" else value.toString()
internal fun sideName(side: Side?) = when (side) { Side.BUY -> "主动买"; Side.SELL -> "主动卖"; null -> "未知" }
// Trade direction follows the market colours, independently of the account's profit and loss colours.
internal fun TradingPalette.sideColor(side: Side?) = when (side) { Side.BUY -> UpText; Side.SELL -> DownText; null -> Muted }
internal fun TradingPalette.flowColor(delta: Long) = when { delta > 0 -> UpText; delta < 0 -> DownText; else -> Ink }
internal fun shortVolume(volume: Long): String {
    val v = kotlin.math.abs(volume)
    val scale = when {
        v >= 1_000_000 -> 1_000_000
        v >= 10_000 -> 1_000
        else -> return volume.toString()
    }
    return (if (volume < 0) "−" else "") + (v / scale) + "." + (v % scale * 10 / scale) + if (scale == 1_000) "K" else "M"
}

@Composable
internal fun FlowText(
    value: String, modifier: Modifier = Modifier, color: Color = TradingColors.Ink,
    size: Int = 12, strong: Boolean = false, align: TextAlign = TextAlign.Center,
) {
    Text(value, modifier, color, fontSize = size.sp, lineHeight = (size + 4).sp,
        fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
        textAlign = align, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun FlowChip(label: String, active: Boolean, tag: String, onClick: () -> Unit) {
    val c = TradingColors
    Box(Modifier.height(32.dp).clip(MaterialTheme.shapes.small).background(if (active) c.Selection else c.Shell)
        .menuFeedback(enabled = !active).semantics { selected = active }.testTag(tag).clickable(onClick = onClick)
        .padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        FlowText(label, color = if (active) c.Accent else c.Muted, strong = active)
    }
}

@Composable
private fun <T> Pick(tag: String, value: T, items: List<T>, label: (T) -> String, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.flowField()
            .testTag(tag).clickable { open = true }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            FlowText(label(value), strong = true)
            Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), TradingColors.Muted)
        }
        FlowDropdown(open, { open = false }) {
            items.forEach { option ->
                FlowMenuOption("$tag-$option", label(option), value == option, {
                    open = false
                    select(option)
                })
            }
        }
    }
}

private fun FlowControls.panelQuery(frame: Timeframe, menu: FlowIndicatorMenu?, indicators: Boolean): FlowQuery {
    val timed = tab != FlowTool.PROFILE && tab != FlowTool.TAPE
    return query(frame).copy(period = frame, pine = if (timed && indicators && menu != null) menu.request else FlowPineRequest())
}

// Host subscriptions above chart cells so switching tabs or reparenting a chart
// never starts a second history request. Do not read the live frames in the parent.
@Composable
internal fun rememberWorkspaceTapes(
    plugin: BrokerPlugin, source: MarketDataSource,
    panes: Map<OrderFlowWorkspace, Pair<Instrument, Timeframe>>,
): Map<Pair<OrderFlowWorkspace, Instrument>, State<FlowView>> {
    val result = mutableMapOf<Pair<OrderFlowWorkspace, Instrument>, State<FlowView>>()
    for ((spec, group) in panes.keys.groupBy { panes.getValue(it).first }) {
        key(plugin, source, spec.symbol, spec.executionSymbol) {
            val requests = group.associateWith { tab ->
                key(tab) {
                    val settings by tab.menu.controller.settings.collectAsState()
                    tab.controls.panelQuery(panes.getValue(tab).second, tab.menu, settings.indicators.isNotEmpty())
                }
            }
            val latest by rememberUpdatedState(requests.values.toSet())
            val views = remember {
                source.splitFlowViews(spec.symbol, latest, snapshotFlow { latest }).onStart {
                    source.prepareChartTape(plugin)
                }
            }
            val frames = views.collectAsState(emptyMap())
            for ((tab, request) in requests) {
                result[tab to spec] = remember(request, frames) {
                    val empty = FlowView(request)
                    derivedStateOf { frames.value[request] ?: empty }
                }
            }
        }
    }
    return result
}

private fun MarketDataSource.prepareChartTape(plugin: BrokerPlugin) {
    if (this is SharedTradeFeed) {
        val broker = plugin.descriptor
        persistTape("${broker.id}|${broker.environment}|${broker.name}")
    }
}

@Composable
private fun rememberFlowView(
    plugin: BrokerPlugin, source: MarketDataSource, instrument: Instrument, query: FlowQuery,
): State<FlowView> {
    val current by rememberUpdatedState(query)
    return key(source, instrument.symbol, instrument.executionSymbol) {
        // Opt in only on opening a real order-flow view. Login, the ordinary chart
        // and headless quote subscriptions must never wait for a disk lookup.
        val views = remember {
            source.flowViews(instrument.symbol, query, snapshotFlow { current }).onStart {
                source.prepareChartTape(plugin)
            }
        }
        views.collectAsState(remember { FlowView(query) })
    }
}

@Composable
internal fun OrderFlowPanel(
    plugin: BrokerPlugin,
    instrument: Instrument,
    timeframe: Timeframe,
    modifier: Modifier = Modifier,
    indicators: IndicatorController? = null,
    workspace: OrderFlowWorkspace? = null,
    onNewTab: (() -> Unit)? = null,
    hostedView: State<FlowView>? = null,
    pineSubscriptions: FlowPineSubscriptions? = null,
    onClose: () -> Unit,
) {
    val source = plugin.marketData ?: return
    val controls = workspace?.controls ?: remember(source) { FlowControls() }
    val menu = workspace?.menu ?: remember(indicators) { indicators?.let(::FlowIndicatorMenu) }
    val timed = controls.tab != FlowTool.PROFILE && controls.tab != FlowTool.TAPE
    val configs = indicators?.settings?.collectAsState()?.value?.indicators.orEmpty()
    val period = if (workspace != null && !workspace.id.isFlowTab()) timeframe else controls.period ?: timeframe
    val query = controls.panelQuery(period, menu, configs.isNotEmpty())
    key(source, instrument.symbol, instrument.executionSymbol) {
        val data by (hostedView ?: rememberFlowView(plugin, source, instrument, query))
        // A paused display must not carry any rows across a reconnect, contract change or session boundary.
        val contract = data.frame.contract
        LaunchedEffect(contract) { controls.frozen = null }
        val replay = contract?.let { (source as? TapeReplaySource)?.replayFor(it) }
        val progress = if (replay != null) key(replay) { replay.replayStatus.collectAsState().value } else null
        val detail = replay?.replayProgress?.let { key(it) { it.collectAsState().value } }
        val c = TradingColors
        BoxWithConstraints(modifier.fillMaxSize().background(c.Surface).testTag("order-flow-panel")) {
            val focused = workspace?.focused == true
            val narrow = maxWidth < 650.dp
            val veryShort = maxHeight < 305.dp
            val tight = maxWidth < 670.dp
            val panelWidth = maxWidth
            val inlineSummary = maxWidth >= 960.dp
            val spec = contract?.instrument ?: instrument
            val sessionDay = contract?.tradingDay?.openMs
            val nav = if (contract == null) null else controls.navigation("${spec.executionSymbol}/${query.period}/${query.ticks}/$sessionDay")
            val studies = controls.studies
            LaunchedEffect(controls, configs) {
                val live = configs.filter { it.visible }.map { it.id }.toSet()
                for (tool in FlowTool.entries) with(controls.studiesFor(tool)) {
                    if (expanded !in live) expanded = null
                    collapsed.syncStudyVisibility(configs, setOf("CVD", "DELTA"))
                }
            }
            CompositionLocalProvider(LocalContentColor provides c.Ink,
                LocalFlowNavigation provides nav, LocalStudyLayout provides studies, LocalStudyMenu provides menu,
                LocalFlowTicker provides instrument.symbol,
                com.unitrading.chart.LocalChartPineState provides null) {
                if (menu != null) key(menu) { FlowIndicatorDialogs(menu) }
                val plotted = if (menu != null && timed && configs.isNotEmpty() && data.candles.isNotEmpty())
                    key(menu, contract, data.query.period) {
                        val chartSpec = instrument.takeIf { it.isContinuous && it.executionSymbol == spec.symbol &&
                            it.priceDecimals == spec.priceDecimals && it.tickSize == spec.tickSize } ?: spec
                        rememberFlowIndicators(menu, configs, data, chartSpec, plugin, pineSubscriptions)
                    } else null
                val legend: @Composable (Int, androidx.compose.ui.unit.Dp) -> Unit = { index, titleWidth ->
                    FlowPriceLegend(plugin, instrument, spec, data, index, menu, configs, plotted, titleWidth,
                        table = controls.tab == FlowTool.FOOTPRINT || controls.grid)
                }
                Column(Modifier.fillMaxSize()) {
                    if (!focused) {
                        FlowHeader(controls, data, spec, narrow, veryShort, inlineSummary, onClose, workspace,
                            menu.takeIf { timed && workspace == null }, progress, onNewTab,
                            (source as? SharedTradeFeed)?.let { feed -> { feed.diagnosticLog() } },
                            (replay as? TradeStream)?.let { stream -> { stream.reloadFromOpen() } }) { replay?.retryReplay() }
                        DividerLine()
                    }
                    if (controls.tab != FlowTool.BUBBLES) {
                        FlowTools(controls, query, data, tight, showPeriod = workspace == null)
                        DividerLine()
                    }
                    Row(Modifier.weight(1f).fillMaxWidth().background(c.Chart)) {
                        val actions = LocalFlowChart.current
                        if (actions != null && actions.tools && !focused &&
                            (controls.tab == FlowTool.BUBBLES || controls.tab == FlowTool.FOOTPRINT)) {
                            FlowDrawingTools(actions)
                            Box(Modifier.fillMaxHeight().width(1.dp).background(c.Border))
                        }
                        Box(Modifier.weight(1f).fillMaxHeight().background(c.Chart)) {
                            key(contract, query.period, query.ticks) {
                                val chart = if (controls.tab == FlowTool.BUBBLES)
                                    data.copy(query = data.query.copy(zones = controls.zones)) else data
                                when {
                                    data.analysis.bars.isEmpty() -> Waiting(data.frame.status, progress, detail)
                                    data.query.period != query.period || data.query.ticks != query.ticks ||
                                        (data.query.bubble == null) != (query.bubble == null) ->
                                        FlowText("正在更新…", Modifier.align(Alignment.Center), c.Muted)
                                    controls.tab == FlowTool.TAPE -> TapeTable(data, spec, controls.frozen)
                                    controls.tab == FlowTool.PROFILE -> VolumeProfile(data, spec, controls.net)
                                    controls.tab == FlowTool.DELTA -> DeltaChart(data, plotted, controls.bubble.cvdCandles)
                                    controls.tab == FlowTool.BUBBLES && !controls.grid ->
                                        BubbleChart(chart, spec, controls.bubble, controls.details, data.query.bySize,
                                            { controls.bySize = it }, { controls.details = false }, plotted, legend,
                                            setDeltaFraction = { controls.bubble = controls.bubble.copy(deltaFraction = it) })
                                    else -> Footprint(chart, spec, controls.metric, controls.footprint, controls.tab == FlowTool.BUBBLES, plotted, controls.bubble, legend)
                                }
                            }
                            if (controls.tab == FlowTool.DELTA && menu != null && configs.isNotEmpty() && !studies.isSolo(plotted) && studies.solo == null) {
                                Box(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 42.dp)
                                    .widthIn(max = panelWidth * .6f)) { FlowIndicatorStrip(menu, configs, plotted, true) }
                            }
                        }
                    }
                    val shared = LocalFlowFooter.current
                    val footer = FlowFooter(source.provider == MarketProvider.TRADOVATE, progress,
                        data.frame.gap || data.frame.truncated, data.candles.firstOrNull()?.timeMs,
                        contract?.tradingDay?.openMs, data.prints, LocalOrderFlowTimeZone.current)
                    if (shared != null) {
                        // Publish scalar values only, never retaining candles or the live tape.
                        SideEffect { shared.value = footer }
                    } else if (!veryShort && !focused) {
                        DividerLine()
                        FlowStatusBar(footer, Modifier.fillMaxWidth().height(26.dp), tight)
                    }
                }
            }
        }
    }
}

internal data class FlowFooter(
    val tdv: Boolean, val progress: TapeReplayStatus?, val incomplete: Boolean, val first: Long?,
    val opened: Long?, val prints: Int, val zone: ChartTimeZone,
)

internal val LocalFlowFooter = compositionLocalOf<MutableState<FlowFooter?>?> { null }

@Composable
internal fun FlowStatusBar(value: FlowFooter, modifier: Modifier, tight: Boolean) {
    val c = TradingColors
    val progress = value.progress
    val zone = value.zone
    Row(modifier.horizontalScroll(rememberScrollState()).testTag("flow-status-bar").padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowText(if (value.tdv) "TDV" else "Rithmic", color = c.Accent, size = 11, strong = true)
        if (progress?.canRetry == true) {
            FlowText(historyLabel(progress).orEmpty(), color = c.Caution, size = 11)
        }
        if (value.incomplete) {
            FlowText("数据不完整", color = c.Caution, size = 11)
        }
        if (progress == TapeReplayStatus.LOADING || progress == TapeReplayStatus.RETRYING) {
            FlowText("回补中 · 暂计", color = c.Accent, size = 11)
        }
        FlowText("${value.prints} 笔", color = c.Muted, size = 11)
        if (progress != null && value.first != null) {
            FlowText("首柱 " + zone.flowClock(value.first, seconds = false), color = c.Muted, size = 11)
        }
        value.opened?.let { open ->
            FlowText("交易日开盘 ${chartDateTime(open, zoneId = zone.zoneId)} ${zone.flowOffset(open)}",
                color = c.Muted, size = 11)
        }
        if (!tight) FlowText("数量为张 · 未知方向不计入 Delta", color = c.Muted, size = 11)
    }
}

private fun historyLabel(progress: TapeReplayStatus?) = when (progress) {
    TapeReplayStatus.LOADING -> "历史回补中"
    TapeReplayStatus.RETRYING -> "历史重试中"
    TapeReplayStatus.EMPTY -> "历史无返回"
    TapeReplayStatus.REJECTED -> "历史请求被拒"
    TapeReplayStatus.TIMEOUT -> "历史请求超时"
    TapeReplayStatus.INVALID -> "历史数据异常"
    TapeReplayStatus.FAILED -> "历史回补失败"
    else -> null
}

@Composable
private fun Waiting(status: TapeStatus, progress: TapeReplayStatus?, detail: TapeReplayProgress?) {
    val history = historyLabel(progress)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            FlowText(when {
                status == TapeStatus.CLOSED -> "当前休市，开盘后自动加载"
                status == TapeStatus.WAITING_FOR_CONTRACT -> "等待主力合约确认"
                status == TapeStatus.UNAVAILABLE -> "逐笔行情不可用，请检查行情权限"
                history != null -> history
                progress == TapeReplayStatus.FINISHED && detail != null && detail.trades > 0L -> "正在计算订单流…"
                else -> "等待实时逐笔成交"
            }, color = TradingColors.Muted, size = 13)
            if (detail != null && history != null) {
                Row(Modifier.padding(top = 8.dp).testTag("flow-history-progress"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FlowText("已回补至", color = TradingColors.Muted, size = 12)
                    val timeZone = LocalOrderFlowTimeZone.current
                    FlowText("${timeZone.flowClock(detail.fromMs, seconds = false)} ${timeZone.flowOffset(detail.fromMs)}",
                        color = TradingColors.Ink, size = 12)
                    FlowText("·  ${detail.trades} 笔", color = TradingColors.Accent, size = 12)
                }
            }
        }
    }
}

@Composable
private fun FlowHeader(
    s: FlowControls, data: FlowView, spec: Instrument, narrow: Boolean, short: Boolean, inlineSummary: Boolean,
    close: () -> Unit, workspace: OrderFlowWorkspace?, menu: FlowIndicatorMenu?,
    progress: TapeReplayStatus?, onNewTab: (() -> Unit)?, diagnostics: (() -> String)?,
    reload: (() -> Unit)?, retry: () -> Unit,
) {
    val c = TradingColors
    val recovering = progress?.canRetry == true && data.frame.status != TapeStatus.UNAVAILABLE
    val history = historyLabel(progress)
    val status = history ?: when (data.frame.status) {
        TapeStatus.LIVE -> if (data.frame.gap || data.frame.truncated) "数据不完整" else "实时"
        TapeStatus.WAITING_FOR_CONTRACT -> "待确认"
        TapeStatus.DISCONNECTED -> "连接中断"
        TapeStatus.CLOSED -> "休市"
        TapeStatus.SUBSCRIBING -> "加载中"
        TapeStatus.UNAVAILABLE -> "不可用"
    }
    @Composable fun statusLabel() {
        val tint = when {
            recovering -> c.Caution
            history != null -> c.Accent
            data.frame.gap || data.frame.truncated -> c.Caution
            data.frame.status == TapeStatus.LIVE -> c.Profit
            else -> c.Muted
        }
        Box(Modifier.size(6.dp).background(tint, RoundedCornerShape(50)))
        FlowText(status, Modifier.testTag("orderflow-status").padding(horizontal = 6.dp), tint, 11)
        if (recovering) FlowChip("重试历史", true, "flow-retry-history", retry)
    }
    val settings = s.tab == FlowTool.FOOTPRINT || s.tab == FlowTool.BUBBLES || s.tab == FlowTool.DELTA
    Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!narrow && !short && workspace == null) {
            Icon(WorkspaceIcons.orderFlow, null, Modifier.padding(start = 10.dp).size(19.dp), c.Accent)
            FlowText("订单流", Modifier.padding(start = 6.dp, end = 8.dp), size = 14, strong = true)
        }
        // The desktop/tablet host owns the sole indicator button, above this row.
        if (menu != null) ActionIcon(WorkspaceIcons.indicators, "指标", "flow-indicators", iconSize = 20.dp) {
            menu.picker = true
        }
        if (inlineSummary) {
            FlowTabs(s, Modifier.width(398.dp), true)
            Box(Modifier.weight(1f).padding(end = 8.dp)) { FlowSummary(data, spec) }
        } else FlowTabs(s, Modifier.weight(1f), !narrow)
        statusLabel()
        if (onNewTab != null) {
            val shape = RoundedCornerShape(6.dp)
            Row(Modifier.padding(horizontal = 4.dp).height(if (narrow) 36.dp else 30.dp)
                .clip(shape).background(c.Accent.copy(.08f))
                .testTag(NEW_FLOW_TAB).clickable(role = Role.Button, onClickLabel = "新建订单流", onClick = onNewTab)
                .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(WorkspaceIcons.orderFlow, null, Modifier.size(16.dp), c.Accent)
                FlowText(if (LocalLanguage.current == com.unitrading.app.UiLanguage.CHINESE) "新建订单流" else "New order flow",
                    color = c.Accent, size = 12, strong = true)
            }
        }
        val shelf = workspace?.preferences?.shelf
        if (settings || shelf != null || reload != null || diagnostics != null) Box {
            var show by remember(shelf, s.tab) { mutableStateOf(false) }
            var templates by remember(shelf) { mutableStateOf(false) }
            var quickReplace by remember(shelf) { mutableStateOf<FlowShelf?>(null) }
            if (templates && shelf != null) FlowTemplateDialog(shelf, s, quickReplace,
                onApplied = { workspace.preferences?.markApplied(shelf, it) }) {
                templates = false
                quickReplace = null
            }
            ActionIcon(AppIcons.Settings, "显示设置", "flow-settings", iconSize = 19.dp) { show = true }
            FlowDropdown(show, { show = false }, Modifier.width(if (s.tab == FlowTool.BUBBLES) 384.dp else 336.dp).testTag("flow-settings-menu")) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChartPanelIcon(s.tab.glyph)
                    FlowText(s.tab.title, Modifier.weight(1f), size = 14, strong = true, align = TextAlign.Start)
                    if (shelf != null) ReviewLabel(shelf.product.orEmpty())
                }
                if (shelf != null) {
                    // Read once for each opening. Keep this exact version for stale-write checks at confirmation.
                    val snapshot = remember(shelf, show) { runCatching { shelf.shelf() }.getOrNull() }
                    FlowTemplateSelector(snapshot, s, shelf) { target ->
                        quickReplace = target
                        show = false
                        templates = true
                    }
                }
                if (reload != null || diagnostics != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (reload != null) FlowSettingsTool(AppIcons.Sync, reviewText("从开盘重新回补", "Reload from open"),
                            "flow-reload-open", Modifier.weight(1f)) { show = false; s.frozen = null; reload() }
                        if (diagnostics != null) {
                            @Suppress("DEPRECATION")
                            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                            if (reload != null) VerticalDivider(Modifier.height(14.dp), color = c.Border)
                            FlowSettingsTool(WorkspaceIcons.copy, reviewText("复制诊断日志", "Copy diagnostics"),
                                "flow-copy-diagnostics", Modifier.weight(1f)) {
                                val report = "status=${data.frame.status} replay=$progress prints=${data.prints} gap=${data.frame.gap}\n" + diagnostics()
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(report))
                                show = false
                            }
                        }
                    }
                }
                if (shelf != null || reload != null || diagnostics != null) ChartToolDivider()
                if (s.tab == FlowTool.DELTA || !settings) {
                    Column(Modifier.padding(horizontal = 12.dp)) {
                        when (s.tab) {
                            FlowTool.DELTA -> {
                                StudyVisibility(s)
                                CvdMode(s)
                            }
                            FlowTool.PROFILE -> {
                                SegmentedChoice(listOf(false, true), s.net, { if (it) "净差分布" else "买卖分布" },
                                    { "flow-settings-profile-$it" }, { s.net = it }, Modifier.fillMaxWidth())
                                Spacer(Modifier.height(8.dp))
                                SegmentedChoice(listOf(1L, 2L, 4L, 8L), s.ticks, { "$it tick" },
                                    { "flow-settings-ticks-$it" }, { s.ticks = it }, Modifier.fillMaxWidth())
                            }
                            FlowTool.TAPE -> {
                                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FlowText("自定义过滤手数", Modifier.weight(1f), align = TextAlign.Start)
                                    FlowLotsPicker("flow-settings-tape-min", s.threshold.toLongOrNull()?.coerceAtLeast(1L) ?: 1L,
                                        listOf(1L, 5L, 10L, 20L, 50L), maximum = 999999L) {
                                        s.threshold = it.toString()
                                        s.frozen = null
                                    }
                                }
                                SegmentedChoice(FlowSide.entries, s.tapeSide, { it.label },
                                    { "flow-settings-tape-$it" }, { s.tapeSide = it; s.frozen = null }, Modifier.fillMaxWidth())
                            }
                            else -> Unit
                        }
                        TextButton({ show = false }, Modifier.align(Alignment.End).testTag("flow-settings-done")) { Text("完成") }
                    }
                } else FlowSettings(s, data.gapMs) { show = false }
            }
        }
        if (workspace == null) ActionIcon(AppIcons.Close, "关闭订单流", "close-order-flow", iconSize = 21.dp, onClick = close)
    }

}

@Composable
private fun FlowTabs(s: FlowControls, modifier: Modifier, icons: Boolean) {
    val c = TradingColors
    Row(modifier.horizontalScroll(rememberScrollState())) {
        FlowTool.entries.forEach { tool ->
            val active = s.tab == tool
            val color = if (active) c.Accent else c.Muted
            Box(Modifier.height(if (icons) 40.dp else 36.dp).testTag("flow-tab-$tool")
                .menuFeedback(enabled = !active).semantics { selected = active; role = Role.Tab }.clickable { s.tab = tool }, contentAlignment = Alignment.Center) {
                Row(Modifier.padding(horizontal = if (icons) 9.dp else 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (icons) Icon(tool.glyph, null, Modifier.padding(end = 5.dp).size(17.dp), color)
                    FlowText(tool.title, color = color, strong = active, size = 13)
                }
                if (active) Box(Modifier.align(Alignment.BottomCenter).size(36.dp, 2.dp).background(c.Brand))
            }
        }
    }
}

@Composable
private fun ComparisonPicker(s: FlowControls, tag: String) {
    val f = s.footprint
    Pick(tag, f.imbalance?.mode, listOf(ImbalanceMode.DIAGONAL, ImbalanceMode.HORIZONTAL, null), {
        when (it) {
            ImbalanceMode.DIAGONAL -> "对角失衡"
            ImbalanceMode.HORIZONTAL -> "同档失衡"
            null -> "Delta 热力"
        }
    }) { mode ->
        s.footprint = if (mode == null) f.copy(showImbalance = false)
            else f.copy(showImbalance = true, comparison = f.comparison.copy(mode = mode))
    }
}

@Composable
private fun BubbleFilters(s: FlowControls, gapMs: Long) {
    @Composable fun row(label: String, content: @Composable RowScope.() -> Unit) {
        Row(Modifier.fillMaxWidth().height(39.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            FlowText(label, Modifier.weight(1f), align = TextAlign.Start)
            content()
        }
    }
    row("图表模式") {
        SegmentedChoice(listOf(false, true), s.grid, { if (it) "足迹" else "主图" },
            { if (it) "flow-bubble-grid" else "flow-bubble-chart" }, { s.grid = it }, Modifier.width(140.dp), height = 32.dp)
    }
    if (s.grid) row("每档") {
        Pick("flow-ticks", s.ticks, listOf(1L, 2L, 4L, 8L), { "$it tick" }) { s.ticks = it }
    }
    row("成交方式") {
        SegmentedChoice(listOf(false, true), s.merge, { if (it) "聚合" else "单笔" },
            { if (it) "flow-merge" else "flow-single" }, { s.merge = it }, Modifier.width(140.dp), height = 32.dp)
    }
    if (s.merge) {
        row("聚合方式") {
            Pick("flow-sweep", s.sweep, listOf(true, false), { if (it) "跨价扫单" else "同价聚合" }) { s.sweep = it }
        }
        val adjacent = s.sweep && s.window == BubbleWindow.MS_5
        row("时间窗口") {
            Pick<Boolean?>("flow-alignment", s.sliding.takeUnless { adjacent },
                if (s.sweep) listOf(null, true, false) else listOf(true, false),
                { when (it) { null -> "相邻间隔"; true -> "滑动窗口"; false -> "固定窗口" } }) {
                if (it == null) s.window = BubbleWindow.MS_5
                else {
                    s.sliding = it
                    if (adjacent) s.window = BubbleWindow.MS_100
                }
            }
            if (adjacent) GapPicker(s, gapMs)
            else Pick("flow-window", s.window, BubbleWindow.entries.filter {
                it != BubbleWindow.SINGLE && (!s.sweep || it != BubbleWindow.MS_5)
            }.sortedBy { it.millis }, { if (it == BubbleWindow.SECOND) "1 秒" else "${it.millis} ms" }) {
                s.window = it
            }
        }
        if (s.sweep) row("标记价格") {
            Pick("flow-sweep-price", s.placement, SweepPrice.entries, { it.label() }) { s.placement = it }
        }
    }
    DividerLine()
    row("气泡门槛") {
        FlowLotsPicker("flow-bubble-min", s.minimum, listOf(1L, 5L, 6L, 10L, 20L, 30L, 40L, 50L, 60L, 80L, 100L)) {
            s.minimum = it
        }
    }
    row("成交方向") {
        SegmentedChoice(listOf(FlowSide.ALL, FlowSide.BUY, FlowSide.SELL), s.bubbleSide, { it.label },
            { "flow-bubble-$it" }, { s.bubbleSide = it }, Modifier.width(199.dp), height = 32.dp)
    }
    if (!s.grid) row("大单明细") {
        CompactSwitch(s.details, { s.details = it }, Modifier.testTag("flow-bubble-list"))
    }
    if (s.merge && s.sweep) Text(if (s.window == BubbleWindow.MS_5)
        "同向成交间隔小于所设毫秒数、单次最多顺向跨 8 跳时合并。点击毫秒数可自动估算或手动设置。"
        else "跨价扫单按时间、方向和相邻价位推断。位置按所选价格及该价最后成交的 K 线判断，收盘前可能变化。",
        color = TradingColors.Muted, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 4.dp))
}

@Composable
private fun FlowPercent(label: String, tag: String, value: Int, range: IntRange = 0..100, set: (Int) -> Unit) {
    val update: (Float) -> Unit = { set(it.roundToInt().coerceIn(range)) }
    val title = LocalLanguage.current.render(label)
    if (range == 0..100) PercentSlider(title, value.toFloat(), tag, update, compact = true)
    else FlowWidthSlider(title, value.toFloat(), range, tag, update)
}

@Composable
private fun StudyVisibility(s: FlowControls) {
    val layout = s.studies
    for (pane in listOf(FlowPane.CVD, FlowPane.DELTA)) {
        val cvd = pane == FlowPane.CVD
        val shown = if (cvd) layout.cvd else layout.delta
        Row(Modifier.fillMaxWidth().height(40.dp).testTag(if (cvd) "flow-cvd-visible" else "flow-delta-visible")
            .toggleable(shown, role = Role.Switch) { layout.visible(pane, it) },
            verticalAlignment = Alignment.CenterVertically) {
            FlowText(if (cvd) "CVD 副图" else "Delta 柱状图", Modifier.weight(1f), align = TextAlign.Start)
            CompactSwitch(shown, null, Modifier.width(48.dp))
        }
    }
}

@Composable
private fun CvdMode(s: FlowControls) {
    val candles = s.bubble.cvdCandles
    Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        FlowText("CVD 图形", Modifier.weight(1f), align = TextAlign.Start)
        SegmentedChoice(listOf(false, true), candles, { if (it) "K 线" else "折线" },
            { if (it) "flow-cvd-candles" else "flow-cvd-line" }, { s.bubble = s.bubble.copy(cvdCandles = it) }, Modifier.width(140.dp), height = 32.dp)
    }
}

@Composable
private fun FlowSettings(s: FlowControls, gapMs: Long, close: () -> Unit) {
    val bubbleTab = s.tab == FlowTool.BUBBLES
    var page by remember(s.tab) { mutableIntStateOf(if (bubbleTab) 0 else 3) }
    val bubble = page == 1
    val b = s.bubble
    val f = s.footprint
    @Composable fun field(label: String, picker: @Composable () -> Unit) {
        Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            FlowText(label, Modifier.weight(1f), align = TextAlign.Start)
            picker()
        }
    }
    @Composable fun option(name: String, active: Boolean, tag: String? = null, set: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().height(42.dp).then(if (tag == null) Modifier else Modifier.testTag(tag))
            .toggleable(active, role = Role.Switch, onValueChange = set), verticalAlignment = Alignment.CenterVertically) {
            FlowText(name, Modifier.weight(1f), align = TextAlign.Start)
            CompactSwitch(active, null, Modifier.width(48.dp))
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (bubbleTab) {
            val names = listOf("聚合筛选", "显示", "分区规则", "足迹")
            val ids = listOf("filters", "display", "zones", "footprint")
            SegmentedChoice(if (s.grid) listOf(0, 1, 2, 3) else listOf(0, 1, 2), page, { names[it] },
                { "flow-settings-${ids[it]}" }, { page = it }, Modifier.fillMaxWidth().padding(vertical = 4.dp), height = 34.dp)
        } else FlowText("足迹显示设置", Modifier.padding(vertical = 8.dp), size = 14, strong = true)
        DividerLine()
        if (page == 0) {
            BubbleFilters(s, gapMs)
        } else if (page == 2) {
            BubbleZoneOptions(s.zones, s.minimum) { s.zones = it }
        } else if (bubble) {
            FlowPercent("气泡透明度", "flow-bubble-transparency", b.transparency) { s.bubble = s.bubble.copy(transparency = it) }
            option("隐藏重叠气泡", b.hideOverlaps, "flow-hide-overlaps") { s.bubble = b.copy(hideOverlaps = it) }
            option("气泡数字总开关", b.labels) { s.bubble = b.copy(labels = it) }
            if (!s.grid) {
                option("显示 K 线", b.candle) { s.bubble = b.copy(candle = it) }
                DividerLine()
                option("左侧成交量分布", b.profile, "flow-show-profile") { s.bubble = b.copy(profile = it) }
                if (b.profile) {
                    FlowPercent("分布宽度", "flow-profile-width", b.profileWidth, 5..50) { s.bubble = s.bubble.copy(profileWidth = it) }
                    FlowPercent("分布透明度", "flow-profile-transparency", b.profileTransparency) { s.bubble = s.bubble.copy(profileTransparency = it) }
                }
                option("下方 Delta 副图", b.delta && s.studies.count > 0, "flow-show-delta") {
                    s.studies.restore()
                    s.bubble = b.copy(delta = it)
                }
                if (b.delta) StudyVisibility(s)
                if (b.delta && s.studies.cvd) CvdMode(s)
                if (b.delta) Text("拖动副图上边缘调整高度，双击恢复默认。", color = TradingColors.Muted, fontSize = 12.sp)
                DividerLine()
            }
        } else {
            field("价档着色") { ComparisonPicker(s, "flow-settings-comparison") }
            f.imbalance?.let { rule ->
                fun change(next: ImbalanceSettings) { s.footprint = f.copy(comparison = next) }
                field("失衡比例") {
                    Pick("flow-ratio", rule.ratioPercent, listOf(150, 200, 250, 300, 400, 500, 600), { "$it%" }) {
                        change(rule.copy(ratioPercent = it))
                    }
                }
                field("强侧最低量") {
                    FlowLotsPicker("flow-signal-min", rule.minVolume, listOf(1L, 5L, 10L, 20L, 30L, 50L, 100L)) {
                        change(rule.copy(minVolume = it))
                    }
                }
                field("连续档数") {
                    Pick("flow-stack-count", rule.stackSize, (2..8).toList(), Int::toString) {
                        change(rule.copy(stackSize = it))
                    }
                }
                option("允许对侧为零", rule.includeZero) { change(rule.copy(includeZero = it)) }
                Text("300% 表示强侧至少是对侧的 3 倍。竖线标记连续失衡，缺档会中断比较。",
                    color = TradingColors.Muted, fontSize = 12.sp, lineHeight = 17.sp)
            }
            DividerLine()
            option("高低点信号", f.patterns) { s.footprint = f.copy(patterns = it) }
            if (f.patterns) Text("A 吸收候选 · E 衰竭候选 · U 未完成拍卖。仅在 1 tick 且数据完整时显示，未收盘前可能变化。",
                color = TradingColors.Muted, fontSize = 12.sp, lineHeight = 17.sp)
            option("单柱分价量条", f.volumeBars) { s.footprint = f.copy(volumeBars = it) }
            option("Delta %", f.deltaPercent) { s.footprint = f.copy(deltaPercent = it) }
            option("K 线轮廓", f.candle) { s.footprint = f.copy(candle = it) }
            option("单柱 POC 边框", f.poc) { s.footprint = f.copy(poc = it) }
            option("右侧成交量分布", f.profile) { s.footprint = f.copy(profile = it) }
            option("底部 CVD", f.cvd && s.studies.cvd) { s.studies.visible(FlowPane.CVD, it); s.footprint = f.copy(cvd = it) }
            if (f.cvd) CvdMode(s)
        }
        if (bubble || page == 3) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            FlowText(if (bubble) "整体气泡大小" else "热力强度", Modifier.weight(1f), align = TextAlign.Start)
            val values = if (bubble) listOf(.72f, 1f, 1.35f) else listOf(.55f, 1f, 1.45f)
            val labels = if (bubble) listOf("小", "标准", "大") else listOf("浅", "标准", "深")
            SegmentedChoice(values.indices.toList(), values.indexOf(if (bubble) b.scale else f.heat),
                { labels[it] }, { "flow-style-$it" }, { i ->
                    if (bubble) s.bubble = b.copy(scale = values[i]) else s.footprint = f.copy(heat = values[i])
                }, Modifier.width(173.dp), height = 32.dp)
        }
        if (page == 3) Text("窄面板自动收起右侧分布，完整数据可在分布页查看。", color = TradingColors.Muted,
            fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 8.dp))
        DividerLine()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({
                s.studies.apply {
                    visible(FlowPane.CVD, true)
                    visible(FlowPane.DELTA, true)
                    collapsed.clear()
                    expanded = null
                    solo = null
                    split = .623f
                }
                if (s.tab == FlowTool.BUBBLES) {
                    s.zones = fittedZones()
                    s.window = BubbleWindow.MS_5
                    s.adjacentMs = 5L
                    s.minimum = 30L
                    s.merge = true
                    s.sweep = true
                    s.sliding = true
                    s.placement = SweepPrice.MID
                    s.bubble = BubbleStyle()
                    s.bubbleSide = FlowSide.ALL
                    s.details = false
                    s.bySize = false
                    if (s.grid) {
                        s.grid = false
                        if (page == 3) page = 0
                    }
                } else s.footprint = FootprintStyle()
            }, Modifier.testTag("flow-settings-reset")) { Text("恢复默认") }
            TextButton(close, Modifier.testTag("flow-settings-done")) { Text("完成") }
        }
    }
}

@Composable
internal fun VolumeTrack(buy: Long, sell: Long, unknown: Long, modifier: Modifier) {
    val c = TradingColors
    val total = (buy + sell + unknown).coerceAtLeast(1L)
    Canvas(modifier.clip(RoundedCornerShape(3.dp)).background(c.Grid)) {
        val left = size.width * sell / total
        val right = size.width * buy / total
        drawRect(c.Down, size = size.copy(width = left))
        if (unknown > 0) drawRect(c.Muted.copy(.55f), Offset(left, 0f), size.copy(width = (size.width - left - right).coerceAtLeast(0f)))
        drawRect(c.Up, Offset(size.width - right, 0f), size.copy(width = right))
    }
}

@Composable
private fun FlowSummary(data: FlowView, spec: Instrument) {
    val c = TradingColors
    val a = data.analysis
    val change = (data.last ?: 0L) - (data.candles.firstOrNull()?.open ?: 0L)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowText(data.last?.let { spec.formatPrice(it) } ?: "—", color = c.flowColor(change), size = 14, strong = true)
        FlowText("成交量 ${shortVolume(a.totalVolume)}", color = c.Muted)
        FlowText("主动卖 ${shortVolume(a.totalSell)}", color = c.DownText)
        FlowText("主动买 ${shortVolume(a.totalBuy)}", color = c.UpText)
        FlowText("Delta ${signedFlow(a.delta)}", color = c.flowColor(a.delta), strong = true)
        if (a.totalUnknown > 0) FlowText("未知 ${shortVolume(a.totalUnknown)}", color = c.Muted)
        VolumeTrack(a.totalBuy, a.totalSell, a.totalUnknown, Modifier.width(84.dp).height(4.dp))
    }
}

@Composable
private fun GapPicker(s: FlowControls, effective: Long) {
    var open by remember { mutableStateOf(false) }
    val c = TradingColors
    Box {
        Row(Modifier.flowField()
            .testTag("flow-adjacent").clickable { open = true }.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (s.adjacentMs == null) FlowText("自动", color = c.Accent, strong = true)
            FlowText("${s.adjacentMs ?: effective} ms", strong = true)
            Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), c.Muted)
        }
        FlowDropdown(open, { open = false }) {
            var input by remember { mutableStateOf((s.adjacentMs ?: effective).toString()) }
            fun select(ms: Long?) {
                s.adjacentMs = ms
                open = false
            }
            Column(Modifier.width(268.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowChip("自动估算", s.adjacentMs == null, "flow-gap-auto") { select(null) }
                Text("根据当日同向成交估算 1–50 ms，样本不足时使用 5 ms。",
                    color = c.Muted, fontSize = 12.sp, lineHeight = 16.sp)
                DividerLine()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (ms in listOf(1L, 2L, 5L, 10L, 20L, 50L)) {
                        FlowChip(ms.toString(), s.adjacentMs == ms, "flow-gap-$ms") { select(ms) }
                    }
                }
                val ms = input.toLongOrNull()?.takeIf { it in 1L..1000L }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    BasicTextField(input, { value ->
                        if (value.length <= 4 && value.all { it in '0'..'9' }) input = value
                    }, Modifier.weight(1f).testTag("flow-gap-input")
                        .border(1.dp, if (ms == null) c.Caution else c.Grid, RoundedCornerShape(5.dp))
                        .padding(8.dp), singleLine = true, textStyle = TextStyle(color = c.Ink, fontSize = 14.sp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), cursorBrush = SolidColor(c.Accent))
                    FlowText("1–1000 ms", color = c.Muted)
                    TextButton({ ms?.let { select(it) } }, Modifier.testTag("flow-gap-apply"), enabled = ms != null) {
                        Text("应用")
                    }
                }
            }
        }
    }
}

@Composable
private fun FlowTools(s: FlowControls, query: FlowQuery, data: FlowView, tight: Boolean, showPeriod: Boolean) {
    val c = TradingColors
    @Composable fun period() {
        val frames = listOf(15, 30, 60, 120, 180, 300).map { Timeframe.ofSeconds(it) }
        Pick("flow-period", query.period, (frames + query.period).distinct(), { it.label }) { s.period = it }
    }
    @Composable fun ticks() {
        if (tight) {
            Pick("flow-ticks", s.ticks, listOf(1L, 2L, 4L, 8L), { "$it tick" }) { s.ticks = it }
            return
        }
        FlowText(" 每档", color = c.Muted)
        for (n in listOf(1L, 2L, 4L, 8L)) FlowChip(n.toString(), s.ticks == n, "orderflow-ticks-$n") { s.ticks = n }
        FlowText("tick  ", color = c.Muted)
    }
    key(s.tab) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when (s.tab) {
                FlowTool.FOOTPRINT -> {
                    if (showPeriod) period()
                    ticks()
                    if (tight) {
                        Pick("flow-metric", s.metric, FlowMetric.entries, { it.label }) { s.metric = it }
                    } else FlowMetric.entries.forEach { m ->
                        FlowChip(m.label, s.metric == m, "flow-metric-$m") { s.metric = m }
                    }
                    ComparisonPicker(s, "flow-comparison")
                    s.footprint.imbalance?.let { rule ->
                        FlowText("${rule.ratioPercent}%  ≥ ${rule.minVolume} 张  × ${rule.stackSize} 档", color = c.Muted, size = 11)
                    }
                    FlowText("   ● Bid 主动卖", color = c.DownText, size = 11)
                    FlowText("  ● Ask 主动买", color = c.UpText, size = 11)
                    if (s.footprint.poc) FlowText("  □ 单柱 POC", color = c.Accent, size = 11)
                }
                FlowTool.PROFILE -> {
                    ticks()
                    FlowChip("买卖分布", !s.net, "flow-profile-both") { s.net = false }
                    FlowChip("净差分布", s.net, "flow-profile-net") { s.net = true }
                    FlowText("    价值区 70%", color = c.Muted)
                    val a = data.analysis
                    val spec = data.frame.contract?.instrument
                    listOf("VAH" to a.valueAreaHigh, "POC" to a.poc, "VAL" to a.valueAreaLow).forEach { (name, p) ->
                        if (p != null && spec != null) FlowText("  $name ${spec.formatPrice(p)}", color = if (name == "POC") c.Accent else c.Ink, strong = true)
                    }
                }
                FlowTool.DELTA -> {
                    if (showPeriod) period()
                    FlowText("   本交易日累计   ", color = c.Muted)
                    FlowText(if (s.bubble.cvdCandles) "CVD  K" else "━ CVD  ", color = c.Accent)
                    FlowText("● 负 Delta  ", color = c.DownText)
                    FlowText("● 正 Delta", color = c.UpText)
                }
                FlowTool.TAPE -> {
                    FlowChip(if (s.frozen == null) "Ⅱ  暂停" else "▶  继续", s.frozen != null, "flow-tape-pause") {
                        s.frozen = if (s.frozen == null) data.tape else null
                    }
                    FlowText("  最少", color = c.Muted)
                    BasicTextField(s.threshold, { v ->
                        if (v.length <= 6 && v.all { it in '0'..'9' }) { s.threshold = v; s.frozen = null }
                    }, Modifier.width(58.dp).background(c.Chart, RoundedCornerShape(5.dp)).border(1.dp, c.Border, RoundedCornerShape(5.dp))
                        .testTag("flow-tape-min-size").padding(8.dp), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), cursorBrush = SolidColor(c.Accent),
                        textStyle = TextStyle(color = c.Ink, fontSize = 13.sp, textAlign = TextAlign.Center))
                    FlowText("张  ", color = c.Muted)
                    for (v in listOf(1, 10, 20, 50)) FlowChip(if (v == 1) "全部" else "≥ $v", s.threshold == "$v", "flow-min-$v") {
                        s.threshold = "$v"; s.frozen = null
                    }
                    Spacer(Modifier.width(6.dp))
                    FlowSide.entries.forEach { side -> FlowChip(side.label, s.tapeSide == side, "flow-tape-$side") {
                        s.tapeSide = side; s.frozen = null
                    } }
                }
                FlowTool.BUBBLES -> Unit // All bubble controls live in the header settings.
            }
        }
    }
}

@Composable
private fun TapeTable(data: FlowView, spec: Instrument, frozen: List<TapePrint>?) {
    val c = TradingColors
    val timeZone = LocalOrderFlowTimeZone.current
    val rows = frozen ?: data.tape
    val peak = rows.maxOfOrNull { it.trade.size }?.coerceAtLeast(1L) ?: 1L
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > 560.dp
        Column {
            Row(Modifier.fillMaxWidth().height(30.dp).background(c.Surface), verticalAlignment = Alignment.CenterVertically) {
                FlowText(if (frozen == null) "最新 ${rows.size} 笔" else "显示已暂停", Modifier.testTag("orderflow-tape-state").weight(1.4f),
                    if (frozen == null) c.Muted else c.Caution, 11)
                FlowText("成交价", Modifier.weight(1f), c.Muted, 11)
                FlowText("张数", Modifier.weight(1f), c.Muted, 11)
                FlowText("方向", Modifier.weight(1f), c.Muted, 11)
                if (wide) FlowText("方向来源", Modifier.weight(1f), c.Muted, 11)
            }
            if (rows.isEmpty()) FlowText("没有符合筛选条件的成交", Modifier.fillMaxWidth().padding(top = 18.dp), c.Muted)
            LazyColumn(Modifier.fillMaxSize()) {
                // Index the display slots so row zero follows the most recent matching trade.
                items(rows) { print ->
                    val t = print.trade
                    val tone = c.sideColor(t.aggressor)
                    Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
                        FlowText(timeZone.printTime(t.timeMs), Modifier.weight(1.4f), c.Muted, 11)
                        FlowText(spec.formatPrice(t.price), Modifier.weight(1f), strong = true)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Box(Modifier.fillMaxWidth(t.size.toFloat() / peak).height(22.dp)
                                .background(tone.copy(.18f), RoundedCornerShape(3.dp)))
                            FlowText(t.size.toString(), color = tone, strong = true)
                        }
                        FlowText(sideName(t.aggressor), Modifier.weight(1f), tone)
                        if (wide) FlowText(when (t.directionSource) {
                            DirectionSource.NATIVE -> "原生"
                            DirectionSource.BID_ASK_INFERRED -> "报价推断"
                            DirectionSource.UNKNOWN -> "未知"
                        }, Modifier.weight(1f), c.Muted, 11)
                    }
                    DividerLine()
                }
            }
        }
    }
}
