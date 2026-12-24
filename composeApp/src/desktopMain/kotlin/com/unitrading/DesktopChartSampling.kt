package com.unitrading

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import com.unitrading.chart.ChartSampler
import com.unitrading.chart.ChartSampling
import org.jetbrains.skia.ContentChangeMode
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.Rect as SkRect
import kotlin.math.ceil
import kotlin.math.floor

// Limits count RGBA surface storage only. Temporary snapshots and GPU uploads are additional.
internal class ChartPixelBudget(private val total: Long = 32L * 1024 * 1024) {
    private var used = 0L
    @Synchronized fun acquire(pixels: Long): Boolean {
        if (pixels <= 0 || pixels > total - used) return false
        used += pixels
        return true
    }
    @Synchronized fun release(pixels: Long) {
        check(pixels in 0..used)
        used -= pixels
    }
}

private val desktopBudget = ChartPixelBudget()

internal class DesktopChartSampler(
    private val requested: ChartSampling,
    private val budget: ChartPixelBudget = desktopBudget,
    private val allocate: (Int, Int) -> Surface = { w,h -> Surface.makeRasterN32Premul(w,h) },
) : ChartSampler {
    private val scratch = CanvasDrawScope()
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var reserved = 0L
    private var retryAt = 0L
    private var closed = false
    internal var effective = ChartSampling.NATIVE
        private set

    private fun clear() {
        surface?.close()
        surface = null
        budget.release(reserved)
        reserved = 0L
        effective = ChartSampling.NATIVE
    }

    @Synchronized override fun release() {
        closed = true
        clear()
    }

    private fun buffer(w: Int, h: Int): Surface? {
        val now = System.nanoTime()
        if (w == width && h == height && (effective == requested || now - retryAt < 0)) return surface
        clear()
        width = w
        height = h
        retryAt = now + 5_000_000_000L
        for (mode in ChartSampling.entries.asReversed()) {
            if (mode > requested || mode == ChartSampling.NATIVE) continue
            val sw = (w * mode.quarters + 3) / 4
            val sh = (h * mode.quarters + 3) / 4
            val pixels = sw.toLong() * sh
            if (sw > 8192 || sh > 8192 || pixels > 16L*1024*1024 || !budget.acquire(pixels)) continue
            val created = try {
                allocate(sw, sh)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: RuntimeException) {
                null
            }
            if (created == null) {
                budget.release(pixels)
                continue
            }
            reserved = pixels
            effective = mode
            surface = created
            return created
        }
        return null
    }

    @Synchronized override fun draw(destination: DrawScope, bounds: Rect, paint: DrawScope.() -> Unit) {
        val left = floor(maxOf(0f, bounds.left))
        val top = floor(maxOf(0f, bounds.top))
        val right = ceil(minOf(destination.size.width, bounds.right))
        val bottom = ceil(minOf(destination.size.height, bounds.bottom))
        val w = (right-left).toInt()
        val h = (bottom-top).toInt()
        if (closed || requested == ChartSampling.NATIVE || w !in 1..8192 || h !in 1..8192) {
            if (surface != null) clear()
            width = 0
            destination.paint()
            return
        }
        val target = buffer(w, h) ?: return destination.paint()
        // Keep the original Compose size, density and input coordinates. Only the raster grows.
        val canvas = try {
            target.notifyContentWillChange(ContentChangeMode.DISCARD)
            target.canvas.also { it.clear(0) }.asComposeCanvas()
        } catch (_: OutOfMemoryError) {
            clear()
            return destination.paint()
        }
        scratch.draw(destination, destination.layoutDirection, canvas, destination.size) {
            withTransform({
                scale(target.width / w.toFloat(), target.height / h.toFloat(), Offset.Zero)
                translate(-left, -top)
            }) { paint() }
        }
        target.makeImageSnapshot().use { frame ->
            destination.drawContext.canvas.nativeCanvas.drawImageRect(frame,
                SkRect.makeWH(target.width.toFloat(), target.height.toFloat()),
                SkRect.makeLTRB(left, top, right, bottom),
                SamplingMode.LINEAR, null, true)
        }
    }
}
