package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unitrading.app.AxisColors
import com.unitrading.app.ChartPreferencesController
import com.unitrading.chart.IndicatorLinePattern
import com.unitrading.chart.linePatternEffect
import com.unitrading.chart.parseHexColor
import com.unitrading.ui.LocalizedText as Text
import kotlinx.coroutines.launch

internal val LocalAxisPreferences = staticCompositionLocalOf<ChartPreferencesController?> { null }

internal val CandlePriceRed = Color(0xFFEF384D)

internal data class GuideColors(val line: Color, val label: Color, val ask: Color, val askLabel: Color)

/** Use the same colors in the settings preview, the main chart and the order flow chart. */
internal fun AxisColors.guideColors(theme: TradingPalette, bidAsk: Boolean, isReference: Boolean = false): GuideColors {
    val fallback = if (bidAsk) theme.Brand else CandlePriceRed
    val badge = if (isReference) parseHexColor(reference) ?: theme.Muted else parseHexColor(label) ?: fallback
    val offer = parseHexColor(askLine) ?: CandlePriceRed
    val line = parseHexColor(priceLine) ?: badge.copy(alpha = .72f)
    return GuideColors(line, badge, offer.copy(alpha = if (isReference) .45f else .8f), if (isReference) badge else offer)
}

@Composable
private fun AxisPreview(value: AxisColors, bidAsk: Boolean) {
    val theme = TradingColors
    val ink = value.guideColors(theme, bidAsk)
    val timer = parseHexColor(value.countdown) ?: ink.label
    val reference = parseHexColor(value.reference) ?: theme.Muted
    Box(Modifier.fillMaxWidth().height(112.dp).background(theme.Chart, MaterialTheme.shapes.small).padding(8.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val gap = size.width / 12f
            val prices = floatArrayOf(.62f, .48f, .54f, .37f, .46f, .50f, .67f, .53f, .22f, .38f)
            for (i in 1..prices.lastIndex) {
                val a = size.height * prices[i - 1]
                val b = size.height * prices[i]
                val color = if (b < a) theme.UpBody else theme.DownBody
                drawLine(color, Offset(i * gap, minOf(a, b) - 8.dp.toPx()), Offset(i * gap, maxOf(a, b) + 8.dp.toPx()), 1.dp.toPx())
                drawLine(color, Offset(i * gap, a), Offset(i * gap, b), minOf(9.dp.toPx(), gap * .45f))
            }
            fun guide(y: Float, color: Color, pattern: IndicatorLinePattern) =
                drawLine(color, Offset(0f, size.height * y), Offset(size.width, size.height * y), 1.dp.toPx(),
                    pathEffect = linePatternEffect(pattern, 1.dp.toPx()))
            guide(.38f, ink.line, value.priceLinePattern)
            if (bidAsk) guide(.18f, ink.ask, value.askLinePattern)
        }
        Column(Modifier.align(Alignment.CenterEnd).width(if (bidAsk) 108.dp else 78.dp)) {
            @Composable fun tag(label: String, bg: Color) {
                Text(label, Modifier.fillMaxWidth().background(bg).padding(horizontal = 6.dp, vertical = 2.dp),
                    color = contentOn(bg), style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
            if (bidAsk) {
                tag("Ask 26,281.75", ink.askLabel)
                tag("Bid 26,281.50", ink.label)
            } else {
                tag("26,281.50", ink.label)
                tag("00:35", timer)
            }
        }
        Text("26,276.00", Modifier.align(Alignment.BottomStart).background(reference, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 6.dp, vertical = 2.dp), color = contentOn(reference), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun AxisColorEditor(initial: AxisColors, navigation: SettingsNavigation?, save: suspend (AxisColors) -> Boolean,
    saveAll: (suspend (AxisColors) -> Boolean)? = null, bidAsk: Boolean = false, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    fun commit(write: suspend (AxisColors) -> Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                failed = !write(draft)
                if (!failed) close()
            } finally { busy = false }
        }
    }
    @Composable fun saveButton() {
        if (workspaceDialogs) SettingsSave("axis-colors-save", !busy) { commit(save) }
        else Button({ commit(save) }, Modifier.testTag("axis-colors-save"), enabled = !busy, shape = MaterialTheme.shapes.small) { Text("保存") }
    }
    @Composable fun fields() {
        val colors = TradingColors
        AxisPreview(draft, bidAsk)
        SettingsBlock {
            @Composable fun pick(label: String, tag: String, hex: String?, fallback: Color, change: (String) -> Unit) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    ChartColorButton(label, hex ?: colorHex(fallback), "axis-color-" + tag, !busy, showHex = navigation == null || !workspaceDialogs, onChange = change)
                }
            }
            @Composable fun pattern(label: String, tag: String, current: IndicatorLinePattern, change: (IndicatorLinePattern) -> Unit) {
                val language = LocalLanguage.current
                StyleChoices("线型", IndicatorLinePattern.entries, current, !busy, "axis-pattern-$tag",
                    { language.render(label) + " · " + language.render(it.label) }, change) { item, tint ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
                        Canvas(Modifier.weight(1f, fill = false).width(48.dp).height(14.dp)) {
                            drawLine(tint, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx(),
                                pathEffect = linePatternEffect(item, 1.dp.toPx()))
                        }
                        Text(item.label, color = tint, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
            val primary = if (bidAsk) colors.Brand else CandlePriceRed
            val primaryName = if (bidAsk) "买价线" else "最新价格线"
            pick("最新价格标签", "label", draft.label, primary) { draft = draft.copy(label = it) }
            pick("K 线倒计时", "countdown", draft.countdown, parseHexColor(draft.label) ?: CandlePriceRed) { draft = draft.copy(countdown = it) }
            pick("参考价标签", "reference", draft.reference, colors.Muted) { draft = draft.copy(reference = it) }
            DividerLine()
            pick(primaryName, "line", draft.priceLine, parseHexColor(draft.label) ?: primary) { draft = draft.copy(priceLine = it) }
            pattern(primaryName, "line", draft.priceLinePattern) { draft = draft.copy(priceLinePattern = it) }
            pick("卖价线", "ask", draft.askLine, CandlePriceRed) { draft = draft.copy(askLine = it) }
            pattern("卖价线", "ask", draft.askLinePattern) { draft = draft.copy(askLinePattern = it) }
        }
        if (failed) Text("保存失败，请重试", color = colors.Loss)
    }
    @Composable fun reset() {
        TextButton({ draft = AxisColors() }, Modifier.testTag("axis-colors-reset"), enabled = !busy) {
            Icon(AppIcons.RestartAlt, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("恢复默认")
        }
    }
    if (navigation != null) {
        SettingsPane("标签与线条样式", navigation, !busy, "axis-colors-back", saveAction = { saveButton() },
            applyToAll = if (saveAll != null) ({ commit(saveAll) }) else null) { fields(); reset() }
    } else {
        fun dismiss() { if (!busy) close() }
        Dialog(::dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
            ChartSettingsPanel("标签与线条样式", AppIcons.Palette, "axis-colors-dialog", 490.dp, "axis-colors-close", ::dismiss,
                emptyList(), 0, { "" }, {}, enabled = !busy, footer = {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        reset()
                        if (workspaceDialogs) DialogActions(Modifier.weight(1f)) {
                            DialogCancelButton(::dismiss, enabled = !busy) { Text("取消") }
                            saveButton()
                        } else {
                            Spacer(Modifier.weight(1f))
                            TextButton(::dismiss, enabled = !busy) { Text("取消") }
                            saveButton()
                        }
                    }
                }) { side ->
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = side).padding(bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) { fields() }
            }
        }
    }
}
