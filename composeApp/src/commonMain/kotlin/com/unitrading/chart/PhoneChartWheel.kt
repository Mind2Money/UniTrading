package com.unitrading.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import com.unitrading.ui.TradingColors
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.graphics.vector.ImageVector
import com.unitrading.ui.LocalizedText as Text
import kotlin.math.abs
import kotlin.math.roundToInt

private object ChartWheelCenter : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize,
        layoutDirection: LayoutDirection, popupContentSize: IntSize) =
        IntOffset((windowSize.width - popupContentSize.width) / 2, (windowSize.height - popupContentSize.height) / 2)
}

/** Track a single vertical gesture. The horizontal toolbar owns horizontal drags.
 * A cancelled pointer, second finger or disposed control never commits a preview. */
private fun Modifier.rollChartOptions(
    start: Int, options: List<*>, step: Float, insertion: Int?, preview: (Float?) -> Unit, choose: (Int) -> Unit,
) = pointerInput(start, options, step, insertion) {
    val count = options.size
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val slop = viewConfiguration.touchSlop
        var dragging = false
        var cursor = start.toFloat()
        try {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                if (!change.pressed) {
                    if (dragging) {
                        change.consume()
                        choose(cursor.roundToInt().mod(count))
                    }
                    break
                }
                val delta = change.position - down.position
                if (!dragging) {
                    if (maxOf(abs(delta.x), abs(delta.y)) <= slop) continue
                    if (abs(delta.x) >= abs(delta.y)) break
                    dragging = true
                    // The current interval may have been chosen from All without a star.
                    // Start on its nearest favorite in the direction of travel.
                    if (insertion != null) cursor = (if (delta.y < 0f) insertion - 1 else insertion).toFloat()
                    cursor -= delta.y / step
                } else {
                    cursor -= (change.position.y - change.previousPosition.y) / step
                }
                change.consume()
                // Keep the fractional offset across the seam. Only item lookups wrap.
                cursor %= count.toFloat()
                preview(cursor)
            }
        } finally {
            if (dragging) preview(null)
        }
    }
}

/** One gesture recognizer for the two phone toolbar selectors. Only the final
 * release or an explicit tap on a row changes the chart. */
@Composable
internal fun <T : Any> PhoneChartWheel(
    entries: List<T>, initial: Int, tag: String, label: (T) -> String, description: String,
    modifier: Modifier, icon: ((T) -> ImageVector)? = null, choose: (T) -> Unit,
    panel: (@Composable (wheel: @Composable () -> Unit, dismiss: () -> Unit) -> Unit)? = null,
    accessory: (@Composable (T) -> Unit)? = null,
    insertion: Int? = null,
    button: @Composable BoxScope.(Float?) -> Unit,
) = key(tag) {
    var open by remember { mutableStateOf(false) }
    var position by remember(initial, entries) { mutableStateOf<Float?>(null) }
    val row = with(LocalDensity.current) { maxOf(if (open) 40.dp else 22.dp, 19.sp.toDp()) }
    val step = with(LocalDensity.current) { row.toPx() }
    val onSelect by rememberUpdatedState(choose)
    fun close() { open = false; position = null }
    fun finish(index: Int) {
        close()
        onSelect(entries[index])
    }
    val gesture = if (entries.isEmpty()) Modifier else Modifier.rollChartOptions(
        initial, entries, step, insertion.takeUnless { open }, { position = it }, ::finish)
    Box(modifier.semantics { contentDescription = description }.clickable(role = Role.Button) { open = true }
        .then(gesture).clipToBounds(), contentAlignment = Alignment.Center) {
        button(position)
    }
    if (open || position != null) {
        Popup(popupPositionProvider = ChartWheelCenter, onDismissRequest = ::close,
            properties = PopupProperties(focusable = open, dismissOnClickOutside = open, dismissOnBackPress = open)) {
            val palette = TradingColors
            val floating = !open || panel == null
            val backdrop = if (floating) Modifier.background(Brush.verticalGradient(
                0f to palette.Surface.copy(alpha = 0f),
                .25f to palette.Surface.copy(alpha = .54f),
                .5f to palette.Surface.copy(alpha = .90f),
                .75f to palette.Surface.copy(alpha = .54f),
                1f to palette.Surface.copy(alpha = 0f),
            )) else Modifier
            val wheel: @Composable () -> Unit = {
                Box(Modifier.width(184.dp).testTag(tag)) {
                    val cursor = position ?: initial.toFloat()
                    val nearest = cursor.roundToInt()
                    val rows = if (open) 5 else 7
                    Box(Modifier.fillMaxWidth().height(row * rows).clipToBounds().then(backdrop)
                        .then(if (open) gesture else Modifier), contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).height(row)
                            .background(palette.Selection.copy(alpha = if (floating) .76f else 1f), RoundedCornerShape(7.dp)))
                        // Keep one hit target per favorite even with fewer favorites than rows.
                        val first = nearest - minOf(rows / 2, (entries.size - 1) / 2)
                        for (slot in first until first + minOf(entries.size, rows + 1)) {
                            val distance = slot - cursor
                            val i = slot.mod(entries.size)
                            if (abs(distance) >= (rows + 1) / 2f) continue
                            key(i) {
                                Box(Modifier.fillMaxWidth().height(row)
                                    .offset { IntOffset(0, (distance * step).roundToInt()) }
                                    .graphicsLayer { alpha = (1f - abs(distance) * .29f).coerceIn(.06f, 1f) }
                                    .testTag("$tag-$i")
                                    .semantics { selected = slot == nearest }
                                    .then(if (open) Modifier.clickable { finish(i) } else Modifier),
                                    contentAlignment = Alignment.Center) {
                                    val ink = if (slot == nearest) palette.Accent else palette.Ink
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (icon != null) Icon(icon(entries[i]), null, Modifier.size(17.dp), tint = ink)
                                        Text(label(entries[i]), maxLines = 1, color = ink, fontSize = 14.sp, lineHeight = 18.sp)
                                    }
                                    if (open && accessory != null) Box(Modifier.align(Alignment.CenterEnd)) { accessory(entries[i]) }
                                }
                            }
                        }
                    }
                }
            }
            if (!open || panel == null) wheel() else Surface(shape = RoundedCornerShape(12.dp), color = palette.Surface, contentColor = palette.Ink,
                border = BorderStroke(1.dp, palette.Border), shadowElevation = 8.dp) {
                panel(wheel, ::close)
            }
        }
    }
}
