package com.unitrading.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import com.unitrading.ui.LocalizedText as Text
import com.unitrading.ui.LocalizedIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal val LocalTicketHandle = compositionLocalOf<Modifier> { Modifier }

/** Non-modal in-window ticket; only the ticket itself handles input, leaving the remaining chart interactive. */
@Composable
internal fun FullscreenOrderOverlay(symbol: String, onClose: () -> Unit, compact: Boolean = false, integrated: Boolean = false, content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().then(if (compact) Modifier.imePadding() else Modifier)) {
        val touch = compact && integrated
        val portrait = touch && maxHeight > maxWidth
        val colors = TradingColors
        val w = minOf(if (touch) 384.dp else if (compact) 288.dp else if (integrated) 420.dp else 380.dp, (maxWidth - 16.dp).coerceAtLeast(1.dp))
        val h = minOf(if (touch) 740.dp else if (compact) 460.dp else if (integrated) w * (876f / 520f) else 720.dp, (maxHeight - 16.dp).coerceAtLeast(1.dp))
        val density = LocalDensity.current
        val maxX = with(density) { (maxWidth - w).toPx().coerceAtLeast(0f) }
        var measured by remember { mutableIntStateOf(0) }
        val maxY = with(density) {
            (maxHeight.toPx() - if (integrated && measured > 0) measured.toFloat() else h.toPx()).coerceAtLeast(0f)
        }
        var left by remember { mutableFloatStateOf(Float.NaN) }
        var top by remember { mutableFloatStateOf(Float.NaN) }
        val x = if (left.isNaN()) { if (touch && !portrait) (maxX - with(density) { 62.dp.toPx() }).coerceAtLeast(0f) else maxX / 2f } else left.coerceIn(0f, maxX)
        val y = if (top.isNaN()) { if (portrait) maxY else maxY / 2f } else top.coerceIn(0f, maxY)
        val handle = Modifier.pointerInput(maxX, maxY) {
            detectDragGestures { change, amount ->
                left = ((if (left.isNaN()) x else left) + amount.x).coerceIn(0f, maxX)
                top = ((if (top.isNaN()) y else top) + amount.y).coerceIn(0f, maxY)
                change.consume()
            }
        }.testTag("fullscreen-ticket-drag")
        Surface(Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }.width(w)
            .then(if (integrated) Modifier.heightIn(max = h).onSizeChanged { measured = it.height } else Modifier.height(h))
            .testTag("fullscreen-order-ticket"), shape = RoundedCornerShape(if (integrated) 17.dp else 12.dp),
            color = MaterialTheme.colorScheme.surface, shadowElevation = 12.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            if (integrated) CompositionLocalProvider(LocalTicketHandle provides handle) {
                content(Modifier.fillMaxWidth())
            } else Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(44.dp).then(handle).padding(start = 10.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(AppIcons.DragIndicator, null, Modifier.size(18.dp), tint = colors.Muted)
                    Text("下单 · $symbol", Modifier.weight(1f).padding(start = 6.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                    ActionIcon(AppIcons.Close, "关闭悬浮下单窗", "fullscreen-ticket-close", onClick = onClose)
                }
                DividerLine()
                content(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}
