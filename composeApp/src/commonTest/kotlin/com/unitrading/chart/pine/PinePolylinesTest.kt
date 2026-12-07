package com.unitrading.chart.pine

import com.unitrading.broker.Candle
import com.unitrading.broker.Instrument
import com.unitrading.broker.Timeframe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PinePolylinesTest {
    private val instrument = Instrument("TEST", "Test", "Futures", 2, tickValueMicrosPerLot = 1)
    private val bars = List(4) { i -> Candle(i * 60_000L, 1_000, 1_250, 800, 1_000, 1) }

    private fun source(body: String, polylineLimit: Int = 50) =
        compilePine("//@version=6\nindicator(\"Points\", overlay=true, max_polylines_count=$polylineLimit)\n${body.trimIndent()}")

    @Test fun pointConstructorsAndCopiesSupplyCoordinatesToAllDrawingOverloads() {
        val script = source("""
            if barstate.islast
                chart.point a = chart.point.now(11)
                chart.point b = chart.point.from_time(time + 60000, 9)
                chart.point c = chart.point.new(time + 120000, bar_index + 2, 12)
                line ln = line.new(a, b, xloc.bar_time)
                ln.set_second_point(c)
                box bx = box.new(top_left=a, bottom_right=b, xloc=xloc.bar_time)
                bx.set_bottom_right_point(c)
                label tag = label.new(point=a, text="point")
                chart.point duplicate = a.copy()
                duplicate.price := 13
                tag.set_point(duplicate)
                array<chart.point> vertices = array.from(a, b, c)
                polyline.new(vertices, curved=true, closed=true, xloc=xloc.bar_time, fill_color=color.blue)
                a.price := 50
                vertices.clear()
        """)
        val drawings = runPine(script, bars, instrument, Timeframe.M1).drawings
        val line = drawings.filterIsInstance<PineDrawing.Line>().single()
        assertEquals(180_000.0, line.x1)
        assertEquals(300_000.0, line.x2)
        assertEquals(12.0, line.y2)
        val box = drawings.filterIsInstance<PineDrawing.Box>().single()
        assertEquals(180_000.0, box.left)
        assertEquals(300_000.0, box.right)
        val label = drawings.filterIsInstance<PineDrawing.Label>().single()
        assertEquals(3.0, label.x)
        assertEquals(13.0, label.y)
        val poly = drawings.filterIsInstance<PineDrawing.Polyline>().single()
        assertTrue(poly.closed && poly.curved && poly.byTime && poly.onPrice && poly.fill != null)
        assertEquals(listOf(PinePolylineVertex(180_000.0, 11.0), PinePolylineVertex(240_000.0, 9.0),
            PinePolylineVertex(300_000.0, 12.0)), poly.vertices)
    }

    @Test fun polylinesRespectDeletionQuotaAndOpenBarRollback() {
        val script = source("""
            var chart.point a = chart.point.from_index(0, 1)
            var chart.point[] points = array.from(a, chart.point.from_index(1, 3))
            if barstate.islast
                a.price := close
                polyline.new(points, line_color=color.red)
                polyline.new(points, line_color=color.orange)
                array.get(polyline.all, 0).delete()
                polyline.new(points, line_color=color.blue)
            plot(array.size(polyline.all))
        """, polylineLimit = 1)
        val session = PineRealtimeSession(script, instrument, Timeframe.M1, 0, 0, emptyMap())
        val initial = assertNotNull(session.update(bars, true, false))
        val revised = bars.dropLast(1) + bars.last().copy(close = 1_050)
        val latest = assertNotNull(session.update(revised, true, false))
        assertEquals(1.0, latest.plots.single().values.last())
        assertEquals(10.0, (initial.drawings.single() as PineDrawing.Polyline).vertices[0].y)
        val drawing = latest.drawings.single() as PineDrawing.Polyline
        assertEquals(PINE_BLUE, drawing.color)
        assertEquals(listOf(PinePolylineVertex(0.0, 10.5), PinePolylineVertex(1.0, 3.0)), drawing.vertices)
        assertFailsWith<PineException> { source("polyline.new(array.from(1, 2))") }
    }
}
