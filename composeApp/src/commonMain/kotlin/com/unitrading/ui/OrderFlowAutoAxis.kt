package com.unitrading.ui

import androidx.compose.runtime.*
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.floor

/** Keep the opposite edge fixed during a breakout. Round outward to the tick grid. */
internal data class FlowBounds(val low: Double, val high: Double) {
    val span get() = high - low

    fun extend(data: FlowBounds, tick: Double, pad: Double, previous: FlowBounds? = null): FlowBounds {
        val margin = maxOf(tick, span * .08, pad * .72)
        val reserve = maxOf(tick * 2, span * .15, pad * 1.1)
        // A larger span on one side must not pull the stationary edge along with it.
        val falls = previous == null || data.low < previous.low || data.low <= low
        val rises = previous == null || data.high > previous.high || data.high >= high
        val bottom = if (falls && data.low < low + margin) minOf(low, floor((data.low - reserve) / tick) * tick) else low
        val top = if (rises && data.high > high - margin) maxOf(high, ceil((data.high + reserve) / tick) * tick) else high
        return FlowBounds(bottom, top)
    }

    fun mix(to: FlowBounds, amount: Double) =
        FlowBounds(low + (to.low - low) * amount, high + (to.high - high) * amount)

    fun contains(data: FlowBounds) = low <= data.low && high >= data.high
}

/** Only animate presentation coordinates. The range consumed by hit testing, annotations
 * and the canvas is identical. A gap is visible even before the animation's first frame. */
@Composable
internal fun liveFlowRange(
    scale: FlowScale, data: FlowBounds, pad: Double, tick: Long, follow: Boolean,
    frozen: FlowRange?, session: Any, width: Int, height: Float,
): FlowRange {
    if (frozen != null) return frozen
    val minimum = tick * 4.0
    val margin = maxOf(pad, (minimum - data.span) / 2)
    val fit = FlowBounds(data.low - margin, data.high + margin)
    if (!scale.auto || !follow) return scale.range(fit.low, fit.high, minimum)
    return key(scale, session, tick, width, height) {
        var target by remember { mutableStateOf(fit) }
        var current by remember { mutableStateOf(fit) }
        val ticks = remember { FlowTickInterval() }
        val previous = remember { arrayOf(data) }
        val next = target.extend(data, tick.toDouble(), margin, previous[0])
        SideEffect { previous[0] = data }
        val expanded = next != target
        if (expanded) SideEffect { target = next }
        val latest by rememberUpdatedState(fit)
        val shrink = !expanded && fit.span < target.span * .78 && target.contains(fit)
        LaunchedEffect(shrink, target) {
            if (shrink) {
                delay(2_000)
                if (target.contains(latest) && latest.span < target.span * .78) target = latest
            }
        }
        LaunchedEffect(next) {
            val start = current
            if (next == start) return@LaunchedEffect
            if (!start.contains(data)) {
                current = next
                return@LaunchedEffect
            }
            val first = withFrameNanos { it }
            do {
                val t = withFrameNanos { ((it - first) / 150_000_000.0).coerceIn(0.0, 1.0) }
                current = start.mix(next, t * (2 - t))
            } while (t < 1.0)
        }
        val bounds = if (current.contains(data)) current else next
        scale.range(bounds.low, bounds.high, minimum).also { it.intervals = ticks }
    }
}

/** Hysteresis around the 1/2/5 label boundaries avoids alternating strides. */
internal class FlowTickInterval {
    private var previous = 0.0
    fun choose(desired: Double, candidate: Double): Double {
        if (previous > 0.0 && desired in previous * .37..previous * 1.12) return previous
        previous = candidate
        return candidate
    }
}
