package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unitrading.app.*
import com.unitrading.chart.ChartMargins
import com.unitrading.chart.parseHexColor
import com.unitrading.ui.LocalizedText as Text

internal enum class AppearanceTab { LAYOUT, GLOBAL, CACHE }

/** Dialog-owned, so switching between settings or opening a sub-editor keeps the draft. */
internal class AppearanceForm(initial: ChartAppearance, visible: Boolean) {
    var tab by mutableStateOf(AppearanceTab.LAYOUT)
    var original by mutableStateOf(initial)
    var draft by mutableStateOf(initial)
    var originalHistory by mutableStateOf(visible)
    var history by mutableStateOf(visible)
    var saving by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var failed by mutableStateOf(false)
    var editDetail by mutableStateOf(false)
    var editingMargin by mutableStateOf(false)
    var reveal by mutableStateOf<String?>(null)
    var display: LayoutDisplay
        get() = draft.display
        set(next) { draft = draft.copy(display = next) }

    fun updateFromSaved(saved: ChartAppearance, visible: Boolean) {
        if (saving) return
        if (draft == original) {
            original = saved
            draft = saved
        }
        if (history == originalHistory) {
            originalHistory = visible
            history = visible
        }
    }
}

@Composable
internal fun AppearancePanel(
    modifier: Modifier, form: AppearanceForm, theme: ThemeSettings, marketTime: Long?, toolsTitle: String,
    open: (SettingsDetail) -> Unit, applyHistory: () -> Unit,
    session: @Composable () -> Unit, other: @Composable ColumnScope.() -> Unit,
) {
    val c = TradingColors
    Column(modifier.fillMaxHeight()) {
        val titles = listOf(reviewText("按布局设置", "Layout settings"), reviewText("全局设置", "Global settings"), toolsTitle)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .background(c.Shell, RoundedCornerShape(8.dp)).padding(3.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            AppearanceTab.entries.forEach { tab ->
                val chosen = form.tab == tab
                Box(Modifier.weight(1f).heightIn(min = 34.dp).clip(RoundedCornerShape(6.dp))
                    .background(if (chosen) c.Selection else Color.Transparent)
                    .testTag("appearance-tab-" + tab.name)
                    .menuFeedback(enabled = !chosen).selectable(chosen, enabled = !form.saving, role = Role.Tab) {
                        form.tab = tab
                        form.message = null
                    }.padding(horizontal = 3.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Text(titles[tab.ordinal], color = if (chosen) c.Accent else c.Muted,
                        style = MaterialTheme.typography.bodyMedium, fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        key(form.tab) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val split = maxWidth >= 560.dp && LocalDensity.current.fontScale <= 1.24f
                val tight = maxHeight < 466.dp
                val rowHeight = when {
                    !split -> 50.dp
                    tight -> 42.dp
                    maxHeight < 512.dp -> 47.dp
                    else -> 53.dp
                }
                val previewHeight = when {
                    !split -> 130.dp
                    tight -> 88.dp
                    maxHeight < 512.dp -> 110.dp
                    else -> 142.dp
                }
                val gap = if (tight) 9.dp else 14.dp
                val body = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = if (tight) 4.dp else 10.dp, bottom = 12.dp)
                if (form.tab != AppearanceTab.LAYOUT) {
                    Column(body, verticalArrangement = Arrangement.spacedBy(14.dp), content = other)
                } else {
                    val candles: @Composable () -> Unit = { CandleSection(form, theme, previewHeight, gap, tight) }
                    val prices: @Composable () -> Unit = { PriceSection(form, marketTime, rowHeight, gap, open, applyHistory, session) }
                    if (split) Row(body, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Box(Modifier.weight(1f)) { candles() }
                        Box(Modifier.weight(1f)) { prices() }
                    } else Column(body, verticalArrangement = Arrangement.spacedBy(gap)) {
                        candles()
                        prices()
                    }
                }
            }
        }
    }
}

@Composable
private fun Title(value: String, hint: String? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = TradingColors.Ink, fontWeight = FontWeight.SemiBold)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = TradingColors.Muted)
    }
}

@Composable
private fun PanelFrame(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Column(modifier.fillMaxWidth().clip(shape).border(1.dp, TradingColors.Border, shape), content = content)
}

private enum class CandlePreset(val up: String, val down: String, val upStroke: String = up) {
    DEFAULT("#3987E5", "#D95926"),
    TRADINGV("#089981", "#F23645"),
    MONO("#FFFFFF", "#000000", "#000000");

    val parts = mapOf(ThemeColor.UP.name to up, ThemeColor.DOWN.name to down,
        ThemeColor.UP_BORDER.name to upStroke, ThemeColor.DOWN_BORDER.name to down,
        ThemeColor.UP_WICK.name to upStroke, ThemeColor.DOWN_WICK.name to down)
}

@Composable
private fun MiniCandle(body: Color, edge: Color, modifier: Modifier, wick: Color = edge) {
    Canvas(modifier) {
        val w = size.width * .62f
        drawLine(wick, Offset(center.x, 0f), Offset(center.x, size.height), 1.4.dp.toPx())
        val corner = Offset((size.width - w) / 2f, size.height * .24f)
        val box = Size(w, size.height * .54f)
        drawRect(body, corner, box)
        drawRect(edge, corner, box, style = Stroke(1.dp.toPx()))
    }
}

@Composable
private fun CandleSection(form: AppearanceForm, theme: ThemeSettings, height: Dp, gap: Dp, tight: Boolean) {
    val c = TradingColors
    val dark = isSystemInDarkTheme()
    val desktop = desktopReview
    val overrides = form.display.candleColors
    val palette = remember(theme, overrides, dark, desktop) {
        themePalette(theme.copy(colors = theme.colors + overrides), dark, desktop)
    }
    val resolved = remember(palette) { candleParts.associate { it.name to colorHex(palette.color(it)) } }
    val selected = CandlePreset.entries.firstOrNull { it.parts == resolved }
    val mono = selected == CandlePreset.MONO
    // A contrasting preview never changes the user's background.
    val preview = if (mono) palette.copy(Chart = Color(0xFFF4F5F6), Grid = Color(0xFFD6DCE1)) else palette
    var editing by remember { mutableStateOf<ThemeColor?>(null) }
    Column(Modifier.appearanceTarget(form, "settings-candle-colors"), verticalArrangement = Arrangement.spacedBy(gap)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Title("K 线颜色", if (mono) reviewText("白底预览", "Light preview") else null)
            ThemePreview(preview, compact = tight, chartHeight = height)
        }
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Title(reviewText("经典配色", "Presets"), if (selected == null) reviewText("自定义", "Custom") else null)
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CandlePreset.entries.forEach { preset ->
                    val active = selected == preset
                    val shape = RoundedCornerShape(7.dp)
                    val bw = preset == CandlePreset.MONO
                    Box(Modifier.weight(1f).clip(shape)
                        .background(if (active) c.Selection else c.Surface)
                        .border(1.dp, if (active) c.Key else c.Border, shape)
                        .testTag("candle-preset-" + preset.name)
                        .menuFeedback(enabled = !active)
                        .selectable(active, enabled = !form.saving, role = Role.RadioButton) {
                            form.display = form.display.copy(candleColors = preset.parts)
                        }.padding(vertical = if (tight) 4.dp else 7.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(Modifier.background(if (bw) Color(0xFFE5E7EB) else Color.Transparent,
                                RoundedCornerShape(4.dp)).padding(horizontal = 2.dp, vertical = 1.dp)) {
                                MiniCandle(parseHexColor(preset.up)!!, parseHexColor(preset.upStroke)!!, Modifier.size(11.dp, 18.dp))
                                MiniCandle(parseHexColor(preset.down)!!, parseHexColor(preset.down)!!, Modifier.padding(top = 3.dp).size(11.dp, 16.dp))
                            }
                            Text(when (preset) {
                                CandlePreset.DEFAULT -> reviewText("默认配色", "Default")
                                CandlePreset.TRADINGV -> "TradingV"
                                CandlePreset.MONO -> reviewText("黑白配色", "B & W")
                            }, color = if (active) c.Accent else c.Ink, style = MaterialTheme.typography.bodySmall)
                        }
                        if (active) Icon(AppIcons.Check, null, Modifier.align(Alignment.TopEnd).padding(end = 5.dp).size(14.dp), tint = c.Accent)
                    }
                }
            }
        }
        PanelFrame {
            Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                Row(Modifier.fillMaxWidth().height(if (tight) 27.dp else 31.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf(reviewText("方向", "Side"), reviewText("实体", "Body"), reviewText("边框", "Border"), reviewText("影线", "Wick")).forEach {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(it, color = c.Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                DividerLine()
                for (up in listOf(true, false)) {
                    val roles = if (up) listOf(ThemeColor.UP, ThemeColor.UP_BORDER, ThemeColor.UP_WICK)
                        else listOf(ThemeColor.DOWN, ThemeColor.DOWN_BORDER, ThemeColor.DOWN_WICK)
                    Row(Modifier.fillMaxWidth().heightIn(min = if (tight) 42.dp else 47.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically) {
                            MiniCandle(palette.color(roles[0]), palette.color(roles[1]), Modifier.size(11.dp, 22.dp), palette.color(roles[2]))
                            Text(if (up) reviewText("上涨", "Up") else reviewText("下跌", "Down"), style = MaterialTheme.typography.bodyMedium, color = c.Ink)
                        }
                        roles.forEach { role ->
                            val name = LocalLanguage.current.render(role.label)
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                val shape = RoundedCornerShape(7.dp)
                                Box(Modifier.size(36.dp).clip(shape).background(c.Shell).border(1.dp, c.Border, shape)
                                    .testTag("candle-color-" + role.name).semantics { contentDescription = name }
                                    .clickable(enabled = !form.saving, role = Role.Button) { editing = role },
                                    contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(24.dp).background(palette.color(role), MaterialTheme.shapes.extraSmall)
                                        .border(1.dp, c.Muted.copy(alpha = .22f), MaterialTheme.shapes.extraSmall))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { role ->
        key(role) {
            var input by remember { mutableStateOf(resolved.getValue(role.name)) }
            val parsed = parseHexColor(input)
            val color = parsed ?: palette.color(role)
            ActionDialog(role.label, AppIcons.Palette, reviewText("确定", "OK"), { editing = null }, {
                if (parsed != null) {
                    form.display = form.display.copy(candleColors = resolved + (role.name to colorHex(parsed)))
                    editing = null
                }
            }, enabled = parsed != null && input.matches(hexPattern), tag = "candle-color-ok", cancelTag = "candle-color-cancel", width = 392.dp) {
                ColorValueRow(reviewText("颜色", "Color"), input, color, "candle-color-hex",
                    onReset = { input = CandlePreset.DEFAULT.parts.getValue(role.name) }) { input = it }
                ColorControls(color, "candle-picker") { input = colorHex(it) }
            }
        }
    }
}

@Composable
private fun PriceSection(
    form: AppearanceForm, marketTime: Long?, height: Dp, gap: Dp, open: (SettingsDetail) -> Unit,
    applyHistory: () -> Unit, session: @Composable () -> Unit,
) {
    val c = TradingColors
    val display = form.display
    val ready = !form.saving
    @Composable fun divider(full: Boolean = false) {
        HorizontalDivider(Modifier.padding(start = if (full) 11.dp else 49.dp, end = 11.dp),
            color = c.Border.copy(alpha = if (full) 1f else .7f))
    }
    @Composable fun item(tag: String, label: String, icon: ImageVector, action: Modifier, trailing: @Composable RowScope.() -> Unit) {
        Row(Modifier.fillMaxWidth().heightIn(min = height).then(action).appearanceTarget(form, tag).padding(horizontal = 11.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.size(29.dp).background(c.Shell, RoundedCornerShape(7.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(18.dp), tint = c.Muted)
            }
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.Ink)
            trailing()
        }
    }
    @Composable fun toggle(tag: String, label: String, icon: ImageVector, checked: Boolean, change: (Boolean) -> Unit) {
        item(tag, label, icon, Modifier.menuFeedback().toggleable(checked, enabled = ready, role = Role.Switch, onValueChange = change)) {
            CompactSwitch(checked, null, enabled = ready)
        }
    }
    @Composable fun link(tag: String, label: String, icon: ImageVector, summary: String?, click: () -> Unit) {
        item(tag, label, icon, Modifier.menuFeedback().clickable(enabled = ready, role = Role.Button, onClick = click)) {
            if (summary != null) Text(summary, Modifier.widthIn(max = 122.dp), color = c.Muted, style = MaterialTheme.typography.bodySmall,
                overflow = TextOverflow.Ellipsis, maxLines = 2)
            else {
                val shades = display.axisColors.guideColors(c, form.draft.bidAsk)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(shades.label, parseHexColor(display.axisColors.reference) ?: c.Muted, shades.line).forEach {
                        Box(Modifier.size(12.dp).background(it, CircleShape))
                    }
                }
            }
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.Muted)
        }
    }
    Column(Modifier.testTag("settings-chart-section"), verticalArrangement = Arrangement.spacedBy(gap)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Title(reviewText("价格与标记", "Price & markers"))
            PanelFrame {
                toggle("settings-bid-ask", "显示 Bid / Ask", SettingsGlyph.label, form.draft.bidAsk) {
                    form.draft = form.draft.copy(bidAsk = it)
                }
                divider()
                toggle("settings-extremes", reviewText("高低点标记", "High and low markers"), SettingsGlyph.history, form.draft.extremes) {
                    form.draft = form.draft.copy(extremes = it)
                }
                divider()
                toggle("settings-chart-watermark", reviewText("图表水印", "Watermark"), SettingsGlyph.watermark, display.showChartWatermark) {
                    form.display = form.display.copy(showChartWatermark = it)
                }
                divider()
                link("settings-axis-colors", "标签与线条样式", SettingsGlyph.label, null) { open(SettingsDetail.AXIS_COLORS) }
                divider(true)
                item("settings-chart-history", reviewText("历史成交标记", "Fills"), SettingsGlyph.history,
                    Modifier.toggleable(form.history, enabled = ready, role = Role.Switch, onValueChange = { form.history = it })) {
                    val shape = RoundedCornerShape(6.dp)
                    Box(Modifier.clip(shape).border(1.dp, c.Border, shape).testTag("appearance-history-global")
                        .menuFeedback().clickable(enabled = ready, role = Role.Button, onClick = applyHistory)
                        .padding(horizontal = 7.dp, vertical = 7.dp)) {
                        Text(reviewText("应用全局", "Apply globally"), style = MaterialTheme.typography.bodySmall, color = c.Accent)
                    }
                    CompactSwitch(form.history, null, enabled = ready)
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Title(reviewText("时间与留白", "Time & margins"))
            PanelFrame {
                session()
                link("settings-chart-timezone", reviewText("图表时区", "Time zone"), SettingsGlyph.timezone, display.chartTimeZone.labelAt(marketTime)) {
                    open(SettingsDetail.TIME_ZONE)
                }
                divider()
                val m = form.draft.margins ?: ChartMargins()
                val spacing = "${m.topPercent}% / ${m.bottomPercent}% / ${m.rightBars}"
                link("settings-chart-margins", reviewText("图表留白", "Margins"), AppIcons.Tune, reviewText("$spacing 根", "$spacing bars")) {
                    form.editingMargin = true
                }
                divider()
                link("settings-trading-day-divider", reviewText("交易日分割线", "Day separator"), SettingsGlyph.divider,
                    if (display.tradingDayDivider.visible) display.tradingDayDivider.line.pattern.label else "已关闭") {
                    open(SettingsDetail.DIVIDER)
                }
            }
        }
    }
}

@Composable
internal fun AppearanceFooter(form: AppearanceForm, close: () -> Unit, save: (Boolean) -> Unit) {
    val c = TradingColors
    val enabled = !form.saving
    val layout = form.tab == AppearanceTab.LAYOUT
    val dirty = form.draft != form.original || form.history != form.originalHistory
    DividerLine()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 9.dp).testTag("appearance-footer")) {
        val narrow = maxWidth < 525.dp * LocalDensity.current.fontScale
        @Composable fun reset() {
            TextButton({
                form.draft = ChartAppearance()
                form.history = false
                form.message = null
            }, Modifier.testTag("appearance-reset"), enabled = enabled) {
                Icon(AppIcons.RestartAlt, null, Modifier.size(16.dp), tint = c.Muted)
                Spacer(Modifier.width(6.dp))
                Text(reviewText("恢复本页默认", "Reset page"), color = c.Muted)
            }
        }
        @Composable fun buttons() {
            DialogActions {
                if (layout) DialogCancelButton({ save(true) }, Modifier.testTag("appearance-apply-all"), enabled = enabled) {
                    Text(reviewText("应用到全部", "Apply to all"))
                }
                if (layout || dirty) DialogCancelButton(close, Modifier.testTag("appearance-cancel"), enabled = enabled) { Text("取消") }
                DialogActionButton({ if (layout || dirty) save(false) else close() },
                    Modifier.testTag("appearance-save"), enabled = enabled) {
                    Text(if (layout || dirty) "保存" else reviewText("完成", "Done"))
                }
            }
        }
        Column {
            form.message?.let {
                Text(it, Modifier.fillMaxWidth().padding(start = 6.dp, bottom = 5.dp).testTag("appearance-status"),
                    color = if (form.failed) c.Loss else c.Accent, style = MaterialTheme.typography.bodySmall)
            }
            if (narrow) {
                if (layout) reset()
                buttons()
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (layout) reset()
                else Text(if (dirty) reviewText("按布局设置有未保存的修改", "Unsaved layout settings")
                    else reviewText("此页设置单独生效", "Changes on this page are applied separately"),
                    Modifier.padding(start = 6.dp), color = c.Muted, style = MaterialTheme.typography.bodySmall)
                Box(Modifier.weight(1f)) { buttons() }
            }
        }
    }
}

/** Search always opens the same form as the chart menu, including the unsaved draft. */
@Composable
internal fun AppearanceSearchResults(open: (String) -> Unit) {
    @Composable fun link(tag: String, title: String, icon: ImageVector, section: String) =
        SettingsRow(title, section, icon, tag, { open(tag) }, navigates = true)
    val markers = reviewText("价格与标记", "Price & markers")
    val time = reviewText("时间与留白", "Time & margins")
    link("settings-candle-colors", "K 线颜色", SettingsGlyph.candles, reviewText("经典配色、实体、边框与影线", "Presets, body, border and wick"))
    link("settings-bid-ask", "显示 Bid / Ask", SettingsGlyph.label, markers)
    link("settings-extremes", reviewText("高低点标记", "High and low markers"), SettingsGlyph.history, markers)
    link("settings-chart-watermark", reviewText("图表水印", "Watermark"), SettingsGlyph.watermark, markers)
    link("settings-axis-colors", "标签与线条样式", SettingsGlyph.label, markers)
    link("settings-chart-history", "历史成交标记", SettingsGlyph.history, markers)
    link("settings-chart-timezone", "图表时区", SettingsGlyph.timezone, time)
    link("settings-chart-margins", reviewText("图表留白", "Chart margins"), AppIcons.Tune, time)
    link("settings-trading-day-divider", "交易日分割线", SettingsGlyph.divider, time)
}

@Composable
private fun Modifier.appearanceTarget(form: AppearanceForm, tag: String): Modifier {
    val base = testTag(tag)
    if (form.reveal != tag) return base
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(tag) {
        withFrameNanos { }
        requester.bringIntoView()
        kotlinx.coroutines.delay(1400)
        if (form.reveal == tag) form.reveal = null
    }
    return base.bringIntoViewRequester(requester).border(1.dp, TradingColors.Accent, RoundedCornerShape(8.dp))
}
