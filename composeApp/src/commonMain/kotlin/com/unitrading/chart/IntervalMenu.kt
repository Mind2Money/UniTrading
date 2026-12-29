package com.unitrading.chart

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unitrading.app.ChartPreferences
import com.unitrading.broker.Instrument
import com.unitrading.broker.MAX_RANGE_TICKS
import com.unitrading.broker.Timeframe
import com.unitrading.broker.formatFixed
import com.unitrading.ui.*
import com.unitrading.ui.LocalizedText as Text

private val tile = RoundedCornerShape(8.dp)

@Composable
internal fun IntervalMenu(
    frame: Timeframe, intervals: IntervalOptions, instrument: Instrument?, showRanges: Boolean,
    show: (Boolean) -> Unit, close: () -> Unit, select: (Timeframe) -> Unit,
) {
    val colors = TradingColors
    val options = intervals.range
    val range = options?.takeIf { showRanges }
    var favoritesOnly by remember { mutableStateOf(false) }
    val width = Modifier.width(384.dp).testTag("interval-picker")
    ChartOrderMenu(close, if (LocalTabletWorkspace.current) width.heightIn(max = tabletMenuHeight()) else width, false) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(reviewText("图表周期", "Interval"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = colors.Ink)
                Spacer(Modifier.width(9.dp))
                Text(options?.ticks?.let { "${it}r" } ?: frame.label,
                    Modifier.widthIn(max = 94.dp).background(colors.Selection, tile).padding(horizontal = 7.dp, vertical = 3.dp),
                    color = colors.Accent, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.weight(1f))
                val filter = range == null && favoritesOnly
                Row(Modifier.clip(tile).then(if (filter) Modifier.background(colors.Selection) else Modifier)
                    .testTag(if (range != null) "range-diagnostics" else "interval-filter")
                    .clickable(role = Role.Button) {
                        if (range != null) { close(); range.onDiagnostics() } else favoritesOnly = !favoritesOnly
                    }.padding(6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(if (range != null) AppIcons.TrendingUp else AppIcons.Star, null, Modifier.size(16.dp), tint = colors.Accent)
                    Text(if (range != null) reviewText("行情诊断", "Diagnostics")
                        else reviewText("收藏", "Favorites") + " ${intervals.favorites.size}/${ChartPreferences.MAX_FAVORITES}",
                        color = if (filter) colors.Accent else colors.Muted, style = MaterialTheme.typography.labelMedium)
                }
                ActionIcon(AppIcons.Close, "关闭", "interval-dismiss", Modifier.size(28.dp), iconSize = 16.dp, onClick = close)
            }
            if (options != null) Row(Modifier.fillMaxWidth().background(colors.Shell, tile).padding(3.dp)) {
                for (isRange in listOf(false, true)) {
                    val active = isRange == showRanges
                    val tint = if (active) colors.Accent else colors.Muted
                    Row(Modifier.weight(1f).height(34.dp).clip(tile)
                        .then(if (active) Modifier.background(colors.Surface).border(1.dp, colors.Border, tile) else Modifier)
                        .selectable(active, role = Role.Tab) { show(isRange) }
                        .testTag(if (isRange) "interval-group-range" else "interval-group-time"),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (isRange) AppIcons.Candlestick else WorkspaceIcons.period, null, Modifier.size(16.dp), tint)
                        Text(if (isRange) "Range K" else reviewText("时间", "Time"), style = MaterialTheme.typography.labelLarge, color = tint)
                    }
                }
            }
            if (range != null) RangeIntervals(range, instrument, close)
            else TimeIntervals(frame, intervals, favoritesOnly) { close(); select(it) }
        }
    }
}

@Composable
private fun <T> IntervalGrid(title: String, items: List<T>, columns: Int, note: String = "", cell: @Composable (T) -> Unit) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = TradingColors.Muted, style = MaterialTheme.typography.labelMedium)
            if (note.isNotEmpty()) Text(note, color = TradingColors.Muted, style = MaterialTheme.typography.bodySmall)
        }
        items.chunked(columns).forEach { cells ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                cells.forEach { Box(Modifier.weight(1f)) { cell(it) } }
                repeat(columns - cells.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Modifier.intervalTile(active: Boolean): Modifier {
    val colors = TradingColors
    return clip(tile).background(if (active) colors.Selection else colors.Raised)
        .border(1.dp, if (active) colors.Accent else colors.Border, tile)
}

@Composable
private fun TimeIntervals(frame: Timeframe, intervals: IntervalOptions, favoritesOnly: Boolean, select: (Timeframe) -> Unit) {
    val colors = TradingColors
    val favorites = intervals.favorites
    val presets = Timeframe.presets
    val cell: @Composable (Timeframe) -> Unit = { item ->
        val current = intervals.range?.ticks == null && item == frame
        val starred = item in favorites
        Row(Modifier.fillMaxWidth().height(36.dp).intervalTile(current), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).fillMaxHeight().testTag("interval-option-${item.id}")
                .selectable(current, role = Role.Button) { select(item) }, contentAlignment = Alignment.Center) {
                Text(if (item == Timeframe.D1 || item == Timeframe.W1) "1${item.shortLabel}" else item.shortLabel, maxLines = 1,
                    color = if (current) colors.Accent else colors.Ink, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (current) FontWeight.Bold else FontWeight.Normal)
            }
            ActionIcon(if (starred) AppIcons.Star else AppIcons.StarBorder,
                if (starred) "取消收藏 ${item.label}" else "收藏 ${item.label}", "interval-favorite-${item.id}",
                Modifier.width(27.dp).fillMaxHeight(), iconSize = 16.dp, tint = if (starred) colors.Accent else colors.Muted.copy(alpha = .65f)) {
                intervals.onToggleFavorite(item)
            }
        }
    }
    if (favoritesOnly) {
        IntervalGrid(reviewText("已收藏", "Favorites"), favorites, 4, cell = cell)
        if (favorites.isEmpty()) Text(reviewText("暂无收藏，再次点击星标查看全部周期。", "No favorites. Click the star again to show all."),
            color = colors.Muted, style = MaterialTheme.typography.bodySmall)
    } else {
        IntervalGrid("秒", presets.filter { it.isSeconds }, 5, cell = cell)
        IntervalGrid("分钟", presets.filter { it.seconds in Timeframe.MINUTE until Timeframe.HOUR }, 4, cell = cell)
        IntervalGrid(reviewText("小时、日线与周线", "Hours, days and weeks"), presets.filter { it.seconds >= Timeframe.HOUR }, 5, cell = cell)
        val extra = (intervals.custom + favorites + frame).distinct().filterNot { it in presets }.sortedBy { it.seconds }
        IntervalGrid(reviewText("已添加", "Custom"), extra, 3, cell = cell)
    }
    var input by remember { mutableStateOf("") }
    var unit by remember { mutableStateOf(Timeframe.MINUTE) }
    val value = input.toIntOrNull()?.let { Timeframe.of(it, unit) }
    IntervalInput(reviewText("自定义周期", "Custom interval"), input, { input = it }, false, value != null,
        { value?.let { intervals.onAddCustom(it); select(it) } }) {
        var open by remember { mutableStateOf(false) }
        val units = mapOf(1 to "秒", Timeframe.MINUTE to "分钟", Timeframe.HOUR to "小时", Timeframe.DAY to "天")
        Box {
            Row(Modifier.clip(tile).border(1.dp, colors.Border, tile).height(36.dp).testTag("interval-custom-unit")
                .clickable { open = true }.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(units.getValue(unit), color = colors.Ink, style = MaterialTheme.typography.bodySmall)
                Icon(AppIcons.ExpandMore, null, Modifier.padding(start = 8.dp).size(15.dp), colors.Muted)
            }
            WorkspaceDropdown(open, { open = false }, containerColor = colors.Surface) {
                units.forEach { (seconds, name) ->
                    WorkspaceMenuItem({ Text(name) }, { unit = seconds; open = false }, Modifier.testTag("interval-custom-unit-$seconds"), checked = unit == seconds)
                }
            }
        }
    }
}

@Composable
private fun IntervalInput(title: String, input: String, change: (String) -> Unit, range: Boolean, valid: Boolean,
    apply: () -> Unit, fieldModifier: Modifier = Modifier, extra: @Composable () -> Unit = {}) {
    val colors = TradingColors
    val invalid = !valid && input.isNotEmpty()
    HorizontalDivider(color = colors.Border)
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = colors.Muted, style = MaterialTheme.typography.labelMedium)
            if (invalid) Text(if (range) "1 – $MAX_RANGE_TICKS" else reviewText("1 秒至 366 天", "1 s to 366 days"),
                color = colors.Loss, style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(input, { if (it.length <= (if (range) 5 else 4) && it.all { ch -> ch in '0'..'9' }) change(it) },
                Modifier.weight(1f).then(fieldModifier).testTag(if (range) "range-custom-ticks" else "interval-custom-count"),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.Ink), cursorBrush = SolidColor(colors.Accent),
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) apply() }),
                decorationBox = { inner ->
                    Row(Modifier.height(36.dp).border(1.dp, if (invalid) colors.Loss else colors.Border, tile).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            if (input.isEmpty()) Text(if (range) reviewText("输入跳数", "Ticks") else reviewText("输入数量", "Count"),
                                style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                            inner()
                        }
                        if (range) Text(reviewText("跳", "ticks"), color = colors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                })
            extra()
            Box(Modifier.width(70.dp).height(36.dp).clip(tile).background(if (valid) colors.Accent else colors.Selection)
                .testTag(if (range) "range-apply-custom" else "interval-custom-add")
                .clickable(enabled = valid, role = Role.Button, onClick = apply), contentAlignment = Alignment.Center) {
                Text("应用", style = MaterialTheme.typography.labelLarge, color = if (valid) colors.Surface else colors.Accent.copy(.68f))
            }
        }
    }
}

// Keep the broker's integer price scale. A chart may display fewer decimals than a single tick requires.
internal fun rangeDistance(instrument: Instrument?, ticks: Int): String? {
    if (instrument == null || ticks !in 1..MAX_RANGE_TICKS || instrument.priceDecimals !in 0..8 ||
        instrument.tickSize !in 1..Long.MAX_VALUE / ticks) return null
    val value = formatFixed(instrument.tickSize * ticks, instrument.priceDecimals)
    val precision = instrument.displayPriceDecimals.coerceIn(0, instrument.priceDecimals)
    if (precision == instrument.priceDecimals) return value
    val whole = value.substringBefore('.')
    val fraction = value.substringAfter('.').trimEnd('0').padEnd(precision, '0')
    return if (fraction.isEmpty()) whole else "$whole.$fraction"
}

@Composable
private fun RangeIntervals(options: RangeIntervalOptions, instrument: Instrument?, close: () -> Unit) {
    val colors = TradingColors
    var input by remember(options.ticks) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val value = input.toIntOrNull()?.takeIf { it in 1..MAX_RANGE_TICKS }
    fun select(ticks: Int) { close(); options.onSelect(ticks) }
    val unit = reviewText("点", "pts")
    val ticks = value ?: options.ticks ?: 100
    val tick = rangeDistance(instrument, 1)
    val distance = rangeDistance(instrument, ticks)
    Row(Modifier.fillMaxWidth().background(colors.Selection.copy(alpha = .65f), tile).padding(start = 14.dp)
        .heightIn(min = 104.dp).testTag("range-conversion"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1.35f).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(listOfNotNull(instrument?.symbol, tick?.let { reviewText("每跳 $it 点", "$it pts/tick") }).joinToString("  ·  "),
                style = MaterialTheme.typography.bodySmall, color = colors.Muted)
            Text("${ticks}r" + if (distance != null) "  =  $distance $unit" else reviewText("  ·  $ticks 跳", "  ·  $ticks ticks"),
                color = colors.Accent, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (value != null || options.ticks == null) Text(reviewText("试算", "Preview"), color = colors.Muted, style = MaterialTheme.typography.labelSmall)
        }
        RangeIllustration(Modifier.weight(1f).height(104.dp))
    }
    val presets = ChartPreferences.RANGE_PRESETS
    val values = (presets + options.custom + listOfNotNull(options.ticks)).distinct().sorted()
    IntervalGrid<Int?>(reviewText("Range 档位", "Range presets"), values + listOf(null), 3, reviewText("1r = 1 跳", "1r = 1 tick")) { count ->
        val active = count != null && count == options.ticks
        val removable = count != null && count in options.custom && count !in presets
        Box(Modifier.fillMaxWidth().height(64.dp).intervalTile(active)) {
            if (count == null) {
                Column(Modifier.fillMaxSize().testTag("range-focus-custom").clickable { focus.requestFocus() },
                    verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(AppIcons.Add, null, Modifier.size(18.dp), tint = colors.Accent)
                    Text("自定义", style = MaterialTheme.typography.bodySmall, color = colors.Accent)
                }
            } else {
                Column(Modifier.fillMaxSize().testTag("range-option-$count").selectable(active, role = Role.Button) { select(count) },
                    verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${count}r", color = if (active) colors.Accent else colors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    rangeDistance(instrument, count)?.let { Text("$it $unit", style = MaterialTheme.typography.bodySmall, color = if (active) colors.Accent else colors.Muted) }
                }
                if (removable) ActionIcon(AppIcons.Close, "移除", "range-remove-$count", Modifier.align(Alignment.TopEnd).size(24.dp),
                    iconSize = 14.dp, tint = colors.Muted) { options.onRemove(count) }
                else if (active) Icon(AppIcons.Check, null, Modifier.align(Alignment.TopEnd).padding(5.dp).size(14.dp), colors.Accent)
            }
        }
    }
    IntervalInput(reviewText("自定义 Range", "Custom range"), input, { input = it }, true, value != null,
        { value?.let(::select) }, Modifier.focusRequester(focus))
}

@Composable
private fun RangeIllustration(modifier: Modifier) {
    val ink = TradingColors.Accent
    Canvas(modifier) {
        val dx = size.width / 10f
        val dy = size.height / 10f
        for (i in 1..9) {
            drawLine(ink.copy(.06f), Offset(i * dx, 0f), Offset(i * dx, size.height))
            drawLine(ink.copy(.06f), Offset.Zero.copy(y = i * dy), Offset(size.width, i * dy))
        }
        listOf(6, 5, 6, 4, 5, 3, 2).forEachIndexed { i, y ->
            val x = (i + .6f) * dx
            val color = ink.copy(.25f + i * .12f)
            drawLine(color, Offset(x, (y - .6f) * dy), Offset(x, (y + 2.6f) * dy), 1.dp.toPx())
            val corner = Offset(x - dx * .29f, y * dy)
            val body = Size(dx * .58f, 2 * dy)
            if (i == 1 || i == 4) drawRect(color, corner, body, style = Stroke(1.dp.toPx()))
            else drawRect(color, corner, body)
        }
        val mid = dx * 8.5f
        val stroke = 1.4.dp.toPx()
        drawLine(ink, Offset(mid, 1.4f * dy), Offset(mid, 4.6f * dy), stroke)
        for (side in listOf(-1, 1)) {
            val y = (3 + 1.6f * side) * dy
            drawLine(ink.copy(.5f), Offset(6.9f * dx, y), Offset(9.4f * dx, y))
            for (sign in listOf(-1, 1)) drawLine(ink, Offset(mid, y), Offset(mid + dx * .28f * sign, y - side * dy * .45f), stroke)
        }
    }
}
