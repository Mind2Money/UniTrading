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
        val density = LocalDensity.current
        val tablet = compact && (integrated || LocalTabletWorkspace.current)
        // Keep the portrait anchor when the keyboard temporarily shortens this workspace.
        val ime = WindowInsets.ime.getBottom(density) > 0
        var unobscured by remember(maxWidth) { mutableStateOf(maxHeight) }
        if (tablet && !ime && maxHeight != unobscured) SideEffect { unobscured = maxHeight }
        val portrait = tablet && (LocalTabletPresentation.current?.portrait
            ?: ((if (ime) maxOf(unobscured, maxHeight) else maxHeight) > maxWidth))
        val colors = TradingColors
        val cardWidth = when {
            tablet -> {
                val target = maxWidth * (if (portrait) .48f else .36f)
                // Leave part of the chart available for adjusting entry and protection lines.
                minOf(maxWidth * .68f, target.coerceIn(328.dp, 384.dp) * TabletPanelScale * density.fontScale.coerceIn(1f, 1.125f))
            }
            compact -> 288.dp
            integrated -> 420.dp
            else -> 380.dp
        }
        val w = minOf(cardWidth, (maxWidth - 16.dp).coerceAtLeast(1.dp))
        val cardHeight = when {
            portrait && !ime -> minOf(740.dp, maxHeight * .72f)
            tablet -> 740.dp
            compact -> 460.dp
            integrated -> w * (876f / 520f)
            else -> 720.dp
        }
        val available = (maxHeight - 16.dp).coerceAtLeast(1.dp)
        val h = minOf(cardHeight, available) * if (tablet && available >= 480.dp) TabletPanelScale else 1f
        val margin = with(density) { if (tablet) 8.dp.toPx() else 0f }
        val maxX = with(density) { ((maxWidth - w).toPx() - margin).coerceAtLeast(margin) }
        var measured by remember { mutableIntStateOf(0) }
        val maxY = with(density) {
            val actual = if (integrated && measured > 0) measured.toFloat() else h.toPx()
            (maxHeight.toPx() - actual - margin).coerceAtLeast(margin)
        }
        var left by remember(portrait) { mutableFloatStateOf(Float.NaN) }
        var top by remember(portrait) { mutableFloatStateOf(Float.NaN) }
        val startX = if (tablet && !portrait) maxX - with(density) { 54.dp.toPx() } else (margin + maxX) / 2f
        val startY = if (portrait) maxY else (margin + maxY) / 2f
        val x = (if (left.isNaN()) startX else left).coerceIn(margin, maxX)
        val y = (if (top.isNaN()) startY else top).coerceIn(margin, maxY)
        val handle = Modifier.pointerInput(maxX, maxY, portrait, margin) {
            detectDragGestures { change, amount ->
                // A resize can leave the last drag outside the new bounds. Resume at the visible edge.
                left = ((if (left.isNaN()) x else left.coerceIn(margin, maxX)) + amount.x).coerceIn(margin, maxX)
                top = ((if (top.isNaN()) y else top.coerceIn(margin, maxY)) + amount.y).coerceIn(margin, maxY)
                change.consume()
            }
        }.testTag("fullscreen-ticket-drag")
        Surface(Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }.width(w)
            .then(if (integrated) Modifier.heightIn(max = h).onSizeChanged { measured = it.height } else Modifier.height(h))
            .reportTicketBounds().testTag("fullscreen-order-ticket"), shape = RoundedCornerShape(if (integrated) 17.dp else 12.dp),
            color = MaterialTheme.colorScheme.surface, shadowElevation = 12.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            TabletPanelDensity(tablet, host = density) {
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
}
