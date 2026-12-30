package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerIcon
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import com.unitrading.broker.formatFixed

@Serializable
internal data class ZonePreset(val name: String, val color: String, val text: String, val opacity: Int = 15)

internal val zonePresets = listOf(
    ZonePreset("需求区", "#089981", "Demand"), ZonePreset("供应区", "#E44856", "Supply"),
    ZonePreset("支撑区", "#2962FF", "支撑"), ZonePreset("压力区", "#F18428", "压力"),
    ZonePreset("FVG", "#9151D2", "FVG", 10), ZonePreset("震荡区", "#D8AC25", "Range", 10),
)

internal val zoneOptions = linkedMapOf("high" to "上沿", "low" to "下沿", "mid" to "中间价",
    "span" to "价差", "ticks" to "Tick 数", "percent" to "百分比", "bars" to "K 线数量")

internal fun zoneValues(d: Drawing, ctx: DrawingContext): List<String> {
    if (d.points.size < 2 || d.style.zoneFields.isEmpty()) return emptyList()
    val (a, b) = d.points
    val lo = minOf(a.price, b.price)
    val hi = maxOf(a.price, b.price)
    val span = hi - lo
    val c = ctx.coords
    val bars = abs(c.index(a) - c.index(b)).roundToLong() + 1
    // A geometric midpoint may lie between price ticks. Display the extra half-unit exactly.
    val midpoint = lo + span / 2
    val middle = if (midpoint == midpoint.toLong().toDouble()) ctx.instrument.formatPrice(midpoint.toLong())
        else (if (midpoint < 0) "-" else "") + formatFixed(abs(midpoint).toLong(), ctx.instrument.priceDecimals) +
            (if (ctx.instrument.priceDecimals == 0) ".5" else "5")
    return buildList {
        for (field in zoneOptions.keys) if (field in d.style.zoneFields) add(when (field) {
            "high" -> "上 ${ctx.price(hi)}"
            "low" -> "下 ${ctx.price(lo)}"
            "mid" -> "中 $middle"
            "span" -> "Δ ${ctx.price(span)}"
            "ticks" -> "${ctx.ticks(span)} Tick"
            "percent" -> if (lo == 0.0) "—%" else "${formatRatio(100 * span / abs(lo), 2)}%"
            else -> "$bars 根K线"
        })
    }
}

internal val DrawingTool.shapeCaption get() = this == DrawingTool.RECTANGLE || this == DrawingTool.ROTATED_RECTANGLE ||
    this == DrawingTool.CIRCLE || this == DrawingTool.ELLIPSE

internal val DrawingTool.lineCaption get() = when (this) {
    DrawingTool.TREND_LINE, DrawingTool.INFO_LINE, DrawingTool.RAY, DrawingTool.EXTENDED_LINE,
    DrawingTool.HORIZONTAL_LINE, DrawingTool.HORIZONTAL_RAY, DrawingTool.VERTICAL_LINE, DrawingTool.ARROW,
    DrawingTool.PARALLEL_CHANNEL, DrawingTool.FLAT_TOP_BOTTOM, DrawingTool.DISJOINT_CHANNEL -> true
    else -> false
}

internal fun DrawingScene.lineTextAt(point: Offset, density: Float): Boolean {
    val caption = captionBox ?: return false
    if (parts.any { it is TextPart && it.box == caption && it.containsLabel(point, 2f * density) }) return true
    val segment = parts.filterIsInstance<PolyPart>().firstOrNull { it.stroke != null && it.points.size == 2 }
    val center = if (drawing.tool == DrawingTool.HORIZONTAL_RAY && segment != null)
        mid(segment.points.first(), segment.points.last()) else caption.center
    val length = segment?.let { distance(it.points.first(), it.points.last()) } ?: 150f * density
    val radius = minOf(32f * density, length * .2f)
    return distance(center, point) <= radius ||
        drawing.points.size >= 2 && handles.size >= 2 && distance(mid(handles[0].position, handles[1].position), point) <= radius
}

internal enum class PointerShape { MOVE, NS, EW, NWSE, NESW }
internal expect fun drawingPointer(shape: PointerShape): PointerIcon

internal fun DrawingHit.pointerShape(ctx: DrawingContext): PointerShape {
    if (this !is DrawingHit.Grab) return PointerShape.MOVE
    if (drawing.tool.isTextBlock && handle == TEXT_RESIZE) return PointerShape.EW
    val points = drawing.points
    return when (drawing.tool) {
        DrawingTool.RECTANGLE -> when (handle) {
            4, 5 -> PointerShape.NS
            6, 7 -> PointerShape.EW
            else -> {
                val delta = ctx.coords.offset(points[1]) - ctx.coords.offset(points[0])
                if ((delta.x * delta.y >= 0) == (handle < 2)) PointerShape.NWSE else PointerShape.NESW
            }
        }
        DrawingTool.HORIZONTAL_LINE, DrawingTool.LONG_POSITION, DrawingTool.SHORT_POSITION -> PointerShape.NS
        DrawingTool.VERTICAL_LINE -> PointerShape.EW
        else -> {
            if (points.size < 2) return PointerShape.MOVE
            val delta = ctx.coords.offset(points[1]) - ctx.coords.offset(points[0])
            val v = if (handle >= 2) Offset(-delta.y, delta.x) else delta
            when {
                abs(v.x) > 2 * abs(v.y) -> PointerShape.EW
                abs(v.y) > 2 * abs(v.x) -> PointerShape.NS
                v.x * v.y < 0 -> PointerShape.NESW
                else -> PointerShape.NWSE
            }
        }
    }
}

internal fun DrawingContext.snapLabel(anchor: DrawingPoint): String? {
    val bar = coords.candles.getOrNull(coords.index(anchor).roundToInt()) ?: return null
    val names = if (english) listOf("Open", "High", "Low", "Close") else listOf("开", "高", "低", "收")
    val values = listOf(bar.open, bar.high, bar.low, bar.close)
    val matched = names.filterIndexed { i, _ -> values[i].toDouble() == anchor.price }
    val source = matched.joinToString("/").ifEmpty { if (english) "Indicator" else "指标" }
    return "$source  ${price(anchor.price)}"
}

internal fun DrawingContext.drawingHint(scenes: List<DrawingScene>, hovered: String?, snap: Pair<Offset, String>?): TextPart? {
    val plot = coords.plot
    val hint = if (snap != null) snap else {
        val scene = scenes.firstOrNull { it.drawing.id == hovered } ?: return null
        if (scene.drawing.tool != DrawingTool.RECTANGLE || scene.drawing.text.isNotBlank()) return null
        (scene.captionCenter ?: scene.captionBox?.center ?: return null) to (if (english) "+ Add text" else "＋ 添加文字")
    }
    val size = measure(hint.second, 12f, false, false, null)
    val pad = density * 3f
    val width = size.width + 2 * pad
    val height = size.height + 2 * pad
    if (plot.width < width || plot.height < height) return null
    val x = (hint.first.x - width / 2).coerceIn(plot.left, plot.right - width)
    val y = (hint.first.y - if (snap == null) height / 2 else height + density * 12f)
        .coerceIn(plot.top, plot.bottom - height)
    val box = androidx.compose.ui.geometry.Rect(x, y, x + width, y + height)
    return TextPart(hint.second, box, ink.copy(alpha = if (snap == null) .55f else .95f),
        12f, false, false, surface.copy(alpha = if (snap == null) .55f else .95f), null, pad, pad, 0f, null, false)
}

internal fun Drawing.shiftTo(pointer: Offset, reference: Offset, ctx: DrawingContext): Drawing {
    val c = ctx.coords
    if (tool == DrawingTool.ANCHORED_TEXT) return translate(this, 0.0, 0.0, pointer - reference, ctx)
    if (tool.isTextBlock) return copy(points = points.map { c.pointAt(c.offset(it) + (pointer - reference), snapToBar = false) })
    val bars = ((pointer.x - reference.x) / c.step).roundToInt().toDouble()
    val price = ctx.snapToTick(c.priceAt(pointer.y) - c.priceAt(reference.y))
    return translate(this, bars, price, pointer - reference, ctx)
}

internal fun Drawing.moveOrigin(ctx: DrawingContext): Offset {
    val c = ctx.coords
    if (tool == DrawingTool.ANCHORED_TEXT) return textBounds(ctx, captionFor(ctx)).box.topLeft
    if (tool.screenAnchored) return Offset(c.plot.left + c.plot.width * param("screenX", .25).toFloat(),
        c.plot.top + c.plot.height * param("screenY", .25).toFloat())
    return points.firstOrNull()?.let { c.offset(it) } ?: c.plot.center
}
