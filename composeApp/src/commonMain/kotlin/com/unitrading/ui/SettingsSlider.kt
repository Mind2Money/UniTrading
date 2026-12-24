package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

// Only replace the visuals. Material retains the touch target, pointer capture, keys and accessibility.
@Composable
private fun SettingsThumb(source: MutableInteractionSource, enabled: Boolean) {
    val c = TradingColors
    val hovered by source.collectIsHoveredAsState()
    val dragging by source.collectIsDraggedAsState()
    val focused by source.collectIsFocusedAsState()
    val pressed by source.collectIsPressedAsState()
    val ink = if (enabled) c.Accent else c.Muted.copy(alpha = .55f)
    Canvas(Modifier.size(16.dp).hoverable(source, enabled)) {
        if (enabled && (hovered || dragging || focused || pressed)) drawCircle(ink.copy(alpha = .14f), 13.dp.toPx())
        drawCircle(ink)
        drawCircle(Color.White, 5.75.dp.toPx())
    }
}

@Composable
private fun SettingsTrack(start: Float, end: Float, enabled: Boolean) {
    val c = TradingColors
    Canvas(Modifier.fillMaxWidth().height(4.dp)) {
        val corner = CornerRadius(size.height / 2)
        drawRoundRect(c.Border.copy(alpha = if (enabled) .62f else .35f), cornerRadius = corner)
        val left = if (layoutDirection == LayoutDirection.Rtl) 1f - end else start
        if (end > start) drawRoundRect(if (enabled) c.Accent else c.Muted.copy(alpha = .4f),
            topLeft = Offset(left * size.width, 0f), size = Size((end - start) * size.width, size.height), cornerRadius = corner)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VisibilitySlider(
    value: ClosedFloatingPointRange<Float>, maximum: Float, onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    modifier: Modifier, enabled: Boolean,
) {
    val low = remember { MutableInteractionSource() }
    val high = remember { MutableInteractionSource() }
    RangeSlider(value, onValueChange, modifier, enabled = enabled, valueRange = 1f..maximum,
        startInteractionSource = low, endInteractionSource = high,
        startThumb = { SettingsThumb(low, enabled) }, endThumb = { SettingsThumb(high, enabled) },
        track = { SettingsTrack((value.start - 1f) / (maximum - 1f), (value.endInclusive - 1f) / (maximum - 1f), enabled) })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PercentSlider(
    title: String, value: Float, tag: String, onValueChange: (Float) -> Unit,
    onFinished: (() -> Unit)? = null, enabled: Boolean = true, compact: Boolean = false,
) {
    val c = TradingColors
    val focus = LocalFocusManager.current
    val source = remember { MutableInteractionSource() }
    val percent = value.coerceIn(0f, 100f)
    val number = percent.roundToInt()
    var empty by remember(number) { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(8.dp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 14.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = c.Ink)
        Slider(percent, { empty = false; onValueChange(it) },
            Modifier.weight(1f).testTag(tag).semantics { contentDescription = title },
            enabled = enabled, valueRange = 0f..100f, interactionSource = source, onValueChangeFinished = onFinished,
            thumb = { SettingsThumb(source, enabled) }, track = { SettingsTrack(0f, percent / 100f, enabled) })
        BasicTextField(if (empty) "" else number.toString(), onValueChange = { input ->
            if (input.isEmpty()) empty = true
            else if (input.length <= 3 && input.all { it in '0'..'9' }) {
                empty = false
                val next = input.toInt().coerceAtMost(100)
                if (next != number) {
                    onValueChange(next.toFloat())
                    onFinished?.invoke()
                }
            }
        }, modifier = Modifier.width(if (compact) 60.dp else 72.dp).testTag("$tag-value")
            .semantics { contentDescription = "$title (%)" }.onFocusChanged {
                focused = it.isFocused
                if (!focused) empty = false
            }, singleLine = true, enabled = enabled,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.Ink, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End),
            cursorBrush = SolidColor(c.Accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            decorationBox = { field ->
                Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).background(c.Shell, shape)
                    .border(1.dp, if (focused) c.Accent else c.Border.copy(alpha = .55f), shape)
                    .padding(horizontal = if (compact) 6.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { field() }
                    Text("%", style = MaterialTheme.typography.bodySmall, color = c.Muted)
                }
            })
    }
}
