package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.unitrading.chart.pine.PineTable
import com.unitrading.chart.pine.PineTableCell
import com.unitrading.chart.pine.PineTextVertical
import com.unitrading.chart.pine.PineTextAlign
import com.unitrading.chart.pine.pineChineseDrawingText
import kotlin.math.ceil

internal fun DrawScope.drawPineTables(
    tables: List<PineTable>, left: Float, right: Float, top: Float, bottom: Float, measurer: TextMeasurer,
    tooltip: PineTooltipHover? = null, hit: PineVisualHit? = null, chinese: Boolean = true,
) {
    if (tables.isEmpty() || right <= left || bottom <= top) return
    val availableWidth = right - left
    val availableHeight = bottom - top
    val pad = 3.dp.toPx()
    val rowPadding = 2.dp.toPx()
    val tooltipClip = tooltip?.let { Rect(left, top, right, bottom) }
    val constraints = Constraints(maxWidth = ceil(availableWidth).toInt().coerceIn(1, 2048))
    fun measure(cell: PineTableCell): TextLayoutResult? {
        val color = cell.color ?: return null
        if (color ushr 24 == 0 || cell.text.isEmpty()) return null
        return measurer.measure(if (chinese) pineChineseDrawingText(cell.text) else cell.text,
            pineObjectTextStyle(color, (cell.size.takeIf { it > 0 } ?: 14).coerceAtMost(200).toFloat(),
                cell.monospace, cell.textFormatting),
            maxLines = 3, overflow = TextOverflow.Ellipsis, constraints = constraints)
    }
    clipRect(left, top, right, bottom) {
        for (table in tables) {
            val widths = FloatArray(table.columns) { 1f }
            val heights = FloatArray(table.rows) { 1f }
            val regions = table.merges.associateBy { it.top * table.columns + it.left }
            val count = table.rows * table.columns
            val occupied = if (regions.isEmpty()) null else BooleanArray(count).also { mask ->
                for (region in table.merges) {
                    for (row in region.top..region.bottom) for (column in region.left..region.right) {
                        if (row != region.top || column != region.left) mask[row * table.columns + column] = true
                    }
                }
            }
            val layouts = arrayOfNulls<TextLayoutResult>(count)
            // Fit ordinary cells before merged spans, in insertion order. Only automatic
            // dimensions depend on text. Fixed-size cells can wait until after clipping.
            for (phase in 0..(if (regions.isEmpty()) 0 else 1)) {
                for ((idx, cell) in table.cells) {
                    if (occupied?.get(idx) == true) continue
                    val region = regions[idx]
                    if ((region != null) != (phase == 1)) continue
                    val row = idx / table.columns
                    val column = idx % table.columns
                    val layout = if (cell.width > 0 && cell.height > 0) null else measure(cell)
                    layouts[idx] = layout
                    val w = if (cell.width > 0) availableWidth * cell.width / 100 else (layout?.size?.width ?: 0) + 2 * pad
                    val h = if (cell.height > 0) availableHeight * cell.height / 100 else (layout?.size?.height ?: 0) + 2 * rowPadding
                    widths.fitSpan(column, region?.right ?: column, w)
                    heights.fitSpan(row, region?.bottom ?: row, h)
                }
            }
            val totalW = widths.sum()
            val totalH = heights.sum()
            val index = table.position.ordinal
            val x = left + ((availableWidth - totalW).coerceAtLeast(0f)) * (index % 3) / 2
            val y = top + ((availableHeight - totalH).coerceAtLeast(0f)) * (index / 3) / 2
            val xs = widths.tableEdges(x)
            val ys = heights.tableEdges(y)
            table.background?.takeIf { it ushr 24 != 0 }?.let {
                drawRect(Color(it), Offset(x, y), Size(totalW, totalH))
                hit?.rect(Rect(x, y, x + totalW, y + totalH))
            }
            val border = table.borderColor?.takeIf { table.borderWidth > 0 && it ushr 24 != 0 }?.let(::Color)
            val borderWidth = if (border == null) 0f else table.borderWidth.dp.toPx()
            val stroke = if (border != null) Stroke(borderWidth) else null
            // Anchors start inside the pane. The remaining cells only extend right/down.
            // Allow the inner half of a stroke to cross the clip even if its cell is outside.
            for (row in 0 until table.rows) {
                val y1 = ys[row]
                if (y1 >= bottom + borderWidth / 2f + 1f) break
                for (column in 0 until table.columns) {
                    val x1 = xs[column]
                    if (x1 >= right + borderWidth / 2f + 1f) break
                    val idx = row * table.columns + column
                    if (occupied?.get(idx) == true) continue
                    val inside = x1 < right && y1 < bottom
                    val cell = if (inside) table.cells[idx] else null
                    if (cell == null && border == null) continue
                    val region = regions[idx]
                    val x2 = xs[(region?.right ?: column) + 1]
                    val y2 = ys[(region?.bottom ?: row) + 1]
                    val point = Offset(x1, y1)
                    val cellSize = Size(x2 - x1, y2 - y1)
                    if (tooltip != null && tooltipClip != null && cell != null && cell.tooltip.isNotEmpty()) {
                        tooltip.hit(Rect(point, cellSize), tooltipClip, cell.tooltip)
                    }
                    cell?.background?.takeIf { it ushr 24 != 0 }?.let {
                        drawRect(Color(it), point, cellSize)
                        hit?.rect(Rect(point, cellSize))
                    }
                    if (border != null && stroke != null) {
                        drawRect(border, point, cellSize, style = stroke)
                        hit?.border(Rect(point, cellSize), borderWidth)
                    }
                    if (cell == null) continue
                    val layout = (if (cell.width > 0 && cell.height > 0) measure(cell) else layouts[idx]) ?: continue
                    val tx = when (cell.horizontal) {
                        PineTextAlign.LEFT -> x1 + pad
                        PineTextAlign.CENTER -> x1 + (cellSize.width - layout.size.width) / 2
                        PineTextAlign.RIGHT -> x2 - pad - layout.size.width
                    }
                    val ty = when (cell.vertical) {
                        PineTextVertical.TOP -> y1 + rowPadding
                        PineTextVertical.CENTER -> y1 + (cellSize.height - layout.size.height) / 2
                        PineTextVertical.BOTTOM -> y2 - rowPadding - layout.size.height
                    }
                    clipRect(x1, y1, x2, y2) { drawText(layout, topLeft = Offset(tx, ty)) }
                    if (hit != null) {
                        val textBounds = Rect(tx, ty, tx + layout.size.width, ty + layout.size.height).intersect(Rect(point, cellSize))
                        if (!textBounds.isEmpty) hit.rect(textBounds)
                    }
                }
            }
            if (table.frameWidth > 0) table.frameColor?.let {
                val width = table.frameWidth.dp.toPx()
                drawRect(Color(it), Offset(x, y), Size(totalW, totalH), style = Stroke(width))
                if (it ushr 24 != 0) hit?.border(Rect(x, y, x + totalW, y + totalH), width)
            }
        }
    }
}

private fun FloatArray.fitSpan(from: Int, to: Int, target: Float) {
    if (from == to) {
        this[from] = maxOf(this[from], target)
        return
    }
    val extra = (target - (from..to).sumOf { this[it].toDouble() }.toFloat()).coerceAtLeast(0f) / (to - from + 1)
    for (i in from..to) this[i] += extra
}

private fun FloatArray.tableEdges(start: Float) = FloatArray(size + 1).also { edges ->
    edges[0] = start
    for (i in indices) edges[i + 1] = edges[i] + this[i]
}
