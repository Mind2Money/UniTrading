package com.unitrading.chart

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.unitrading.chart.pine.PineTable
import com.unitrading.chart.pine.PineTableRegion
import com.unitrading.chart.pine.PineTextVertical
import com.unitrading.chart.pine.PineTextAlign
import com.unitrading.chart.pine.pineChineseDrawingText
import kotlin.math.ceil

internal fun DrawScope.drawPineTables(
    tables: List<PineTable>, left: Float, right: Float, top: Float, bottom: Float, measurer: TextMeasurer,
    tooltip: PineTooltipHover? = null, hit: PineVisualHit? = null, translateScriptText: Boolean = true,
) {
    if (tables.isEmpty() || right <= left || bottom <= top) return
    val availableWidth = right - left
    val availableHeight = bottom - top
    val pad = 3.dp.toPx()
    val rowPadding = 2.dp.toPx()
    val tooltipClip = tooltip?.let { Rect(left, top, right, bottom) }
    clipRect(left, top, right, bottom) {
        for (table in tables) {
            val widths = FloatArray(table.columns) { 1f }
            val heights = FloatArray(table.rows) { 1f }
            val regions = table.merges.associateBy { it.top * table.columns + it.left }
            val occupied = BooleanArray(table.rows * table.columns)
            table.merges.forEach { region ->
                for (row in region.top..region.bottom) for (column in region.left..region.right) {
                    if (row != region.top || column != region.left) occupied[row * table.columns + column] = true
                }
            }
            val text = table.cells.mapNotNull { (idx, cell) ->
                val color = cell.color
                if (occupied[idx] || cell.text.isEmpty() || color == null || color ushr 24 == 0) null
                else idx to measurer.measure(if (translateScriptText) pineChineseDrawingText(cell.text) else cell.text,
                    pineObjectTextStyle(color, (cell.size.takeIf { it > 0 } ?: 14).coerceAtMost(200).toFloat(),
                        cell.monospace, cell.textFormatting),
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = ceil(availableWidth).toInt().coerceIn(1, 2048)))
            }.toMap()

            // Establish each unmerged column and row before sharing extra space needed by merged cells.
            val visible = table.cells.filterKeys { !occupied[it] }
            for ((idx, cell) in visible.entries.sortedBy { it.key in regions }) {
                val row = idx / table.columns
                val column = idx % table.columns
                val region = regions[idx] ?: PineTableRegion(column, row, column, row)
                val layout = text[idx]
                val w = if (cell.width > 0) availableWidth * cell.width / 100 else (layout?.size?.width ?: 0) + 2 * pad
                val h = if (cell.height > 0) availableHeight * cell.height / 100 else (layout?.size?.height ?: 0) + 2 * rowPadding
                fun fit(sizes: FloatArray, from: Int, to: Int, target: Float) {
                    val extra = (target - (from..to).sumOf { sizes[it].toDouble() }.toFloat()).coerceAtLeast(0f) / (to - from + 1)
                    for (i in from..to) sizes[i] += extra
                }
                fit(widths, column, region.right, w)
                fit(heights, row, region.bottom, h)
            }
            val totalW = widths.sum()
            val totalH = heights.sum()
            val index = table.position.ordinal
            val x = left + ((availableWidth - totalW).coerceAtLeast(0f)) * (index % 3) / 2
            val y = top + ((availableHeight - totalH).coerceAtLeast(0f)) * (index / 3) / 2
            val xs = widths.runningFold(x, Float::plus)
            val ys = heights.runningFold(y, Float::plus)
            table.background?.let {
                drawRect(Color(it), Offset(x, y), Size(totalW, totalH))
                if (it ushr 24 != 0) hit?.rect(Rect(x, y, x + totalW, y + totalH))
            }
            for (idx in occupied.indices) {
                if (occupied[idx]) continue
                val row = idx / table.columns
                val column = idx % table.columns
                val region = regions[idx] ?: PineTableRegion(column, row, column, row)
                val x1 = xs[column]; val x2 = xs[region.right + 1]
                val y1 = ys[row]; val y2 = ys[region.bottom + 1]
                val point = Offset(x1, y1)
                val cellSize = Size(x2 - x1, y2 - y1)
                val cell = visible[idx]
                if (tooltip != null && tooltipClip != null && cell != null && cell.tooltip.isNotEmpty()) {
                    tooltip.hit(Rect(point, cellSize), tooltipClip, cell.tooltip)
                }
                cell?.background?.let {
                    drawRect(Color(it), point, cellSize)
                    if (it ushr 24 != 0) hit?.rect(Rect(point, cellSize))
                }
                if (table.borderWidth > 0) table.borderColor?.let {
                    val width = table.borderWidth.dp.toPx()
                    drawRect(Color(it), point, cellSize, style = Stroke(width))
                    if (it ushr 24 != 0) hit?.border(Rect(point, cellSize), width)
                }
                val layout = text[idx] ?: continue
                if (cell == null) continue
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
            if (table.frameWidth > 0) table.frameColor?.let {
                val width = table.frameWidth.dp.toPx()
                drawRect(Color(it), Offset(x, y), Size(totalW, totalH), style = Stroke(width))
                if (it ushr 24 != 0) hit?.border(Rect(x, y, x + totalW, y + totalH), width)
            }
        }
    }
}
