package com.unitrading.chart.drawing

import androidx.compose.ui.geometry.Offset
import com.unitrading.app.MemorySnapshotStore
import kotlinx.coroutines.Dispatchers
import kotlin.test.*

class DrawingContinuationTest {
    private val ctx = testContext()
    private var time = 0L
    private fun chart() = ChartDrawings(MemorySnapshotStore(), Dispatchers.Unconfined).apply { bind("TEST") }
    private fun press(at: Offset, down: Boolean = true, shift: Boolean = false) =
        PointerInfo(at, false, shift, false, down, ++time * 500)

    private fun ChartDrawings.click(point: Offset, shift: Boolean = false) {
        assertTrue(pointerDown(press(point, shift = shift), ctx, emptyList()) { false })
        pointerUp(press(point, false), ctx, emptyList()) { _, _ -> }
    }

    private fun ChartDrawings.drawOne(kind: DrawingTool, pass: Int) {
        val before = drawings.size
        val count = if (kind.anchors > 0) kind.anchors else 4
        val points = List(count) { i -> at(7 + pass * 5 + i * 11, 39_000L + (i % 2) * 1_500 + i * 100, ctx) }
        if (kind.anchors == FREEHAND) {
            assertTrue(pointerDown(press(points.first()), ctx, emptyList()) { false })
            points.drop(1).forEach { pointerMove(press(it), ctx, emptyList()) }
            pointerUp(press(points.last(), false), ctx, emptyList()) { _, _ -> }
        } else {
            points.forEachIndexed { index, point ->
                pointerHover(press(point, false), ctx, emptyList())
                click(point)
                if (index < count - 1 || kind.anchors == OPEN_ANCHORS) {
                    assertNull(transferableTool, kind.name)
                    assertNotNull(frame(ctx).draft, kind.name)
                }
            }
            if (kind.anchors == OPEN_ANCHORS) assertTrue(finishOpen(ctx), kind.name)
        }
        if (kind.promptsForText) {
            assertNull(transferableTool, kind.name)
            finishText(assertNotNull(inlineText, kind.name), "Label $pass")
        }
        if (kind == DrawingTool.IMAGE) finishImage(assertNotNull(pendingImageId), pixel)
        assertNull(draft, kind.name)
        val frame = frame(ctx)
        if (kind == DrawingTool.MEASURE) {
            assertEquals(before, drawings.size)
            assertNotNull(measured)
            assertNotNull(frame.draft)
        } else {
            assertEquals(before + 1, drawings.size, kind.name)
            assertEquals(drawings.size, frame.scenes.size, kind.name)
            assertEquals(kind, drawings.last().tool)
            if (kind.promptsForText) assertEquals("Label $pass", drawings.last().text)
            if (kind == DrawingTool.ICON) assertEquals("★", drawings.last().glyph)
            if (kind == DrawingTool.IMAGE) assertNotNull(drawings.last().imageId)
        }
        assertEquals(kind, transferableTool, kind.name)
    }

    @Test fun everyToolRepeatsLocallyAndInAnotherPane() {
        val failures = mutableListOf<String>()
        for (kind in DrawingTool.entries) {
            try {
                val a = chart()
                val b = chart()
                a.keepDrawing = true
                a.chooseTool(kind, if (kind == DrawingTool.ICON) "★" else null)
                a.drawOne(kind, 0)
                a.drawOne(kind, 1)
                b.acceptToolFrom(a)
                assertNull(a.tool)
                assertTrue(b.keepDrawing)
                b.drawOne(kind, 2)
                b.drawOne(kind, 3)
                assertTrue(b.escape())
                assertNull(b.tool)
                assertFalse(b.keepDrawing)
                assertTrue(a.keepDrawing)
                if (kind != DrawingTool.MEASURE) {
                    val expected = b.drawings
                    assertNotEquals(expected.first().id, expected.last().id)
                    b.undo()
                    assertEquals(1, b.drawings.size)
                    assertEquals(2, a.drawings.size)
                    b.redo()
                    assertEquals(expected, b.drawings)
                }
            } catch (error: AssertionError) {
                failures += "${kind.name}: ${error.message?.take(140)}"
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test fun cancelledOrInvalidImageAddsNeitherDrawingNorUndoStep() {
        val d = chart()
        d.keepDrawing = true
        d.chooseTool(DrawingTool.IMAGE)
        for (bytes in listOf(null, byteArrayOf(1, 2))) {
            d.click(at(20, 40_000))
            val pending = assertNotNull(d.pendingImageId)
            d.finishImage(pending, bytes)
            assertTrue(d.drawings.isEmpty())
            assertFalse(d.canUndo)
            assertEquals(DrawingTool.IMAGE, d.transferableTool)
        }
    }

    @Test fun selectingAnotherToolInTheDestinationKeepsTheTemporaryMode() {
        val a = chart()
        val b = chart()
        a.keepDrawing = true
        a.chooseTool(DrawingTool.VERTICAL_LINE)
        b.acceptToolFrom(a)
        b.drawOne(DrawingTool.VERTICAL_LINE, 0)
        b.chooseTool(DrawingTool.RECTANGLE)
        b.drawOne(DrawingTool.RECTANGLE, 1)
        b.cancelTool()
        assertFalse(b.keepDrawing)
    }

    @Test fun lateImageResultsCannotReplaceAnotherRequestOrCrossSymbols() {
        val d = chart()
        d.keepDrawing = true
        d.chooseTool(DrawingTool.IMAGE)
        d.click(at(10, 39_000))
        val first = assertNotNull(d.pendingImageId)
        assertNull(d.transferableTool)
        assertTrue(d.drawings.isEmpty())
        d.bind("OTHER")
        d.chooseTool(DrawingTool.IMAGE)
        d.click(at(20, 40_000))
        val second = assertNotNull(d.pendingImageId)
        d.finishImage(first, pixel)
        assertEquals(second, d.pendingImageId)
        assertTrue(d.drawings.isEmpty())
        d.finishImage(second, pixel)
        assertEquals(second, d.drawings.single().id)
        d.bind("TEST")
        assertTrue(d.drawings.isEmpty())
    }

    @Test fun inProgressAndCancelledDrawingsCannotMigrate() {
        val a = chart()
        val b = chart()
        a.keepDrawing = true
        a.chooseTool(DrawingTool.PATH)
        a.click(at(20, 40_000))
        b.acceptToolFrom(a)
        assertNull(b.tool)
        assertTrue(a.escape())
        assertTrue(a.drawings.isEmpty())
        a.chooseTool(DrawingTool.TEXT)
        a.click(at(20, 40_000))
        b.acceptToolFrom(a)
        assertNull(b.tool)
        a.finishText(assertNotNull(a.inlineText), null)
        assertTrue(a.drawings.isEmpty())
        assertFalse(a.canUndo)
        assertEquals(DrawingTool.TEXT, a.transferableTool)
    }

    @Test fun shiftMeasureRemainsTemporary() {
        val d = chart()
        d.keepDrawing = true
        d.click(at(10, 39_000), shift = true)
        d.click(at(20, 40_000))
        assertNotNull(d.measured)
        assertNull(d.tool)
        assertTrue(d.keepDrawing)
    }

    // 1 x 1 PNG. Exercise the actual image decoding path without opening a native picker.
    private val pixel = kotlin.io.encoding.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
}
