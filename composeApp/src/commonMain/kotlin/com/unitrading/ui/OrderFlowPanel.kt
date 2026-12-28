package com.unitrading.ui

import androidx.compose.foundation.*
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.app.IndicatorController
import com.unitrading.broker.*
import com.unitrading.broker.marketdata.*
import com.unitrading.broker.orderflow.*
import com.unitrading.chart.dateTime
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

internal class FlowSplit(val expanded: Boolean, val toggle: () -> Unit)
internal val LocalFlowSplit = staticCompositionLocalOf<FlowSplit?> { null }

private enum class Tool(val title: String, val glyph: ImageVector) {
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
)

// The fitted preset uses the final print to classify the wick independently
// of the midpoint used to draw a cross-price sweep.
private fun fittedZones() = BubbleZones(
    upper = ZoneRule(BubbleShape.CIRCLE),
    lower = ZoneRule(BubbleShape.CIRCLE),
    body = ZoneRule(BubbleShape.UP),
)

private class Controls {
    var tab by mutableStateOf(Tool.FOOTPRINT)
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
    var bubble by mutableStateOf(BubbleStyle())

    fun query(frame: Timeframe) = FlowQuery(period ?: frame, ticks,
        if (tab == Tool.BUBBLES) BubbleSettings(minimum, if (merge) window else BubbleWindow.SINGLE, sliding = merge && sliding) else null,
        when (tab) {
            Tool.BUBBLES -> bubbleSide
            Tool.TAPE -> tapeSide
            else -> FlowSide.ALL
        }, threshold.toLongOrNull()?.coerceAtLeast(1L) ?: 1L, bySize,
        sweep = tab == Tool.BUBBLES && merge && sweep,
        placement = if (tab == Tool.BUBBLES && merge && sweep) placement else SweepPrice.LAST,
        zones = if (tab == Tool.BUBBLES) zones.filters() else BubbleZones(),
        adjacentMs = if (tab == Tool.BUBBLES && merge && sweep && window == BubbleWindow.MS_5) adjacentMs else 5L,
    )
}

internal fun signedFlow(value: Long) = if (value > 0) "+$value" else value.toString()
internal fun printTime(ms: Long) = quoteTime(ms) + "." + (ms % 1000L).toString().padStart(3, '0')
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
    Box(Modifier.height(34.dp).clip(RoundedCornerShape(6.dp)).background(if (active) c.Selection else c.Raised)
        .semantics { selected = active }.testTag(tag).clickable(onClick = onClick)
        .padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        FlowText(label, color = if (active) c.Accent else c.Muted, strong = active)
    }
}

@Composable
private fun <T> Pick(tag: String, value: T, items: List<T>, label: (T) -> String, select: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.height(34.dp).background(TradingColors.Raised, RoundedCornerShape(6.dp))
            .testTag(tag).clickable { open = true }.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            FlowText(label(value), strong = true)
            Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), TradingColors.Muted)
        }
        DropdownMenu(open, { open = false }) {
            items.forEach { option ->
                DropdownMenuItem(text = { FlowText(label(option), color = if (value == option) TradingColors.Accent else TradingColors.Ink) },
                    onClick = { select(option); open = false }, modifier = Modifier.testTag("$tag-$option"))
            }
        }
    }
}

@Composable
internal fun OrderFlowPanel(
    plugin: BrokerPlugin,
    instrument: Instrument,
    timeframe: Timeframe,
    modifier: Modifier = Modifier,
    indicators: IndicatorController? = null,
    onClose: () -> Unit,
) {
    val source = plugin.marketData ?: return
    val controls = remember(source) { Controls() }
    val menu = remember(indicators) { indicators?.let(::FlowIndicatorMenu) }
    val timed = controls.tab != Tool.PROFILE && controls.tab != Tool.TAPE
    val configs = indicators?.settings?.collectAsState()?.value?.indicators.orEmpty()
    val query = controls.query(timeframe).copy(pine = if (timed && configs.isNotEmpty() && menu != null)
        menu.request else FlowPineRequest())
    val current by rememberUpdatedState(query)
    key(source, instrument.symbol, instrument.executionSymbol) {
        val views = remember { source.flowViews(instrument.symbol, query, snapshotFlow { current }) }
        val data by views.collectAsState(remember { FlowView(query) })
        // A paused display must not carry any rows across a reconnect, contract change or session boundary.
        val contract = data.frame.contract
        LaunchedEffect(contract) { controls.frozen = null }
        val replay = contract?.let { (source as? TapeReplaySource)?.replayFor(it) }
        val progress = if (replay != null) key(replay) { replay.replayStatus.collectAsState().value } else null
        val detail = replay?.replayProgress?.let { key(it) { it.collectAsState().value } }
        val c = TradingColors
        BoxWithConstraints(modifier.fillMaxSize().background(c.Surface).testTag("order-flow-panel")) {
            val compact = maxHeight < 430.dp
            val narrow = maxWidth < 720.dp
            val veryShort = maxHeight < 305.dp
            val tight = maxWidth < 670.dp
            val tiny = maxWidth < 355.dp
            val spec = contract?.instrument ?: instrument
            CompositionLocalProvider(LocalContentColor provides c.Ink, com.unitrading.chart.LocalChartPineState provides null) {
                if (menu != null) key(menu) { FlowIndicatorDialogs(menu) }
                val plotted = if (menu != null && timed && configs.isNotEmpty() && data.candles.isNotEmpty())
                    key(menu, contract, data.query.period) { rememberFlowIndicators(menu, configs, data, spec) } else null
                Column(Modifier.fillMaxSize()) {
                    FlowHeader(controls, data, narrow, veryShort, onClose, menu.takeIf { timed }, progress) {
                        replay?.retryReplay()
                    }
                    DividerLine()
                    if (!veryShort) {
                        FlowSummary(data, spec, compact, tight, tiny)
                        DividerLine()
                    }
                    FlowTools(controls, query, data, tight)
                    DividerLine()
                    if (menu != null && timed && configs.isNotEmpty()) {
                        FlowIndicatorStrip(menu, configs, plotted, controls.tab == Tool.DELTA)
                    }
                    Box(Modifier.weight(1f).fillMaxWidth().background(c.Chart)) {
                        key(contract, query.period, query.ticks) {
                            val chart = if (controls.tab == Tool.BUBBLES)
                                data.copy(query = data.query.copy(zones = controls.zones)) else data
                            when {
                                data.analysis.bars.isEmpty() -> Waiting(data.frame.status, progress, detail)
                                data.query.period != query.period || data.query.ticks != query.ticks ||
                                    (data.query.bubble == null) != (query.bubble == null) ->
                                    FlowText("正在更新…", Modifier.align(Alignment.Center), c.Muted)
                                controls.tab == Tool.TAPE -> TapeTable(data, spec, controls.frozen)
                                controls.tab == Tool.PROFILE -> VolumeProfile(data, spec, controls.net)
                                controls.tab == Tool.DELTA -> DeltaChart(data, plotted)
                                controls.tab == Tool.BUBBLES && !controls.grid ->
                                    BubbleChart(chart, spec, controls.bubble, controls.details, data.query.bySize,
                                        { controls.bySize = it }, { controls.details = false }, plotted)
                                else -> Footprint(chart, spec, controls.metric, controls.footprint, controls.tab == Tool.BUBBLES, plotted, controls.bubble)
                            }
                        }
                    }
                    if (!veryShort) {
                        DividerLine()
                        Row(Modifier.fillMaxWidth().height(26.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            FlowText(if (source.provider == MarketProvider.TRADOVATE) "TDV" else "Rithmic", color = c.Accent, size = 11, strong = true)
                            if (progress?.canRetry == true) {
                                FlowText(historyLabel(progress).orEmpty(), color = c.Caution, size = 11)
                            } else if (data.frame.gap || data.frame.truncated) {
                                FlowText("数据不完整", color = c.Caution, size = 11)
                            }
                            if (progress == TapeReplayStatus.LOADING || progress == TapeReplayStatus.RETRYING) {
                                FlowText("回补中 · 暂计", color = c.Accent, size = 11)
                            }
                            if (progress != null && data.candles.isNotEmpty()) {
                                FlowText("首柱 " + quoteTime(data.candles.first().timeMs).take(5), color = c.Muted, size = 11)
                            }
                            contract?.let { FlowText("交易日开盘 ${dateTime(it.tradingDay.openMs)} UTC", color = c.Muted, size = 11) }
                            FlowText("${data.prints} 笔", color = c.Muted, size = 11)
                            if (!tight) FlowText("数量为张 · 未知方向不计入 Delta", color = c.Muted, size = 11)
                        }
                    }
                }
            }
        }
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
                    FlowText(quoteTime(detail.fromMs).take(5) + " UTC", color = TradingColors.Ink, size = 12)
                    FlowText("·  ${detail.trades} 笔", color = TradingColors.Accent, size = 12)
                }
            }
        }
    }
}

@Composable
private fun FlowHeader(
    s: Controls, data: FlowView, narrow: Boolean, short: Boolean, close: () -> Unit, menu: FlowIndicatorMenu?,
    progress: TapeReplayStatus?, retry: () -> Unit,
) {
    val c = TradingColors
    val split = LocalFlowSplit.current
    val recovering = progress?.canRetry == true && data.frame.status != TapeStatus.UNAVAILABLE
    val history = historyLabel(progress)
    val status = history ?: when (data.frame.status) {
        TapeStatus.LIVE -> "实时"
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
            data.frame.status == TapeStatus.LIVE -> c.Profit
            else -> c.Muted
        }
        Box(Modifier.size(6.dp).background(tint, RoundedCornerShape(50)))
        FlowText(status, Modifier.testTag("orderflow-status").padding(horizontal = 6.dp), tint, 11)
        if (recovering) FlowChip("重试历史", true, "flow-retry-history", retry)
    }
    val bubble = s.tab == Tool.BUBBLES && !s.grid
    val settings = s.tab == Tool.FOOTPRINT || s.tab == Tool.BUBBLES
    Row(Modifier.fillMaxWidth().height(if (short) 40.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!short) {
            Icon(WorkspaceIcons.orderFlow, null, Modifier.padding(start = 10.dp).size(21.dp), c.Accent)
            FlowText("订单流", Modifier.padding(start = 6.dp, end = 8.dp), size = 15, strong = true)
        }
        if (!narrow || short) FlowTabs(s, Modifier.weight(1f), !short)
        else Spacer(Modifier.weight(1f))
        if ((!short && !narrow) || (short && history != null)) statusLabel()
        split?.let {
            val icon = if (it.expanded) AppIcons.FullscreenExit else AppIcons.Fullscreen
            val label = if (it.expanded) "主图并排" else "独立查看"
            if (LocalChartPlatform.current == ChartPlatform.DESKTOP) {
                ActionIcon(icon, label, "flow-expand", iconSize = 20.dp, onClick = it.toggle)
            } else {
                IconButton(it.toggle, Modifier.testTag("flow-expand")) { Icon(icon, label, Modifier.size(20.dp)) }
            }
        }
        if (menu != null) ActionIcon(WorkspaceIcons.indicators, "指标", "flow-indicators", iconSize = 20.dp) {
            menu.picker = true
        }
        if (settings) Box {
            var show by remember { mutableStateOf(false) }
            ActionIcon(AppIcons.Settings, "显示设置", "flow-settings", iconSize = 19.dp) { show = true }
            DropdownMenu(show, { show = false }, Modifier.width(if (s.tab == Tool.BUBBLES) 350.dp else 312.dp), containerColor = c.Surface) {
                FlowSettings(s, bubble) { show = false }
            }
        }
        ActionIcon(AppIcons.Close, "关闭订单流", "close-order-flow", iconSize = 21.dp, onClick = close)
    }
    if (narrow && !short) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FlowTabs(s, Modifier.weight(1f), false)
        statusLabel()
    }
}

@Composable
private fun FlowTabs(s: Controls, modifier: Modifier, icons: Boolean) {
    val c = TradingColors
    Row(modifier.horizontalScroll(rememberScrollState())) {
        Tool.entries.forEach { tool ->
            val active = s.tab == tool
            val color = if (active) c.Accent else c.Muted
            Box(Modifier.height(if (icons) 47.dp else 36.dp).testTag("flow-tab-$tool")
                .semantics { selected = active }.clickable { s.tab = tool }, contentAlignment = Alignment.Center) {
                Row(Modifier.padding(horizontal = if (icons) 12.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (icons) Icon(tool.glyph, null, Modifier.padding(end = 5.dp).size(17.dp), color)
                    FlowText(tool.title, color = color, strong = active, size = 13)
                }
                if (active) Box(Modifier.align(Alignment.BottomCenter).size(36.dp, 2.dp).background(c.Brand))
            }
        }
    }
}

@Composable
private fun ComparisonPicker(s: Controls, tag: String) {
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
private fun FlowSettings(s: Controls, bubble: Boolean, close: () -> Unit) {
    val b = s.bubble
    val f = s.footprint
    @Composable fun field(label: String, picker: @Composable () -> Unit) {
        Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            FlowText(label, Modifier.weight(1f), align = TextAlign.Start)
            picker()
        }
    }
    @Composable fun option(name: String, active: Boolean, set: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().height(43.dp).clickable { set(!active) }, verticalAlignment = Alignment.CenterVertically) {
            FlowText(name, Modifier.weight(1f), align = TextAlign.Start)
            Switch(active, set)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowText(if (bubble) "气泡显示设置" else "足迹显示设置", Modifier.padding(vertical = 8.dp), size = 14, strong = true)
        DividerLine()
        if (s.tab == Tool.BUBBLES) {
            BubbleZoneOptions(s.zones, s.minimum) { s.zones = it }
            DividerLine()
        }
        if (bubble) {
            option("显示 K 线", b.candle) { s.bubble = b.copy(candle = it) }
            option("气泡数字总开关", b.labels) { s.bubble = b.copy(labels = it) }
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
                    Pick("flow-signal-min", rule.minVolume, listOf(1L, 5L, 10L, 20L, 30L, 50L, 100L), { "$it 张" }) {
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
            option("底部 CVD 曲线", f.cvd) { s.footprint = f.copy(cvd = it) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            FlowText(if (bubble) "整体气泡大小" else "热力强度", Modifier.weight(1f), align = TextAlign.Start)
            val values = if (bubble) listOf(.72f, 1f, 1.35f) else listOf(.55f, 1f, 1.45f)
            val labels = if (bubble) listOf("小", "标准", "大") else listOf("浅", "标准", "深")
            values.forEachIndexed { i, v ->
                FlowChip(labels[i], (if (bubble) b.scale else f.heat) == v, "flow-style-$i") {
                    if (bubble) s.bubble = b.copy(scale = v) else s.footprint = f.copy(heat = v)
                }
            }
        }
        Text(if (bubble && s.sweep && s.merge && s.window == BubbleWindow.MS_5)
            "同向成交间隔小于所设毫秒数、单次最多顺向跨 8 跳时合并。点击工具栏的毫秒数可自动估算或手动设置。"
            else if (bubble) "跨价扫单按时间、方向和相邻价位推断。位置按所选价格及该价最后成交的 K 线判断，收盘前可能变化。"
            else "窄面板自动收起右侧分布，完整数据可在分布页查看。", color = TradingColors.Muted,
            fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(vertical = 8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton({
                if (s.tab == Tool.BUBBLES) {
                    s.zones = fittedZones()
                    s.window = BubbleWindow.MS_5
                    s.adjacentMs = 5L
                    s.minimum = 30L
                    s.merge = true
                    s.sweep = true
                    s.sliding = true
                    s.placement = SweepPrice.MID
                    s.bubble = BubbleStyle()
                }
                if (!bubble) s.footprint = FootprintStyle()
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
private fun FlowSummary(data: FlowView, spec: Instrument, compact: Boolean, tight: Boolean, tiny: Boolean) {
    val c = TradingColors
    val a = data.analysis
    val change = (data.last ?: 0L) - (data.candles.firstOrNull()?.open ?: 0L)
    if (tight) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            @Composable fun RowScope.metric(label: String, value: String, color: Color, weight: Float = 1f) {
                Column(Modifier.weight(weight), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!compact) FlowText(label, color = c.Muted, size = 11)
                    FlowText(if (compact && weight == 1f) "$label $value" else value, color = color, size = 12, strong = true)
                }
            }
            metric(spec.symbol, data.last?.let { spec.formatPrice(it) } ?: "—", c.flowColor(change), 1.45f)
            metric("卖", shortVolume(a.totalSell), c.DownText)
            metric("买", shortVolume(a.totalBuy), c.UpText)
            metric("Δ", signedFlow(a.delta), c.flowColor(a.delta))
            if (!tiny) metric("总量", shortVolume(a.totalVolume), c.Ink)
        }
        return
    }
    val known = a.totalBuy + a.totalSell
    val pct = if (known == 0L) 0 else (100.0 * a.totalBuy / known).toInt()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = if (compact) 5.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) {
        @Composable fun stat(label: String, value: String, color: Color = c.Ink) {
            if (compact) FlowText("$label $value", color = color, strong = true)
            else Column {
                FlowText(label, color = c.Muted, size = 11)
                FlowText(value, color = color, size = 15, strong = true)
            }
        }
        stat(spec.symbol, data.last?.let { spec.formatPrice(it) } ?: "—", c.flowColor(change))
        if (!compact && data.last != null) stat("较首笔", (if (change > 0) "+" else "") + spec.formatPrice(change), c.flowColor(change))
        stat("成交量", a.totalVolume.toString())
        stat("主动卖", a.totalSell.toString(), c.DownText)
        stat("主动买", a.totalBuy.toString(), c.UpText)
        if (a.totalUnknown > 0) stat("未知", a.totalUnknown.toString(), c.Muted)
        stat("Delta", signedFlow(a.delta), c.flowColor(a.delta))
        if (!compact) {
            val bars = a.bars.takeLast(24)
            Canvas(Modifier.size(78.dp, 32.dp)) {
                val peak = bars.maxOfOrNull { kotlin.math.abs(it.delta) }?.coerceAtLeast(1L) ?: 1L
                val step = size.width / bars.size.coerceAtLeast(1)
                bars.forEachIndexed { i, bar ->
                    val x = (i + .5f) * step
                    drawLine(c.flowColor(bar.delta), Offset(x, center.y), Offset(x, center.y * (1 - bar.delta.toFloat() / peak)), step * .68f)
                }
            }
        }
        Column(Modifier.width(140.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                FlowText(if (known > 0) "卖 ${100 - pct}%" else "卖 —", color = c.DownText, size = 11)
                FlowText(if (known > 0) "买 $pct%" else "买 —", color = c.UpText, size = 11)
            }
            VolumeTrack(a.totalBuy, a.totalSell, 0L, Modifier.fillMaxWidth().height(5.dp))
        }
    }
}

@Composable
private fun GapPicker(s: Controls, effective: Long) {
    var open by remember { mutableStateOf(false) }
    val c = TradingColors
    Box {
        Row(Modifier.height(34.dp).background(c.Raised, RoundedCornerShape(6.dp))
            .testTag("flow-adjacent").clickable { open = true }.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (s.adjacentMs == null) FlowText("自动", color = c.Accent, strong = true)
            FlowText("${s.adjacentMs ?: effective} ms", strong = true)
            Icon(AppIcons.ExpandMore, null, Modifier.size(17.dp), c.Muted)
        }
        DropdownMenu(open, { open = false }) {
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
private fun FlowTools(s: Controls, query: FlowQuery, data: FlowView, tight: Boolean) {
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
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            when (s.tab) {
                Tool.FOOTPRINT -> {
                    period()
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
                Tool.PROFILE -> {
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
                Tool.DELTA -> {
                    period()
                    FlowText("   本交易日累计   ", color = c.Muted)
                    FlowText("━ CVD  ", color = c.Accent)
                    FlowText("● 负 Delta  ", color = c.DownText)
                    FlowText("● 正 Delta", color = c.UpText)
                }
                Tool.TAPE -> {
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
                Tool.BUBBLES -> {
                    FlowChip("主图", !s.grid, "flow-bubble-chart") { s.grid = false }
                    FlowChip("足迹", s.grid, "flow-bubble-grid") { s.grid = true }
                    period()
                    FlowChip("单笔", !s.merge, "flow-single") { s.merge = false }
                    FlowChip("聚合", s.merge, "flow-merge") { s.merge = true }
                    if (s.merge) {
                        Pick("flow-sweep", s.sweep, listOf(true, false), { if (it) "跨价扫单" else "同价聚合" }) { s.sweep = it }
                        val adjacent = s.sweep && s.window == BubbleWindow.MS_5
                        Pick<Boolean?>("flow-alignment", s.sliding.takeUnless { adjacent },
                            if (s.sweep) listOf(null, true, false) else listOf(true, false),
                            { when (it) { null -> "相邻间隔"; true -> "滑动窗口"; false -> "固定窗口" } }) {
                            if (it == null) s.window = BubbleWindow.MS_5
                            else {
                                s.sliding = it
                                if (adjacent) s.window = BubbleWindow.MS_100
                            }
                        }
                        if (adjacent) GapPicker(s, data.gapMs)
                        else Pick("flow-window", s.window, BubbleWindow.entries.filter {
                            it != BubbleWindow.SINGLE && (!s.sweep || it != BubbleWindow.MS_5)
                        }.sortedBy { it.millis }, { if (it == BubbleWindow.SECOND) "1 秒" else "${it.millis} ms" }) {
                            s.window = it
                        }
                    }
                    Pick("flow-bubble-min", s.minimum, listOf(1L, 5L, 6L, 10L, 20L, 30L, 40L, 50L, 60L, 80L, 100L),
                        { "≥ $it 张" }) { s.minimum = it }
                    if (s.merge && s.sweep) Pick("flow-sweep-price", s.placement, SweepPrice.entries,
                        { it.label() }) { s.placement = it }
                    if (s.grid) ticks()
                    for (side in listOf(FlowSide.ALL, FlowSide.BUY, FlowSide.SELL)) {
                        FlowChip(side.label, s.bubbleSide == side, "flow-bubble-$side") { s.bubbleSide = side }
                    }
                    if (!s.grid) FlowChip("大单明细", s.details, "flow-bubble-list") { s.details = !s.details }
                }
            }
        }
    }
}

@Composable
private fun TapeTable(data: FlowView, spec: Instrument, frozen: List<TapePrint>?) {
    val c = TradingColors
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
                        FlowText(printTime(t.timeMs), Modifier.weight(1.4f), c.Muted, 11)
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
