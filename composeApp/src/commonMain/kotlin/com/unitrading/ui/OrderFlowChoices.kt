package com.unitrading.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role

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


// Match the main 2.1 settings slider while preserving the narrower 5..50 physical range
// (including its keyboard increments and accessible SetProgress values).
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlowWidthSlider(title: String, value: Float, range: IntRange, tag: String, change: (Float) -> Unit) {
    val colors = TradingColors
    val source = remember { MutableInteractionSource() }
    val manager = LocalFocusManager.current
    val shape = RoundedCornerShape(8.dp)
    var input by remember { mutableStateOf<String?>(null) }
    fun commit() {
        input?.toIntOrNull()?.let { change(it.coerceIn(range).toFloat()) }
        input = null
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = colors.Ink)
        Slider(value, { input = null; change(it) }, Modifier.weight(1f).testTag(tag).semantics { contentDescription = title },
            valueRange = range.first.toFloat()..range.last.toFloat(), interactionSource = source,
            thumb = { SettingsThumb(source, true) },
            track = { SettingsTrack(0f, (value - range.first) / (range.last - range.first), true) })
        BasicTextField(input ?: value.roundToInt().toString(), { raw ->
            if (raw.length <= 3 && raw.all { it in '0'..'9' }) {
                input = raw
                raw.toIntOrNull()?.takeIf { it in range }?.let { change(it.toFloat()) }
            }
        }, Modifier.width(60.dp).testTag("$tag-value").semantics { contentDescription = "$title (%)" }
            .onFocusChanged { state -> if (!state.isFocused) commit() }, singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.Ink, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End),
            cursorBrush = SolidColor(colors.Accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit(); manager.clearFocus() }),
            decorationBox = { field ->
                Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).background(colors.Shell, shape)
                    .border(1.dp, if (input != null) colors.Accent else colors.Border.copy(alpha = .55f), shape)
                    .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { field() }
                    Text("%", style = MaterialTheme.typography.bodySmall, color = colors.Muted)
                }
            })
    }
}

@Composable
internal fun Modifier.flowField(): Modifier {
    val c = TradingColors
    val shape = MaterialTheme.shapes.small
    return height(32.dp).clip(shape).background(c.Shell).border(1.dp, c.Border.copy(alpha = .7f), shape)
}

@Composable
internal fun FlowDropdown(open: Boolean, close: () -> Unit, modifier: Modifier = Modifier,
                          content: @Composable ColumnScope.() -> Unit) {
    val c = TradingColors
    DropdownMenu(open, close, modifier, shape = MaterialTheme.shapes.medium, containerColor = c.Surface,
        tonalElevation = 0.dp, shadowElevation = 8.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, c.Border.copy(alpha = .6f)), content = content)
}

@Composable
internal fun FlowMenuOption(tag: String, label: String, selected: Boolean, choose: () -> Unit,
                           icon: (@Composable () -> Unit)? = null) {
    val c = TradingColors
    Row(Modifier.widthIn(min = 126.dp).fillMaxWidth().padding(horizontal = 5.dp).height(34.dp)
        .clip(MaterialTheme.shapes.small).background(if (selected) c.Selection else Color.Transparent)
        .testTag(tag).selectable(selected, role = Role.RadioButton, onClick = choose).padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        icon?.invoke()
        FlowText(label, Modifier.weight(1f), color = if (selected) c.Accent else c.Ink,
            size = 13, strong = selected, align = TextAlign.Start)
        if (selected) Icon(AppIcons.Check, null, Modifier.size(16.dp), c.Accent)
        else Spacer(Modifier.size(16.dp))
    }
}
