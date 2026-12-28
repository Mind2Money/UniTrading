package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import com.unitrading.ui.ChartToolMenu
import com.unitrading.ui.ChartToolItem
import com.unitrading.ui.LocalCommunity
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.render
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import com.unitrading.broker.*
import com.unitrading.app.ChartStyle
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.WorkspaceIcons
import com.unitrading.ui.GuideTarget
import com.unitrading.ui.guideAnchor
import com.unitrading.ui.SegmentedChoice
import com.unitrading.ui.StatusDot
import com.unitrading.ui.MarketSessionBadge
import com.unitrading.ui.MarketSessionState
import com.unitrading.ui.TradingColors
import com.unitrading.ui.label
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class ChartToggle(val label: String, val active: Boolean, val onToggle: () -> Unit)

/** Interval menu state: starred intervals show inline on the toolbar, custom intervals join the dropdown. */
data class IntervalOptions(
    val favorites: List<Timeframe> = Timeframe.defaultFavorites,
    val custom: List<Timeframe> = emptyList(),
    val onToggleFavorite: (Timeframe) -> Unit = {},
    val onAddCustom: (Timeframe) -> Unit = {},
    val range: RangeIntervalOptions? = null,
)

/** Close against the previous close (or the bar's own open when there is no previous bar); percent kept as integer basis points. */
data class BarChange(val diff: Long, val basisPoints: Long) {
    fun label(instrument: Instrument): String {
        val sign = if (diff < 0) "-" else "+"
        val percentSign = if (basisPoints < 0) "-" else "+"
        return "$sign${instrument.formatPrice(abs(diff))} ($percentSign${formatFixed(abs(basisPoints), 2)}%)"
    }
}

fun barChange(bar: Candle, previous: Candle?): BarChange {
    val base = previous?.close ?: bar.open
    val diff = bar.close - base
    val basisPoints = if (base == 0L) 0L else (diff.toDouble() / base * 10_000).roundToLong()
    return BarChange(diff, basisPoints)
}

fun formatVolume(volume: Long?): String = when {
    volume == null || volume < 0 -> "—"
    volume >= 1_000_000 -> formatFixed((volume * 100 + 500_000) / 1_000_000, 2) + "M"
    volume >= 1_000 -> formatFixed((volume * 100 + 500) / 1_000, 2) + "K"
    else -> volume.toString()
}

/** Time left in the bar that opened at [barOpenMs]; null when [nowMs] falls outside that bar (stale data, closed market). */
fun barCountdown(barOpenMs: Long, periodMs: Long, nowMs: Long): String? {
    val remaining = barOpenMs + periodMs - nowMs
    if (periodMs <= 0 || remaining < 0 || remaining > periodMs) return null
    val total = remaining / 1_000
    val minutes = (total / 60 % 60).toString().padStart(2, '0')
    val seconds = (total % 60).toString().padStart(2, '0')
    val hours = total / 3_600
    return if (hours > 0) "$hours:$minutes:$seconds" else "$minutes:$seconds"
}

/** Time-axis label: clock time for intraday bars, to the second for second intervals, and the calendar day for daily and longer bars. */
fun axisTimeLabel(timeMs: Long, timeframe: Timeframe, zoneId: String = "Asia/Shanghai"): String =
    if (timeframe.seconds >= Timeframe.DAY) dateTime(timeMs).substring(5, 10) else chartDateTime(timeMs, seconds = timeframe.isSeconds, zoneId = zoneId).substring(11)

internal fun chartWatermarkText(symbol: String, timeframe: Timeframe, rangeTicks: Int?, replay: Boolean): String {
    val interval = rangeTicks?.let { "${it}r" } ?: timeframe.label
    return (if (replay) "回放 · " else "") + "$symbol · $interval"
}

/**
 * Chart controls: symbol, interval, indicators and layers, with the favourite intervals inline. Wide layouts float them
 * over the plot; phones pin one row above the plot, scrolling sideways when it is too narrow, with [trailing] (the
 * account environment) fixed at the end.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChartToolbar(
    instrument: Instrument,
    instruments: List<Instrument>,
    onSymbol: (String) -> Unit,
    timeframe: Timeframe,
    onTimeframe: (Timeframe) -> Unit,
    intervals: IntervalOptions,
    layers: List<ChartToggle>,
    indicators: ChartToggle?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    trailing: @Composable () -> Unit = {},
    chartStyleControl: @Composable () -> Unit = {},
    additionalControls: @Composable () -> Unit = {},
    singleRow: Boolean = false,
    onAlerts: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    phoneWheel: Boolean = false,
    phoneLayout: (@Composable () -> Unit)? = null,
) {
    val hasFolder = phoneWheel && compact && !singleRow && LocalCommunity.current?.mobile == true
    val controls: @Composable (Boolean, Boolean, Modifier, Boolean) -> Unit = { narrow, tight, slot, inlineLayout ->
        SymbolChip(instrument, instruments, onSymbol, showSearch = !narrow, tight = tight)
        if (tight) Spacer(Modifier.width(4.dp))
        IntervalControl(timeframe, onTimeframe, intervals, toolbarScrolls = compact || singleRow, phoneWheel = phoneWheel)
        if (indicators != null) com.unitrading.ui.DesktopToolDivider()
        indicators?.let { Box(slot) { IndicatorChip(it, compact) } }
        onShare?.let { share -> Box(slot) {
            androidx.compose.material3.IconButton(share,Modifier.size(32.dp).testTag("share-chart")) {
                Icon(com.unitrading.ui.AppIcons.Send,"分享图表",Modifier.size(17.dp),tint=com.unitrading.ui.TradingColors.Muted)
            }
        } }
        onAlerts?.let { Box(slot) { com.unitrading.ui.AlertButton(it) } }
        // On narrow phones keep the layout picker in sight, with the cloud folder beside chart style.
        if (inlineLayout) Box(slot) { phoneLayout?.invoke() }
        else if (layers.isNotEmpty()) Box(slot) { LayerMenu(layers, compact) }
        chartStyleControl()
        if (hasFolder) Box(slot) { additionalControls() } else additionalControls()
        if (inlineLayout && layers.isNotEmpty()) Box(slot) { LayerMenu(layers, compact) }
    }
    val toolbar = modifier.guideAnchor(GuideTarget.CHART)
    if (compact || singleRow) BoxWithConstraints(toolbar.height(48.dp).testTag("chart-toolbar")) {
        // Size phone controls from the whole toolbar. Folding the account strip adds a
        // trailing button but must not change the symbol width or move the interval.
        val tight = phoneWheel && maxWidth < (if (hasFolder) 464.dp else 416.dp)
        val hideSearch = phoneWheel && maxWidth < (if (hasFolder) 488.dp else 432.dp)
        val compactIcons = phoneWheel && maxWidth < (if (hasFolder) 536.dp else 488.dp)
        val inlineLayout = compactIcons && phoneLayout != null
        val iconSize = if (compactIcons) 40.dp else LocalMinimumInteractiveComponentSize.current
        // Keep the wheel at 40 dp and budget space for both status and account restore even when expanded.
        val slot = if (hasFolder && maxWidth < 380.dp)
            Modifier.widthIn(max = ((maxWidth - 216.dp) / 4).coerceIn(36.dp, 40.dp)) else Modifier
        val phoneGap = when {
            hasFolder && tight -> ((maxWidth - 400.dp) / 7).coerceIn(0.dp, 6.dp)
            hasFolder && maxWidth < 488.dp -> 4.dp
            tight -> ((maxWidth - 364.dp) / 6).coerceIn(0.dp, 5.dp)
            maxWidth < 452.dp -> 4.dp
            else -> 8.dp
        }
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides iconSize) {
            Row(Modifier.fillMaxSize().padding(start = if (tight) 4.dp else 8.dp, end = if (tight) 0.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (tight) 0.dp else 4.dp)) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    val narrow = onAlerts != null && (if (phoneWheel) hideSearch else maxWidth < 340.dp)
                    val gap = when {
                        phoneWheel -> phoneGap
                        narrow -> 1.dp
                        com.unitrading.ui.desktopReview -> (com.unitrading.ui.LocalDesktopUi.current.gapDp / 2).dp
                        else -> 8.dp
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(gap)) { controls(narrow, tight, slot, inlineLayout) }
                }
                if (!inlineLayout) phoneLayout?.invoke()
                trailing()
            }
        }
    } else FlowRow(toolbar.testTag("chart-toolbar"), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) { controls(false, false, Modifier, false) }
}

/** Chart control chip; it stays legible when it floats over the candles. */
@Composable
internal fun ToolbarChip(label: String, onClick: () -> Unit, tag: String, modifier: Modifier = Modifier, active: Boolean = false,
    leading: ImageVector? = null, trailing: ImageVector? = null) {
    val scheme = MaterialTheme.colorScheme
    if (com.unitrading.ui.desktopReview) {
        val c = com.unitrading.ui.TradingColors
        com.unitrading.ui.DesktopHint(label) {
            AssistChip(onClick, { Text(label, maxLines = 1) },
                modifier.testTag(tag).height(com.unitrading.ui.LocalDesktopUi.current.fieldDp.dp),
                shape = MaterialTheme.shapes.small,
                leadingIcon = leading?.let { icon -> { Icon(icon, null, Modifier.size(17.dp)) } },
                trailingIcon = trailing?.let { icon -> { Icon(icon, null, Modifier.size(15.dp)) } },
                colors = AssistChipDefaults.assistChipColors(containerColor = if (active) c.Selection else c.Surface,
                    labelColor = if (active) c.Accent else c.Ink, leadingIconContentColor = c.Muted, trailingIconContentColor = c.Muted),
                border = BorderStroke(1.dp, if (active) c.Accent.copy(alpha = .38f) else c.Border))
        }
        return
    }
    AssistChip(onClick, { Text(label, maxLines = 1) }, modifier.testTag(tag),
        leadingIcon = leading?.let { icon -> { Icon(icon, contentDescription = null, Modifier.size(AssistChipDefaults.IconSize)) } },
        trailingIcon = trailing?.let { icon -> { Icon(icon, contentDescription = null, Modifier.size(AssistChipDefaults.IconSize)) } },
        colors = AssistChipDefaults.assistChipColors(containerColor = if (active) scheme.secondaryContainer else scheme.surfaceContainerHigh.copy(alpha = .94f),
            labelColor = if (active) scheme.onSecondaryContainer else scheme.onSurface, leadingIconContentColor = scheme.onSurfaceVariant, trailingIconContentColor = scheme.onSurfaceVariant),
        border = BorderStroke(1.dp, scheme.outlineVariant))
}

/** Phones keep the toolbar to one row: indicators and layers shrink to their icons, with the same labels for screen readers. */
@Composable
private fun IndicatorChip(toggle: ChartToggle, compact: Boolean) {
    if (compact) ActionIcon(WorkspaceIcons.indicators, toggle.label, "chart-indicators", onClick = toggle.onToggle,
        tint = if (toggle.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    else ToolbarChip(toggle.label, toggle.onToggle, "chart-indicators", active = toggle.active, leading = WorkspaceIcons.indicators)
}

/** Chart layers and the OHLC table behind one menu; it stays open so several layers can be switched in a row. */
@Composable
internal fun LayerMenu(layers: List<ChartToggle>, compact: Boolean) {
    val colors = TradingColors
    var expanded by remember { mutableStateOf(false) }
    Box {
        if (compact) ActionIcon(AppIcons.Layers, "图层", "chart-layers", tint = MaterialTheme.colorScheme.onSurfaceVariant) { expanded = true }
        else ToolbarChip("图层", { expanded = true }, "chart-layers", leading = AppIcons.Layers, trailing = AppIcons.ExpandMore)
        ChartToolMenu(expanded, { expanded = false }, "图层", AppIcons.Layers, Modifier.widthIn(min = 196.dp)) {
            layers.forEachIndexed { index, layer ->
                ChartToolItem(
                    text = { Text(layer.label, color = if (layer.active) colors.Ink else colors.Muted) },
                    onClick = layer.onToggle,
                    trailingIcon = { if (layer.active) Icon(AppIcons.Check, contentDescription = "已显示", tint = colors.Accent) },
                    modifier = Modifier.testTag("layer-$index"),
                )
            }
        }
    }
}

/** Current symbol with a menu over the market page's watch list, in its order. */
@Composable
internal fun LandscapeLegend(instrument: Instrument, instruments: List<Instrument>, onSymbol: (String) -> Unit,
    timeframe: Timeframe, intervals: IntervalOptions, onTimeframe: (Timeframe) -> Unit, interactive: Boolean,
    lastPrice: Long? = null, toggleFocus: (() -> Unit)? = null) {
    Row(Modifier.height(28.dp), verticalAlignment = Alignment.CenterVertically) {
        if (interactive) {
            SymbolChip(instrument, instruments, onSymbol, showSearch = false, tight = true, inline = true)
            Text("·", color = TradingColors.Muted)
            Box(Modifier.testTag("interval-menu")) {
                PhoneIntervalPicker(timeframe, intervals.range?.ticks, intervals, onTimeframe, inline = true)
            }
        } else {
            Text("${instrument.symbol} · ${intervals.range?.ticks?.let { "${it}r" } ?: timeframe.shortLabel}",
                Modifier.testTag("landscape-legend"), style = MaterialTheme.typography.titleSmall, maxLines = 1)
        }
        if (lastPrice != null) Text(instrument.formatPrice(lastPrice),
            Modifier.padding(start = 6.dp).testTag("landscape-price"), style = MaterialTheme.typography.titleSmall,
            color = TradingColors.Accent, maxLines = 1)
        if (toggleFocus != null) Box(Modifier.size(30.dp, 28.dp).testTag("landscape-focus")
            .clickable(role = Role.Button, onClick = toggleFocus), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Fullscreen, "全屏", Modifier.size(18.dp), tint = TradingColors.Muted)
        }
    }
}

@Composable
private fun SymbolChip(instrument: Instrument, instruments: List<Instrument>, onSymbol: (String) -> Unit, showSearch: Boolean, tight: Boolean, inline: Boolean = false) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val type = MaterialTheme.typography
    var expanded by remember { mutableStateOf(false) }
    var query by remember(expanded) { mutableStateOf("") }
    Box {
        val symbol = Modifier.semantics { contentDescription = language.render("选择品种") }
        if (inline) {
            Text(instrument.symbol, symbol.testTag("chart-symbol").widthIn(max = 108.dp)
                .clickable(role = Role.Button) { expanded = true }.padding(horizontal = 3.dp, vertical = 4.dp),
                style = type.titleSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        } else if (tight) {
            val scheme = MaterialTheme.colorScheme
            Surface({ expanded = true }, symbol.widthIn(min = 48.dp).height(32.dp).testTag("chart-symbol"),
                shape = MaterialTheme.shapes.small, color = scheme.surfaceContainerHigh, border = BorderStroke(1.dp, scheme.outlineVariant)) {
                Box(Modifier.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                    Text(instrument.symbol, style = type.labelMedium, maxLines = 1)
                }
            }
        } else ToolbarChip(instrument.symbol, { expanded = true }, "chart-symbol", symbol, trailing = if (showSearch) AppIcons.Search else null)
        DropdownMenu(expanded, { expanded = false }, Modifier.widthIn(min = 240.dp, max = 320.dp)) {
            MenuTextField(query, { query = it }, "筛选自选品种", "symbol-filter", Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp))
            val matches = instruments.filter { it.symbol.contains(query, true) || it.name.contains(query, true) }
            if (matches.isEmpty()) Text("自选中没有该品种，请在行情页添加", Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = type.bodySmall, color = colors.Muted)
            matches.take(40).forEach { candidate ->
                DropdownMenuItem(
                    text = {
                        Column {
                            androidx.compose.material3.Text(candidate.symbol, style = type.titleSmall)
                            Text("${candidate.name} · ${candidate.category}", style = type.bodySmall, color = colors.Muted)
                        }
                    },
                    onClick = { expanded = false; onSymbol(candidate.symbol) },
                    trailingIcon = { if (candidate.symbol == instrument.symbol) Icon(AppIcons.Check, contentDescription = "当前品种", tint = colors.Accent) },
                    modifier = Modifier.testTag("symbol-option-${candidate.symbol}"),
                )
            }
        }
    }
}

/** Toolbar name of an interval, short enough for a row of them on a phone: 15s, 5m, 4h, D, 2D. */
internal val Timeframe.shortLabel: String get() = when {
    seconds == Timeframe.DAY -> "D"
    isDaily -> "${seconds / Timeframe.DAY}D"
    seconds % Timeframe.HOUR == 0 -> "${seconds / Timeframe.HOUR}h"
    isSeconds -> "${seconds}s"
    else -> "${seconds / Timeframe.MINUTE}m"
}

/** Starred intervals inline plus a dropdown with second / minute / hour / day presets, favourites and custom intervals. */
@Composable
internal fun IntervalControl(timeframe: Timeframe, onTimeframe: (Timeframe) -> Unit, intervals: IntervalOptions, toolbarScrolls: Boolean = false, phoneWheel: Boolean = false) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val type = MaterialTheme.typography
    var expanded by remember { mutableStateOf(false) }
    var showRanges by remember { mutableStateOf(false) }
    val range = intervals.range
    Box(Modifier.guideAnchor(GuideTarget.INTERVAL)) {
        if (phoneWheel) {
            ToolbarPill(Modifier.height(32.dp).testTag("interval-menu")) {
                PhoneIntervalPicker(timeframe, range?.ticks, intervals, onTimeframe, inline = false)
            }
        } else {
            ChartControlFrame(Modifier.testTag("interval-frame")) {
                Row(Modifier.padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    val segments: @Composable () -> Unit = {
                        range?.ticks?.let { ticks ->
                            PillSegment("${ticks}r", true, Modifier.testTag("range-interval-active")) {
                                showRanges = true
                                expanded = true
                            }
                        }
                        // The starred time intervals keep their order; an unstarred active interval follows them.
                        val shown = if (timeframe in intervals.favorites) intervals.favorites else intervals.favorites + timeframe
                        shown.forEach { frame ->
                            PillSegment(frame.shortLabel, frame == timeframe && range?.ticks == null, Modifier.testTag("interval-inline-${frame.id}")) { onTimeframe(frame) }
                        }
                        range?.let {
                            PillSegment("Range", false, Modifier.testTag("range-inline-menu")) {
                                showRanges = true
                                expanded = true
                            }
                        }
                    }
                    if (range != null && !toolbarScrolls) {
                        // Keep the menu reachable even when many favorites need horizontal scrolling.
                        Row(Modifier.widthIn(max = 440.dp).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                            segments()
                        }
                    } else {
                        segments()
                    }
                    Box(Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { expanded = true }
                        .semantics { contentDescription = language.render("选择图表周期") }.testTag("interval-menu").padding(horizontal = 4.dp, vertical = 4.dp)) {
                        Icon(AppIcons.ExpandMore, contentDescription = null, Modifier.size(18.dp), tint = colors.Muted)
                    }
                }
            }
        }
        if (phoneWheel) return@Box
        ChartToolMenu(expanded, { expanded = false }, "周期", WorkspaceIcons.period, Modifier.widthIn(min = 252.dp)) {
            if (range != null) {
                SegmentedChoice(listOf(false, true), showRanges, { if (it) "Range" else "时间" },
                    { if (it) "interval-group-range" else "interval-group-time" }, { showRanges = it },
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), height = 32.dp)
            }
            if (range != null && showRanges) {
                RangeIntervalSection(range) { expanded = false }
            } else {
                CustomIntervalRow { frame -> intervals.onAddCustom(frame); onTimeframe(frame); expanded = false }
                val listed = (Timeframe.presets + intervals.custom + intervals.favorites + timeframe).distinct().sortedBy { it.seconds }
                // Grouped by unit like TradingView. An interval that is not a whole number of minutes counts as seconds whatever its length.
                listOf<Pair<String, (Timeframe) -> Boolean>>(
                    "秒" to { it.isSeconds },
                    "分钟" to { !it.isSeconds && it.seconds < Timeframe.HOUR },
                    "小时" to { !it.isSeconds && it.seconds in Timeframe.HOUR until Timeframe.DAY },
                    "天" to { !it.isSeconds && it.seconds >= Timeframe.DAY },
                ).forEach { (title, belongs) ->
                    val members = listed.filter(belongs)
                    if (members.isEmpty()) return@forEach
                    Text(title, Modifier.padding(start = 12.dp, top = 8.dp, bottom = 4.dp), style = type.labelMedium, color = colors.Muted)
                    members.forEach { frame ->
                        val starred = frame in intervals.favorites
                        val current = frame == timeframe && range?.ticks == null
                        ChartToolItem(
                            text = { Text(frame.label, style = if (current) type.titleSmall else type.bodyMedium, color = if (current) colors.Accent else colors.Ink) },
                            onClick = { expanded = false; onTimeframe(frame) },
                            trailingIcon = {
                                ActionIcon(if (starred) AppIcons.Star else AppIcons.StarBorder, if (starred) "取消收藏 ${frame.label}" else "收藏 ${frame.label}",
                                    "interval-favorite-${frame.id}", tint = if (starred) colors.Accent else colors.Muted) { intervals.onToggleFavorite(frame) }
                            },
                            modifier = Modifier.testTag("interval-option-${frame.id}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun CustomIntervalRow(onAdd: (Timeframe) -> Unit) {
    val type = MaterialTheme.typography
    var count by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf(Timeframe.MINUTE) }
    val candidate = count.toIntOrNull()?.let { Timeframe.of(it, unit) }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("添加自定义周期", style = type.labelMedium, color = TradingColors.Muted)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MenuTextField(count, { if (it.length <= 4 && it.all(Char::isDigit)) count = it }, "数量", "interval-custom-count", Modifier.weight(1f))
            TextButton({ candidate?.let(onAdd) }, Modifier.testTag("interval-custom-add"), enabled = candidate != null) { Text("添加") }
        }
        SegmentedChoice(listOf(1, Timeframe.MINUTE, Timeframe.HOUR, Timeframe.DAY), unit,
            { when (it) { 1 -> "秒"; Timeframe.MINUTE -> "分钟"; Timeframe.HOUR -> "小时"; else -> "天" } }, { "interval-custom-unit-$it" },
            { unit = it }, Modifier.fillMaxWidth(), height = 32.dp)
    }
}

/**
 * Zoom and scroll controls floating above the time axis; [compact] keeps zoom and reset, since phones pan by dragging.
 * [locked] adds the lock button, lit while the chart is locked (the wheel then moves it through time); null leaves it out.
 */
@Composable
internal fun ChartNavigation(
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onEarlier: () -> Unit,
    onLater: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    resetOnly: Boolean = false,
    locked: Boolean? = null,
    onLocked: () -> Unit = {},
) {
    val language = LocalLanguage.current
    val button = Modifier.size(if (resetOnly) 48.dp else 36.dp)
    ToolbarPill(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!resetOnly) {
                ActionIcon(AppIcons.ZoomIn, "放大图表", "chart-zoom-in", button, iconSize = 20.dp, onClick = onZoomIn)
                ActionIcon(AppIcons.ZoomOut, "缩小图表", "chart-zoom-out", button, iconSize = 20.dp, onClick = onZoomOut)
            }
            if (!compact && !resetOnly) {
                ActionIcon(AppIcons.ChevronLeft, "较早", "chart-earlier", button, iconSize = 20.dp, onClick = onEarlier)
                ActionIcon(AppIcons.ChevronRight, "较新", "chart-later", button, iconSize = 20.dp, onClick = onLater)
            }
            ActionIcon(AppIcons.RestartAlt, "重置视图", "chart-reset", button, iconSize = 20.dp, onClick = onReset)
            if (locked != null && !resetOnly) ActionIcon(if (locked) AppIcons.Lock else AppIcons.LockOpen,
                if (locked) "已锁定：滚轮前后移动图表，点按解锁" else "锁定图表：滚轮改为前后移动", "chart-lock",
                button.semantics { stateDescription = language.render(if (locked) "已锁定" else "未锁定") }, iconSize = 20.dp,
                tint = if (locked) TradingColors.Accent else Color.Unspecified, onClick = onLocked)
        }
    }
}

/** A narrow halo follows the glyphs without covering the chart between labels. */
@Composable
internal fun TextStyle.onChart(): TextStyle {
    val background = TradingColors.Chart
    val radius = with(LocalDensity.current) { 1.2.dp.toPx() }
    return remember(this, background, radius) { copy(shadow = Shadow(background, blurRadius = radius)) }
}

/**
 * Legend in the top-left corner of the plot: instrument title, hovered-bar OHLC and change, Bid/Ask trade buttons with
 * the spread, volume, and a collapse toggle. The transparent legend takes no pointer input, so panning that starts over
 * its text still reaches the chart; only the buttons consume clicks. [compact] (phones) leaves the trade buttons to the
 * order bar below the chart and folds the volume into the OHLC line. [keysHint] is the line about the trading keys while
 * keyboard trading is on, highlighted while they are live ([keysLive]); it stays when the legend is folded, because a
 * key press can trade whether the legend is open or not.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChartLegend(
    instrument: Instrument,
    timeframe: Timeframe,
    bar: Candle?,
    previous: Candle?,
    quote: Quote?,
    connected: Boolean,
    collapsed: Boolean,
    onToggleCollapsed: () -> Unit,
    onSide: (Side) -> Unit,
    readout: String? = null,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    marketState: MarketSessionState = MarketSessionState.WAITING,
    keysHint: String? = null,
    keysLive: Boolean = false,
    zoneId: String = "Asia/Shanghai",
    rangeTicks: Int? = null,
    calendarContext: com.unitrading.ui.CalendarContext? = null,
) {
    val language = LocalLanguage.current
    val colors = TradingColors
    val titleStyle = MaterialTheme.typography.labelMedium.onChart()
    val readoutStyle = MaterialTheme.typography.labelSmall.onChart()
    @Composable
    fun Figure(label: String, value: String, color: Color) = Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = readoutStyle, color = colors.Muted)
        Text(value, style = readoutStyle, color = color)
    }
    Column(modifier
        .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp).testTag("chart-legend"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${instrument.name} · ${rangeTicks?.let { "${it}r" } ?: timeframe.label} · ${instrument.category}", Modifier.weight(1f, fill = false), style = titleStyle, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            StatusDot(if (connected) colors.Profit else colors.Loss, Modifier.semantics { contentDescription = language.render(if (connected) "行情已连接" else "行情未连接") })
            MarketSessionBadge(marketState, instrument, calendarContext, zoneId)
            ActionIcon(if (collapsed) AppIcons.ExpandMore else AppIcons.ExpandLess, if (collapsed) "展开图例" else "收起图例", "legend-toggle", Modifier.size(28.dp), tint = colors.Muted, iconSize = 20.dp, onClick = onToggleCollapsed)
        }
        // A line drag's estimate shows even when the legend is folded: it is the only live feedback until the drag ends.
        if (readout != null) Text(readout, Modifier.testTag("chart-readout"), style = readoutStyle)
        if (keysHint != null) Text(keysHint, Modifier.padding(end = 4.dp).testTag("trading-keys-hint"), style = readoutStyle, color = if (keysLive) colors.Accent else colors.Muted)
        if (!collapsed) {
            if (readout == null && bar != null) {
                val tone = if (bar.close >= bar.open) colors.UpText else colors.DownText
                val change = barChange(bar, previous)
                FlowRow(Modifier.testTag("chart-readout").padding(end = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf("开" to bar.open, "高" to bar.high, "低" to bar.low, "收" to bar.close).forEach { (label, value) -> Figure(label, instrument.formatPrice(value), tone) }
                    Text(change.label(instrument), style = readoutStyle, color = if (change.diff >= 0) colors.UpText else colors.DownText)
                    Figure("量", formatVolume(bar.volume), colors.Ink)
                    val barTime = if (rangeTicks != null) rangeDateTime(bar.timeMs, zoneId) else chartBarDateTime(bar.timeMs, timeframe, zoneId)
                    Text(barTime, Modifier.testTag("legend-bar-time"), style = readoutStyle, color = colors.Muted)
                }
            }
            if (!compact) Row(Modifier.padding(top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TradeButton(Side.SELL, quote?.let { instrument.formatPrice(it.bid) } ?: "—", colors.DownText, Modifier.testTag("legend-sell")) { onSide(Side.SELL) }
                Text(quote?.let { instrument.formatPrice(it.ask - it.bid) } ?: "—", style = readoutStyle, color = colors.Muted)
                TradeButton(Side.BUY, quote?.let { instrument.formatPrice(it.ask) } ?: "—", colors.UpText, Modifier.testTag("legend-buy")) { onSide(Side.BUY) }
            }
        }
    }
}

/** Match the unselected toolbar chips. Floating pan controls keep their raised surface. */
@Composable
internal fun ChartControlFrame(modifier: Modifier, content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val height = if (com.unitrading.ui.desktopReview) com.unitrading.ui.LocalDesktopUi.current.fieldDp.dp else 32.dp
    Surface(modifier.height(height), shape = MaterialTheme.shapes.small,
        color = com.unitrading.ui.toolbarSurface(scheme.surfaceContainerHigh.copy(alpha = .94f)),
        border = BorderStroke(1.dp, scheme.outlineVariant), content = content)
}

/** Grouped controls on a chip-like surface. */
@Composable
private fun ToolbarPill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(modifier, shape = MaterialTheme.shapes.small, color = scheme.surfaceContainerHigh.copy(alpha = .94f), border = BorderStroke(1.dp, scheme.outlineVariant), content = content)
}

@Composable
private fun PillSegment(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier.fillMaxHeight().clip(RoundedCornerShape(4.dp))
        .background(if (selected) TradingColors.Selection else Color.Transparent)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) TradingColors.Accent else scheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
internal fun MenuTextField(value: String, onValue: (String) -> Unit, placeholder: String, tag: String, modifier: Modifier = Modifier) {
    val colors = TradingColors
    val scheme = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    BasicTextField(
        value, onValue, modifier.testTag(tag), singleLine = true,
        textStyle = TextStyle(color = colors.Ink).merge(style), cursorBrush = SolidColor(colors.Accent),
        decorationBox = { inner ->
            Box(Modifier.heightIn(min = 40.dp).background(scheme.surfaceContainerHighest, MaterialTheme.shapes.small).border(1.dp, scheme.outlineVariant, MaterialTheme.shapes.small)
                .padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(placeholder, style = style, color = colors.Muted)
                inner()
            }
        },
    )
}

/** Bid or Ask price over its side; picks the order side and never submits an order by itself. */
@Composable
internal fun TradeButton(side: Side, price: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    Column(
        modifier.clip(shape).background(TradingColors.Surface).background(color.copy(alpha = .14f))
            .border(1.dp, color.copy(alpha = .6f), shape)
            .clickable(role = Role.Button, onClick = onClick).widthIn(min = 84.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(price, style = MaterialTheme.typography.titleSmall, color = color)
        Text(side.label(), style = MaterialTheme.typography.labelSmall, color = color)
    }
}
