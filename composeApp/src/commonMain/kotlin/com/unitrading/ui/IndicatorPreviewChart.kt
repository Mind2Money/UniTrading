package com.unitrading.ui

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Fixed illustrative series from the design. Never subscribe to quotes or execute
// user scripts while scrolling the catalog or opening a preview.
private val demoPrices = intArrayOf(
    106,111,102,97,100,106,94,83,87,78,66,71,59,64,55,44,37,44,55,49,61,68,62,72,77,66,68,
    58,62,52,45,50,39,31,35,24,34,44,40,51,57,53,69,85,79,88,97,87,91,77,80,70,74,60,
)
private val sparkPrices = intArrayOf(24,25,22,24,18,21,14,12,16,13,15,17,20,18,22,20,15,17,13,10,13,6,10,7,9,4,6,3)
private val trendPath = intArrayOf(0,21,8,21,8,24,17,24,17,16,29,16,29,10,41,10,41,15,53,15,53,22,63,22,63,10,72,10,72,6,79,6)

private class PreviewNoise(seed: Int) {
    private var state = seed.toUInt()
    operator fun invoke(): Float {
        state = state * 1664525u + 1013904223u
        return state.toFloat() / 4294967296f
    }
}

private inline fun DrawScope.previewViewport(w: Float, h: Float, draw: DrawScope.() -> Unit) {
    val factor = min(size.width / w, size.height / h)
    if (factor <= 0f) return
    withTransform({
        translate((size.width - factor * w) / 2, (size.height - factor * h) / 2)
        scale(factor, factor, Offset.Zero)
    }, draw)
}

private inline fun DrawScope.previewLine(n: Int, ink: Color, stroke: Float, point: (Int) -> Offset) {
    val path = Path()
    repeat(n) { i ->
        val p = point(i)
        if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y)
    }
    drawPath(path, ink, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

@Composable
internal fun IndicatorSpark(kind: String, modifier: Modifier, id: String = "") {
    val p = LocalIndicatorPalette.current
    val k = if (kind == "osc") "momentum" else kind
    Canvas(modifier.clipToBounds()) {
        val rng = PreviewNoise(135 + (id.lastOrNull()?.code ?: k.lastOrNull()?.code ?: 0) * 5)
        previewViewport(80f, 34f) {
            when (k) {
                "profile", "volume", "momentum" -> {
                    repeat(20) { i ->
                        val n = sin(i * .39f - .45f) * 8 + (rng() - .5f) * 8
                        val x = i * 4f
                        when (k) {
                            "profile" -> drawRoundRect(p.purple, Offset(x, 17f - n), Size(2.7f, 13f + n),
                                CornerRadius(.55f), alpha = .5f + rng() * .5f)
                            "volume" -> {
                                val h = 4f + rng() * 24
                                drawRoundRect(if (rng() > .38f) p.up else p.down, Offset(x, 30f - h),
                                    Size(2.6f, h), CornerRadius(1f), alpha = .9f)
                            }
                            else -> drawRoundRect(if (n > 0) p.up else p.down, Offset(x, 16f - max(n, 0f)),
                                Size(2.7f, abs(n)), CornerRadius(.4f), alpha = .85f)
                        }
                    }
                    if (k == "momentum") previewLine(40, p.gold, 1.2f) { i ->
                        Offset(i * 2f, 16f - 11f * sin(i * .19f - 1.2f))
                    }
                }
                "gap", "levels" -> {
                    val color = if (k == "gap") p.up else p.gold
                    drawRect(color, Offset(15f, 12f), Size(52f, 7f), alpha = .2f)
                    for (y in listOf(12f, 19f)) drawLine(color, Offset(15f, y), Offset(67f, y), 1f)
                    var price = 22f
                    repeat(18) { i ->
                        val base = when {
                            k == "levels" -> 15f + 8 * sin(i * .55f)
                            i < 6 -> 24f
                            i < 10 -> 10f
                            i < 14 -> 15f
                            else -> 6f
                        }
                        val y = base + (rng() - .5f) * 10f
                        val x = 2f + i * 4.4f
                        val ink = if (y < price) p.up else p.down
                        drawLine(ink, Offset(x, y - 3), Offset(x, price + 3), 1f)
                        drawRect(ink, Offset(x - 1.35f, min(y, price)), Size(2.7f, abs(y - price) + .5f))
                        price = y
                    }
                }
                "bands", "ma" -> for (j in -1..1) {
                    previewLine(40, when (j) { 0 -> p.gold; 1 -> p.purple; else -> p.blue }, 1.35f) { i ->
                        Offset(i * 2f, 21f - i * .23f + 4.4f * sin(i * .27f + j * .55f) +
                            j * (6.5f + 1.8f * sin(i * .6f)))
                    }
                }
                "trend" -> previewLine(trendPath.size / 2, p.purple, 1.7f) { i ->
                    Offset(trendPath[2 * i].toFloat(), trendPath[2 * i + 1].toFloat())
                }
                else -> {
                    val area = Path().apply {
                        moveTo(0f, 33f)
                        sparkPrices.forEachIndexed { i, y -> lineTo(i * 2.92f, y + 2f) }
                        lineTo(79f, 33f)
                        close()
                    }
                    drawPath(area, Brush.verticalGradient(listOf(p.blue.copy(alpha = .36f), p.blue.copy(alpha = 0f)), 5f, 33f))
                    previewLine(sparkPrices.size, p.blue, 1.65f) { i -> Offset(i * 2.92f, sparkPrices[i] + 2f) }
                }
            }
        }
    }
}

@Composable
internal fun IndicatorPreviewChart(kind: String, modifier: Modifier) {
    val p = LocalIndicatorPalette.current
    val meter = rememberTextMeasurer(10)
    val k = if (kind == "osc") "momentum" else kind
    val caption = reviewText("指标效果示例", "Illustrative indicator chart")
    Canvas(modifier.clipToBounds().semantics { contentDescription = caption }) {
        val random = PreviewNoise(87)
        val pane = k == "smt" || k == "volume" || k == "momentum"
        fun x(i: Int) = 13f + i * 5.72f
        fun y(i: Int) = demoPrices[max(0, i)] * (if (pane) .96f else 1.38f) + if (pane) 0f else -1f
        fun label(text: String, x: Float, y: Float, ink: Color, font: Float = 11f, center: Boolean = false) {
            val layout = meter.measure(text, TextStyle(fontSize = font.toSp(), fontFeatureSettings = "tnum"))
            val left = if (center) x - layout.size.width / 2f else x
            drawText(layout, ink, Offset(left, y - layout.firstBaseline))
        }
        previewViewport(330f, 197f) {
            repeat(5) { i ->
                val a = 24f + i * 36
                val b = 23f + i * 70
                drawLine(p.grid, Offset(12f, a), Offset(318f, a), .8f)
                drawLine(p.grid, Offset(b, 4f), Offset(b, 171f), .8f)
                label(if (i == 0) "09:30" else "${i + 9}:30", b, 188f, p.dim, 10.5f, true)
            }
            if (pane) drawLine(p.line, Offset(0f, 121f), Offset(330f, 121f), 1f)
            when (k) {
                "gap" -> {
                    fun band(x: Float, y: Float, w: Float, color: Color) {
                        drawRect(color, Offset(x, y), Size(w, 12f), alpha = .16f)
                        drawLine(color, Offset(x, y), Offset(x + w, y), 1f)
                        drawLine(color, Offset(x, y + 12), Offset(x + w, y + 12), 1f)
                    }
                    band(46f, 104f, 154f, p.up)
                    band(184f, 68f, 134f, p.down)
                    band(75f, 129f, 240f, p.up)
                }
                "levels" -> for (v in listOf(47f, 97f, 134f)) {
                    drawLine(if (v == 97f) p.gold else p.purple, Offset(12f, v), Offset(318f, v), 1.2f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 3f)))
                }
            }
            val count = demoPrices.size
            val candles = FloatArray(count * 3) { random() }
            if (k == "profile") {
                repeat(34) { i ->
                    val length = 9f + abs(sin(i / 4.1f) * sin(i / 9f)) * 70 + random() * 12
                    drawRect(p.purple, Offset(318f - length, i * 4.35f + 14), Size(length, 3.5f), alpha = .5f)
                }
                drawLine(p.gold, Offset(10f, 97f), Offset(318f, 97f), 1.35f)
            }
            repeat(count) { i ->
                val open = y(i - 1) + candles[i * 3] * 3 - 1.5f
                val close = y(i)
                val top = min(open, close)
                val bottom = max(open, close)
                val color = if (close < open) p.up else p.down
                drawLine(if (close < open) p.upWick else p.downWick, Offset(x(i), top - candles[i * 3 + 1] * 6),
                    Offset(x(i), bottom + candles[i * 3 + 2] * 6), 1.15f)
                drawRoundRect(color, Offset(x(i) - 1.85f, top), Size(3.7f, max(1.45f, bottom - top)), CornerRadius(.45f))
            }
            when (k) {
                "smt" -> {
                    previewLine(count, p.purple, 1.7f) { i ->
                        Offset(x(i), 112f + demoPrices[i] * .42f + i * .53f - 4.7f * cos((i - 16) * .29f) - 1.2f * max(0, i - 38))
                    }
                    fun divergence(a: Float, b: Float) {
                        val start = Offset(x(16), a)
                        val end = Offset(x(35), b)
                        drawLine(p.gold, start, end, 1.65f)
                        drawCircle(p.gold, 2.6f, start)
                        drawCircle(p.gold, 2.6f, end)
                    }
                    divergence(29f, 16f)
                    divergence(130f, 138f)
                    label("SMT", 166f, 15f, p.gold, 11.5f, true)
                    label("NQ", 12f, 21f, p.text)
                    label("ES", 12f, 137f, p.purple)
                }
                "volume", "momentum" -> {
                    val volume = k == "volume"
                    repeat(count) { i ->
                        val height = if (volume) 5f + random() * 35 else sin(i * .29f) * 16 + random() * 4
                        val green = if (volume) demoPrices[i] <= demoPrices[max(i - 1, 0)] else height > 0
                        val top = (if (volume) 168f else 146f) - max(height, 0f)
                        drawRoundRect(if (green) p.up else p.down, Offset(x(i) - 1.85f, top), Size(3.7f, abs(height)),
                            CornerRadius(.5f), alpha = .83f)
                    }
                    if (!volume) previewLine(count, p.gold, 1.3f) { i -> Offset(x(i), 146f - sin((i - 3) * .29f) * 19) }
                }
                "ma", "trend", "bands" -> {
                    val mean = FloatArray(count) { i ->
                        var sum = 0f
                        repeat(9) { j -> sum += y(i - j) }
                        sum / 9f
                    }
                    previewLine(count, p.gold, 1.6f) { i -> Offset(x(i), mean[i]) }
                    if (k != "ma") {
                        previewLine(count, p.purple, 1.3f) { i -> Offset(x(i), mean[i] + 21) }
                        previewLine(count, p.blue, 1.3f) { i -> Offset(x(i), mean[i] - 21) }
                    }
                }
            }
        }
    }
}
