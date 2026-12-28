package com.unitrading.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.unitrading.broker.Side
import com.unitrading.ui.LocalizedIcon as Icon
import com.unitrading.ui.LocalizedText as Text

private val zoneCorner = RoundedCornerShape(6.dp)
private val minimumWidth = 62.dp
private val shapeWidth = 48.dp
private val swatchWidth = 36.dp

@Composable
internal fun BubbleZoneOptions(zones: BubbleZones, globalMinimum: Long, onChange: (BubbleZones) -> Unit) {
    val c = TradingColors
    val language = LocalLanguage.current
    val spacing = Arrangement.spacedBy(5.dp)
    Column(Modifier.fillMaxWidth().testTag("flow-bubble-zones"), verticalArrangement = spacing) {
        Row(Modifier.fillMaxWidth().height(24.dp), horizontalArrangement = spacing,
            verticalAlignment = Alignment.CenterVertically) {
            FlowText("成交位置", Modifier.weight(1f), c.Muted, 11, align = TextAlign.Start)
            FlowText("气泡门槛", Modifier.width(minimumWidth), c.Muted, 11)
            FlowText("形状", Modifier.width(shapeWidth), c.Muted, 11)
            FlowText("买", Modifier.width(swatchWidth), c.Muted, 11)
            FlowText("卖", Modifier.width(swatchWidth), c.Muted, 11)
        }
        for (zone in BubbleZone.entries) key(zone) {
            val rule = zones[zone]
            val tag = "flow-zone-${zone.name}"
            val name = language.render(zone.label)
            fun change(next: ZoneRule) = onChange(zones.withRule(zone, next))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = spacing, verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).height(36.dp).clip(zoneCorner).testTag("$tag-enabled")
                    .semantics { selected = rule.enabled }.clickable { change(rule.copy(enabled = !rule.enabled)) },
                    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (rule.enabled) AppIcons.Visibility else AppIcons.VisibilityOff, null,
                        Modifier.size(16.dp), if (rule.enabled) c.Accent else c.Muted)
                    FlowText(zone.label, Modifier.weight(1f), if (rule.enabled) c.Ink else c.Muted,
                        align = TextAlign.Start)
                }
                ZoneMinimum("$tag-min", name, "气泡门槛", rule.minimum, globalMinimum) { change(rule.copy(minimum = it)) }
                ZoneShape("$tag-shape", name, rule.shape) { change(rule.copy(shape = it)) }
                ZoneColor("$tag-buy", name, Side.BUY, rule.buy) { change(rule.copy(buy = it)) }
                ZoneColor("$tag-sell", name, Side.SELL, rule.sell) { change(rule.copy(sell = it)) }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 3.dp), horizontalArrangement = spacing,
                verticalAlignment = Alignment.CenterVertically) {
                FlowText("大小", Modifier.weight(1f), c.Muted, 11, align = TextAlign.Start)
                ZoneScale("$tag-scale", name, rule.scale) { change(rule.copy(scale = it)) }
                FlowChip("显示张数", rule.labels, "$tag-labels") { change(rule.copy(labels = !rule.labels)) }
                ZoneMinimum("$tag-label-min", name, "数字门槛", rule.labelMinimum, 5L, rule.labels) {
                    change(rule.copy(labelMinimum = it))
                }
            }
            if (zone != BubbleZone.BODY) DividerLine()
        }
        Text("气泡门槛留空时跟随工具栏。显示张数只控制气泡内数字，留空时从 5 张起显示。", color = c.Muted, fontSize = 11.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun ZoneScale(tag: String, name: String, scale: Float, change: (Float) -> Unit) {
    val c = TradingColors
    val label = LocalLanguage.current.render("气泡大小")
    var open by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.size(77.dp, 36.dp).clip(zoneCorner).background(c.Raised).testTag(tag)
            .semantics { contentDescription = "$name $label" }.clickable { open = true },
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            FlowText("${(scale * 100).toInt()}%", strong = true)
            Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), c.Muted)
        }
        DropdownMenu(open, { open = false }, containerColor = c.Surface) {
            for (pct in listOf(50, 75, 100, 125, 150, 200)) {
                val factor = pct / 100f
                DropdownMenuItem(text = { FlowText("$pct%", color = if (factor == scale) c.Accent else c.Ink) },
                    modifier = Modifier.testTag("$tag-$pct").semantics { selected = factor == scale },
                    onClick = { open = false; change(factor) })
            }
        }
    }
}

@Composable
private fun ZoneMinimum(tag: String, name: String, title: String, minimum: Long?, fallback: Long,
                        enabled: Boolean = true, change: (Long?) -> Unit) {
    val c = TradingColors
    val label = LocalLanguage.current.render(title)
    var focused by remember { mutableStateOf(false) }
    BasicTextField(minimum?.toString().orEmpty(), { text ->
        if (text.isEmpty()) change(null)
        else if (text.all { it in '0'..'9' }) text.toLongOrNull()?.takeIf { it > 0L }?.let(change)
    }, Modifier.size(minimumWidth, 36.dp).testTag(tag).semantics { contentDescription = "$name $label" }
        .onFocusChanged { focused = it.isFocused }
        .background(c.Chart, zoneCorner).border(1.dp, if (focused) c.Accent else c.Border, zoneCorner)
        .padding(horizontal = 5.dp), singleLine = true, enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        cursorBrush = SolidColor(c.Accent),
        textStyle = TextStyle(color = if (enabled) c.Ink else c.Muted, fontSize = 13.sp, textAlign = TextAlign.Center),
        decorationBox = { field ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowText("≥", color = c.Muted, size = 11)
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    if (minimum == null && !focused) FlowText(fallback.toString(), color = c.Muted)
                    field()
                }
            }
        })
}

@Composable
private fun ZoneShape(tag: String, name: String, shape: BubbleShape, change: (BubbleShape) -> Unit) {
    val c = TradingColors
    var open by remember { mutableStateOf(false) }
    val current = LocalLanguage.current.render(shape.label)
    Box {
        Row(Modifier.size(shapeWidth, 36.dp).clip(zoneCorner).background(c.Raised).testTag(tag)
            .semantics { contentDescription = "$name $current" }.clickable { open = true },
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(19.dp)) { drawFlowMarker(shape, center, 8.dp.toPx(), c.Ink) }
            Icon(AppIcons.ExpandMore, null, Modifier.size(16.dp), c.Muted)
        }
        DropdownMenu(open, { open = false }, containerColor = c.Surface) {
            BubbleShape.entries.forEach { option ->
                val tint = if (shape == option) c.Accent else c.Ink
                DropdownMenuItem(text = { FlowText(option.label, color = tint) },
                    leadingIcon = { Canvas(Modifier.size(20.dp)) { drawFlowMarker(option, center, 8.dp.toPx(), tint) } },
                    modifier = Modifier.testTag("$tag-${option.name}").semantics { selected = option == shape },
                    onClick = { open = false; change(option) })
            }
        }
    }
}

@Composable
private fun ZoneColor(tag: String, name: String, side: Side, overrideColor: Color?, change: (Color?) -> Unit) {
    val c = TradingColors
    val title = "$name · ${LocalLanguage.current.render(sideName(side))}"
    val color = overrideColor ?: c.sideColor(side)
    var open by remember { mutableStateOf(false) }
    Box {
        Box(Modifier.size(swatchWidth, 36.dp).clip(zoneCorner).background(c.Raised)
            .testTag(tag).semantics { contentDescription = title }.clickable { open = true },
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(21.dp).background(color, zoneCorner).border(1.dp, c.Border, zoneCorner))
        }
        DropdownMenu(open, { open = false }, Modifier.width(288.dp), containerColor = c.Surface) {
            // Keep picker drags local. Apply one finished color to the chart.
            var draft by remember(color) { mutableStateOf(color) }
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    FlowText(title, Modifier.weight(1f), strong = true, align = TextAlign.Start)
                    FlowText(colorHex(draft), color = c.Muted, size = 11)
                }
                ColorControls(draft, tag, showAlpha = false) { draft = it }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    FlowChip("跟随主题", overrideColor == null, "$tag-theme") { open = false; change(null) }
                    FlowChip("应用", true, "$tag-apply") { open = false; change(draft) }
                }
            }
        }
    }
}
