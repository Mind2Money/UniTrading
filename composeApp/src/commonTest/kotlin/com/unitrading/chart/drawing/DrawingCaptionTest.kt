package com.unitrading.chart.drawing

import com.unitrading.broker.Timeframe
import kotlinx.serialization.json.Json
import kotlin.test.*

class DrawingCaptionTest {
    private val ctx = testContext()
    private val p = DrawingPoint(START + 20 * HOUR, 40000.0)
    private val q = DrawingPoint(START + 65 * HOUR, 40100.0)
    private val r = DrawingPoint(START + 52 * HOUR, 40800.0)
    private val marker = CaptionTemplate("High", "PDH {{price}}", "#FF0055", 2, 12,
        16, true, true, "#33CC11", 4f, DrawingDash.DASHED, true)

    @Test fun allLineToolsSupportNineDistinctEditableSlotsAndKeepTheirAnchors() {
        val tools = DrawingTool.entries.filter { it.lineCaption }
        assertTrue(tools.containsAll(listOf(DrawingTool.HORIZONTAL_LINE, DrawingTool.VERTICAL_LINE,
            DrawingTool.TREND_LINE, DrawingTool.EXTENDED_LINE, DrawingTool.PARALLEL_CHANNEL, DrawingTool.RAY)))
        for (tool in tools) {
            val line = newDrawing(tool, "a", listOf(p, q, r).take(tool.anchors))
            val slots = (0..8).map { slot ->
                val result = marker.copy(slot = slot).applyTo(line, CaptionMode.FULL)
                assertEquals(line.points, result.points)
                val scene = buildScene(result, ctx)
                val center = assertNotNull(scene.captionBox, tool.name).center
                assertTrue(scene.lineTextAt(center, 1f))
                assertEquals(result, scene.drawing)
                assertEquals(center, buildScene(result, ctx, editingText = true).captionBox?.center)
                center
            }
            assertEquals(9, slots.distinct().size, tool.name)
        }
    }

    @Test fun gapAndSlotSurviveTemplatesWithoutChangingLegacyContent() {
        val line = newDrawing(DrawingTool.HORIZONTAL_LINE, "l", listOf(p)).copy(text = "A")
        val edited = marker.applyTo(line, CaptionMode.FULL)
        val fresh = DrawingDefaults.of(edited)
        val loaded = Json.decodeFromString<DrawingDefaults>(Json.encodeToString(fresh))
        val next = loaded.applyTo(line)
        assertEquals("A", next.text)
        assertEquals(2, next.style.rayCaptionSlot)
        val box = assertNotNull(buildScene(next, ctx).captionBox)
        assertEquals(ctx.coords.y(p.price) - 12f, box.bottom, .01f)
        assertEquals(ctx.coords.plot.right - 8f, box.right, .01f)
        assertEquals(line, DrawingDefaults.of(line).applyTo(next))
        val earlier = buildScene(line, ctx).captionBox!!
        assertEquals(ctx.coords.plot.center.x, earlier.center.x)
        assertEquals(ctx.coords.y(p.price) - 2f, earlier.bottom)
    }

    @Test fun tokensFollowTheCurrentContextWithoutReplacingTheEditableSource() {
        val raw = "{{price}} {{date}} {{symbol}} {{timeframe}} {{other}}"
        val d = newDrawing(DrawingTool.HORIZONTAL_RAY, "x", listOf(p.copy(timeMs = START))).copy(text = raw)
        val scene = buildScene(d, ctx)
        assertEquals("${ctx.price(p.price)} 2023-11-15 TEST 1h {{other}}",
            scene.parts.filterIsInstance<TextPart>().single().text)
        assertEquals(raw, scene.drawing.text)
        val moved = d.copy(points = listOf(p.copy(price = 40100.0, timeMs = START + 24 * HOUR)),
            text = "{{价格}} {{日期}} {{品种}} {{周期}}")
        assertEquals("${ctx.price(40100.0)} 2023-11-16 TEST 5m",
            moved.captionFor(testContext(timeframe = Timeframe.M5)))
        assertEquals("${ctx.price(p.price)} 2023-11-14 TEST D {{other}}",
            d.captionFor(testContext(timeframe = Timeframe.D1)))
        val c = ctx.coords
        val range = DrawingContext(DrawingCoordinates(c.candles, c.periodMs, c.viewport, c.plot,
            c.chartBottom, c.scale, emptyList(), "left/TEST|LIVE|TEST|20r"), ctx.instrument, Timeframe.M1,
            ctx.density, ctx.surface, ctx.ink, ctx.up, ctx.down, ctx.measure, zoneId = "America/Chicago")
        assertEquals("${ctx.price(p.price)} 2023-11-14 TEST 20r {{other}}", d.captionFor(range))
        assertEquals("unmodified", moved.copy(text = "unmodified").captionFor(ctx))
    }

    @Test fun applyingStyleIsExplicitAndDoesNotReplaceGeometryOrOtherDrawingProperties() {
        val source = newDrawing(DrawingTool.RAY, "ray", listOf(p, q)).copy(text = "old",
            params = mapOf("extra" to 17.0), folder = "study")
        assertEquals(source.copy(text = marker.text), marker.applyTo(source, CaptionMode.CONTENT))
        val formatted = marker.applyTo(source, CaptionMode.FORMATTED)
        assertEquals(source.style.color, formatted.style.color)
        assertEquals(source.style.width, formatted.style.width)
        assertEquals(source.style.dash, formatted.style.dash)
        assertEquals(marker.color, formatted.style.textColor)
        assertEquals(16, formatted.style.fontSize)
        assertEquals(12, formatted.captionGap)
        val full = marker.applyTo(source, CaptionMode.FULL)
        assertEquals(formatted.copy(style = formatted.style.copy(color = "#33CC11", width = 4f, dash = DrawingDash.DASHED)), full)
        assertTrue(full.style.extendRight)
        assertEquals(17.0, full.params["extra"])
        assertEquals(source.copy(locked = true), marker.applyTo(source.copy(locked = true), CaptionMode.FULL))
        val rect = marker.applyTo(newDrawing(DrawingTool.RECTANGLE, "b", listOf(p, q)), CaptionMode.FULL)
        assertEquals(2, rect.style.captionSlot)
        assertEquals(12, rect.style.captionInset)
        assertEquals(marker.copy(name = marker.text, favorite = false), CaptionTemplate.from(full))
    }
}
