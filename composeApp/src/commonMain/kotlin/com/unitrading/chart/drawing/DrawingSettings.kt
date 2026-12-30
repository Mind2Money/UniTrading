package com.unitrading.chart.drawing

import com.unitrading.ui.CompactSwitch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.UiLanguage
import com.unitrading.broker.Instrument
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.ui.IndicatorVisibilityDraft
import com.unitrading.ui.IndicatorVisibilityEditor
import com.unitrading.ui.ActionIcon
import com.unitrading.ui.AppIcons
import com.unitrading.ui.ChartColorButton
import com.unitrading.ui.ChartSettingsPanel
import com.unitrading.ui.DialogActions
import com.unitrading.ui.DialogActionButton
import com.unitrading.ui.DialogCancelButton
import com.unitrading.ui.workspaceDialogs
import com.unitrading.ui.ChartSettingsSlider
import com.unitrading.ui.IndicatorValueField
import com.unitrading.ui.LineSample
import com.unitrading.ui.LocalLanguage
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.SettingsBlock
import com.unitrading.ui.StyleChoices
import com.unitrading.ui.TradingColors
import com.unitrading.ui.render
import kotlin.math.roundToInt

/** Numeric or on/off settings of a tool beyond its style and levels. */
private class ParamSpec(val key: String, val label: String, val fallback: Double, val range: ClosedFloatingPointRange<Double>? = null, val toggle: Boolean = false)

/** The params the settings dialog sets for [tool], which its saved default keeps; any other param belongs to one drawing. */
internal fun settingParams(tool: DrawingTool): Set<String> {
    if (tool.lineCaption) return setOf(CAPTION_GAP)
    return paramSpecs(tool).map { it.key }.toSet() + when (tool) {
        DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION -> setOf("accountSize", "riskPercent")
        DrawingTool.BARS_PATTERN -> setOf("mode")
        DrawingTool.ELLIOTT_IMPULSE, DrawingTool.ELLIOTT_CORRECTION, DrawingTool.ELLIOTT_TRIANGLE,
        DrawingTool.ELLIOTT_DOUBLE, DrawingTool.ELLIOTT_TRIPLE -> setOf("degree")
        else -> emptySet()
    }
}

private fun paramSpecs(tool: DrawingTool): List<ParamSpec> = when (tool) {
    DrawingTool.REGRESSION_TREND -> listOf(ParamSpec("upper", "上偏差", 2.0, .0..10.0), ParamSpec("lower", "下偏差", 2.0, .0..10.0))
    DrawingTool.GHOST_FEED -> listOf(ParamSpec("averageHl", "平均振幅（跳）", 20.0, 1.0..10000.0), ParamSpec("variance", "波动", 50.0, .0..100.0))
    DrawingTool.FIXED_RANGE_VOLUME_PROFILE, DrawingTool.ANCHORED_VOLUME_PROFILE -> listOf(ParamSpec("rows", "行数", 24.0, 4.0..200.0), ParamSpec("valueArea", "价值区 %", 70.0, 10.0..100.0), ParamSpec("widthPercent", "宽度 %", 30.0, 5.0..100.0))
    DrawingTool.ANCHORED_VWAP -> listOf(ParamSpec("band1", "波段倍数 1", 1.0, .0..10.0), ParamSpec("band2", "波段倍数 2", .0, .0..10.0), ParamSpec("band3", "波段倍数 3", .0, .0..10.0))
    DrawingTool.BARS_PATTERN -> listOf(ParamSpec("mirrored", "水平镜像", .0, toggle = true), ParamSpec("flipped", "上下翻转", .0, toggle = true))
    DrawingTool.FIB_SPEED_ARCS -> listOf(ParamSpec("fullCircles", "完整圆", .0, toggle = true))
    DrawingTool.FIB_SPIRAL -> listOf(ParamSpec("counterclockwise", "逆时针", .0, toggle = true))
    DrawingTool.GANN_BOX -> listOf(ParamSpec("showFans", "显示角度线", .0, toggle = true))
    DrawingTool.POLYLINE -> listOf(ParamSpec("closed", "闭合", .0, toggle = true))
    else -> emptyList()
}

private val BARS_MODES = listOf("K线", "开盘价", "最高价", "最低价", "收盘价", "中间价")

@Composable
private fun SwitchRow(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        CompactSwitch(checked, onChange, Modifier.testTag(tag))
    }
}

@Composable
private fun LineEditor(style: DrawingStyle, onChange: (DrawingStyle) -> Unit) {
    val language = LocalLanguage.current
    val colors = TradingColors
    SettingsBlock {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("线条", style = MaterialTheme.typography.titleSmall, color = colors.Ink)
            LineSample(Modifier.weight(1f), IndicatorLinePattern.valueOf(style.dash.name), colorOf(style.color),
                style.width.roundToInt())
            ChartColorButton("线条颜色", style.color, "settings-color", showHex = true) { onChange(style.copy(color = it)) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 396.dp * LocalDensity.current.fontScale
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StyleChoices("线宽", listOf(1, 2, 3, 4), style.width.roundToInt(), true, "settings-width",
                    { language.render("线宽") + " $it px" }, { onChange(style.copy(width = it.toFloat())) }) { n, color ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (wide) LineSample(Modifier.width(28.dp), IndicatorLinePattern.SOLID, color, n)
                        Text("$n px", color = color, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
                StyleChoices("线型", DrawingDash.entries, style.dash, true, "settings-dash",
                    { language.render(it.label) }, { onChange(style.copy(dash = it)) }) { dash, color ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        LineSample(Modifier.width(if (wide) 44.dp else 36.dp), IndicatorLinePattern.valueOf(dash.name), color, 2)
                        if (wide) Text(dash.label, color = color, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun LevelsEditor(title: String, levels: List<DrawingLevel>, tag: String, onChange: (List<DrawingLevel>) -> Unit) {
    if (levels.isEmpty()) return
    SettingsBlock(title) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (maxWidth >= 440.dp * LocalDensity.current.fontScale && levels.none { it.value2 != null }) 2 else 1
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (start in levels.indices step columns) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        repeat(columns) { column ->
                            val index = start + column
                            val level = levels.getOrNull(index)
                            if (level == null) Spacer(Modifier.weight(1f))
                            else Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                fun edit(next: DrawingLevel) = onChange(levels.mapIndexed { i, old -> if (i == index) next else old })
                                Checkbox(level.visible, { edit(level.copy(visible = it)) },
                                    Modifier.size(36.dp).testTag("$tag-visible-$index"))
                                var value by remember(tag, index, levels.size) { mutableStateOf(formatRatio(level.value).replace('−', '-')) }
                                IndicatorValueField(value, { text ->
                                    value = text
                                    text.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { edit(level.copy(value = it)) }
                                }, "$title " + (index + 1), Modifier.weight(1f).testTag("$tag-value-$index"),
                                    keyboardType = KeyboardType.Decimal, invalid = value.toDoubleOrNull()?.isFinite() != true)
                                level.value2?.let { Text("/ " + formatRatio(it), style = MaterialTheme.typography.bodySmall) }
                                ChartColorButton("层级颜色", level.color, "$tag-color-$index") { edit(level.copy(color = it)) }
                                ActionIcon(AppIcons.Delete, "移除层级", "$tag-remove-$index", Modifier.size(32.dp),
                                    iconSize = 17.dp, tint = TradingColors.Muted) {
                                    onChange(levels.filterIndexed { i, _ -> i != index })
                                }
                            }
                        }
                    }
                }
            }
        }
        TextButton({ onChange(levels + DrawingLevel(levels.maxOf { it.value } + .5, "#2962FF")) },
            Modifier.testTag("$tag-add")) {
            Icon(AppIcons.Add, null, Modifier.size(18.dp))
            Text("添加层级")
        }
    }
}

@Composable
private fun ParameterFields(d: Drawing, specs: List<ParamSpec>, onChange: (Drawing) -> Unit) {
    val numeric = specs.filterNot { it.toggle }
    if (numeric.isEmpty()) return
    SettingsBlock("绘图参数") {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val count = if (maxWidth >= 144.dp * numeric.size * LocalDensity.current.fontScale) numeric.size else 1
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                numeric.chunked(count).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { spec ->
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(spec.label, style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                                var text by remember(spec.key) { mutableStateOf(formatRatio(d.param(spec.key, spec.fallback), 4).replace('−', '-')) }
                                fun parse(value: String) = value.toDoubleOrNull()?.takeIf { spec.range == null || it in spec.range }
                                IndicatorValueField(text, { value ->
                                    text = value
                                    parse(value)?.let { onChange(d.copy(params = d.params + (spec.key to it))) }
                                }, spec.label, Modifier.fillMaxWidth().testTag("settings-param-" + spec.key),
                                    invalid = parse(text) == null, keyboardType = KeyboardType.Decimal)
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class Toggle(val label: String, val tag: String, val checked: Boolean, val set: (Boolean) -> Unit)

@Composable
private fun ToggleGrid(items: List<Toggle>) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 428.dp * LocalDensity.current.fontScale && items.size > 1) 2 else 1
        Column {
            items.chunked(columns).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    pair.forEach { item ->
                        Box(Modifier.weight(1f)) { SwitchRow(item.label, item.checked, item.tag, item.set) }
                    }
                    if (pair.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StyleTab(d: Drawing, change: (Drawing) -> Unit) {
    fun style(transform: DrawingStyle.() -> DrawingStyle) = change(d.copy(style = d.style.transform()))
    val tool = d.tool
    val specs = remember(tool) { paramSpecs(tool) }
    LineEditor(d.style) { next -> change(d.copy(style = if (tool.isTextBlock) next.copy(textBorder = true) else next)) }
    if (tool.isTextBlock) {
        val en = LocalLanguage.current == UiLanguage.ENGLISH
        SettingsBlock {
            SwitchRow(if (en) "Border" else "边框", d.style.textBorder, "settings-text-border") {
                style { copy(textBorder = it) }
            }
            SwitchRow(if (en) "Fit width to text" else "宽度随文字调整", d.textWidth == null, "settings-text-auto") {
                change(d.withTextWidth(if (it) null else DEFAULT_TEXT_WIDTH))
            }
            d.textWidth?.let {
                Text(if (en) "Width  ${it.roundToInt()} dp · Drag the right handle to resize"
                    else "宽度  ${it.roundToInt()} dp · 拖动右侧方块调宽",
                    style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            }
            Text(if (en) "Enter for a new line · Ctrl+Enter or click outside to save · Esc to cancel"
                else "Enter 换行 · Ctrl+Enter 或单击框外保存 · Esc 取消",
                style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
            if (tool.screenAnchored) Text(if (en) "Stays in the same position on the chart while you pan or zoom."
                else "固定在图表可视区域，平移或缩放 K 线时保持原位。", color = TradingColors.Accent,
                style = MaterialTheme.typography.bodySmall)
        }
    }
    if (tool.isPosition) {
        PositionStyle(d, change)
        return
    }
    ParameterFields(d, specs, change)
    val options = buildList {
        if (tool.hasExtend) {
            add(Toggle("向左延伸", "settings-extend-left", d.style.extendLeft) { style { copy(extendLeft = it) } })
            add(Toggle("向右延伸", "settings-extend-right", d.style.extendRight) { style { copy(extendRight = it) } })
        }
        if (tool in setOf(DrawingTool.TREND_LINE, DrawingTool.RAY, DrawingTool.EXTENDED_LINE, DrawingTool.INFO_LINE, DrawingTool.ARROW)) {
            add(Toggle("显示统计信息", "settings-stats", d.style.showStats) { style { copy(showStats = it) } })
            add(Toggle("显示中点", "settings-middle", d.style.showMiddle) { style { copy(showMiddle = it) } })
            add(Toggle("显示价格标签", "settings-prices", d.style.showPrices) { style { copy(showPrices = it) } })
        }
        if (tool in setOf(DrawingTool.TREND_LINE, DrawingTool.ARROW, DrawingTool.PATH, DrawingTool.RAY, DrawingTool.BRUSH)) {
            add(Toggle("起点箭头", "settings-arrow-left", d.style.leftArrow) { style { copy(leftArrow = it) } })
            add(Toggle("终点箭头", "settings-arrow-right", d.style.rightArrow) { style { copy(rightArrow = it) } })
        }
        if (tool == DrawingTool.RECTANGLE) add(Toggle("中线", "settings-middle", d.style.showMiddle) { style { copy(showMiddle = it) } })
        if (d.levels.isNotEmpty()) {
            add(Toggle("显示层级比例", "settings-labels", d.style.showLabels) { style { copy(showLabels = it) } })
            add(Toggle("显示价格", "settings-prices", d.style.showPrices) { style { copy(showPrices = it) } })
            if (tool == DrawingTool.FIB_RETRACEMENT)
                add(Toggle("反转", "settings-reverse", d.style.reverse) { style { copy(reverse = it) } })
        }
        specs.filter { it.toggle }.forEach { spec ->
            add(Toggle(spec.label, "settings-param-" + spec.key, d.param(spec.key, spec.fallback) != 0.0) { on ->
                change(d.copy(params = d.params + (spec.key to if (on) 1.0 else 0.0)))
            })
        }
    }
    if (tool.hasFill || options.isNotEmpty()) SettingsBlock {
        if (tool.hasFill) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    SwitchRow("填充", d.style.fill != null, "settings-fill-on") { on ->
                        style { copy(fill = if (on) (fill ?: color) else null) }
                    }
                }
                d.style.fill?.let { fill ->
                    ChartColorButton("填充颜色", fill, "settings-fill", showHex = true, showAlpha = false) { style { copy(fill = it) } }
                }
            }
            if (d.style.fill != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("不透明度", style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
                ChartSettingsSlider(d.style.fillAlpha, { style { copy(fillAlpha = it) } }, Modifier.weight(1f).testTag("settings-fill-alpha"))
                Text((d.style.fillAlpha * 100).roundToInt().toString() + "%", style = MaterialTheme.typography.labelMedium)
            }
        }
        if (options.isNotEmpty()) ToggleGrid(options)
    }
    if (tool == DrawingTool.RECTANGLE) SettingsBlock("区域数据") {
        ToggleGrid(zoneOptions.map { (key, title) ->
            Toggle(title, "settings-zone-$key", key in d.style.zoneFields) { on ->
                style { copy(zoneFields = if (on) zoneFields + key else zoneFields - key) }
            }
        })
        Text("百分比按下沿计算，K 线数包含两个锚点，不计延伸区域。", style = MaterialTheme.typography.bodySmall,
            color = TradingColors.Muted)
    }
    val square = tool == DrawingTool.GANN_SQUARE || tool == DrawingTool.GANN_SQUARE_FIXED
    LevelsEditor(if (square) "网格" else "比例层级", d.levels, "settings-levels") { change(d.copy(levels = it)) }
    LevelsEditor(if (square) "角度线" else "时间层级", d.levels2, "settings-levels2") { change(d.copy(levels2 = it)) }
    LevelsEditor("弧线", d.levels3, "settings-levels3") { change(d.copy(levels3 = it)) }
    val mode = when {
        tool == DrawingTool.BARS_PATTERN -> "mode"
        "degree" in settingParams(tool) -> "degree"
        else -> null
    }
    if (mode != null) SettingsBlock(if (mode == "mode") "K线" else "浪级") {
        val labels = if (mode == "mode") BARS_MODES else ElliottDegree.entries.map { it.label }
        val current = d.param(mode, if (mode == "mode") 0.0 else 4.0).toInt()
        val tag = if (mode == "mode") "settings-bars-mode" else "settings-degree"
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            labels.forEachIndexed { index, name ->
                FilterChip(current == index, { change(d.copy(params = d.params + (mode to index.toDouble()))) },
                    label = { Text(name) }, modifier = Modifier.testTag("$tag-$index"))
            }
        }
    }
}

@Composable
private fun TableFields(rows: List<List<String>>, change: (List<List<String>>) -> Unit) {
    val columns = rows.firstOrNull()?.size ?: 0
    Column(Modifier.horizontalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEachIndexed { r, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEachIndexed { c, cell ->
                    OutlinedTextField(cell, { value ->
                        val next = rows.toMutableList()
                        next[r] = row.toMutableList().also { it[c] = value }
                        change(next)
                    }, Modifier.width(132.dp).testTag("table-cell-$r-$c"), maxLines = 4)
                }
            }
        }
    }
    Row {
        TextButton({ change(rows + listOf(List(columns) { "" })) }, Modifier.testTag("table-add-row"), enabled = rows.size < 20) { Text("添加行") }
        TextButton({ change(rows.dropLast(1)) }, Modifier.testTag("table-remove-row"), enabled = rows.size > 1) { Text("删除行") }
    }
    Row {
        TextButton({ change(rows.map { it + "" }) }, Modifier.testTag("table-add-column"), enabled = columns < 10) { Text("添加列") }
        TextButton({ change(rows.map { it.dropLast(1) }) }, Modifier.testTag("table-remove-column"), enabled = columns > 1) { Text("删除列") }
    }
}

@Composable
internal fun CaptionPositionGrid(selected: Int?, automatic: Boolean, gap: Int, tag: String,
                                select: (Int?) -> Unit, onGap: (Int) -> Unit) {
    val labels = listOf("左上", "上中", "右上", "左中", "居中", "右中", "左下", "下中", "右下")
    if (automatic) FilterChip(selected == null, { select(null) },
        label = { Text("自动") }, modifier = Modifier.testTag("$tag-auto"))
    for (r in 0..2) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (i in r * 3..r * 3 + 2) {
                val active = selected == i
                val tone = MaterialTheme.colorScheme
                Surface(onClick = { select(i) },
                    modifier = Modifier.weight(1f).height(34.dp).testTag("$tag-$i"),
                    shape = MaterialTheme.shapes.small, color = if (active) tone.primary else tone.surfaceVariant,
                    contentColor = if (active) tone.onPrimary else tone.onSurfaceVariant) {
                    Box(contentAlignment = Alignment.Center) { Text(labels[i], style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
    }
    if (automatic) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (LocalLanguage.current == UiLanguage.ENGLISH) "Line gap" else "文字间距")
        ChartSettingsSlider(gap / 36f, { onGap((it * 36).roundToInt()) },
            Modifier.weight(1f).testTag("$tag-gap"))
        Text("$gap dp")
    }
}

@Composable
private fun CaptionPositionOptions(d: Drawing, change: (Drawing) -> Unit) {
    val line = d.tool.lineCaption
    val selected = if (line) d.style.rayCaptionSlot else d.style.captionSlot
    fun style(transform: DrawingStyle.() -> DrawingStyle) = change(d.copy(style = d.style.transform()))
    SettingsBlock("文字位置") {
        CaptionPositionGrid(selected, line, d.captionGap, "drawing-align",
            select = { slot -> style { if (line) copy(rayCaptionSlot = slot) else copy(captionSlot = slot ?: 4) } },
            onGap = { change(d.copy(params = d.params + (CAPTION_GAP to it.toDouble()))) })
        if (line) return@SettingsBlock
        SwitchRow("自动换行", d.style.captionWrap, "settings-wrap") { style { copy(captionWrap = it) } }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("边距")
            ChartSettingsSlider(d.style.captionInset / 36f, { style { copy(captionInset = (it * 36).roundToInt()) } },
                Modifier.weight(1f).testTag("settings-caption-inset"))
            Text("${d.style.captionInset} dp")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                SwitchRow("文字背景", d.style.captionBackground != null, "settings-caption-background") { on ->
                    style { copy(captionBackground = if (on) "#E5EDF8E6" else null) }
                }
            }
            d.style.captionBackground?.let { bg ->
                ChartColorButton("文字背景颜色", bg, "settings-caption-color", showHex = true) { style { copy(captionBackground = it) } }
            }
        }
    }
}

@Composable
private fun TextTab(d: Drawing, drawings: ChartDrawings, enabled: Boolean, change: (Drawing) -> Unit) {
    fun style(transform: DrawingStyle.() -> DrawingStyle) = change(d.copy(style = d.style.transform()))
    SettingsBlock {
        if (d.tool == DrawingTool.TABLE) TableFields(d.table) { change(d.copy(table = it)) }
        else {
            CaptionTextField(d.text, "settings-text", enabled) { change(d.copy(text = it)) }
            if (enabled) CaptionTools(drawings.templates.captions, d, "settings-captions", change)
        }
        if (d.tool == DrawingTool.SIGNPOST)
            OutlinedTextField(d.glyph.orEmpty(), { change(d.copy(glyph = it.ifBlank { null })) }, Modifier.fillMaxWidth().testTag("settings-glyph"),
                shape = MaterialTheme.shapes.small, label = { Text("表情") }, singleLine = true)
        if (d.tool == DrawingTool.POST || d.tool == DrawingTool.IDEA) {
            val uriHandler = LocalUriHandler.current
            OutlinedTextField(d.link, { change(d.copy(link = it)) }, Modifier.fillMaxWidth().testTag("settings-link"),
                shape = MaterialTheme.shapes.small, label = { Text("链接") }, singleLine = true)
            if (d.link.isNotBlank()) TextButton({ runCatching { uriHandler.openUri(d.link.trim()) } },
                Modifier.testTag("drawing-open-link")) { Text("打开链接") }
        }
    }
    if (d.tool == DrawingTool.RECTANGLE || d.tool.lineCaption)
        CaptionPositionOptions(d, change)
    SettingsBlock {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("文字颜色", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            ChartColorButton("文字颜色", d.style.textColor ?: d.style.color, "settings-text-color", showHex = true) {
                style { copy(textColor = it) }
            }
        }
        if (d.tool.hasText) ParagraphControls(d.style.paragraph, "settings") { value ->
            style { copy(paragraph = value) }
        }
        StyleChoices("字号", listOf(10, 12, 14, 16, 20, 24, 28), d.style.fontSize, true, "settings-font",
            { it.toString() }, { style { copy(fontSize = it) } }) { size, color ->
            Text(size.toString(), color = color, style = MaterialTheme.typography.labelMedium)
        }
        ToggleGrid(listOf(
            Toggle("粗体", "settings-bold", d.style.bold) { style { copy(bold = it) } },
            Toggle("斜体", "settings-italic", d.style.italic) { style { copy(italic = it) } },
        ))
    }
}

@Composable
internal fun DrawingSettingsDialog(drawings: ChartDrawings, instrument: Instrument) {
    val id = drawings.settingsId ?: return
    val original = remember(id) { drawings.drawings.firstOrNull { it.id == id } } ?: return
    var d by remember(id) { mutableStateOf(original) }
    val tabs = buildList {
        if (d.tool.isPosition) add("输入")
        add("样式")
        if (d.tool.hasText || d.tool == DrawingTool.TABLE) add("文字")
        add("可见范围")
    }
    var tab by remember(id) { mutableIntStateOf(if (drawings.openVisibility) tabs.lastIndex else 0) }
    var defaultStatus by remember(id) { mutableStateOf<String?>(null) }
    var generation by remember(id) { mutableIntStateOf(0) }
    var visibility by remember(id, generation) { mutableStateOf(IndicatorVisibilityDraft.from(d.editableVisibility())) }
    var inputs by remember(id, generation) { mutableStateOf(if (d.tool.isPosition) PositionInputs.from(d, instrument) else null) }
    val readOnly = drawings.lockDrawings || drawings.drawings.firstOrNull { it.id == id }?.locked != false
    val valid = !readOnly && visibility.value() != null && (inputs == null || inputs?.resolve(d, instrument) != null)
    fun change(value: Drawing) { if (!readOnly) { d = value; drawings.preview(value) } }
    fun dismiss() { if (!readOnly) drawings.preview(original); drawings.closeSettings() }
    val language = LocalLanguage.current
    val label = language.render(d.tool.label)
    val english = language == UiLanguage.ENGLISH
    Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        ChartSettingsPanel("$label 设置", DrawingIcons.of(d.tool), "drawing-settings", 640.dp, "drawing-settings-cancel",
            ::dismiss, tabs, tab, { "drawing-settings-tab-$it" }, { tab = it }, footer = {
                defaultStatus?.let { Text(it,Modifier.testTag("settings-default-status"),
                    style = MaterialTheme.typography.bodySmall, color = TradingColors.Accent) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (readOnly) Text("已锁定 · 仅查看", color = TradingColors.Muted)
                    else DrawingTemplateMenu(drawings,d,valid,english,
                        onApply = { name, settings ->
                            change(settings.applyTo(d))
                            generation++
                            defaultStatus = if (english) "Previewing $name. Confirm to apply." else "正在预览「$name」，点确定后应用"
                        },
                        onDefault = {
                            drawings.setAsDefault(d)
                            defaultStatus = if (english) "Saved as default for new drawings of this type" else "已设为默认，之后新画的$label 将使用这些设置"
                        },
                        onReset = {
                            drawings.clearDefault(d.tool)
                            change(drawings.builtInSettings(d))
                            generation++
                            defaultStatus = if (english) "Defaults restored. Confirm to apply." else "已恢复初始默认，点确定后应用到当前图形"
                        })
                    fun applyChanges() {
                        drawings.preview(original)
                        drawings.update(d)
                        drawings.closeSettings()
                    }
                    if (workspaceDialogs) DialogActions(Modifier.weight(1f)) {
                        DialogCancelButton(::dismiss, Modifier.testTag("drawing-settings-dismiss")) { Text("取消") }
                        DialogActionButton(::applyChanges, Modifier.testTag("drawing-settings-save"), enabled = valid) { Text("确定") }
                    } else {
                        Spacer(Modifier.weight(1f))
                        OutlinedButton(::dismiss, Modifier.testTag("drawing-settings-dismiss"), shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 10.dp)) { Text("取消") }
                        Button(::applyChanges, Modifier.testTag("drawing-settings-save"), shape = MaterialTheme.shapes.small,
                            enabled = valid, contentPadding = PaddingValues(horizontal = 18.dp)) { Text("确定") }
                    }
                }
            }) { side ->
            key(id, generation, tab) {
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = side).padding(top = 4.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (tabs[tab]) {
                        "样式" -> StyleTab(d, ::change)
                        "文字" -> TextTab(d, drawings, !readOnly, ::change)
                        "输入" -> inputs?.let { current ->
                            PositionEditor(current, d, instrument) { next ->
                                inputs = next
                                next.resolve(d, instrument)?.let(::change)
                            }
                        }
                        "可见范围" -> SettingsBlock {
                            IndicatorVisibilityEditor(visibility, true) { next ->
                                visibility = next
                                next.value()?.let { change(d.withVisibility(it)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
