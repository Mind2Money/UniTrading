package com.unitrading.chart

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import com.unitrading.chart.pine.compilePine
import com.unitrading.chart.pine.runPine
import com.unitrading.chart.pine.PineException
import com.unitrading.chart.pine.PinePriceScale
import com.unitrading.chart.pine.PineDrawing
import com.unitrading.chart.pine.PineExtend
import com.unitrading.chart.pine.PineLocation
import com.unitrading.chart.pine.PineMark
import com.unitrading.chart.pine.PineResult
import com.unitrading.chart.pine.PineShape
import com.unitrading.chart.pine.PineStroke
import com.unitrading.chart.pine.PineTable
import com.unitrading.chart.pine.PineTableCell
import com.unitrading.chart.pine.PineTablePosition
import com.unitrading.chart.pine.PineTextAlign
import com.unitrading.chart.pine.PineTextVertical
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PineVisualBitmapTest {
    private val instrument = Instrument("MES", "Micro ES", "期货", 2, tickSize = 25, tickValueMicrosPerLot = 1)
    private val measurer = TextMeasurer(createFontFamilyResolver(), Density(1f), LayoutDirection.Ltr)

    private fun paint(source: String, candles: List<Candle>, x: (Double) -> Float, y: (Double) -> Float,
        pointer: Offset? = null): IntArray {
        val result = runPine(compilePine(source), candles, instrument, Timeframe.M1)
        val bitmap = ImageBitmap(120, 120)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(120f, 120f)) {
            drawRect(Color.White)
            val hover = pointer?.let { PineTooltipHover(it) }
            drawPineVisuals(result, candles.indices, candles.indices, candles, 60_000L,
                0f, 120f, 0f, 120f, 24f, measurer, x = x, y = y, tooltip = hover)
            hover?.draw(this, measurer, Color.Yellow, Color.Black)
        }
        return IntArray(120 * 120).also { bitmap.readPixels(it) }
    }

    @Test fun openStrokeClippingKeepsEdgeSegmentsAndFindsValidLogNeighbors() {
        val candles = List(12) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val source = """
            //@version=6
            indicator("Clipped")
            if barstate.islast
                points = array.from(chart.point.from_index(0, 60), chart.point.from_index(2, -1), chart.point.from_index(9, -1), chart.point.from_index(11, 60))
                polyline.new(points, line_color=#000000, line_width=2)
        """.trimIndent()
        val x = { index: Double -> index.toFloat() * 20f - 50f }
        val pixels = paint(source, candles, x, { if (it < 0) Float.NaN else it.toFloat() })
        val normal = paint(source.replace(", -1)", ", 60)"), candles, x, { it.toFloat() })
        for (col in listOf(0, 55, 119)) {
            assertEquals(0xff000000.toInt(), pixels[60 * 120 + col])
            assertEquals(pixels[60 * 120 + col], normal[60 * 120 + col])
        }
    }

    @Test fun dashedAndDottedPlotsKeepGapsAcrossAdjacentSegments() {
        val candles = List(26) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val pixels = paint("""
            //@version=6
            indicator("Line patterns")
            plot(1, color=#000000, linewidth=2, linestyle=plot.linestyle_solid)
            plot(2, color=#000000, linewidth=2, linestyle=plot.linestyle_dashed)
            plot(3, color=#000000, linewidth=2, linestyle=plot.linestyle_dotted)
        """.trimIndent(), candles, { 8f + it.toFloat() * 4f }, { it.toFloat() * 30f })
        fun ink(row: Int) = (12 until 106).count { pixels[row * 120 + it] != 0xFFFFFFFF.toInt() }
        assertEquals(94, ink(30))
        assertTrue(ink(60) in 20..80)
        assertTrue(ink(90) in 10 until ink(60))
    }

    @Test fun areaStepMarkersAndTrackPriceDrawTheirDistinctGeometry() {
        val candles = List(4) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val x = { index: Double -> 14f + index.toFloat() * 30f }
        val y = { value: Double -> value.toFloat() }
        fun plot(body: String) = paint("//@version=6\nindicator(\"Styles\")\n$body", candles, x, y)
        fun IntArray.ink(a: Int, b: Int) = this[b * 120 + a] != 0xFFFFFFFF.toInt()
        val line = "bar_index == 1 ? na : 20 + bar_index * 6"
        val area = plot("plot($line, style=plot.style_area, color=color.new(color.blue, 50), histbase=82)")
        val areaBreak = plot("plot($line, style=plot.style_areabr, color=color.new(color.blue, 50), histbase=82)")
        assertTrue(area.ink(44, 58))
        assertTrue(!areaBreak.ink(44, 58))
        assertTrue(areaBreak.ink(87, 58))
        val areaInk = area[58 * 120 + 44]
        assertTrue((areaInk ushr 16 and 255) in 40..254)

        val step = plot("plot($line, style=plot.style_stepline, color=color.red, linewidth=2)")
        val stepBreak = plot("plot($line, style=plot.style_steplinebr, color=color.red, linewidth=2)")
        val diamonds = plot("plot(20 + bar_index * 6, style=plot.style_stepline_diamond, color=color.red, linewidth=4)")
        val plain = plot("plot(20 + bar_index * 6, style=plot.style_stepline, color=color.red, linewidth=4)")
        assertTrue(step.ink(44, 26) && !stepBreak.ink(44, 26))
        assertTrue(diamonds.ink(74, 36) && !plain.ink(74, 36))

        val joined = plot("plot(44, style=plot.style_circles, join=true, color=color.red, linewidth=2)")
        val points = plot("plot(44, style=plot.style_circles, color=color.red, linewidth=2)")
        assertTrue(joined.ink(60, 44) && !points.ink(60, 44))
        val tracked = plot("plot(65, offset=-99999, show_last=1, trackprice=true)")
        assertTrue((5..114).count { tracked.ink(it, 65) } in 10..100)
    }

    @Test fun boxWrappingContainsTextAndOutlineDrawsBothInks() {
        val candles = List(3) { Candle(it * 60_000L, 100, 100, 100, 100) }
        fun box(mode: String) = paint("""
            //@version=6
            indicator("Box layout")
            if barstate.islast
                box.new(0, 8, 1, 90, text="One Two Three Four", text_size=12, text_halign=text.align_left,
                        text_valign=text.align_top, border_color=na, bgcolor=na, text_wrap=$mode)
        """.trimIndent(), candles, { 10f + it.toFloat() * 35f }, { it.toFloat() })
        val wrap = box("text.wrap_auto")
        val noWrap = box("text.wrap_none")
        fun IntArray.transparency(x: Int, y: Int) = (this[y * 120 + x] ushr 16 and 255) < 235
        assertTrue((45..113).any { x -> (10..33).any { y -> noWrap.transparency(x, y) } })
        assertTrue((45..113).none { x -> (10..89).any { y -> wrap.transparency(x, y) } })
        assertTrue((14..42).any { x -> (29..82).any { y -> wrap.transparency(x, y) } })

        val outline = paint("""
            //@version=6
            indicator("Outline")
            if barstate.islast
                label.new(1, 50, "Pine", style=label.style_text_outline, color=color.red, textcolor=color.blue, size=24)
        """.trimIndent(), candles, { 15f + it.toFloat() * 35f }, { it.toFloat() })
        assertTrue(outline.any { pixel -> (pixel ushr 16 and 255) > 200 && (pixel and 255) < 120 })
        assertTrue(outline.any { pixel -> (pixel ushr 16 and 255) < 65 && (pixel and 255) > 230 })
    }

    @Test fun independentOverlayScaleDoesNotAlterMainChartBounds() {
        val candles = List(3) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val source = "//@version=6\nindicator(\"Independent\", overlay=true, scale=scale.none)\nplot(3000 + bar_index)"
        val result = runPine(compilePine(source), candles, instrument, Timeframe.M1)
        val pane = ChartPinePanel(result, 0)
        val y = pane.independentY(pane.bounds(candles.indices, candles.indices, candles, 60_000L), 0f, 100f)
        assertEquals(95f, y(3_000.0))
        assertEquals(5f, y(3_002.0))
        assertTrue(pineOverlayScaleValues(listOf(pane), candles.indices, candles.indices, candles, 60_000L, 100.0).isEmpty())
        assertFailsWith<PineException> { compilePine(source.replace("overlay=true, ", "")) }
        assertFailsWith<PineException> { compilePine(source.replace("scale.none", "scale.left")) }
        assertEquals(PinePriceScale.LEFT, compilePine(source.replace("overlay=true, scale=scale.none", "scale=scale.left")).priceScale)
        assertEquals(PinePriceScale.RIGHT, compilePine(source.replace("overlay=true, scale=scale.none", "scale=scale.right")).priceScale)
    }

    @Test fun arrowHeadsPaintAtObjectEndpointsAndNotAtViewClips() {
        val candles = List(3) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val pixels = paint("""
            //@version=6
            indicator("Endpoint arrows")
            if barstate.islast
                line.new(0, 20, 2, 20, color=#000000, style=line.style_arrow_both)
                line.new(-2, 50, 2, 50, color=#000000, style=line.style_arrow_left)
                points = array.from(chart.point.from_index(0, 80), chart.point.from_index(2, 80))
                polyline.new(points, line_color=#000000, line_style=line.style_arrow_right)
        """.trimIndent(), candles, { 20f + it.toFloat() * 40f }, { it.toFloat() })
        fun hasArrowInk(y: Int, x: IntRange) = (y + 2..y + 4).any { row ->
            x.any { pixels[row * 120 + it] != 0xFFFFFFFF.toInt() }
        }
        assertTrue(hasArrowInk(20, 21..27))
        assertTrue(hasArrowInk(20, 93..99))
        assertTrue(!hasArrowInk(50, 0..10))
        assertTrue(!hasArrowInk(80, 21..27))
        assertTrue(hasArrowInk(80, 93..99))
    }

    @Test fun tooltipAppearsOnlyWhenThePointerHitsTheRenderedLabel() {
        val source = """
            //@version=6
            indicator("Tooltip")
            label.new(0, 2, "", style=label.style_circle, color=#000000, size=size.large, tooltip="Footprint level")
        """.trimIndent()
        val candles = listOf(Candle(0, 100, 100, 100, 100))
        fun paintAt(point: Offset) = paint(source, candles, { 60f }, { 60f }, point)
        assertTrue(0xFFFFFF00.toInt() in paintAt(Offset(60f, 60f)))
        assertTrue(0xFFFFFF00.toInt() !in paintAt(Offset(10f, 10f)))
    }

    @Test fun bollingerBarsDrawTheBodyAboveTheEarlierWickLayer() {
        val candles = listOf(Candle(0, 1_800, 2_000, 1_000, 1_200, 10))
        val pixels = paint("""
            //@version=6
            indicator("Bars", overlay=true, explicit_plot_zorder=true, behind_chart=false)
            plotcandle(high, high, low, low, color=#0D349E, bordercolor=#0D349E, wickcolor=na)
            plotcandle(open, high, low, close, color=#F23645, bordercolor=#F23645, wickcolor=na)
        """.trimIndent(), candles, { 60f }, { 100f - it.toFloat() * 4f })
        assertEquals(0xFF0D349E.toInt(), pixels[25 * 120 + 60])
        assertEquals(0xFFF23645.toInt(), pixels[40 * 120 + 60])
    }

    @Test fun rsiGradientChangesColorWithinTheBand() {
        val candles = listOf(Candle(0, 100, 100, 100, 100), Candle(60_000, 100, 100, 100, 100))
        val pixels = paint("""
            //@version=6
            indicator("Gradient")
            p = plot(100, color=na)
            q = plot(0, color=na)
            fill(p, q, 100, 0, top_color=color.red, bottom_color=color.green)
        """.trimIndent(), candles, { 20f + it.toFloat() * 80f }, { 100f - it.toFloat() })
        val upper = pixels[10 * 120 + 60]
        val lower = pixels[90 * 120 + 60]
        assertTrue((upper ushr 16 and 255) > (lower ushr 16 and 255))
        assertTrue((lower ushr 8 and 255) > (upper ushr 8 and 255))
    }

    @Test fun steppedPlotChangesVerticallyBetweenTheCandleCenters() {
        val candles = listOf(Candle(0, 1_000, 1_000, 1_000, 1_000), Candle(60_000, 2_000, 2_000, 2_000, 2_000))
        val color = 0xFF0D349E.toInt()
        val pixels = paint("""
            //@version=6
            indicator("Steps", overlay=true)
            plot(close, color=#0D349E, linewidth=4, style=plot.style_stepline)
        """.trimIndent(), candles, { 20f + it.toFloat() * 80f }, { 100f - it.toFloat() * 3f })
        assertEquals(color, pixels[70 * 120 + 40])
        assertEquals(color, pixels[55 * 120 + 60])
        assertEquals(color, pixels[40 * 120 + 80])
        assertEquals(0xFFFFFFFF.toInt(), pixels[62 * 120 + 40])
    }

    @Test fun boxTextUsesTheRequestedVerticalAlignment() {
        val candles = listOf(Candle(0, 100, 100, 100, 100), Candle(60_000, 100, 100, 100, 100))
        val pixels = paint("""
            //@version=6
            indicator("Text")
            area = box.new(0, 80, 1, 20, bgcolor=na, border_color=na, text="BOTTOM", text_color=#000000)
            area.set_text_valign(text.align_bottom)
        """.trimIndent(), candles, { 20f + it.toFloat() * 80f }, { 110f - it.toFloat() })
        fun hasInk(rows: IntRange) = rows.any { row -> (22..98).any { pixels[row * 120 + it] != 0xFFFFFFFF.toInt() } }
        assertTrue(hasInk(68..88))
        assertTrue(!hasInk(32..60))
    }

    @Test fun linefillsPaintBetweenInvisibleLinesAndFollowOnlySharedExtensions() {
        val candles = List(3) { Candle(it * 60_000L, 100, 100, 100, 100) }
        fun channel(secondExtend: String) = paint("""
            //@version=6
            indicator("Channel")
            if barstate.islast
                upper = line.new(0, 20, 1, 30, color=na, extend=extend.right)
                lower = line.new(0, 40, 1, 50, color=na, extend=extend.$secondExtend)
                linefill.new(upper, lower, #0080FF)
        """.trimIndent(), candles, { 20f + it.toFloat() * 40f }, { it.toFloat() })
        val sharedExtension = channel("right")
        val oneExtension = channel("none")
        val blue = 0xFF0080FF.toInt()
        val white = 0xFFFFFFFF.toInt()
        assertEquals(blue, sharedExtension[45 * 120 + 100])
        assertEquals(white, oneExtension[45 * 120 + 100])
        assertEquals(blue, oneExtension[35 * 120 + 40])
        assertEquals(white, sharedExtension[30 * 120 + 100])
    }

    @Test fun polylinesRenderTheClosedFillAndTheCurvedStrokeOnTheChart() {
        val candles = List(3) { Candle(it * 60_000L, 100, 100, 100, 100) }
        val coordinates = { value: Double -> 20f + value.toFloat() * 40f }
        val price = { value: Double -> value.toFloat() }
        val closed = paint("""
            //@version=6
            indicator("Polygon")
            if barstate.islast
                points = array.from(chart.point.from_index(0, 95), chart.point.from_index(1, 25), chart.point.from_index(2, 95))
                doomed = polyline.new(points, closed=true, fill_color=#FF0000, line_color=na)
                polyline.delete(doomed)
                polyline.new(points, closed=true, fill_color=#0080FF, line_color=#000000, line_width=2)
        """.trimIndent(), candles, coordinates, price)
        assertEquals(0xFF0080FF.toInt(), closed[65 * 120 + 60])
        assertEquals(0xFF000000.toInt(), closed[95 * 120 + 60])
        assertEquals(0xFFFFFFFF.toInt(), closed[65 * 120 + 20])
        val curved = paint("""
            //@version=6
            indicator("Curve")
            if barstate.islast
                points = array.from(chart.point.from_index(0, 80), chart.point.from_index(1, 80), chart.point.from_index(2, 20))
                polyline.new(points, curved=true, line_color=#000000, line_width=2)
        """.trimIndent(), candles, coordinates, price)
        assertTrue((82..87).any { curved[it * 120 + 40] != 0xFFFFFFFF.toInt() })
        assertEquals(0xFFFFFFFF.toInt(), curved[79 * 120 + 40])
    }

    @Test fun mergedTableCellStaysAnchoredInItsPane() {
        val result = runPine(compilePine("""
            //@version=6
            indicator("Table")
            var table panel = table.new(position.bottom_right, 2, 1, bgcolor=#FFA000)
            table.cell(panel, 0, 0, "", width=25, height=25, bgcolor=#349E66, tooltip="Merged cell")
            table.merge_cells(panel, 0, 0, 1, 0)
        """.trimIndent()), listOf(Candle(0, 100, 100, 100, 100)), instrument, Timeframe.M1)
        fun paint(pointer: Offset): IntArray {
            val bitmap = ImageBitmap(120, 120)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(120f, 120f)) {
                drawRect(Color.White)
                val hover = PineTooltipHover(pointer)
                drawPineTables(result.paneTables, 10f, 110f, 10f, 110f, measurer, hover)
                hover.draw(this, measurer, Color.Magenta, Color.Black)
            }
            return IntArray(120 * 120).also { bitmap.readPixels(it) }
        }
        val pixels = paint(Offset(111f, 105f))
        assertEquals(0xFF349E66.toInt(), pixels[98 * 120 + 98])
        assertEquals(0xFFFFFFFF.toInt(), pixels[15 * 120 + 15])
        assertEquals(0xFFFFFFFF.toInt(), pixels[112 * 120 + 112])
        assertTrue(pixels.none { it == 0xFFFF00FF.toInt() })
        assertTrue(paint(Offset(108f, 105f)).any { it == 0xFFFF00FF.toInt() })
    }

    private fun snapshot(
        drawings: List<PineDrawing> = emptyList(), marks: List<PineMark> = emptyList(),
        sites: List<Int> = emptyList(), budget: Int = 16_000, hit: PineVisualHit? = null,
        project: (Double) -> Float = { it.toFloat() },
    ): IntArray {
        val result = PineResult("", false, emptyList(), emptyList(), emptyList(), marks,
            drawings, emptyArray(), emptyArray()).copy(visualOrder = sites, explicitPlotZorder = sites.isNotEmpty())
        val bitmap = ImageBitmap(120, 120)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(120f, 120f)) {
            drawRect(Color.White)
            drawPineVisuals(result, 0..119, 0..119, emptyList(), 60_000L,
                0f, 120f, 0f, 120f, 1f, measurer, geometryBudget = PineGeometryBudget(budget),
                x = project, y = { it.toFloat() }, hit = hit)
        }
        return IntArray(120 * 120).also { bitmap.readPixels(it) }
    }

    @Test fun offscreenObjectsLeaveBudgetForCrossingAndExtendedLinesAndBoxes() {
        val ink = 0xff0080ff.toInt()
        val line = PineDrawing.Line(-90.0, 24.0, 150.0, 24.0, false, PineExtend.NONE, ink, PineStroke.SOLID, 2f, false)
        val ray = line.copy(x1 = 150.0, x2 = 160.0, y1 = 36.0, y2 = 36.0, extend = PineExtend.LEFT)
        val box = PineDrawing.Box(-40.0, 60.0, -20.0, 80.0, false, PineExtend.RIGHT, ink,
            PineStroke.SOLID, 2f, ink, "", null, false)
        val offscreen = PineDrawing.Label(700.0, 100.0, false, PineLocation.ABSOLUTE,
            PineShape.LABEL_LEFT, ink, "Away", ink, 12f, false)
        val drawings = buildList {
            add(line)
            add(ray)
            add(box)
            repeat(100) {
                add(ray.copy(extend = PineExtend.RIGHT))
                add(box.copy(extend = PineExtend.LEFT))
                add(offscreen)
            }
        }
        val hit = PineVisualHit(Offset(50f, 36f), Offset(50f, 70f), 0f)
        val pixels = snapshot(drawings, budget = 8, hit = hit)
        for (row in listOf(24, 36, 60, 80)) assertEquals(ink, pixels[row * 120 + 50])
        assertEquals(0xffffffff.toInt(), pixels[70 * 120 + 50], "only the horizontal borders extend")
        assertTrue(hit.firstHit && !hit.secondHit)
    }

    @Test fun sideLabelAndBoxShareProjectedAnchorsWithTextAndHitTesting() {
        val ink = 0xff0080ff.toInt()
        val label = PineDrawing.Label(-78.0, 30.0, false, PineLocation.ABSOLUTE, PineShape.LABEL_LEFT,
            ink, "WWWWWWWWWWWWWWWWWW", ink, 12f, false)
        val box = PineDrawing.Box(20.0, 55.0, 100.0, 100.0, false, PineExtend.NONE, null,
            PineStroke.SOLID, 1f, ink, "Box", ink, false)
        val hit = PineVisualHit(Offset(8f, 30f), Offset(60f, 78f), 0f)
        var projections = 0
        val pixels = snapshot(listOf(label, box), hit = hit) { projections++; it.toFloat() }
        assertEquals(3, projections)
        assertEquals(ink, pixels[30 * 120 + 8])
        assertTrue(hit.firstHit && hit.secondHit)
    }

    @Test fun explicitSitesKeepDuplicateMarksInOrderWithoutScanningEverySite() {
        fun mark(site: Int, color: Int) = PineMark(60, 60.0, PineLocation.ABSOLUTE,
            PineShape.SQUARE, color, "", null, 12f, false, site)
        val lastColor = 0xff123456.toInt()
        val source = List(80) { mark(it % 16, 0xffff0000.toInt()) } + mark(0, lastColor) + mark(9, 0xff0000ff.toInt())
        var visits = 0
        val marks = object : AbstractList<PineMark>() {
            override val size = source.size
            override fun get(index: Int): PineMark { visits++; return source[index] }
        }
        val pixels = snapshot(marks = marks, sites = (15 downTo 0).toList())
        assertEquals(lastColor, pixels[60 * 120 + 60])
        assertTrue(visits <= source.size * 2 + 20, "marks visited $visits times")
    }

    @Test fun fixedSizeOverflowTableOnlyPaintsCellsInThePane() {
        val ink = 0xff123456.toInt()
        val cell = PineTableCell("wide", ink, ink, 14, PineTextAlign.CENTER, PineTextVertical.CENTER, 100f, 100f)
        val all = (0 until 100).associateWith { cell }
        val visited = mutableListOf<Int>()
        val cells = object : Map<Int, PineTableCell> by all {
            override fun get(key: Int): PineTableCell? { visited.add(key); return all[key] }
        }
        val table = PineTable(PineTablePosition.TOP_LEFT, 10, 10, null, null, 0, null, 0, cells)
        val bitmap = ImageBitmap(120, 120)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(120f, 120f)) {
            drawRect(Color.White)
            drawPineTables(listOf(table), 10f, 110f, 10f, 110f, measurer)
        }
        val pixels = IntArray(120 * 120).also { bitmap.readPixels(it) }
        assertEquals(ink, pixels[50 * 120 + 50])
        assertEquals(0xffffffff.toInt(), pixels[50 * 120 + 115])
        assertEquals(listOf(0), visited)
    }
}
