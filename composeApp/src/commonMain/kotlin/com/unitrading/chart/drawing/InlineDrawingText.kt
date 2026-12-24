package com.unitrading.chart.drawing

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** Shares the plot's coordinates and focus hierarchy, including when the price scale moves. */
@Composable
internal fun InlineDrawingText(layer: DrawingLayer, ctx: DrawingContext, edit: ChartDrawings.TextEdit) {
    val source = edit.source
    val anchor = ctx.coords.offset(source.points.first())
    val plot = ctx.coords.plot
    val style = source.style
    val textStyle = TextStyle(
        color = colorOf(style.color), fontSize = style.fontSize.sp,
        fontWeight = if (style.bold) FontWeight.Bold else FontWeight.Normal,
        fontStyle = if (style.italic) FontStyle.Italic else FontStyle.Normal,
    )
    val blue = Color(0xFF2962FF)
    val keyboard = LocalSoftwareKeyboardController.current
    key(edit) {
        val focus = remember { FocusRequester() }
        var focused by remember { mutableStateOf(false) }
        var value by remember { mutableStateOf(TextFieldValue(source.text, TextRange(source.text.length))) }
        fun finish(save: Boolean) {
            layer.controller.finishText(edit, if (save) value.text else null)
            layer.focus.requestFocus()
        }
        BasicTextField(
            value = value, onValueChange = { value = it },
            textStyle = textStyle, cursorBrush = SolidColor(blue), maxLines = 8,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { finish(true) }),
            modifier = Modifier.layout { measurable, constraints ->
                val width = plot.width.roundToInt().coerceIn(1, constraints.maxWidth.coerceAtLeast(1))
                val height = plot.height.roundToInt().coerceIn(1, constraints.maxHeight.coerceAtLeast(1))
                val field = measurable.measure(constraints.copy(minWidth = 0, maxWidth = width, minHeight = 0, maxHeight = height))
                val inset = if (style.fill != null) 0 else 4.dp.roundToPx()
                val x = (anchor.x.roundToInt() - inset).coerceIn(plot.left.roundToInt(), plot.left.roundToInt() + width - field.width)
                val y = (anchor.y.roundToInt() - inset).coerceIn(plot.top.roundToInt(), plot.top.roundToInt() + height - field.height)
                layout(constraints.maxWidth, constraints.maxHeight) { field.place(x, y) }
            }.widthIn(min = 86.dp, max = 328.dp).width(IntrinsicSize.Min)
                .background(ctx.surface).border(1.dp, blue.copy(alpha = .65f)).padding(4.dp)
                .testTag("drawing-text").focusRequester(focus)
                .onFocusChanged {
                    if (focused && !it.isFocused) layer.controller.finishText(edit, value.text)
                    focused = it.isFocused
                }.onPreviewKeyEvent { event ->
                    // Let the IME accept or dismiss a candidate before handling the editor shortcuts.
                    if (event.type != KeyEventType.KeyDown || value.composition != null) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Escape -> { finish(false); true }
                        Key.Enter, Key.NumPadEnter -> if (event.isShiftPressed) false else { finish(true); true }
                        else -> false
                    }
                },
            decorationBox = { input ->
                androidx.compose.foundation.layout.Box {
                    if (value.text.isEmpty()) Text(if (ctx.english) "Add text" else "添加文字", style = textStyle.copy(color = ctx.ink.copy(alpha = .55f)))
                    input()
                }
            },
        )
        LaunchedEffect(focus) {
            focus.requestFocus()
            keyboard?.show()
        }
        DisposableEffect(edit) {
            onDispose { layer.controller.finishText(edit, value.text) }
        }
    }
}
