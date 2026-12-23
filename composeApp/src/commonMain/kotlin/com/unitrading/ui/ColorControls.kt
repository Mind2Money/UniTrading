package com.unitrading.ui

import androidx.compose.foundation.Canvas
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unitrading.ui.LocalizedText as Text

internal val hexPattern = Regex("#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?")

/** Both swatches and direct entry edit the draft. A partial value stays editable and cannot be saved. */
@Composable
internal fun ColorValueRow(
    label: String, value: String, swatch: Color, tag: String, selected: Boolean = false,
    onPick: (() -> Unit)? = null, onFocus: (() -> Unit)? = null, onReset: (() -> Unit)? = null, onValue: (String) -> Unit,
) {
    val colors = TradingColors
    val valid = value.matches(hexPattern)
    val shape = MaterialTheme.shapes.small
    val name = LocalLanguage.current.render(label)
    var focused by remember { mutableStateOf(false) }
    val interactive = if (onPick == null) Modifier else Modifier.clip(shape)
        .clickable(role = Role.Button, onClick = onPick).testTag("$tag-pick")
    Row(Modifier.fillMaxWidth().background(if (selected) colors.Selection else Color.Transparent, shape)
        .padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(interactive).heightIn(min = if (desktopPanel) 42.dp else 48.dp)
            .padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(22.dp).background(swatch, shape).border(1.dp, colors.Muted.copy(alpha = .25f), shape))
            Text(label, Modifier.weight(1f), color = if (selected) colors.Accent else colors.Ink,
                style = if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (selected && onReset == null) Icon(AppIcons.Check, null, Modifier.size(16.dp), tint = colors.Accent)
        }
        if (onReset != null) ActionIcon(AppIcons.RestartAlt, "恢复默认", "theme-reset-one", Modifier.size(36.dp),
            tint = colors.Accent, iconSize = 18.dp, onClick = onReset)
        BasicTextField(value, { input ->
            val hex = input.trim().uppercase()
            onValue(if ((hex.length == 6 || hex.length == 8) && !hex.startsWith("#")) "#$hex" else hex)
        }, Modifier.width(108.dp).testTag(tag).semantics { contentDescription = name }
            .onFocusChanged { focused = it.isFocused; if (focused) onFocus?.invoke() },
            singleLine = true, cursorBrush = SolidColor(colors.Accent),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace,
                color = if (valid) colors.Muted else colors.Loss, textAlign = TextAlign.Center),
            decorationBox = { field ->
                val line = when {
                    !valid -> colors.Loss
                    focused -> colors.Accent
                    else -> Color.Transparent
                }
                Box(Modifier.heightIn(min = 34.dp).background(if (focused) colors.Surface else Color.Transparent, shape)
                    .border(1.dp, line, shape).padding(horizontal = 4.dp), contentAlignment = Alignment.Center) { field() }
            })
    }
}

private val quickColors = listOf(
    0xFFFFFFFF, 0xFFE2E8F0, 0xFF94A3B8, 0xFF64748B, 0xFF334155, 0xFF1E293B, 0xFF111317, 0xFF000000,
    0xFFF23645, 0xFFEF6C00, 0xFFF5B942, 0xFF089981, 0xFF00BCD4, 0xFF2962FF, 0xFF805AD5, 0xFFDB3984,
).map { Color(it) }
private val rainbow = Brush.horizontalGradient((0..6).map { Color.hsv(it * 60f, 1f, 1f) })

private fun Color.hueOr(previous: Float): Float {
    val high = maxOf(red, green, blue)
    val range = high - minOf(red, green, blue)
    if (range == 0f) return previous
    val sector = when (high) {
        red -> (green - blue) / range
        green -> (blue - red) / range + 2f
        else -> (red - green) / range + 4f
    }
    return (sector * 60f + 360f) % 360f
}

private fun DrawScope.marker(point: Offset) {
    drawCircle(Color.Black.copy(alpha = .45f), 7.dp.toPx(), point, style = Stroke(3.dp.toPx()))
    drawCircle(Color.White, 6.dp.toPx(), point, style = Stroke(2.dp.toPx()))
}

@Composable
private fun Modifier.colorGesture(tag: String, onChange: (Float, Float) -> Unit): Modifier {
    val update by rememberUpdatedState(onChange)
    return testTag(tag).pointerInput(tag) {
        awaitEachGesture {
            val down = awaitFirstDown()
            fun pick(point: Offset) = update((point.x / size.width).coerceIn(0f, 1f), (point.y / size.height).coerceIn(0f, 1f))
            down.consume()
            pick(down.position)
            do {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (change.pressed) pick(change.position)
            } while (change.pressed)
        }
    }
}

/** Keep the chosen hue when dragging through white, grey or black. Hex entry is the keyboard alternative. */
@Composable
internal fun ColorControls(color: Color, tag: String, showAlpha: Boolean = true, onChange: (Color) -> Unit) {
    var lastHue by remember(tag) { mutableFloatStateOf(220f) }
    var lastSaturation by remember(tag) { mutableFloatStateOf(0f) }
    val hue = color.hueOr(lastHue).let { if (it == 0f && lastHue > 359f) 360f else it }
    val value = maxOf(color.red, color.green, color.blue)
    val saturation = if (value > 0f) 1f - minOf(color.red, color.green, color.blue) / value else lastSaturation
    SideEffect { lastHue = hue; lastSaturation = saturation }
    val shape = MaterialTheme.shapes.small
    val currentHex = colorHex(color)
    val border = TradingColors.Muted.copy(alpha = .22f)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(Modifier.fillMaxWidth().height(118.dp).clip(shape).border(1.dp, border, shape)
            .colorGesture("$tag-saturation") { x, y ->
                lastSaturation = x
                onChange(Color.hsv(hue, x, 1f - y, color.alpha))
            }) {
            drawRect(Brush.horizontalGradient(listOf(Color.White, Color.hsv(hue, 1f, 1f))))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
            val inset = minOf(7.dp.toPx(), size.minDimension / 2f)
            marker(Offset((size.width * saturation).coerceIn(inset, size.width - inset),
                (size.height * (1f - value)).coerceIn(inset, size.height - inset)))
        }
        Box(Modifier.fillMaxWidth().height(34.dp).colorGesture("$tag-hue") { x, _ ->
            lastHue = (x * 360f).coerceAtMost(359.99f)
            onChange(Color.hsv(lastHue, saturation, value, color.alpha))
        }, contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxWidth().height(12.dp).background(rainbow, CircleShape))
            Canvas(Modifier.fillMaxSize()) { marker(Offset((size.width - 14.dp.toPx()) * hue / 360f + 7.dp.toPx(), center.y)) }
        }
        if (showAlpha) TransparencySlider(color.alpha, tag) { onChange(color.copy(alpha = it)) }
        quickColors.chunked(8).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { choice ->
                    val hex = colorHex(choice)
                    Box(Modifier.weight(1f).height(32.dp).clip(shape).background(choice).border(1.dp, border, shape)
                        .testTag("$tag-swatch-${hex.drop(1)}").clickable(role = Role.Button) { onChange(choice.copy(alpha = color.alpha)) }
                        .semantics { contentDescription = hex }, contentAlignment = Alignment.Center) {
                        if (hex == currentHex.take(7)) Icon(AppIcons.Check, null, Modifier.size(18.dp), tint = contentOn(choice))
                    }
                }
            }
        }
    }
}

@Composable
internal fun TransparencySlider(alpha: Float, tag: String, fixedLabel: Boolean = false, onAlpha: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("透明度", if (fixedLabel) Modifier.width(68.dp) else Modifier, style = MaterialTheme.typography.labelMedium)
        ChartSettingsSlider(1f - alpha, { onAlpha(1f - it) },
            Modifier.weight(1f).height(36.dp).testTag("$tag-transparency"))
        Text(((1f - alpha) * 100).roundToInt().toString() + "%", Modifier.width(42.dp),
            textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
    }
}
