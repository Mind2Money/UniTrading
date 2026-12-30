package com.unitrading.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.unitrading.broker.Candle
import com.unitrading.chart.*
import kotlin.math.roundToInt

internal val LocalFlowSync = compositionLocalOf<ChartPaneSynchronization?> { null }

/** A received window is display-only. Only gestures, initial alignment or a following
 * source publish, so a clamp at the session boundary can never move the source. */
@Composable
internal fun linkedFlowWindow(
    data: FlowView, nav: FlowTime, cursor: FlowCursor, local: FlowWindow, inset: Float = 0f,
    columns: Boolean = false,
): FlowWindow? {
    val link = LocalFlowSync.current ?: return local
    val bars = data.candles
    if (bars.isEmpty() || local.end > bars.size) return local
    val period = data.query.period.millis
    val contract = data.frame.contract?.instrument?.executionSymbol ?: LocalFlowTicker.current.orEmpty()
    val own = local.axis(inset).chartViewport(bars.size, local.start)
    val serial = nav.interaction
    var handled by remember(link, nav) { mutableStateOf(serial) }
    val gesture = serial != handled
    val remote = link.remoteView.takeUnless { gesture }
    val requested = link.requestedSource
    val follow = link.followingSource && local.following
    LaunchedEffect(link, requested, follow, serial, bars.last().timeMs, own) {
        if (link.syncView && (gesture || requested || follow)) {
            own.timeWindow(bars, period)?.let { link.workspace.move(link.chart, it.copy(followsLatest = local.following)) }
        }
        handled = serial
    }
    DisposableEffect(cursor, link, contract, period) {
        onDispose {
            cursor.publish = null
            cursor.remote = null
            link.workspace.clearCursor(link.chart)
        }
    }
    val visible = remote?.let {
        val view = own.alignedWith(it, bars, period, link.settings.dateRange)
        val range = view.range(bars.size)
        if (range.isEmpty()) {
            SideEffect { cursor.publish = null; cursor.remote = null }
            Box(Modifier.fillMaxSize().testTag("flow-outside-session"), contentAlignment = Alignment.Center) {
                FlowChip("此时段无订单流 · 返回最新", false, "flow-sync-latest") { nav.latest() }
            }
            return null
        }
        local.aligned(nav, bars, view, range, it.followsLatest, columns)
    } ?: local
    val axis = visible.axis(inset)
    val tick = data.frame.contract?.instrument?.tickSize ?: 1L
    val decimals = data.frame.contract?.instrument?.priceDecimals
    val remoteCursor = link.remoteCursor
    val range = cursor.priceRange
    val incoming = remoteCursor?.toFlowPointer(bars, period, contract, visible.start, axis, range, columns, decimals)
    SideEffect {
        cursor.publish = if (!link.settings.crosshair) null else { point ->
            if (point == null) link.workspace.clearCursor(link.chart)
            else {
                val time = point.timeOn(axis, period) { bars[visible.start + it].timeMs }
                val price = if (point.origin == "price" || point.origin == "ladder")
                    cursor.priceRange?.valueAt(point.y, tick) else null
                link.workspace.point(LinkedChartCursor(link.chart, contract, time, price, priceDecimals = decimals))
            }
        }
        cursor.synchronize(incoming, remoteCursor != null,
            link.settings.crosshair && link.workspace.cursor?.chart == link.chart)
    }
    return visible
}

internal fun LinkedChartCursor.toFlowPointer(bars: List<Candle>, period: Long, contract: String,
    start: Int, axis: FlowAxis, scale: FlowRange?, ladder: Boolean, decimals: Int? = null): FlowPointer? {
    if (axis.count == 0) return null
    val slot = slotIn(bars, period, null, contract) ?: return null
    val projected = slot !in bars.indices
    if (!projected && slot - start !in 0 until axis.count) return null
    val center = axis.x(slot - start)
    val x = cursorSlotX(center, axis.step, 0f, 1f)
        ?: if (projected) center.coerceIn(0f, 1f) else return null
    val y = priceFor(contract, decimals)?.let { scale?.fraction(it) }?.takeIf { it in 0f..1f }
    return FlowPointer(if (y == null) "time" else if (ladder) "ladder" else "price", x, y ?: 0f, time.takeIf { projected })
}

private fun FlowWindow.aligned(nav: FlowTime, bars: List<Candle>, view: ChartViewport, range: IntRange,
                               following: Boolean, columns: Boolean): FlowWindow {
    val count = range.last - range.first + 1
    val slots = view.count.roundToInt().coerceAtLeast(1)
    // The table has whole cells. The canvas can also represent partially visible candles.
    val projected = if (columns) FlowAxis(count) else FlowAxis(count, 0f, slots,
        (range.first - view.start(bars.size)).toFloat(), view.count.toFloat().coerceAtLeast(.0001f))
    fun act(change: (ChartViewport) -> ChartViewport) {
        nav.adopt(bars, change(view).bounded(bars.size))
    }
    return FlowWindow(range.first, count, following,
        applyZoom = { factor, x ->
            if (factor > 0f && factor.isFinite()) act { old ->
                val n = (old.count / factor).coerceIn(1.0, maxOf(old.count, bars.size.toDouble()))
                ChartViewport(n, old.offset + (old.count - n) * (1 - x.coerceIn(0f, 1f)))
            }
        },
        applyPan = { dx -> if (dx.isFinite() && dx != 0f) act { it.pan(dx, 1f, bars.size) } },
        applyMove = { index -> act { it.copy(offset = bars.size - it.count - index) } },
        slots = slots, linkedAxis = projected)
}
