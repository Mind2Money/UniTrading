package com.unitrading.chart.drawing

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.unitrading.ui.contrast
import kotlin.math.roundToInt

private val editBlue = Color(0xFF2962FF)

/** Shares the plot's coordinates and focus hierarchy, including when the price scale moves. */
@Composable
internal fun InlineDrawingText(layer: DrawingLayer, ctx: DrawingContext, edit: ChartDrawings.TextEdit) {
    val source = edit.source
    val plot = ctx.coords.plot
    val style = source.style
    val plain = source.tool.isTextBlock
    // Labels on drawings keep their geometric anchors. Free text uses the same width and wraps as the canvas.
    val position = remember(ctx, edit) {
        if (plain) null else {
            val scene = buildScene(source, ctx, expanded = true)
            edit.cell?.let { scene.cells[it] } ?: scene.captionBox
        }
    }
    val slot = if (source.tool == DrawingTool.RECTANGLE) style.captionSlot.coerceIn(0, 8) else 4
    val captionAnchor = position?.let { b ->
        Offset(
            when (slot % 3) { 0 -> b.left; 2 -> b.right; else -> b.center.x },
            when (slot / 3) { 0 -> b.top; 2 -> b.bottom; else -> b.center.y },
        )
    } ?: plot.center
    val requestedInk = colorOf(style.textColor ?: style.color)
    val textStyle = drawingTextStyle(style.fontSize.toFloat(), style.bold, style.italic,
        if (contrast(requestedInk, ctx.surface) >= 4.5f) requestedInk else ctx.ink, style.paragraph)
    val keyboard = LocalSoftwareKeyboardController.current
    key(edit) {
        val focus = remember { FocusRequester() }
        var focused by remember { mutableStateOf(false) }
        var value by remember { mutableStateOf(TextFieldValue(edit.initialText, TextRange(edit.initialText.length))) }
        val bounds = if (plain) edit.resized(source).textBounds(ctx, value.text, editing = true) else null
        fun finish(save: Boolean) {
            layer.controller.finishText(edit, if (save) value.text else null)
            layer.focus.requestFocus()
        }
        // Keep the field mounted. Disposing it would commit an unfinished edit.
        Box(Modifier.layout { measurable, constraints ->
            val width = plot.width.roundToInt().coerceIn(1, constraints.maxWidth.coerceAtLeast(1))
            val height = plot.height.roundToInt().coerceIn(1, constraints.maxHeight.coerceAtLeast(1))
            val grip = if (plain) 10.dp.roundToPx().coerceAtMost(width / 2) else 0
            val fixed = bounds?.let { (it.box.width.roundToInt() + grip).coerceIn(1, width + grip) }
            val field = measurable.measure(constraints.copy(minWidth = fixed ?: 0, maxWidth = fixed ?: width,
                minHeight = 0, maxHeight = height))
            val anchor = bounds?.box?.topLeft ?: captionAnchor
            val x = (anchor.x.roundToInt() - (if (plain) 0 else (slot % 3) * field.width / 2))
                .coerceIn(plot.left.roundToInt(), plot.left.roundToInt() + width + grip - field.width)
            val y = (anchor.y.roundToInt() - (if (plain) 0 else (slot / 3) * field.height / 2))
                .coerceIn(plot.top.roundToInt(), plot.top.roundToInt() + height - field.height)
            layout(constraints.maxWidth, constraints.maxHeight) { field.place(x, y) }
        }.alpha(if (layer.controller.peek) 0f else 1f)) {
            val fieldSize = if (plain) Modifier.fillMaxWidth().padding(end = 10.dp)
                else Modifier.widthIn(min = 86.dp, max = 328.dp).width(IntrinsicSize.Min)
            val pad = if (bounds == null || bounds.padding > 0f) 4.dp else 0.dp
            BasicTextField(
                value = value, onValueChange = { value = it },
                textStyle = textStyle, cursorBrush = SolidColor(editBlue),
                maxLines = if (plain) Int.MAX_VALUE else 8,
                keyboardOptions = KeyboardOptions(imeAction = if (plain) ImeAction.Default else ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { finish(true) }),
                modifier = fieldSize.background(ctx.surface).border(1.dp, editBlue).padding(pad)
                    .testTag("drawing-text").focusRequester(focus)
                    .onFocusChanged {
                        if (focused && !it.isFocused) layer.controller.finishText(edit, value.text)
                        focused = it.isFocused
                    }.onPreviewKeyEvent { event ->
                        // Let the IME accept or dismiss a candidate before handling the editor shortcuts.
                        if (event.type != KeyEventType.KeyDown || value.composition != null) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.Escape -> { finish(false); true }
                            Key.Enter, Key.NumPadEnter -> {
                                val save = event.isCtrlPressed || event.isMetaPressed || (!plain && !event.isShiftPressed)
                                if (save) finish(true)
                                save
                            }
                            else -> false
                        }
                    },
                decorationBox = { input ->
                    Box {
                        if (value.text.isEmpty()) Text(if (ctx.english) "Add text" else "添加文字",
                            style = textStyle.copy(color = ctx.ink.copy(alpha = .55f)), maxLines = 1)
                        input()
                    }
                },
            )
            if (bounds != null && !layer.controller.peek) {
                TextWidthGrip(edit, bounds, ctx, Modifier.align(Alignment.CenterEnd))
            }
        }
        LaunchedEffect(focus) {
            focus.requestFocus()
            keyboard?.show()
        }
        DisposableEffect(edit) {
            onDispose { layer.controller.finishText(edit, value.text) }
        }
    }
}

@Composable
private fun TextWidthGrip(edit: ChartDrawings.TextEdit, bounds: TextBlockBounds, ctx: DrawingContext, modifier: Modifier) {
    val current by rememberUpdatedState(bounds.box)
    val context by rememberUpdatedState(ctx)
    Box(modifier.size(20.dp).testTag("drawing-text-resize").pointerHoverIcon(drawingPointer(PointerShape.EW))
        .pointerInput(edit) {
            var start = current
            var before = edit.resizedWidth
            var dx = 0f
            detectDragGestures(
                onDragStart = { start = current; before = edit.resizedWidth; dx = 0f },
                onDragCancel = { edit.resizedWidth = before },
            ) { change, amount ->
                change.consume()
                dx += amount.x
                edit.resizedWidth = textResizeWidth(start, dx, context)
            }
        }, contentAlignment = Alignment.Center) {
        val shape = RoundedCornerShape(2.dp)
        Box(Modifier.size(10.dp).background(ctx.surface, shape).border(1.5.dp, editBlue, shape))
    }
}
